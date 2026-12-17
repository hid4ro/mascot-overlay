package jp.hiromu.myuchan.mascot

/**
 * v3.9.95 (sub 3446): 他アプリのライブ通知（昇格通知）が出ている間、
 * マスコットの常駐通知の昇格要求だけを外してステータスバーのチップを
 * 譲るための判定。codex/live-chip-yield (a57186e) の設計を現行版へ
 * 載せ替えたもの。通知の本文・タイトル・パッケージ名は扱わない。
 *
 * Android 16 以降、昇格通知が2つ以上あるとチップがどちらも
 * アイコンだけに縮み、Google マップの「あと何駅」等の文字が
 * 見えなくなる（2026-12-14 実機報告）。譲るのは昇格だけで、
 * 常駐通知そのもの（本文・ボタン）は通知欄に残す。
 */
internal object LiveChipLogic {
    /** 昇格要求の extra キー（API 36.1 追加のため文字列で参照する）。 */
    const val REQUEST_PROMOTION_EXTRA = "android.requestPromotedOngoing"

    /** チップの短文 extra キー（setShortCriticalText の保存先）。 */
    const val SHORT_CRITICAL_TEXT_EXTRA = "android.shortCriticalText"

    /** 他アプリのライブ通知が消えてからチップを戻すまでの待ち。 */
    const val RESTORE_DELAY_MS = 2_000L

    enum class Match { PRIMARY, FALLBACK }

    /**
     * 他アプリのライブ通知かどうか。
     * 主判定: システムが付けた昇格印（FLAG_PROMOTED_ONGOING）。
     * 予備判定: ongoing で、昇格要求 extra かチップ短文 extra がある。
     * どちらもリスナーから見えるかは実機未確認のため、診断で内訳を出す。
     */
    fun match(
        sdk: Int,
        isOwnPackage: Boolean,
        promoted: Boolean,
        ongoing: Boolean,
        requested: Boolean,
        hasShortCriticalText: Boolean = false
    ): Match? = when {
        isOwnPackage -> null
        sdk < 36 -> null
        promoted -> Match.PRIMARY
        ongoing && (requested || hasShortCriticalText) -> Match.FALLBACK
        else -> null
    }

    data class Counts(val primary: Int = 0, val fallback: Int = 0) {
        val total: Int get() = primary + fallback
        val active: Boolean get() = total > 0
    }

    /**
     * 通知キーごとの判定を保持し、「空 ↔ 1件以上」の変化だけを返す。
     * 件数はサービス側スレッドからも読むため、読み書きを同期化する。
     */
    class Tracker {
        private val matches = mutableMapOf<String, Match>()

        val counts: Counts
            @Synchronized get() {
                val primary = matches.values.count { it == Match.PRIMARY }
                return Counts(primary, matches.size - primary)
            }

        /** 投稿・更新・削除（match=null）で1件を付け替える。 */
        @Synchronized
        fun update(key: String, match: Match?): Boolean {
            val wasActive = matches.isNotEmpty()
            if (match == null) matches.remove(key) else matches[key] = match
            return wasActive != matches.isNotEmpty()
        }

        /** 再接続時の走査で作り直す。取得失敗（null）では前の値を保つ。 */
        @Synchronized
        fun replace(scan: Map<String, Match>?): Boolean {
            if (scan == null) return false
            val wasActive = matches.isNotEmpty()
            matches.clear()
            matches.putAll(scan)
            return wasActive != matches.isNotEmpty()
        }
    }

    /** 復帰は「消えてから丸2秒」待つ。再出現で予定を取り消す。 */
    class RestoreDelay {
        var deadline: Long? = null
            private set

        fun onActiveChanged(active: Boolean, now: Long) {
            deadline = if (active) null else now + RESTORE_DELAY_MS
        }

        fun canRestore(now: Long): Boolean = deadline?.let { now >= it } == true
    }

    /** 設定画面の診断行へ足す、件数と譲り状態だけの文面。 */
    fun diagnosticSuffix(counts: Counts?, yielding: Boolean): String =
        if (counts == null) {
            "他アプリのライブ通知 未確認（リスナー未接続）・" +
                "譲り ${if (yielding) "あり" else "なし"}"
        } else diagnosticSuffixKnown(counts, yielding)

    private fun diagnosticSuffixKnown(counts: Counts, yielding: Boolean): String =
        "他アプリのライブ通知 ${counts.total}件" +
            "（主判定 ${counts.primary}件／予備判定 ${counts.fallback}件）・" +
            "譲り ${if (yielding) "あり" else "なし"}"
}
