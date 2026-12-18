package jp.hiromu.myuchan.mascot

import java.net.URI
import java.net.URL

/**
 * 主中継⇄予備中継の自動切替（item16 sub3770、2026-12-17）。
 *
 * 判定条件:
 * - 主への要求（信号 /state の1ポーリング周期、または声一覧取得
 *   1回）が HTTP 5xx か接続失敗で終わることを「失敗1票」とする。
 *   既存リトライの内側の試行は数えない（瞬断で切り替えない）。
 * - 失敗票が8秒以上空けて2票以上、最初の票から45秒以上にわたって
 *   5分以内の窓に集まったら予備へ切り替える（v4.0.5 レビュー
 *   P2-5）。信号10秒・声15秒の両方が票になるため、約10秒の瞬断
 *   でも2票が集まって最低約10分の予備滞在＋drain が発生していた。
 *   主の障害（rows_read 上限等）は分〜時間単位で続くので、切替が
 *   約45秒遅れても実害は小さく、その間の通知は通知送信側の予備
 *   再送で拾える。成功・401/403・その他4xx は票を消す（鍵の問題は
 *   予備でも直らないので切り替えない）。HTTP 200 は本文の形に
 *   よらず「中継は生きている」として票を消す。
 * - 予備中は主へ5分ごとに1回だけ GET /state で復帰判定する
 *   （新規ポーリングはこの probe だけ。平常時は予備を叩かない）。
 *   200が2回連続（間隔4分以上を状態機械でも強制）したら主へ
 *   戻る。予備滞在は最低でも約10分になるので、主が 500/200 を
 *   繰り返しても切替は約10分に1往復までしか起きない。
 * - 主へ戻った直後とアプリ起動直後は drainStandby=true とし、
 *   予備側に残ったクリップを捌く間、声の取得は「予備→主」の順で
 *   両方行う。drain の終了条件は「予備に未処理の通常クリップが
 *   無い」こと（v4.0.5 レビュー P1-3）。保留・イヤホン保留・
 *   挨拶・確認・要約待ちのクリップが残っていても drain は終わり、
 *   回答・中止・イヤホン接続などの状態変化で再開する。共有状態
 *   （保留・承認・イヤホン保留・要約・確認・挨拶イベント）の
 *   所有者は現在の宛先（主側 pass）だけで、drain pass は予備側
 *   クリップの再生・破棄・ack だけを行う（P1-1〜P1-3）。
 *   生成側が先に主へ戻っていても、予備に残った声が孤児にならない。
 *   再生済みID集合（Prefs）が二重再生の最終防衛。
 *
 * 判定だけを担う純粋ロジックで、宛先の差し替えは MascotService、
 * 声の二重取得は VoiceAutoplay が行う。手動切替（設定で自動切替を
 * 切って宛先を固定する）は RelayCredentials 側で残す。
 */
internal object RelayFallbackLogic {
    enum class Mode { PRIMARY, STANDBY }

    /** 既知の本予備ペア。鍵を別ホストへ送らないため、予備URLの
     *  自動補完はこのペアの時だけ行う（配布先の自前中継では
     *  予備URLを明示設定した時だけ自動切替する）。 */
    const val KNOWN_PRIMARY_HOST = "glow-relay.hid4ro.workers.dev"
    const val KNOWN_STANDBY_HOST = "glow-relay-standby.vercel.app"
    const val KNOWN_PRIMARY_STATE_URL = "https://$KNOWN_PRIMARY_HOST/state"
    const val KNOWN_STANDBY_STATE_URL = "https://$KNOWN_STANDBY_HOST/state"

    const val FAILURE_VOTES_TO_SWITCH = 2
    const val FAILURE_VOTE_MIN_GAP_MS = 8_000L
    /** 最初の票からこの時間以上失敗が続いて初めて切り替える。
     *  信号と声の両方が票になるため、瞬断の2票で切り替えない。 */
    const val FAILURE_VOTE_MIN_SPAN_MS = 45_000L
    const val FAILURE_VOTE_WINDOW_MS = 5 * 60_000L
    const val PROBE_SUCCESSES_TO_RETURN = 2
    const val PROBE_MIN_GAP_MS = 4 * 60_000L

    /** 5xx か接続失敗（httpCode=null）だけが切替の票になる。 */
    fun isSwitchFailure(httpCode: Int?): Boolean =
        httpCode == null || httpCode in 500..599

    /**
     * 通知送信の再送先（v4.0.5 レビュー P2-2）。現在の宛先が主なら
     * 予備、予備なら主へ再送する。反対側が無い・同じURLなら null。
     */
    fun retryDestinationUrl(
        primaryUrl: String?,
        standbyUrl: String?,
        activeUrl: String?
    ): String? {
        val other = if (activeUrl != null && activeUrl == standbyUrl) {
            primaryUrl
        } else {
            standbyUrl
        }
        return other?.takeIf { it != activeUrl }
    }

    /**
     * 保持中の現在宛先が、保存済み設定（主／予備）のどちらかと
     * URL・鍵とも一致するか（P2-4）。設定を消した・替えた後に
     * 古い宛先へ鍵と通知本文を送らないための照合。
     */
    fun isActiveConfigCurrent(
        savedPrimaryUrl: String?,
        savedPrimaryKey: String?,
        savedStandbyUrl: String?,
        activeUrl: String?,
        activeKey: String?
    ): Boolean {
        if (savedPrimaryUrl == null || activeUrl == null) return false
        if (activeKey != savedPrimaryKey) return false
        return activeUrl == savedPrimaryUrl ||
            (savedStandbyUrl != null && activeUrl == savedStandbyUrl)
    }

    /**
     * ペアリング成功時に旧設定の予備URLを引き継いでよいか（P2-4）。
     * 同じホストへの再ペアリングの時だけ引き継ぐ。自前中継へ
     * ペアリングし直した時に、新しい鍵と通知本文が旧予備ホストへ
     * 送られる組み合わせを作らない。
     */
    fun inheritStandbyOnPairing(
        savedPrimaryHost: String?,
        savedStandbyUrl: String?,
        newPrimaryHost: String?
    ): String? =
        if (savedPrimaryHost != null &&
            savedPrimaryHost == newPrimaryHost
        ) {
            savedStandbyUrl
        } else {
            null
        }

    /**
     * 設定URL（.../state 形式）から接頭辞を取り出す。
     * 主中継（接頭辞なし）でも接頭辞つき予備
     * （/functions/v1/<name>/state 等）でも同じ組み立てで通す。
     */
    fun pathPrefix(stateUrl: URL): String {
        val path = stateUrl.path.orEmpty()
        return when {
            path.endsWith("/state") -> path.removeSuffix("/state")
            path.isEmpty() || path == "/" -> ""
            else -> path.trimEnd('/')
        }
    }

    /** 設定URLのオリジン＋接頭辞へ API パスを付ける。 */
    fun resolve(stateUrl: URL, apiPath: String): URL =
        URI(
            "https", null, stateUrl.host, stateUrl.port,
            pathPrefix(stateUrl) + apiPath, null, null
        ).toURL()

    class StateMachine {
        @Volatile
        var mode: Mode = Mode.PRIMARY
            private set

        /** 主にいる間、予備側の残りを捌いている最中か。 */
        @Volatile
        var drainStandby: Boolean = false
            private set

        private var failureVotes = 0
        private var firstFailureVoteMs = Long.MIN_VALUE / 2
        private var lastFailureVoteMs = Long.MIN_VALUE / 2
        private var probeSuccesses = 0
        private var lastProbeSuccessMs = Long.MIN_VALUE / 2

        /**
         * 主への要求1周期の結果を記録する。予備へ切り替わった
         * 瞬間だけ true。
         */
        @Synchronized
        fun onPrimaryResult(httpCode: Int?, nowMs: Long): Boolean {
            if (mode != Mode.PRIMARY) return false
            if (!isSwitchFailure(httpCode)) {
                failureVotes = 0
                return false
            }
            if (nowMs - lastFailureVoteMs < FAILURE_VOTE_MIN_GAP_MS) {
                return false
            }
            if (nowMs - lastFailureVoteMs > FAILURE_VOTE_WINDOW_MS) {
                failureVotes = 0
            }
            if (failureVotes == 0) firstFailureVoteMs = nowMs
            failureVotes++
            lastFailureVoteMs = nowMs
            if (failureVotes < FAILURE_VOTES_TO_SWITCH) return false
            // 瞬断の2票（信号＋声）では切り替えない。失敗が
            // FAILURE_VOTE_MIN_SPAN_MS 以上続いて初めて切り替える。
            if (nowMs - firstFailureVoteMs < FAILURE_VOTE_MIN_SPAN_MS) {
                return false
            }
            mode = Mode.STANDBY
            drainStandby = false
            failureVotes = 0
            probeSuccesses = 0
            lastProbeSuccessMs = Long.MIN_VALUE / 2
            return true
        }

        /**
         * 予備中の主への復帰判定1回の結果。主へ戻る瞬間だけ
         * true。その時 drainStandby が立ち、予備の残りを捌く。
         */
        @Synchronized
        fun onPrimaryProbe(httpCode: Int?, nowMs: Long): Boolean {
            if (mode != Mode.STANDBY) return false
            if (httpCode != 200) {
                probeSuccesses = 0
                return false
            }
            if (probeSuccesses > 0 &&
                nowMs - lastProbeSuccessMs < PROBE_MIN_GAP_MS
            ) {
                // 近すぎる成功は数えない（振動防止の二重化）。
                return false
            }
            probeSuccesses++
            lastProbeSuccessMs = nowMs
            if (probeSuccesses < PROBE_SUCCESSES_TO_RETURN) return false
            mode = Mode.PRIMARY
            drainStandby = true
            probeSuccesses = 0
            failureVotes = 0
            return true
        }

        /** 起動直後・設定変更直後・状態変化時: 予備の残り確認を
         *  （再開）する。保留クリップへの回答・中止・イヤホン接続
         *  などで、drain 終了後に予備側クリップが処理可能になった
         *  時にも呼ぶ（v4.0.5）。 */
        @Synchronized
        fun beginDrain() {
            if (mode == Mode.PRIMARY) drainStandby = true
        }

        /** 予備に未処理の通常クリップが無いことを確認できた。
         *  drain 終了（保留等が残っていてもよい）。 */
        @Synchronized
        fun onStandbyDrained() {
            drainStandby = false
        }

        /** 設定変更などで主からやり直す。 */
        @Synchronized
        fun reset() {
            mode = Mode.PRIMARY
            drainStandby = false
            failureVotes = 0
            probeSuccesses = 0
            firstFailureVoteMs = Long.MIN_VALUE / 2
            lastFailureVoteMs = Long.MIN_VALUE / 2
            lastProbeSuccessMs = Long.MIN_VALUE / 2
        }
    }
}
