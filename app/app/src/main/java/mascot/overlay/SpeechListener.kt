package mascot.overlay

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * 設定で選ばれたアプリの通知を受け取り、吹き出し表示のために MascotService へ渡す。
 *
 * v2 での絞り込み（codex_checklist.md の指摘反映）:
 * - 自分自身の通知（FGS通知・呼び戻し通知）は対象外
 * - グループ要約通知は除外（子通知を優先し、二重表示を防ぐ）
 * - 本文抽出は MessagingStyle の最新メッセージ → EXTRA_BIG_TEXT → EXTRA_TEXT → EXTRA_TEXT_LINES の順
 * - 同一キー・同一本文の短時間連投は抑制する
 *
 * v2.4 機能2: 顕現中（表示中・退避でも抑制でもない）に限り、吹き出しへ内容を渡した直後に
 * 元の通知を通知欄から消去する（設定トグル、初期ON）。退避中・抑制中は消去しない
 * （退避中は呼び戻し通知のプレビューで気づける導線を残すため）。
 * 自分で消した通知の onNotificationRemoved は「作業終了」と誤認しないよう、
 * 自己消去キーを記録してサービスへの転送から除外する（機能3の解除条件の再設計）。
 *
 * v2.4.2: 作業中状態の「存在ベース」維持に対応。リスナー接続時と通知削除時に、
 * アクティブ通知の中に対象アプリの処理中系通知が残っているかを確認する。
 * 残っていればサービスへ notifyWorkingAlive を送り、作業中表示（ドット）を維持させる。
 * 通知の削除イベントでも、処理中系が残っている間は解除シグナルを転送しない。
 * なお機能2の自動消去で処理中通知自体が消去されている場合は存在確認では拾えないため、
 * その場合は従来どおりイベント＋サービス側タイマー（120秒）が維持を担う。
 *
 * v3.0: ブラウザカードの存在ベース維持にも対応。リスナー接続時と通知削除時に、
 * アクティブ通知の中にブラウザカードが残っているかを確認し、残っていれば
 * アクション文とともに notifyBrowserAlive を送ってブラウザ状態を維持させる。
 * 削除イベントでは、ブラウザカードが残っている間は解除シグナルを転送しない
 * （ブラウザは最優先状態のため）。
 *
 * v3.6.4: 自動消去と状態解除の見直し（仕様書 §48）。
 * - 自動消去（機能2）は通常メッセージだけを対象にする。ブラウザカードと
 *   ステータス通知は、存在ベース維持の材料になるため消去しない。
 * - 通知の削除は、削除された通知自体の種別ごとに独立して扱う。ブラウザ
 *   カードの削除はブラウザ状態だけ、ステータス通知の削除は作業中状態
 *   だけを解除し、通常メッセージの削除ではどちらの状態も解除しない。
 *   従来の「両状態の一括解除」は、文面が取れず分類できない削除の
 *   フォールバックとしてだけ残る。
 *
 * v3.7.1: 状態カードの定期存在確認（仕様書 §54）。
 * - 従来の存在確認はリスナー接続時と通知削除時だけで、サービス側の
 *   解除タイマー（最後の更新から120秒）は通知イベントが来ないと
 *   延長されなかった。そのため、長い作業でカードが更新されないと
 *   途中でステータス表示が落ちる穴があった。
 * - ブラウザ／ステータス状態がアクティブな間は、45秒間隔で
 *   アクティブ通知を再確認し、カードが残っていれば存在シグナル
 *   （notifyBrowserAlive / notifyWorkingAlive）を再送してタイマーを
 *   延長する。カードが無くなったら再予約せずに止まる。
 * - 自動消去の安全化も入れた。対象アプリのブラウザカードの文面・
 *   形式が変わって現行の分類に一致しなくなると、実行中カードが
 *   通常メッセージ扱いで即時消去され、通知欄に残らない疑いが
 *   実機で出たため、タスクカードらしい語（Browser / ブラウザ /
 *   Running / Completed / Failed / 処理中 / リクエスト）をタイトル
 *   か本文に含む通知は、分類に一致しなくても消去しない。あわせて
 *   分類結果と消去有無をタイトル・本文の冒頭付きで Log.d に残し、
 *   実機で実行中カードの実文面と分類結果を切り分けられるように
 *   した（チャット返信だけを積極的に識別して消す方式は、通知側に
 *   識別材料が無く採らなかった）。
 *
 * v3.7.2: Codex完成品レビューの指摘への対応（仕様書 §55）。
 * - 通知分類を4状態（BROWSER／WORKING／NORMAL／UNKNOWN_TASK）にし、
 *   分類結果を Intent の extra で MascotService へ伝える。従来は
 *   showSpeech が無条件に送られ、サービス側にガード相当の分岐が
 *   無かったため、分類不能のタスク通知が通常メッセージとして処理
 *   され、作業中・ブラウザ状態を両方解除して吹き出しにも出ていた。
 *   UNKNOWN_TASK は、消去しない・吹き出しに出さない・既存の状態を
 *   変更しない。45秒の存在確認の対象にも含め、カードが残っている
 *   間は確認ループを維持する（存在シグナル自体は送らない＝状態を
 *   強制的に ON にはしない）。
 * - 診断ログは通常時メタデータ（分類・消去有無・ガード理由・
 *   タイトル／本文の文字数）のみとし、文面の冒頭記録は設定
 *   「詳細診断ログ（通常はOFF）」を明示的に ON にした時だけにする。
 * - 存在確認は「存在／不在／取得失敗」の3状態を区別する。取得失敗
 *   の時は不在扱いせず、定期確認は次回を再予約してループを続け、
 *   削除イベント経路でも状態を解除しない。
 *
 * v3.7.3: 分類一元化の残りを仕上げた（仕様書 §56）。v3.7.2 の一元化は
 * 投稿経路だけで、存在確認（接続時・45秒定期確認）と削除経路には
 * isBrowserNotification／isStatusNotification の独立判定が残っており、
 * 両方に一致するカード（例: タイトル「Browser」・本文「Processing」）
 * がブラウザと作業中に二重計上される穴が Codex の再レビューで指摘
 * された。本バージョンではアクティブ通知の走査を scanActiveStateCards
 * に一本化し、1枚のカードを classifyNotification の結果で1つの分類
 * だけに数える。削除経路も削除された通知の分類で分岐し、対応する
 * 状態だけを解除する。
 *
 * v3.8: 存在確認の世代管理と監視の後片付け（仕様書 §57）。
 * - 削除イベントと定期確認に世代番号（stateScanGen）を持たせ、走査
 *   結果をシグナルとして適用する直前に照合する。取得と適用の間に
 *   別の削除・確認が割り込んでいたら、その結果は古いものとして
 *   捨てる（現在のコールバックはメインスレッドで直列化されている
 *   ため、世代がずれること自体は無い。照合は構造として置く）。
 * - 削除経路で「状態カードが1枚も残っていない」ことが確定したら、
 *   定期存在確認（45秒ループ）もその場で止める。従来はループ自身の
 *   次回走査まで止まらなかった。
 *
 * v3.8.1: 特殊タグ分類の入口一元化（仕様書 §58、P1-2）。
 * - 分類（MascotService.classifyNotification）が有効な文頭の特殊
 *   タグ（承認待ち／承認終了／ダウンロード完了）を文面分類より先に
 *   判定するようになり、KIND_SPECIAL が追加された。本文にタスク
 *   カードらしい語を含んでいても特殊タグ処理へ届く。
 * - KIND_SPECIAL は制御系として扱う: 自動消去しない、状態カード
 *   としての存在確認の対象にしない、削除でも状態を解除しない
 *   （削除経路の else 節で従来どおり読み捨てる）。
 *
 * v3.9.19: リスナーの再接続・健全性チェック（subtask 936、933 の
 * 再調査 §3／§6.1 の是正）。従来は接続状態の記録も requestRebind
 * の呼び出しも無く、アプリ更新や OS 側の切断でリスナーが外れると
 * 通知が無言で届かなくなり、グロー全種と吹き出しが止まっていた。
 * - 接続／切断を companion の状態（isListenerConnected）へ記録する。
 * - 切断時はその場で requestRebind を要求する。
 * - MascotService の起動時・開始時と前面ポーリング（5分に間引き）
 *   から ensureListenerConnection が呼ばれ、許可済みなのに未接続
 *   なら requestRebind を要求する。未許可の場合は試みても効かない
 *   ため何もしない（許可は端末側の操作でのみ変わる）。
 */
class SpeechListener : NotificationListenerService() {

    // v3.9.95 (sub 3446): 他アプリのライブ通知（昇格通知）をキーごとに
    // 追跡し、マスコットのチップを譲る判断へ渡す。既存の吹き出し・
    // 状態・通知読み上げ・自動消去の順番と条件は変えない。追加処理の
    // 例外で既存経路を止めないよう trackLiveChips 内で握る。
    private val liveChipTracker = LiveChipLogic.Tracker()

    /** 診断用の内訳（本文・タイトルなし、sub 4045）。 */
    private fun liveChipDetail(
        sbn: StatusBarNotification
    ): LiveChipLogic.Detail? {
        val notification = sbn.notification ?: return null
        val flags = notification.flags
        val extras = notification.extras
        return LiveChipLogic.Detail(
            sourcePackage = sbn.packageName,
            category = notification.category,
            template = extras?.getString(Notification.EXTRA_TEMPLATE),
            promoted = flags and
                Notification.FLAG_PROMOTED_ONGOING != 0,
            ongoing = flags and Notification.FLAG_ONGOING_EVENT != 0,
            requested = extras?.getBoolean(
                LiveChipLogic.REQUEST_PROMOTION_EXTRA
            ) == true,
            hasShortCriticalText = !extras?.getCharSequence(
                LiveChipLogic.SHORT_CRITICAL_TEXT_EXTRA
            ).isNullOrBlank(),
            // 昇格条件を満たすかはシステム判定をそのまま使う。
            // 短文 extra の有無は昇格の必須条件ではない (sub 4045)。
            promotable = Build.VERSION.SDK_INT >= 36 && try {
                notification.hasPromotableCharacteristics()
            } catch (_: Exception) {
                false
            }
        )
    }

    private fun liveChipMatch(
        sbn: StatusBarNotification,
        detail: LiveChipLogic.Detail? = liveChipDetail(sbn)
    ): LiveChipLogic.Match? {
        val notification = sbn.notification ?: return null
        val d = detail ?: return null
        return LiveChipLogic.match(
            sdk = Build.VERSION.SDK_INT,
            isOwnPackage = sbn.packageName == packageName,
            promoted = d.promoted,
            ongoing = d.ongoing,
            requested = d.requested,
            promotable = d.promotable,
            // v4.0.11 (sub 4017): ナビ分類・ProgressStyle も予備判定へ。
            category = d.category,
            template = d.template,
            isGroupSummary = notification.flags and
                Notification.FLAG_GROUP_SUMMARY != 0
        )
    }

    // 予備判定だけの譲りは期限付き (sub 4045)。期限が来たら
    // 主判定が立っていないか再判定して譲りを解除する。
    private val liveChipFallbackExpiry = Runnable {
        trackLiveChips(forcePush = true) { false }
    }

    /**
     * v3.9.95 レビュー修正: ライブ通知の走査は対象パッケージ設定と
     * 無関係に activeNotifications を直接読む（fetchActiveNotifications
     * は対象未設定時に空配列を返し、既出のマップ等を取りこぼすため）。
     * 取得失敗は null として前の追跡を保つ。
     */
    private fun resyncLiveChipsFromActive() {
        val actives = try {
            activeNotifications
        } catch (_: Exception) {
            null
        }
        // v4.0.11 (sub 4017 レビュー): 再走査では遷移が無くても
        // 現在の有無を無条件で送り、サービス側の譲り状態の
        // 取りこぼし（常駐無効中の遷移等）を自己回復させる。
        trackLiveChips(forcePush = true) {
            liveChipTracker.replaceWithDetails(
                actives?.let { notifications ->
                    buildMap {
                        for (sbn in notifications) {
                            val detail = liveChipDetail(sbn)
                            liveChipMatch(sbn, detail)?.let {
                                put(sbn.key, it to detail)
                            }
                        }
                    }
                })
        }
    }

    private inline fun trackLiveChips(
        forcePush: Boolean = false,
        change: () -> Boolean
    ) {
        if (Build.VERSION.SDK_INT < 36) return
        try {
            val before = liveChipTracker.counts
            val activeChanged = change()
            val after = liveChipTracker.counts
            // 予備判定が期限内なら期限到達時に再判定を予約する。
            // 再走査・更新で firstSeen は延びない (Tracker 側)。
            aliveHandler.removeCallbacks(liveChipFallbackExpiry)
            if (after.fallback > 0) {
                aliveHandler.postDelayed(
                    liveChipFallbackExpiry,
                    LiveChipLogic.FALLBACK_YIELD_TTL_MS + 1_000L
                )
            }
            if (activeChanged || forcePush) {
                MascotService.setOtherLiveUpdateActive(this, after.active)
            } else if (before != after) {
                // 件数・内訳だけの変化では診断行だけを更新する。
                MascotService.refreshOtherLiveUpdateDiagnostic(this)
            }
        } catch (e: Exception) {
            Prefs.recordVoiceException(this, "trackLiveChips", e)
        }
    }

    /**
     * v2.4.2: リスナー接続時にアクティブ通知を走査し、対象アプリの処理中系通知が
     * 既に出ている場合はサービスへ存在を伝える（プロセス再起動後など、投稿イベントを
     * 取りこぼした状況でも作業中ドットが追随できるようにする）。
     */
    override fun onListenerConnected() {
        try {
            onListenerConnectedInternal()
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                this, "onListenerConnected", e)
        }
    }

    private fun onListenerConnectedInternal() {
        super.onListenerConnected()
        try {
            Prefs.installUncaughtExceptionRecorder(this)
        } catch (_: Exception) {
        }
        // v3.9.19: 接続状態を記録する（subtask 936）。健全性チェック
        // （ensureListenerConnection）が未接続の検知に使う。
        isListenerConnected = true
        lastListenerConnectedAtMs = System.currentTimeMillis()
        // v3.9.22 再々レビュー修正（subtask 1084、P2・988）: 接続中の
        // インスタンスを保持する。MascotService が後から起動した時に
        // 再走査を促す入口（rescanBrowserActionRequests）が使う。
        connectedInstance = this
        // v3.7.2: 取得失敗は「カード無し」と区別する（§55）。失敗時は
        // 状態に触らず、定期存在確認だけ予約して後の確認に委ねる。
        val actives = fetchActiveNotifications()
        // v3.9.95 (sub 3446): 接続時点で既に出ている他アプリのライブ
        // 通知を、対象パッケージ設定と無関係に走査して追跡へ合わせる。
        resyncLiveChipsFromActive()
        if (actives == null) {
            // v3.9.22 レビュー4回目修正（subtask 1092、P2・988）:
            // 対応必須の復元も未完了として保持する。従来は取得失敗で
            // 復元自体が抜け落ち、取得が回復しても（定期存在確認は
            // 対応必須を復元しないため）要求が戻らなかった。
            browserActionRestorePending = true
            scheduleAliveRecheck()
            return
        }
        // v3.0: ブラウザカードが既に出ている場合はブラウザ状態も復元する
        // v3.7.3: 走査は分類ベースに一本化（§56）。1枚のカードは1つの
        // 分類だけに数え、ブラウザカードを作業中の存在確認に重複計上
        // しない。
        val cards = scanActiveStateCards(actives)
        val browserText = cards.browserActionText
        if (browserText != null) {
            MascotService.notifyBrowserAlive(this, browserText)
        }
        if (cards.workingAlive) {
            MascotService.notifyWorkingAlive(this)
        }
        // v3.9.22 レビュー修正（subtask 1076）: ブラウザ対応必須の状態も
        // 復元する。残っている対応必須通知は再生演出なしで登録し直し、
        // 明示的な終了タグが残っていれば照合して解除する。通知が
        // 残っていないことだけでは解決扱いにしない（状態カードの
        // 復元とは別に、要求の集合そのものを組み直す）。
        restoreBrowserActionRequests(actives)
        // v3.9.22 レビュー4回目修正（subtask 1092、P2・988）: 取得
        // できた時点の復元が済んだため、未完了の保持を下ろす
        browserActionRestorePending = false
        // v3.7.1: 状態カードが残っている間は定期存在確認も回す（§54）
        // v3.7.2: UNKNOWN_TASK カードもループ維持の対象に含める（§55）
        if (cards.hasAnyStateCard) {
            scheduleAliveRecheck()
        }
    }

    override fun onListenerDisconnected() {
        try {
            onListenerDisconnectedInternal()
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                this, "onListenerDisconnected", e)
        }
    }

    private fun onListenerDisconnectedInternal() {
        // v3.7.1: 切断時は定期存在確認を止める（§54）
        stopAliveRecheck()
        // v3.9.22 再々レビュー修正（subtask 1084、P2・988）: 接続中
        // インスタンスの保持を外す（自分が保持対象の場合だけ）。
        if (connectedInstance === this) connectedInstance = null
        // v3.9.19: 接続状態を落とし、その場で再バインドを要求する
        // （subtask 936）。OS が自動で再バインドしない切断（アプリ
        // 更新直後など）では、要求しない限り通知が届かないままに
        // なる。許可が取り消されている場合は有効リストに自コンポー
        // ネントが無いため requestRebind は効かず、端末側の許可
        // 状態は変わらない。
        isListenerConnected = false
        try {
            NotificationListenerService.requestRebind(
                ComponentName(this, SpeechListener::class.java)
            )
        } catch (_: Exception) {
        }
        // v3.9.95 (sub 3446): 切断時は追跡を空にしてチップの復帰を
        // 促す（引っ込めたままにしない）。
        trackLiveChips { liveChipTracker.replace(emptyMap()) }
        super.onListenerDisconnected()
    }

    // --- v3.7.1: 状態カードの定期存在確認（仕様書 §54） ---

    private val aliveHandler = Handler(Looper.getMainLooper())
    private var aliveRecheckScheduled = false

    /**
     * v3.8: 存在確認の世代番号（仕様書 §57）。削除イベントと定期確認の
     * たびに進める。取得した走査結果をシグナルとして適用する直前に
     * 世代を照合し、その間に別の削除・確認が割り込んでいたら、その
     * 結果は古いものとして捨てる。現在の実装ではリスナーのコール
     * バックはメインスレッドで直列化されているため世代がずれることは
     * 無いが、適用直前の照合を構造として置くことで、将来取得が非同期
     * 化されても「遅れて返った確認結果で新しい状態を壊す」経路が
     * 成立しないようにする。
     */
    private var stateScanGen = 0
    private val aliveRecheckRunnable = object : Runnable {
        override fun run() {
            try {
                runInternal()
            } catch (e: Exception) {
                Prefs.recordVoiceException(
                    this@SpeechListener, "aliveRecheck", e)
                scheduleAliveRecheck()
            }
        }

        private fun runInternal() {
            aliveRecheckScheduled = false
            // v3.8: 世代を採ってから取得し、適用直前に照合する（§57）
            val gen = ++stateScanGen
            // v3.7.2: 取得失敗は不在と区別し、不在扱いせず次回を再予約
            // してループを続ける（§55）。シグナルは送らない。
            val actives = fetchActiveNotifications()
            if (actives == null) {
                scheduleAliveRecheck()
                return
            }
            // v3.7.3: 走査は分類ベースに一本化（§56）。1枚のカードは
            // 1つの分類だけに数えるため、ブラウザカードの存在で作業中
            // シグナルまで送ることはない。
            val cards = scanActiveStateCards(actives)
            // v3.8: 取得と適用の間に別の削除・確認が割り込んでいたら、
            // この結果は古いのでシグナルには使わない（§57）。ループの
            // 継続判断は最新の走査が担うため、ここでは再予約だけする。
            if (gen != stateScanGen) {
                scheduleAliveRecheck()
                return
            }
            // v3.9.95 レビュー修正: 定期確認が成功した時にも他アプリの
            // ライブ通知の追跡を合わせ直す（接続時走査の失敗や削除
            // 取りこぼしからの自己回復）。
            resyncLiveChipsFromActive()
            val browserText = cards.browserActionText
            if (browserText != null) {
                MascotService.notifyBrowserAlive(this@SpeechListener, browserText)
            }
            if (cards.workingAlive) {
                MascotService.notifyWorkingAlive(this@SpeechListener)
            }
            // v3.9.22 レビュー4回目修正（subtask 1092、P2・988）:
            // 対応必須の復元が未完了のままなら、取得できたこの回で
            // 一度照合する。復元は投稿時刻の時系列で組み直すため、
            // 繰り返し走っても状態は壊れない。
            if (browserActionRestorePending) {
                restoreBrowserActionRequests(actives)
                browserActionRestorePending = false
            }
            // カードが残っている間だけ次回を予約する（無くなれば止まる）。
            // v3.7.2: UNKNOWN_TASK カードも維持対象に含める。ただし存在
            // シグナルは送らない（状態を強制的に ON にはしない）。
            // v3.9.22 レビュー4回目修正（subtask 1092、P2・988）:
            // 復元が未完了の間もループを止めない（次に取得できた回で
            // 照合するため）。
            if (cards.hasAnyStateCard || browserActionRestorePending) {
                scheduleAliveRecheck()
            }
        }
    }

    private fun scheduleAliveRecheck() {
        if (aliveRecheckScheduled) return
        aliveRecheckScheduled = true
        aliveHandler.postDelayed(aliveRecheckRunnable, ALIVE_RECHECK_INTERVAL_MS)
    }

    /**
     * 状態カード（UNKNOWN_TASK を含む）が存在する間だけ、定期存在確認を
     * 開始する。v3.7.2: 取得に失敗した場合は「不在」と断定できないため、
     * 確認を開始して後の回に委ねる（§55）。
     */
    private fun ensureAliveRecheck() {
        val actives = fetchActiveNotifications()
        if (actives == null) {
            scheduleAliveRecheck()
            return
        }
        if (scanActiveStateCards(actives).hasAnyStateCard) {
            scheduleAliveRecheck()
        }
    }

    private fun stopAliveRecheck() {
        aliveHandler.removeCallbacks(aliveRecheckRunnable)
        aliveRecheckScheduled = false
    }

    /**
     * v3.9.22 レビュー5回目修正（subtask 1097、P2-1・988）: 状態カードが
     * 1枚も残っていないことが確定しても、ブラウザ対応必須の復元が
     * 未完了の間は定期存在確認を止めない。完了・削除処理が「通常の
     * 状態カードなし」と判定して予約を取り消すと、取得が回復しても
     * 復元を照合する機会が無くなる。定期存在確認の次回実行が、取得
     * できた時点で復元を走らせてフラグを下ろす。
     */
    private fun stopAliveRecheckUnlessRestorePending() {
        if (!browserActionRestorePending) stopAliveRecheck()
    }

    override fun onDestroy() {
        try {
            DeviceTts.shutdown(this)
        } catch (e: Exception) {
            Prefs.recordVoiceException(this, "listenerOnDestroy", e)
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // sub 4045: コールバックの例外でプロセスごと落とさない。
        // クラス名だけ診断へ残す（通知本文は残さない）。
        try {
            onNotificationPostedInternal(sbn)
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                this, "onNotificationPosted", e)
        }
    }

    private fun onNotificationPostedInternal(
        sbn: StatusBarNotification?
    ) {
        // v4.0.0 (sub 3679): ナビ分類の継続中通知の更新時刻だけを
        // 記録する（本文は読まない・残さない）。ドライブモードが
        // 「案内中は始めない・始まったら止める」判定に使う。
        if (sbn?.notification?.category ==
            Notification.CATEGORY_NAVIGATION &&
            (sbn.notification.flags and
                Notification.FLAG_ONGOING_EVENT) != 0
        ) {
            lastNavigationUpdateAtMs = System.currentTimeMillis()
        }
        if (sbn == null) return
        if (sbn.packageName == packageName) return
        // v3.9.95 (sub 3446): 対象アプリの絞り込みより前に、他アプリの
        // ライブ通知を追跡する（同じキーが昇格をやめたら外れる）。
        trackLiveChips {
            val detail = liveChipDetail(sbn)
            liveChipTracker.update(
                sbn.key, liveChipMatch(sbn, detail),
                sbn.packageName, detail)
        }
        // v3.9.86 (sub 3405): 通知読み上げは吹き出し対象以外の
        // 全アプリが対象。対象アプリの通知はチャットの声と二重に
        // なるため NotificationVoiceRelay 側で除外する。送信可否
        // （声オン・通知読み上げオン・常駐通知の除外等）も向こうで判定する。
        sbn.notification?.extras?.let { extras ->
            val notifyTitle = extras.getCharSequence(Notification.EXTRA_TITLE)
                ?.toString()?.trim().orEmpty()
            // 読み上げ送信の例外で吹き出し経路を止めない（sub 3405 レビュー）
            try {
                NotificationVoiceRelay.maybeRelay(
                    this, sbn, notifyTitle, extractBody(extras)
                )
            } catch (_: Exception) {
            }
        }
        val target = Prefs.targetPackage(this) ?: return
        if (sbn.packageName != target) return
        if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = extractBody(extras)
        if (title.isEmpty() && body.isEmpty()) return

        // 同一通知の同一本文が短時間に繰り返し来たら抑制する
        // v3.9.22 レビュー8回目修正（subtask 1118、P2）: その通知が
        // 一度削除された場合は、onNotificationRemoved 側でスロット
        // を空けるため、削除後の再投稿はここを通る（削除→再投稿を
        // 繰り返しとみなさない）。
        // v3.9.27 レビュー7回目確認点の修正（subtask 1295）:
        // (1) フィンガープリントに実行IDも含める。進捗文面は定型で
        // 回が違っても同じになり、実行IDは extras 側にあって文面
        // には現れない。キー・タイトル・本文だけでは、別実行の
        // 同一文面を重複として落としてしまう。
        // (2) 記録はここでは行わない。従来は判定の直後に記録を
        // 更新していたため、分類で墓標に一致して破棄される通知
        // でも記録が残り、破棄した旧進捗の直後に来た新しい実行
        // の同一文面まで重複として落ちていた。記録は配送が確定
        // した後（破棄の早期リターンの後）で recordDedupePost
        // が行う。判定から記録までの間に別の投稿が割り込むこと
        // は、リスナーのコールバックがメインスレッドで直列に
        // 処理されるため無い。
        val postedTaskId = browserTaskId(sbn)
        val fingerprint = dedupeFingerprint(sbn.key, postedTaskId, title, body)
        val now = System.currentTimeMillis()
        if (isDuplicatePost(fingerprint, now)) return

        // v3.7.2: 分類をここで一元的に確定し、結果を Intent の extra で
        // MascotService へ伝える（仕様書 §55）。従来は showSpeech が
        // 無条件に送られ、分類不能のタスク通知がサービス側で通常
        // メッセージとして処理されていた（状態の両解除＋吹き出し表示）。
        // v3.9.27 (subtask 1210): 本文の取りこぼし対策と格下げ防止。
        // (1) extractBody が優先フィールド（MessagingStyle 等）から
        // 採った本文で特殊判定に届かない場合、他のフィールド
        // （BIG_TEXT／TEXT／TEXT_LINES／MessagingStyle）も候補として
        // 照合し、特殊（承認バナー等）と判定できた候補を本文として
        // サービスへ渡す。1196 の残候補 (a)（文言が優先フィールド
        // 以外に載る形）への対処。対象は通常／UNKNOWN_TASK に落ちた
        // 場合だけ（状態系の分類は従来どおり本文で確定する）。
        // (2) 分類結果へキーごとの保持（applyStickyKind）を適用し、
        // 状態系に分類済みのキーが文面更新だけで通常へ格下げ
        // されないようにする。
        var effectiveBody = body
        // v3.9.27 レビュー修正（subtask 1264、P2-2）: 代替候補で特殊と
        // 判定できた場合、分類に使った候補は classifyBody として別に
        // 渡し、表示用の本文（effectiveBody）は元の本文のままにする
        // （分類に使う文面と表示する本文の分離）。従来は候補を本文
        // そのものへ差し替えていたため、別フィールドで承認を検知
        // すると元の本文にある操作依頼が吹き出しから落ちていた。
        var classifyBody: String? = null
        var classifiedKind = MascotService.classifyNotification(title, body)
        if (classifiedKind == MascotService.KIND_NORMAL ||
            classifiedKind == MascotService.KIND_UNKNOWN_TASK
        ) {
            // v3.9.27 再レビュー修正（subtask 1268、P2-2）: 主本文が
            // 120字を超える場合に代替候補の照合自体をやめる設計は
            // 廃止する。候補側の文面が長いと、候補の照合が主本文の
            // 長さに引きずられて承認を取りこぼしていた（1264 の
            // ゲートは「主本文が長い」場合を塞いでいたが、取りこぼし
            // は「候補が長い」場合にも起きる）。長文ガードは照合の
            // 形で担保する: 候補の分類は classifyNotification 経由で
            // parseApprovalNotice の行単位の照合（全文が120字以内、
            // または120字以内の行の行全体一致）に委ね、部分一致では
            // 決して特殊にならない。したがって短い候補が長文ガード
            // をすり抜ける問題（1264 で塞いだ経路）は再発しない。
            for (candidate in alternateBodyCandidates(extras, body)) {
                if (MascotService.classifyNotification(title, candidate) ==
                    MascotService.KIND_SPECIAL
                ) {
                    classifyBody = candidate
                    classifiedKind = MascotService.KIND_SPECIAL
                    break
                }
            }
        }
        // v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-1）:
        // 墓標の存在ベース判定のため、投稿時刻も一緒に渡す
        // v3.9.27 再々々々々レビュー修正（subtask 1287、継続P2）:
        // 投稿時刻ではなく実行ID（taskId）を渡す。同一キー・同一
        // 実行IDの更新は完了済みカードの更新であり、新しい回と
        // して扱わない（applyStickyKind のコメントを参照）
        val kind = applyStickyKind(sbn.key, classifiedKind, postedTaskId)
        // v3.9.27 再々々々々々レビュー修正（subtask 1291、新規
        // P2）: 墓標に一致した旧進捗はその場で破棄する。終端種別
        // として配送へ回すと、完了・失敗の配送がこの通知自身の
        // 投稿時刻で対応必須の解除信号を送り、完了後に始まった
        // 新しい要求まで解除してしまう（先生の指摘）。表示・
        // 状態・解除・自動消去のいずれにも使わず、ここで終える
        // （診断ログはメタデータだけ、§55 と同じ扱い）。
        if (kind == MascotService.KIND_DISCARD) {
            Log.d(
                "SpeechListener",
                "notify kind=discard guarded=true" +
                    " titleLen=${title.length} bodyLen=${body.length}"
            )
            return
        }
        // v3.9.27 レビュー7回目確認点の修正（subtask 1295）: 重複
        // 判定の記録は、配送が確定したここで行う（破棄した通知
        // では更新しない）。スロットを占めた通知のキーも記録
        // する（削除時の解除はキーで照合する。v3.9.22 レビュー
        // 9回目修正、subtask 1124、P2-1）。
        recordDedupePost(fingerprint, sbn.key, now)
        // v3.9.86 (sub 3408): 承認系は催促コメント付き読み上げへ。
        // 判定と送信可否は NotificationVoiceRelay 側。例外で吹き出し
        // 経路を止めない。
        if (kind == MascotService.KIND_SPECIAL ||
            kind == MascotService.KIND_BROWSER_ACTION
        ) {
            try {
                NotificationVoiceRelay.maybeRelayApproval(
                    this, sbn, title, classifyBody ?: effectiveBody
                )
            } catch (_: Exception) {
            }
        }
        // v3.9.22 レビュー9回目修正（subtask 1124、P2-1・988）:
        // 開始通知と分類できたキーを投稿時点で記録する。削除時は
        // 文面の再分類が失敗し得るため、削除された通知が開始通知
        // だったかはこの記録で照合する（onNotificationRemoved）。
        if (kind == MascotService.KIND_BROWSER_ACTION ||
            (kind == MascotService.KIND_SPECIAL &&
                MascotService.parseBrowserActionStart(title, body) != null)
        ) {
            recordPostedBrowserActionKey(sbn.key)
        }
        if (kind == MascotService.KIND_BROWSER_COMPLETED) {
            deliverBrowserCompletion(sbn)
        } else if (kind == MascotService.KIND_BROWSER_FAILED) {
            // v3.9.22 (subtask 989): 失敗・キャンセル・タイムアウトは、
            // 表示や状態には出さず、同じタスクのブラウザ対応必須の
            // 解除信号としてだけサービスへ渡す
            deliverBrowserFailure(sbn)
        } else {
            if (kind == MascotService.KIND_BROWSER && MascotService.isBrowserProgress(body)) {
                // 実行中通知で通知枠の再利用を判定し、通知キーによる履歴だけを解く。
                completedBrowserTasks.remove(browserNotificationKey(sbn))
                // v3.9.6: 再実行が始まったタスクは既読も取り消す（subtask 666）
                Prefs.forgetReadBrowserTaskId(this, browserNotificationKey(sbn))
            }
            // v3.9.22 レビュー修正（subtask 1076）: 対応必須の解除信号
            // としての再開判定は、明示的な再開信号（「再開」/ resumed）
            // の場合だけに限る。"Browser" や "Waiting for user input"
            // のような状態文（isBrowserProgress）だけでは解除しない。
            if (kind == MascotService.KIND_BROWSER &&
                MascotService.isBrowserResumeSignal(title, body)
            ) {
                browserTaskId(sbn)?.let {
                    // v3.9.22 レビュー4回目修正（subtask 1092、P1）:
                    // ライブ経路でも解決通知の投稿時刻を渡す
                    MascotService.notifyBrowserActionResolved(
                        this, "task:${sbn.packageName}:$it", sbn.postTime
                    )
                }
            }
            // v3.9.22 (subtask 988): 対応必須の要求をタスクへひもづける
            // ため、通知から読めたタスクIDも一緒に渡す
            val speechTaskId = if (kind == MascotService.KIND_BROWSER_ACTION) {
                browserTaskId(sbn)
            } else {
                null
            }
            // v3.9.22 レビュー4回目修正（subtask 1092、P1・988）:
            // 開始通知の投稿時刻も渡す（ライブ登録の開始時刻を投稿
            // 時刻にそろえ、再接続の走査と同じ時系列で照合するため）
            // v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
            // 通知のキーも渡す。AOSP では同じ通知の更新でも新しい
            // postTime が付くため、回の同一性はキーで判定する
            // v3.9.27 (subtask 1210): 本文は分類に使った実効本文を渡す
            // （代替フィールドで特殊と判定できた場合はその候補。
            // サービス側は渡された本文で特殊タグ・承認バナーを再解析
            // するため、分類と解析の本文を一致させる）
            // v3.9.27 レビュー修正（subtask 1264、P2-2）: 表示本文は
            // 元の本文に戻し、分類に使った候補は classifyBody として
            // 別に渡す（サービス側は承認バナーの検知にだけ使う）
            MascotService.showSpeech(
                this, title, effectiveBody, kind, speechTaskId, sbn.postTime,
                sbn.key, classifyBody,
                // v3.9.76 (sub 3295): 通知タップ時の飛び先。吹き出し
                // タップでそのメッセージのチャットへ行くために渡す
                sbn.notification?.contentIntent
            )
        }
        // v2.4 機能2: 内容を取り込んだ後でのみ消去する（順序が重要。
        // ステータスの維持はサービス側の状態として保持されるため、
        // ここで通知を消しても作業中表示は終わらない）
        // v3.6.4: 自動消去は通常メッセージだけに限定する。ブラウザ
        // カードとステータス通知は、存在ベースの状態維持（アクティブ
        // 通知の残存確認）の材料になるため消去しない（仕様書 §48）。
        // v3.7.2: UNKNOWN_TASK も消去しない（分類不能のタスクカードを
        // 守る。v3.7.1 の looksLikeTaskCard ガードを分類へ統合した）。
        var dismissed = false
        var guarded = false
        when (kind) {
            MascotService.KIND_NORMAL -> {
                dismissed = maybeAutoDismiss(sbn)
            }
            MascotService.KIND_UNKNOWN_TASK -> {
                guarded = true
                // カードが残る間は定期存在確認の対象にする（§55）
                ensureAliveRecheck()
            }
            MascotService.KIND_BROWSER_COMPLETED, MascotService.KIND_SPECIAL,
            MascotService.KIND_BROWSER_ACTION, MascotService.KIND_BROWSER_FAILED -> {
                // 成功・制御・対応必須・失敗通知は通知欄に残す。
                // 実行中カードにも数えない（対応必須は専用カテゴリとして
                // サービス側の状態だけで保持する。v3.9.22、subtask 988）
            }
            else -> {
                // ブラウザ／ステータス: 状態カードが出ている間は定期
                // 存在確認を回し、サービス側の解除タイマー（約30秒）を
                // 延長し続ける（§54）
                ensureAliveRecheck()
            }
        }
        // v3.7.2: 診断ログ（§55）。通常時は分類結果・消去有無・ガード
        // 理由・タイトル／本文の文字数だけのメタデータに留める。
        // 文面そのものの記録は、設定「詳細診断ログ（通常はOFF）」を
        // 明示的に ON にした時だけ（実機での分類切り分け調査用）。
        if (Prefs.isVerboseDiagLogEnabled(this)) {
            Log.d(
                "SpeechListener",
                "notify kind=${MascotService.kindName(kind)}" +
                    " dismissed=$dismissed guarded=$guarded" +
                    " title=${title.take(30)} body=${body.take(30)}"
            )
        } else {
            Log.d(
                "SpeechListener",
                "notify kind=${MascotService.kindName(kind)}" +
                    " dismissed=$dismissed guarded=$guarded" +
                    " titleLen=${title.length} bodyLen=${body.length}"
            )
        }
    }

    private fun deliverBrowserCompletion(sbn: StatusBarNotification) {
        val taskId = browserTaskId(sbn)
        val key = if (taskId == null) browserNotificationKey(sbn) else "task:${sbn.packageName}:$taskId"
        // v3.9.22 レビュー5回目修正（subtask 1097、P2-2・989/1050）:
        // 初回完了は、時刻付きの完了Intentの中で解除と完了演出を一緒に
        // 処理する。サービス側 ACTION_BROWSER_COMPLETED は、完了通知の
        // 投稿時刻で対応必須を解除してから演出（完了ホップ）を判定する
        // ため、ここでは解除専用Intentを先行させない。従来は初回でも
        // 解除だけを別Intentで先に送っており、最後の対応必須が解けた
        // ときに、その解除が予約した到着リリースの再評価
        // （reevaluatePendingArrivalReleaseOnUrgentCleared の post）が
        // 完了Intentのホップより先に走って保留を消費し、後からホップ
        // が重なる経路があった。1つのIntent内なら、再評価の post が
        // 走る時点でホップ側の browserCompletionPlaying が立っており、
        // 保留はホップ終了時の再試行へ回る。
        // 演出を省く重複完了の時だけ、解除専用Intentを送る（レビュー
        // 4回目修正（subtask 1092、P2・989）の「要求の解除は完了演出
        // の重複防止・既読化とは独立に処理する」は重複側で維持される:
        // 完了履歴にタスクIDが残っていても、新しい要求の解除は届く。
        // 解除は通知の投稿時刻で照合するため、投稿時刻より後に始まった
        // 要求はサービス側で解除されない）。
        if (!completedBrowserTasks.add(key)) {
            if (taskId != null) {
                MascotService.notifyBrowserActionResolved(this, key, sbn.postTime)
            }
            return
        }
        if (completedBrowserTasks.size > MAX_COMPLETED_BROWSER_TASKS) {
            completedBrowserTasks.remove(completedBrowserTasks.first())
        }
        val cards = fetchActiveNotifications()?.let { actives ->
            scanActiveStateCards(actives, completed = sbn, completedTaskId = taskId)
        }
        // v3.9.22 レビュー5回目修正（subtask 1097、P2-1・988）: 対応必須
        // の復元が未完了の間は、状態カードなしと判定しても定期存在
        // 確認の予約を取り消さない
        if (cards != null && !cards.hasAnyStateCard) stopAliveRecheckUnlessRestorePending()
        MascotService.notifyBrowserCompleted(
            this, cards?.let { it.browserActionText.orEmpty() }, key, sbn.postTime
        )
    }

    /**
     * v3.9.22 (subtask 989): 失敗・キャンセル・タイムアウトのカードを、
     * 同じタスクのブラウザ対応必須の解除信号としてサービスへ渡す。
     * タスクIDが読めないカードは、どの要求の話か特定できないため送らない。
     */
    private fun deliverBrowserFailure(sbn: StatusBarNotification) {
        val taskId = browserTaskId(sbn) ?: return
        // v3.9.22 レビュー4回目修正（subtask 1092、P1）: ライブ経路でも
        // 解決通知の投稿時刻を渡す（投稿後に始まった要求を巻き込まない）
        MascotService.notifyBrowserActionResolved(
            this, "task:${sbn.packageName}:$taskId", sbn.postTime
        )
    }

    /**
     * v3.9.27 レビュー7回目確認点の修正（subtask 1295）: 重複判定の
     * フィンガープリント。キー・タイトル・本文に実行IDを加える
     * （実行IDは extras 側にあり文面には現れないため、文面が同じ
     * 別実行を重複とみなさないために必要）。
     */
    private fun dedupeFingerprint(
        key: String?,
        taskId: String?,
        title: String,
        body: String
    ): String {
        return key + "|" + (taskId ?: "") + "|" + title + "|" + body
    }

    /** 重複判定だけを行う（記録は recordDedupePost が別に行う）。 */
    private fun isDuplicatePost(fingerprint: String, nowMs: Long): Boolean {
        return fingerprint == lastFingerprint &&
            nowMs - lastPostedAtMs < DEDUPE_WINDOW_MS
    }

    /**
     * 重複判定の記録。配送が確定した通知についてだけ呼ぶ。破棄
     * （KIND_DISCARD）した通知では呼ばない（破棄した旧進捗の記録
     * が、直後の新しい実行の同一文面を重複として落とさないため）。
     */
    private fun recordDedupePost(fingerprint: String, key: String?, nowMs: Long) {
        lastFingerprint = fingerprint
        lastPostedAtMs = nowMs
        lastPostedKey = key
    }

    private fun browserNotificationKey(sbn: StatusBarNotification): String = "notification:${sbn.key}"

    private fun browserTaskId(sbn: StatusBarNotification): String? {
        val extras = sbn.notification?.extras ?: return null
        for (field in listOf("task_id", "taskId")) {
            @Suppress("DEPRECATION")
            val value = extras.get(field)
            val id = when (value) {
                is String -> value.trim().takeIf { it.isNotEmpty() }
                is Int, is Long -> value.toString()
                else -> null
            }
            if (id != null) return id
        }
        return null
    }

    /**
     * v2.4 機能2: 顕現中のみ、対象アプリの通知を通知欄から消去する。
     * 消去したキーは自己消去として記録し、直後に届く onNotificationRemoved を
     * 「作業終了シグナル」としてサービスへ転送しないようにする。
     * v3.6.4: 呼び出し側（onNotificationPosted）で通常メッセージだけに
     * 絞ってから呼ばれる。ブラウザカード・ステータス通知はここへ来ない。
     * v3.7.1: 実際に消去したら true を返す（診断ログ用。§54）。
     */
    private fun maybeAutoDismiss(sbn: StatusBarNotification): Boolean {
        if (!Prefs.isAutoDismissEnabled(this)) return false
        if (!MascotService.shouldAutoDismiss(this)) return false
        val key = sbn.key ?: return false
        synchronized(selfDismissedKeys) {
            selfDismissedKeys[key] = System.currentTimeMillis()
        }
        return try {
            cancelNotification(key)
            true
        } catch (_: Exception) {
            // 消せなかった場合は記録を取り消す（通常の削除として扱わせる）
            synchronized(selfDismissedKeys) {
                selfDismissedKeys.remove(key)
            }
            false
        }
    }

    /** 自己消去キーなら消費して true を返す。古い記録はこのタイミングで掃除する。 */
    private fun consumeSelfDismissed(key: String?): Boolean {
        if (key == null) return false
        val now = System.currentTimeMillis()
        synchronized(selfDismissedKeys) {
            val iterator = selfDismissedKeys.entries.iterator()
            while (iterator.hasNext()) {
                if (now - iterator.next().value > SELF_DISMISS_TTL_MS) iterator.remove()
            }
            return selfDismissedKeys.remove(key) != null
        }
    }

    /**
     * 対象アプリの通知が削除されたらサービスへ伝える。
     * 「処理中です」系の通知が消える = 処理完了の目安として、作業中表示の解除に使う。
     * （ユーザーが手動で消した場合も解除されるが、表示上のヒューリスティクスとして許容する）
     * ★v2.4: 機能2で自分が消した通知はここで消費し、終了シグナルとして転送しない。
     * ステータスはタイムアウト（サービス側 約30秒）で解除される。
     * v3.9.27 (subtask 1259): 通常通知の到着による解除に続いて、
     * 削除検知による即時解除も廃止した（解除は生存確認の失効に
     * 一本化。削除は「状態の更新が止まった」として扱う）。
     * ★v2.4.2: 削除後もアクティブ通知に処理中系が残っている場合は解除せず、
     * 代わりに存在シグナル（notifyWorkingAlive）を送って作業中表示を維持する。
     * 無関係な通知の削除で作業中表示が落ちる事故を防ぐための存在ベース化。
     * ★v3.6.4: 削除された通知自体を分類し、種別ごとに独立して解除する
     * （仕様書 §48）。従来は「ブラウザもステータスも残っていない」削除
     * すべてが両状態の一括解除になり、通常メッセージの削除でもブラウザ・
     * 作業中の表示が落ちていた。ブラウザカードの削除はブラウザだけ、
     * ステータス通知の削除は作業中だけを対象にし、他方の状態には触らない。
     * 通常メッセージの削除ではどちらの状態も解除しない。文面が取れず
     * 分類できない削除だけは、従来どおり残存ベース＋一括解除に落とす。
     * ★v3.7.2: 残存確認の取得に失敗した場合は「残っていない」と扱わず、
     * どの状態も解除しない（仕様書 §55）。従来は取得失敗が null／false
     * に潰れて不在と解釈され、状態が早期に解除される穴があった。
     * UNKNOWN_TASK の削除も、従来どおりどちらの状態も解除しない
     * （else 節。投稿時の分類と対称）。
     * ★v3.7.3: 分岐と残存確認を classifyNotification ベースに統一した
     * （仕様書 §56）。v3.7.2 までは isBrowserNotification／
     * isStatusNotification の独立判定で分岐しており、両方に一致する
     * カード（タイトル「Browser」・本文「Processing」）の削除では
     * ブラウザ分岐だけが実行され、作業中状態がサービス側タイマー
     * （最大120秒）まで残る穴があった。残存確認も分類ベースの走査
     * （scanActiveStateCards）に一本化し、残っているカードも1枚を
     * 1つの分類だけに数える。
     */
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        try {
            onNotificationRemovedInternal(sbn)
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                this, "onNotificationRemoved", e)
        }
    }

    private fun onNotificationRemovedInternal(
        sbn: StatusBarNotification?
    ) {
        if (sbn == null) return
        if (sbn.packageName == packageName) return
        // v3.9.95 (sub 3446): 対象アプリの絞り込みより前に追跡から外す。
        trackLiveChips { liveChipTracker.update(sbn.key, null) }
        val target = Prefs.targetPackage(this) ?: return
        if (sbn.packageName != target) return
        if (consumeSelfDismissed(sbn.key)) return
        // v3.8: 存在確認の世代を進める（この削除より前に始まっていた
        // 定期確認の結果は、この後の照合で古いものとして捨てられる。§57）
        val gen = ++stateScanGen
        // v3.6.4: 削除された通知の文面を取り、投稿時と同じ分類関数で分ける
        val extras = sbn.notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()?.trim().orEmpty()
        val body = if (extras != null) extractBody(extras) else ""
        // v3.7.3: 分岐は classifyNotification の結果ベースに統一（§56）。
        // 従来は isBrowserNotification／isStatusNotification の独立判定で
        // 分岐しており、両方に一致するカード（タイトル「Browser」・本文
        // 「Processing」）ではブラウザ分岐だけが実行され、作業中状態が
        // タイマー（最大120秒）まで残る穴があった。
        val kind = MascotService.classifyNotification(title, body)
        // v3.9.27 (subtask 1210): キーごとの分類の保持は、この削除の
        // 観測で消費する（格下げは削除でのみ起きる）。削除時の文面は
        // AOSP の軽量化で投稿時と変わり、再分類が通常に落ちることが
        // あるため、再分類が通常で保持が作業中／ブラウザだった場合は
        // 保持側の分類で削除分岐を判定する（状態カードの削除で
        // 対応する状態だけが解除される従来の形を、文面が変わった
        // 削除でも維持する）。
        val stickyRemovedKind = consumeStickyKind(sbn.key)
        val removalKind = if (kind == MascotService.KIND_NORMAL &&
            (stickyRemovedKind == MascotService.KIND_WORKING ||
                stickyRemovedKind == MascotService.KIND_BROWSER)
        ) {
            stickyRemovedKind
        } else {
            kind
        }
        // v3.9.22 レビュー8回目修正（subtask 1118、P2・988）:
        // 削除された通知が直近の重複判定スロット（キー・タイトル・
        // 本文）と一致したら、その分の重複判定を解除する。従来は、
        // 直前に投稿された開始通知を削除し、同じキー・タイトル・
        // 本文で10秒以内に再投稿すると、onNotificationPosted の
        // 重複判定が先に戻って再投稿がサービスへ届かず、NEW_ROUND
        // や開始文の再表示まで進まなかった。削除された通知の再
        // 投稿は「同一通知の繰り返し」ではないため、スロットを
        // 空けて次の投稿を通す。対象は削除された通知そのものの
        // フィンガープリントが一致した場合だけ（他の通知の重複
        // 判定には触れない）。
        // v3.9.22 レビュー9回目修正（subtask 1124、P2-1・988）:
        // 解除の照合はフィンガープリントではなく通知キーで行う。
        // 削除時は AOSP が削除通知を軽量化して EXTRA_MESSAGES の
        // 配列を落とすため、本文は投稿時（配列の末尾）と削除時
        // （EXTRA_TEXT）で取り方が変わり、両者が異なる通知では
        // フィンガープリントが一致せず重複判定が残っていた。
        // スロットは直近に投稿された1件分だけなので、その通知の
        // キーと一致したら空ける（他の通知の重複判定には触れない）。
        if (sbn.key != null && sbn.key == lastPostedKey) {
            lastFingerprint = null
            lastPostedAtMs = 0L
            lastPostedKey = null
        }
        // v3.9.22 レビュー7回目修正（subtask 1111、P1-2・988/989）:
        // 対応必須の開始通知（文型検知のカード／明示タグの開始）が
        // 削除されたことをサービスへ伝える。同じ通知枠（キー）が
        // 別の回に再利用された場合、キーと投稿時刻だけでは「同じ
        // 通知の更新」と区別できないため、削除→再投稿という事実を
        // サービス側で回の区切りとして記録する。状態の解除自体は
        // 従来どおり下の分岐（存在ベース）に任せ、ここでは印だけを
        // 送る。
        // v3.9.22 レビュー9回目修正（subtask 1124、P2-1・988）:
        // 開始通知だったかは、削除時の文面の再分類だけでなく、
        // 投稿時に記録したキー（postedBrowserActionKeys）でも
        // 照合する。再分類は本文の取り方の変化で失敗し得る。
        // あわせて、削除された版の投稿時刻（sbn.postTime）も
        // サービスへ渡す（サービス側で古い版の復元と本物の
        // 再投稿を時刻で見分けるため。1124 の P1）。
        val removedNotificationKey = sbn.key
        val wasPostedBrowserActionStart =
            removedNotificationKey != null &&
                postedBrowserActionKeys.remove(removedNotificationKey)
        if (wasPostedBrowserActionStart ||
            kind == MascotService.KIND_BROWSER_ACTION ||
            (kind == MascotService.KIND_SPECIAL &&
                MascotService.parseBrowserActionStart(title, body) != null)
        ) {
            sbn.key?.let {
                MascotService.notifyBrowserActionNotificationRemoved(
                    this, it, sbn.postTime
                )
            }
        }
        when {
            title.isEmpty() && body.isEmpty() -> {
                // 文面が取れず分類できない削除は、残存ベースで生存
                // シグナルだけを判定する（残っていれば維持の確認を送る）
                // v3.7.2: 取得に失敗したら何もしない（§55）。
                // v3.7.3: 残存確認も分類ベースの走査で数える（§56）。
                // v3.9.27 (subtask 1259、設計の微修正): 残っていない
                // ことが分かっても即時の一括解除は送らない。解除は
                // サービス側の生存確認の失効（最終確認から約30秒）に
                // 一本化した（下の種別ごとの削除分岐と同じ方針）。
                val actives = fetchActiveNotifications() ?: return
                val cards = scanActiveStateCards(actives)
                // v3.8: 適用直前の世代照合（§57）
                if (gen != stateScanGen) return
                val browserText = cards.browserActionText
                if (browserText != null) {
                    MascotService.notifyBrowserAlive(this, browserText)
                    return
                }
                if (cards.workingAlive) {
                    MascotService.notifyWorkingAlive(this)
                    return
                }
                // v3.9.27: 即時解除は送らない（失効に委ねる）
                // v3.8: 状態カードが1枚も残っていないことが確定した
                // ため、定期存在確認もここで止める（監視の所有物を
                // 削除と一緒に解除する。仕様書 §57）
                // v3.9.22 レビュー5回目修正（subtask 1097、P2-1・988）:
                // 対応必須の復元が未完了の間は止めない
                if (!cards.hasAnyStateCard) stopAliveRecheckUnlessRestorePending()
            }
            removalKind == MascotService.KIND_BROWSER -> {
                // ブラウザカードの削除: 別のブラウザカードが残って
                // いれば生存シグナルで維持する。
                // v3.9.27 (subtask 1259、設計の微修正): 残っていなく
                // てもブラウザ状態を即時解除しない。Muse アプリの
                // 状態通知は生成のたびに出て消える断続的なもので、
                // 裏で作業が続いていても通知が無い時間帯があるため、
                // 削除＝「状態の更新が止まった」として扱い、解除は
                // サービス側の生存確認の失効（最終確認から約30秒）
                // に一本化する（2026-11-23 本人指摘）。
                // v3.7.2: 残存確認の取得に失敗したら何もしない（§55）。
                val actives = fetchActiveNotifications()
                if (actives != null) {
                    val cards = scanActiveStateCards(actives)
                    // v3.8: 適用直前の世代照合（§57）
                    if (gen != stateScanGen) return
                    val rest = cards.browserActionText
                    if (rest != null) {
                        MascotService.notifyBrowserAlive(this, rest)
                    } else {
                        // v3.9.27: 即時解除は送らない（失効に委ねる）
                        // v3.8: 他の状態カードも残っていなければ
                        // 定期存在確認を止める（§57）
                        // v3.9.22 レビュー5回目修正（subtask 1097、
                        // P2-1・988）: 復元が未完了の間は止めない
                        if (!cards.hasAnyStateCard) stopAliveRecheckUnlessRestorePending()
                    }
                }
            }
            removalKind == MascotService.KIND_WORKING -> {
                // ステータス通知の削除: 別のステータス通知が残って
                // いれば生存シグナルで維持する。
                // v3.9.27 (subtask 1259、設計の微修正): 残っていなく
                // ても作業中状態を即時解除しない（ブラウザ分岐と
                // 同じ方針。処理中カードの取り下げは「状態の更新が
                // 止まった」として扱い、解除は生存確認の失効に
                // 一本化する）。
                // v3.7.2: 残存確認の取得に失敗したら何もしない（§55）。
                val actives = fetchActiveNotifications()
                if (actives != null) {
                    val cards = scanActiveStateCards(actives)
                    // v3.8: 適用直前の世代照合（§57）
                    if (gen != stateScanGen) return
                    if (cards.workingAlive) {
                        MascotService.notifyWorkingAlive(this)
                    } else {
                        // v3.9.27: 即時解除は送らない（失効に委ねる）
                        // v3.8: 他の状態カードも残っていなければ
                        // 定期存在確認を止める（§57）
                        // v3.9.22 レビュー5回目修正（subtask 1097、
                        // P2-1・988）: 復元が未完了の間は止めない
                        if (!cards.hasAnyStateCard) stopAliveRecheckUnlessRestorePending()
                    }
                }
            }
            else -> {
                // 通常メッセージ／UNKNOWN_TASK の削除では、どちらの
                // 状態も解除しない（投稿時の分類と対称）
            }
        }
    }

    /**
     * v3.7.2: アクティブ通知の一覧を取得する（仕様書 §55）。
     * 取得に失敗した場合は null を返し、「カードが無い（空配列）」と
     * 区別できるようにする。呼び出し側は null の間は不在扱いせず、
     * 状態を解除しない／定期確認を再予約する判断に使う。
     * 対象パッケージ未設定の場合は対象が存在しないので空配列を返す。
     */
    private fun fetchActiveNotifications(): Array<StatusBarNotification>? {
        if (Prefs.targetPackage(this) == null) {
            return emptyArray()
        }
        return try {
            activeNotifications
        } catch (_: Exception) {
            null
        }
    }

    /**
     * v3.7.3: アクティブ通知の分類ベース走査の結果（仕様書 §56）。
     * 1枚のカードは classifyNotification の結果で1つの分類だけに数える。
     */
    private data class ActiveStateCards(
        /** 最初の BROWSER カードのアクション文。無ければ null。 */
        val browserActionText: String?,
        /** WORKING カードが1枚でもあれば true。 */
        val workingAlive: Boolean,
        /** UNKNOWN_TASK カードが1枚でもあれば true（ループ維持専用）。 */
        val unknownTaskAlive: Boolean
    ) {
        /** 状態カード（UNKNOWN_TASK を含む）が1枚でも残っているか。 */
        val hasAnyStateCard: Boolean
            get() = browserActionText != null || workingAlive || unknownTaskAlive
    }

    /**
     * v3.7.3: アクティブ通知を1回走査し、対象アプリの状態カードを
     * MascotService.classifyNotification の結果で分類して集計する
     * （仕様書 §56）。v3.7.2 までは findActiveBrowserActionText（v3.0）／
     * hasActiveStatusNotification（v2.4.2）／hasActiveUnknownTaskNotification
     * （v3.7.2）が isBrowserNotification／isStatusNotification を独立に
     * 評価しており、両方に一致するカード（タイトル「Browser」・本文
     * 「Processing」等）がブラウザと作業中の両方に二重計上されていた。
     * 本走査では when で1枚を1つの分類だけに振り分ける。
     * 一覧は呼び出し側が fetchActiveNotifications で取得して渡す
     * （取得失敗と不在を区別するため。§55）。
     */
    private fun scanActiveStateCards(
        actives: Array<StatusBarNotification>,
        completed: StatusBarNotification? = null,
        completedTaskId: String? = null
    ): ActiveStateCards {
        val target = Prefs.targetPackage(this)
            ?: return ActiveStateCards(null, false, false)
        var browserText: String? = null
        var working = false
        var unknown = false
        for (sbn in actives) {
            if (sbn.packageName != target) continue
            if (completed != null && (sbn.key == completed.key ||
                (completedTaskId != null && browserTaskId(sbn) == completedTaskId))) continue
            if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) continue
            val extras = sbn.notification?.extras ?: continue
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val body = extractBody(extras)
            if (title.isEmpty() && body.isEmpty()) continue
            // v3.9.27 レビュー修正（subtask 1264、P2-1）: 走査は
            // 分類保持（sticky）を生存確認に使わない。保持は自動
            // 消去の保護（投稿経路の格下げ防止）専用で、生存確認の
            // 期限が延びるのは「現行カードが今も作業中／ブラウザと
            // 判定できた場合」だけにする。従来は保持を走査にも
            // 使っていたため、working だったキーが通常返信に差し
            // 替わっても、返信が残る限り15秒ごとに期限が延び続け
            // た。あわせて、同じキーの明示完了（墓標）が保持より
            // 優先され、旧カードから再点灯しない（scanKindFor）。
            val rawScanKind = MascotService.classifyNotification(title, body)
            // v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-1）:
            // 墓標の存在ベース判定のため、カードの投稿時刻も渡す
            // v3.9.27 再々々々々レビュー修正（subtask 1287、
            // 継続P2）: 投稿時刻ではなくカードの実行ID（taskId）を
            // 渡す。完了した実行と同一IDのカードは、同一キーの
            // 更新で投稿時刻が進んでいても旧カードとして除外する
            val scanKind = scanKindFor(sbn.key, rawScanKind, browserTaskId(sbn))
            when (scanKind) {
                MascotService.KIND_BROWSER -> {
                    if (browserText == null) {
                        browserText = MascotService.browserActionText(title, body)
                    }
                }
                MascotService.KIND_WORKING -> working = true
                MascotService.KIND_UNKNOWN_TASK -> unknown = true
                // 通常・制御・成功通知は実行中カードとして数えない。
            }
        }
        return ActiveStateCards(browserText, working, unknown)
    }

    /**
     * v3.9.22 レビュー修正（subtask 1076）: 再接続時にアクティブ通知を
     * 走査し、ブラウザ対応必須の要求を復元する。対応必須通知は
     * MascotService.handleBrowserActionNotice と同じ要求IDの導出で
     * 登録し直し（演出なし）、終了タグの通知が残っていれば解除として
     * 照合する。どちらも残っていない場合は何もしない（不在だけでは
     * 解決扱いにしない）。
     * v3.9.22 再レビュー修正（subtask 1079、P2・988）:
     * - 明示タグの開始（#ブラウザ対応必須）も復元対象にする（従来は
     *   文型検知分と終了タグしか読んでいなかった）。
     * - 通知は投稿時刻の昇順に処理し、開始と解決を同じ時系列で照合
     *   する（走査順に再登録すると、対応する終了が先に処理された後で
     *   古い開始が要求を復活させていた）。
     * - 完了・失敗・再開の通知が残っていれば、投稿時と同じ解除信号を
     *   送る。あわせてサービス側は解決済みの墓標と開始通知の投稿
     *   時刻を照合するため、手動解除で解決済みの要求も復活しない。
     */
    private fun restoreBrowserActionRequests(actives: Array<StatusBarNotification>) {
        val target = Prefs.targetPackage(this) ?: return
        val ordered = actives.sortedBy { it.postTime }
        for (sbn in ordered) {
            if (sbn.packageName != target) continue
            if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) continue
            val extras = sbn.notification?.extras ?: continue
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val body = extractBody(extras)
            if (title.isEmpty() && body.isEmpty()) continue
            when (MascotService.classifyNotification(title, body)) {
                MascotService.KIND_BROWSER_ACTION -> {
                    val taskId = browserTaskId(sbn)
                    val text = if (body.isNotBlank()) body else title
                    val requestId = if (taskId != null) {
                        "task:$taskId"
                    } else {
                        "text:${text.hashCode()}"
                    }
                    // v3.9.22 レビュー10回目修正（subtask 1128、
                    // P2-1・988）: 復元で開始と分類したキーも投稿時
                    // と同じく記録する。従来はライブ投稿でしか記録
                    // されず、復元で初めて知った開始通知は、削除時
                    // に本文が軽量化されて再分類できないと削除
                    // イベントがサービスへ届かなかった。
                    recordPostedBrowserActionKey(sbn.key)
                    // v3.9.22 レビュー6回目修正（subtask 1103、P1・
                    // 988/989）: 通知のキーも渡す（回の同一性判定用）
                    MascotService.notifyBrowserActionRestored(
                        this, requestId, taskId, sbn.postTime, sbn.key
                    )
                }
                MascotService.KIND_SPECIAL -> {
                    val start = MascotService.parseBrowserActionStart(title, body)
                    if (start != null) {
                        // v3.9.22 レビュー10回目修正（subtask 1128、
                        // P2-1・988）: 明示タグの開始も、復元時に
                        // 分類したキーを記録する（文型側と同じ扱い）
                        recordPostedBrowserActionKey(sbn.key)
                        // v3.9.22 レビュー6回目修正（subtask 1103、
                        // P1・988/989）: 通知のキーも渡す
                        MascotService.notifyBrowserActionRestored(
                            this, start.payload, start.taskId, sbn.postTime,
                            sbn.key
                        )
                    } else {
                        val end = MascotService.parseBrowserActionEnd(title, body)
                        if (end != null) {
                            // v3.9.22 再々レビュー修正（subtask 1084、
                            // P1・988/989）: 終了タグ通知の投稿時刻も
                            // 渡す。その時刻より後に始まった要求は
                            // サービス側で解除しない。
                            MascotService.notifyBrowserActionEndTag(
                                this, end.payload, end.taskId, sbn.postTime
                            )
                        }
                    }
                }
                MascotService.KIND_BROWSER_COMPLETED,
                MascotService.KIND_BROWSER_FAILED -> {
                    // 完了・失敗が残っていれば同じタスクの要求を解除する
                    // （投稿時の deliverBrowserCompletion／Failure と同じ
                    // 解除信号。時系列順のため、開始より後の解決だけが
                    // 開始の後で適用される）
                    // v3.9.22 再々レビュー修正（subtask 1084、
                    // P1・988/989）: 解決通知の投稿時刻も渡す。同じ
                    // タスクで「古い完了通知 → 新しい対応必須の開始」の
                    // 順に残っている場合、サービス側は開始時刻より前の
                    // 解除を適用しないため、新しい要求が消えない。
                    browserTaskId(sbn)?.let {
                        MascotService.notifyBrowserActionResolved(
                            this, "task:${sbn.packageName}:$it", sbn.postTime
                        )
                    }
                }
                MascotService.KIND_BROWSER -> {
                    // 再開済みの通知が残っていれば解除信号にする
                    // （投稿時と同じ明示的な再開信号だけを対象にする）
                    // v3.9.22 再々レビュー修正（subtask 1084）: こちらも
                    // 解決通知の投稿時刻を渡す（完了・失敗と同じ扱い）。
                    if (MascotService.isBrowserResumeSignal(title, body)) {
                        browserTaskId(sbn)?.let {
                            MascotService.notifyBrowserActionResolved(
                                this, "task:${sbn.packageName}:$it", sbn.postTime
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * v3.9.27 (subtask 1210): extractBody が採らなかった側の本文候補。
     * 承認バナーの文言が優先フィールド以外（BIG_TEXT／TEXT／
     * TEXT_LINES／MessagingStyle の最新文）に載る形でも、分類が
     * 文言へ届くようにするための照合用候補。表示用の本文
     * （extractBody の優先順位）は変えない。重複と空は除く。
     */
    private fun alternateBodyCandidates(extras: Bundle, primary: String): List<String> {
        val candidates = mutableListOf<String>()
        fun add(text: String) {
            val trimmed = text.trim()
            if (trimmed.isNotEmpty() && trimmed != primary &&
                !candidates.contains(trimmed)
            ) {
                candidates.add(trimmed)
            }
        }
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?.toString()?.let { add(it) }
        extras.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()?.let { add(it) }
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        if (!lines.isNullOrEmpty()) {
            add(lines.joinToString("\n") { it.toString() })
        }
        try {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (!messages.isNullOrEmpty()) {
                val last = messages.lastOrNull() as? Bundle
                last?.getCharSequence("text")?.toString()?.let { add(it) }
            }
        } catch (_: Exception) {
        }
        return candidates
    }

    private fun extractBody(extras: Bundle): String {
        // MessagingStyle: 履歴ではなく最新メッセージだけを採る
        try {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (!messages.isNullOrEmpty()) {
                val last = messages.lastOrNull() as? Bundle
                val text = last?.getCharSequence("text")?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) return text
            }
        } catch (_: Exception) {
        }
        var body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        if (body.isEmpty()) {
            body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        }
        if (body.isEmpty()) {
            val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            if (!lines.isNullOrEmpty()) {
                body = lines.joinToString("\n") { it.toString() }.trim()
            }
        }
        return body
    }

    companion object {
        /**
         * ナビ案内通知が最後に更新された時刻 (sub 3679)。
         * 通知本文は保持しない。ドライブ再生の優先判定専用。
         */
        @Volatile
        var lastNavigationUpdateAtMs: Long = 0L
            private set

        private const val DEDUPE_WINDOW_MS = 10_000L
        private const val MAX_COMPLETED_BROWSER_TASKS = 256
        private val completedBrowserTasks = LinkedHashSet<String>()

        /** v3.7.1: 状態カードの定期存在確認の間隔（§54）。サービス側の
         *  解除タイマーより十分短く取る。
         *  v3.9.27 (subtask 1259): サービス側の失効が約30秒
         *  （STATUS_EXPIRY_MS）へ短縮されたため、間隔も45秒→15秒へ
         *  詰めた。生きているカードは失効窓の中で複数回再確認され、
         *  カードが消えた場合は最終確認から約30秒で状態が落ちる。 */
        private const val ALIVE_RECHECK_INTERVAL_MS = 15_000L

        // v3.7.2: タスクカードらしい語の一覧と looksLikeTaskCard は、
        // 分類の一元化に伴い MascotService 側へ移した（仕様書 §55）。

        /** 自己消去キーの保持期間。これを過ぎた記録は削除イベントと対応付けない。 */
        private const val SELF_DISMISS_TTL_MS = 120_000L

        @Volatile
        private var lastFingerprint: String? = null

        @Volatile
        private var lastPostedAtMs: Long = 0L

        /**
         * v3.9.22 レビュー9回目修正（subtask 1124、P2-1）: 重複判定
         * スロットを占めている通知のキー。削除時の解除はキーで
         * 照合する（削除時は AOSP が EXTRA_MESSAGES を落とすため
         * 本文の取り方が投稿時と変わり、フィンガープリントでは
         * 一致しないことがある）。
         */
        @Volatile
        private var lastPostedKey: String? = null

        private const val MAX_POSTED_BROWSER_ACTION_KEYS = 64

        /**
         * v3.9.22 レビュー9回目修正（subtask 1124、P2-1・988）:
         * 投稿時点で「対応必須の開始通知」と分類できた通知のキー。
         * 削除時は文面の再分類が失敗し得る（本文の取り方の変化）
         * ため、削除された通知が開始通知だったかはこちらで照合
         * する。削除を観測したらその場で除く。
         * v3.9.22 レビュー10回目修正（subtask 1128、P2-1・988）:
         * 復元（restoreBrowserActionRequests）で開始と分類した
         * キーも記録する。ライブ投稿を経ていない開始通知の削除を
         * 取りこぼさないため。
         */
        private val postedBrowserActionKeys = LinkedHashSet<String>()

        private fun recordPostedBrowserActionKey(key: String?) {
            if (key.isNullOrBlank()) return
            postedBrowserActionKeys.add(key)
            while (postedBrowserActionKeys.size >
                MAX_POSTED_BROWSER_ACTION_KEYS
            ) {
                postedBrowserActionKeys.remove(
                    postedBrowserActionKeys.first()
                )
            }
        }

        private const val MAX_STICKY_KIND_KEYS = 64

        /**
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 墓標
         * （terminatedStickyKeys）の有効期限。墓標は「同じキーで
         * 新しい回が始まった」ことを示す投稿・削除の観測で下りる
         * のが原則だが、その観測自体を取りこぼすと、古い墓標が
         * 正当な再点灯まで消してしまう。期限を設け、切れた墓標は
         * 参照時に自動で下ろす。長さは 120 秒: サービス側の作業中
         * 状態の失効（約30秒）の4倍、定期確認の間隔（15秒）の
         * 8周期分あり、完了直後に旧カードが走査で状態系に見える
         * 滞留窓を十分に覆う。一方で、再開の投稿を取りこぼして
         * も最大2分で遮断が解ける。なおこれは分類保持側の期限で
         * あり、承認待ち／対応待ちタグのグロー自体を時間で消す
         * ものではない（タグ方式に自動失効は入れない確定仕様）。
         * v3.9.27 再々々レビュー修正（subtask 1278、P2-1）: 時刻の
         * 基準は壁時計（System.currentTimeMillis）ではなく単調
         * 時計（SystemClock.elapsedRealtime）にする。墓標は
         * メモリ内のみで、寿命はプロセス起動中（＝単調時計の
         * スコープ）に閉じる。壁時計基準では、端末時刻の巻き
         * 戻し（手動変更・NTP補正）で立てた時刻が未来へずれ、
         * TTL を実時間で大きく超えても期限切れにならない穴が
         * あった。単調時計では時刻変更の影響を受けず、TTL は
         * 常に実時間どおりに効く。再起動で単調時計がリセット
         * されても、その時点で墓標の保持自体が消えているため
         * 不整合は生じない。
         * v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-1）:
         * 墓標の主たる解除条件を「時間」から「カードの存在」へ
         * 移した。完了を観測したカードの投稿時刻（postTime）を
         * 墓標と一緒に記録し、走査で
         * 同じ投稿時刻のカードが残っている間は、TTL が切れて
         * いても除外を維持する。投稿時刻が新しいカードは完了後
         * に再投稿された新しい回とみなして受理し、墓標を下ろす。
         * TTL は、投稿時刻で照合できない場合（記録が無い・走査
         * 側が投稿時刻を渡さない場合）の予備として残す。
         * v3.9.27 再々々々々レビュー修正（subtask 1287、継続P2）:
         * 投稿時刻による墓標解除は廃止した。Android では同一キー
         * の更新でも新しい postTime が付くため、「進捗→完了→
         * 同じキーのまま進捗へ更新」の流れで、完了したはずの
         * 旧カードの更新を新しい回と誤認して再点灯していた
         * （先生の指摘）。投稿時刻は順序付けにだけ使い、墓標の
         * 解除は「実行ID（ブラウザカードの taskId）の変化」と
         * 「削除の観測のあとの再投稿」だけに限る。墓標には完了
         * した実行の taskId を対で記録する
         * （terminatedCardTaskIds）。実行IDが記録側・観測側の
         * どちらかで読めない場合に限り、TTL を予備の解除条件
         * として残す。
         * v3.9.27 再々々々々々レビュー修正（subtask 1291、新規
         * P2）: 1287 では墓標と対で終端種別
         * （terminatedCardKinds）も記録し、投稿経路で同一実行
         * の更新が来たらその終端種別を返して重複の終端信号と
         * して扱っていた。しかし完了・失敗の配送は、その通知
         * 自身の投稿時刻で対応必須の解除信号
         * （notifyBrowserActionResolved）を送るため、完了後に
         * 同じ taskId を参照する新しい対応必須が始まっていた
         * 場合、その新しい要求まで解除してしまう（先生の指摘：
         * 完了200・新しい対応必須の開始230・旧進捗の更新250）。
         * 終端種別を返して配送へ回す設計自体をやめ、墓標に一致
         * した旧進捗は投稿経路でその場で破棄する
         * （KIND_DISCARD）形へ変更した。終端種別の記録
         * （terminatedCardKinds）は不要になったため廃止した。
         */
        private const val TOMBSTONE_TTL_MS = 120_000L

        /**
         * v3.9.27 (subtask 1210): 通知キーごとの分類の保持
         * （格下げ防止）。一度状態系（ブラウザ／作業中／特殊／
         * ブラウザ対応必須）に分類されたキーは、同じ通知の文面
         * 更新だけで通常（KIND_NORMAL）へ格下げしない。状態系の
         * 通知は文面が更新されるたびに再分類され、更新後の文面が
         * 分類に一致しなくなると normal に化けて自動消去の対象に
         * までなっていた（先生の指摘）。格下げが起きるのは、その
         * 通知の削除を観測した時と、サービス側の生存確認の失効
         * （約30秒）だけにする。完了・失敗の信号は終端として
         * 保持を解く。保持は上限 64 件で古い順に押し出す。
         * v3.9.27 レビュー修正（subtask 1264、P2-1）: 保持の役割は
         * 投稿経路の格下げ防止（＝自動消去の保護）に限る。定期
         * 走査の生存確認には使わない（scanKindFor を参照。生存
         * 確認の期限更新は、現行カードが今も状態系と判定できた
         * 場合だけ）。明示完了は保持より優先され、墓標
         * （terminatedStickyKeys）で旧カードの再点灯も防ぐ。
         */
        private val stickyKindByKey = LinkedHashMap<String, Int>()

        private fun isStickyKind(kind: Int): Boolean {
            return kind == MascotService.KIND_BROWSER ||
                kind == MascotService.KIND_WORKING ||
                kind == MascotService.KIND_SPECIAL ||
                kind == MascotService.KIND_BROWSER_ACTION
        }

        /**
         * v3.9.27 (subtask 1210): 投稿時の分類へ保持を適用する。
         * 状態系へ分類されたら保持し、保持済みのキーが通常／
         * UNKNOWN_TASK に落ちたら保持側の分類を返す（サービス側の
         * 状態を文面更新だけで壊さない）。完了・失敗は保持を解く。
         */
        private fun applyStickyKind(
            key: String?,
            newKind: Int,
            cardTaskId: String? = null
        ): Int {
            if (key.isNullOrBlank()) return newKind
            synchronized(stickyKindByKey) {
                when {
                    newKind == MascotService.KIND_BROWSER_COMPLETED ||
                        newKind == MascotService.KIND_BROWSER_FAILED -> {
                        // v3.9.27 レビュー修正（subtask 1264、P2-1）:
                        // 明示完了は分類保持より優先する。保持を解く
                        // だけでなく墓標を立て、その後の走査で旧
                        // カードから再点灯しないようにする。
                        // v3.9.27 再レビュー修正（subtask 1268、P2-1）:
                        // 墓標には立てた時刻を持たせ、有効期限
                        // （TOMBSTONE_TTL_MS）を過ぎたものは自動で
                        // 下ろす。立てる時に期限切れの掃除も行う。
                        stickyKindByKey.remove(key)
                        // v3.9.27 再々々レビュー修正（subtask 1278、
                        // P2-1）: 墓標の時刻は単調時計で記録する
                        // （TOMBSTONE_TTL_MS のコメントを参照）
                        val nowMs = SystemClock.elapsedRealtime()
                        terminatedStickyKeys[key] = nowMs
                        // v3.9.27 再々々々レビュー修正（subtask
                        // 1283、継続P2-1）: 完了を観測したカードの
                        // 投稿時刻も記録する。走査側はこの投稿時刻と
                        // 照合し、同じカードが残る間は TTL が切れて
                        // いても除外を維持する（scanKindFor）。
                        // v3.9.27 再々々々々レビュー修正（subtask
                        // 1287、継続P2）: 投稿時刻による照合は廃止
                        // し、完了した実行のID（ブラウザカードの
                        // taskId）を記録する形へ置き換えた。同一
                        // キー・同一実行IDの更新は同じ実行のカード
                        // の更新であり、新しい回ではない
                        // （scanKindFor と同じ判定を投稿経路でも
                        // 行う）。
                        // v3.9.27 再々々々々々レビュー修正
                        // （subtask 1291、新規P2）: 1287 で対に記録
                        // していた終端種別（terminatedCardKinds）
                        // は廃止した。投稿経路で同一実行の更新へ
                        // 終端種別を返して配送へ回すと、その通知
                        // 自身の投稿時刻で対応必須の解除信号が送
                        // られ、新しい要求を巻き込むため（下の
                        // isStickyKind 分岐のコメントを参照）。
                        if (!cardTaskId.isNullOrBlank()) {
                            terminatedCardTaskIds[key] = cardTaskId
                        } else {
                            terminatedCardTaskIds.remove(key)
                        }
                        pruneTerminatedStickyKeys(nowMs)
                        return newKind
                    }
                    isStickyKind(newKind) -> {
                        // v3.9.27 再々々々々レビュー修正（subtask
                        // 1287、継続P2）: 墓標があり、完了した実行の
                        // ID と今回の投稿の実行ID がどちらも読めて
                        // 一致する場合は、完了済みカードの同一キー
                        // 更新（進捗表示への差し替え等）であり、
                        // 新しい回ではない。対象は進捗系（ブラウザ／
                        // 作業中）だけに限る。
                        // v3.9.27 再々々々々々レビュー修正
                        // （subtask 1291、新規P2）: 1287 ではこの
                        // 一致で記録した終端種別を返し、重複の終端
                        // 信号として配送へ回していた。しかし完了・
                        // 失敗の配送は重複でも、この通知自身の投稿
                        // 時刻で対応必須の解除信号
                        // （notifyBrowserActionResolved）を送る。
                        // 完了の後に同じ taskId を参照する新しい
                        // 対応必須が始まっていた場合、その解除信号
                        // が新しい要求まで解除してしまう（先生の
                        // 具体例：完了200・新しい対応必須の開始
                        // 230・旧進捗の更新250）。捨てるべき旧進捗
                        // は配送へ回さず、墓標は下ろさないまま
                        // KIND_DISCARD を返して投稿経路でその場で
                        // 破棄する（呼び出し側は表示・状態・解除の
                        // いずれにも使わない）。
                        val tombTaskId = terminatedCardTaskIds[key]
                        if ((newKind == MascotService.KIND_BROWSER ||
                                newKind == MascotService.KIND_WORKING) &&
                            terminatedStickyKeys.containsKey(key) &&
                            tombTaskId != null &&
                            !cardTaskId.isNullOrBlank() &&
                            cardTaskId == tombTaskId
                        ) {
                            return MascotService.KIND_DISCARD
                        }
                        // 新しい状態系の投稿は新しい回とみなし、墓標を
                        // 下ろす（キー再利用での再開を取りこぼさない）
                        terminatedStickyKeys.remove(key)
                        terminatedCardTaskIds.remove(key)
                        stickyKindByKey[key] = newKind
                        while (stickyKindByKey.size > MAX_STICKY_KIND_KEYS) {
                            stickyKindByKey.remove(stickyKindByKey.keys.first())
                        }
                        return newKind
                    }
                    else -> {
                        val stored = stickyKindByKey[key]
                        if (stored != null && isStickyKind(stored)) {
                            return stored
                        }
                        return newKind
                    }
                }
            }
        }

        /**
         * v3.9.27 レビュー修正（subtask 1264、P2-1）: 明示完了が
         * 観測されたキーの墓標。保持（sticky）とは別に持ち、定期
         * 走査の生存確認で旧カードを数えないために使う。新しい
         * 状態系の投稿が同じキーで来たら下ろす（applyStickyKind）。
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 値に立てた
         * 時刻（ミリ秒）を持ち、有効期限を持つ形へ変更した。
         */
        private val terminatedStickyKeys = LinkedHashMap<String, Long>()

        /**
         * v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-1）:
         * 墓標を立てたカード（完了を観測した投稿）の投稿時刻を
         * 対で保持していた。
         * v3.9.27 再々々々々レビュー修正（subtask 1287、継続P2）:
         * 投稿時刻による照合は廃止し、完了した実行のID（ブラウザ
         * カードの taskId）へ置き換えた。Android では同一キーの
         * 更新でも新しい postTime が付くため、投稿時刻では旧
         * カードの更新と新しい回の再投稿を区別できない（先生の
         * 指摘）。実行IDが同じ間は同じ実行のカードとして除外を
         * 維持し、実行IDの変化と、削除の観測のあとの再投稿
         * （consumeStickyKind で墓標が下りている）だけを新しい
         * 回として受理する。実行IDが読めなかった完了では記録を
         * 持たず、TTL が予備の解除条件になる。
         */
        private val terminatedCardTaskIds = LinkedHashMap<String, String>()

        /**
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 墓標が
         * 有効かどうかを、そのキーについてだけ判定する。期限
         * 切れなら、そのキーの墓標だけを下ろして false を返す
         * （他のキーの墓標には触れない）。呼び出し側は
         * stickyKindByKey の synchronized の中から呼ぶこと。
         * v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-1）:
         * これは投稿時刻で照合できない場合の予備判定。投稿時刻の
         * 記録があるキーでは scanKindFor が存在ベースで判定する
         * ため、ここには来ない。
         * v3.9.27 再々々々々レビュー修正（subtask 1287、継続P2）:
         * 位置づけは「実行IDで照合できない場合の予備判定」へ
         * 変わった。実行IDの記録があるキーで走査側の実行IDが
         * 読める場合は scanKindFor が実行IDで判定するため、ここ
         * には来ない。
         */
        private fun isTerminatedStickyKey(key: String, nowMs: Long): Boolean {
            val markedAt = terminatedStickyKeys[key] ?: return false
            if (nowMs - markedAt >= TOMBSTONE_TTL_MS) {
                terminatedStickyKeys.remove(key)
                terminatedCardTaskIds.remove(key)
                return false
            }
            return true
        }

        /**
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 墓標の
         * 掃除。期限切れのものを下ろし、上限を超えたら古いもの
         * から下ろす。呼び出し側は stickyKindByKey の
         * synchronized の中から呼ぶこと。
         * v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-1）:
         * 投稿時刻の記録がある墓標は存在ベースで管理するため、
         * TTL では下ろさない（旧カードが残る間、掃除で除外が
         * 切れてしまうのを防ぐ）。上限による押し出しと、対の
         * 記録の同期は従来どおり行う。
         * v3.9.27 再々々々々レビュー修正（subtask 1287、継続P2）:
         * TTL で下ろさない対象は「実行IDの記録がある墓標」へ
         * 置き換えた（実行IDで管理する墓標は、旧カードが残る
         * 間は掃除で除外が切れてはならないため）。対の記録
         * （実行ID）の同期もあわせて行う。
         */
        private fun pruneTerminatedStickyKeys(nowMs: Long) {
            val iterator = terminatedStickyKeys.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (!terminatedCardTaskIds.containsKey(entry.key) &&
                    nowMs - entry.value >= TOMBSTONE_TTL_MS
                ) {
                    iterator.remove()
                }
            }
            while (terminatedStickyKeys.size > MAX_STICKY_KIND_KEYS) {
                val eldest = terminatedStickyKeys.keys.first()
                terminatedStickyKeys.remove(eldest)
                terminatedCardTaskIds.remove(eldest)
            }
            terminatedCardTaskIds.keys
                .retainAll(terminatedStickyKeys.keys)
        }

        /**
         * v3.9.27 レビュー修正（subtask 1264、P2-1）: 定期走査での
         * 1枚のカードの数え方。分類保持は使わず、現行の分類だけを
         * 見る。ただし墓標が立っているキーは、現行の分類が状態系
         * に戻って見えても旧カードとして数えず、通常として返す
         * （明示完了が分類保持より優先される）。墓標の判定と解除
         * はこのキーに限定される（キーごとに呼ばれる前提で、他の
         * キーの墓標は走査では下ろさない）。
         * v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-1）:
         * 呼び出し側は走査中のカードの投稿時刻（postTime）も渡す。
         * 墓標に投稿時刻の記録がある場合は、TTL ではなく投稿時刻
         * の照合で判定する（下の実装部分のコメントを参照）。
         * v3.9.27 再々々々々レビュー修正（subtask 1287、継続P2）:
         * 投稿時刻の照合は廃止し、呼び出し側は走査中のカードの
         * 実行ID（taskId）を渡す。墓標に完了した実行のIDの記録
         * があり、走査中のカードの実行IDも読める場合は、実行ID
         * で判定する（下の実装部分のコメントを参照）。実行IDで
         * 照合できない場合だけ TTL の予備判定へ委ねる。
         */
        private fun scanKindFor(
            key: String?,
            rawKind: Int,
            cardTaskId: String? = null
        ): Int {
            if (key.isNullOrBlank()) return rawKind
            if (!isStickyKind(rawKind)) return rawKind
            synchronized(stickyKindByKey) {
                // v3.9.27 再々々々々レビュー修正（subtask 1287、
                // 継続P2）: 墓標に完了した実行IDの記録があり、
                // 走査中のカードの実行IDも読める場合は、実行ID
                // で判定する。同じ実行ID＝完了した旧カードがまだ
                // 残っている（同一キーの更新で投稿時刻が進んで
                // いても、TTL が切れていても除外を維持）。違う
                // 実行ID＝新しい回（墓標を下ろして受理する）。
                // 削除の観測のあとの再投稿は、削除の時点で墓標
                // が下りているため、この判定以前に受理される。
                val tombTaskId = terminatedCardTaskIds[key]
                if (terminatedStickyKeys.containsKey(key) &&
                    tombTaskId != null && !cardTaskId.isNullOrBlank()
                ) {
                    return if (cardTaskId == tombTaskId) {
                        MascotService.KIND_NORMAL
                    } else {
                        terminatedStickyKeys.remove(key)
                        terminatedCardTaskIds.remove(key)
                        rawKind
                    }
                }
                return if (isTerminatedStickyKey(
                        key,
                        SystemClock.elapsedRealtime()
                    )
                ) {
                    MascotService.KIND_NORMAL
                } else {
                    rawKind
                }
            }
        }

        /** v3.9.27 (subtask 1210): 保持中の分類を参照する。 */
        private fun stickyKindFor(key: String?): Int? {
            if (key.isNullOrBlank()) return null
            synchronized(stickyKindByKey) {
                return stickyKindByKey[key]
            }
        }

        /**
         * v3.9.27 (subtask 1210): 削除時の保持の消費。保持していた
         * 分類を返し、保持からは除く（格下げは削除でのみ起きる）。
         */
        private fun consumeStickyKind(key: String?): Int? {
            if (key.isNullOrBlank()) return null
            synchronized(stickyKindByKey) {
                // v3.9.27 レビュー修正（subtask 1264、P2-1）: 削除を
                // 観測したら墓標も下ろす（キーの寿命が終わったため）
                // v3.9.27 再々々々々レビュー修正（subtask 1287、
                // 継続P2）: この「削除の観測で墓標が下りる」ことが、
                // 削除のあとの再投稿を新しい回として受理する根拠
                // になる（実行IDが同じ再投稿でも、削除を挟めば
                // 受理される）。
                terminatedStickyKeys.remove(key)
                terminatedCardTaskIds.remove(key)
                return stickyKindByKey.remove(key)
            }
        }

        /** v2.4: 機能2で自分が消去した通知キーと消去時刻。再投稿と区別するため時刻付き。 */
        private val selfDismissedKeys = HashMap<String, Long>()

        /**
         * v3.9.19: リスナーが OS に接続されているか（subtask 936）。
         * onListenerConnected／onListenerDisconnected で更新する。
         * MascotService と同一プロセスのため、健全性チェックから
         * そのまま参照できる。
         */
        @Volatile
        var isListenerConnected: Boolean = false
            private set

        /** v3.9.19: 最後に接続が確認できた時刻（診断用。subtask 936）。 */
        @Volatile
        var lastListenerConnectedAtMs: Long = 0L
            private set

        /**
         * v3.9.22 再々レビュー修正（subtask 1084、P2・988）: 接続中の
         * リスナー本体。MascotService の起動時に再走査を促すために
         * 保持する（同一プロセスのため直接参照できる）。
         */
        @Volatile
        private var connectedInstance: SpeechListener? = null

        // v3.9.95 (sub 3446): 常駐の開始時と診断更新時に、接続中の
        // リスナーが数えた他アプリのライブ通知の件数を読む。未接続は
        // 「0件」と区別して null（未確認）を返す。
        internal fun otherLiveUpdateCounts(): LiveChipLogic.Counts? =
            connectedInstance?.liveChipTracker?.counts

        /** 譲り対象の内訳（診断用、本文なし、sub 4045）。 */
        internal fun otherLiveUpdateDetails():
            List<LiveChipLogic.Detail> =
            connectedInstance?.liveChipTracker?.details
                ?: emptyList()

        /**
         * v3.9.22 レビュー4回目修正（subtask 1092、P2・988）:
         * ブラウザ対応必須の復元が未完了かどうか。復元用の通知取得が
         * 一度失敗すると、取得が回復しても復元しないままになっていた
         * （接続時の失敗は定期存在確認へ回るが、その確認は対応必須を
         * 復元しなかった。サービス起動側の再走査も取得失敗時はそのまま
         * 戻っていた）。失敗した復元は未完了として保持し、次に取得
         * できた時点で一度照合する（接続・再走査・定期存在確認の
         * いずれの成功でもよい）。
         */
        @Volatile
        private var browserActionRestorePending: Boolean = false

        /**
         * v3.9.22 再々レビュー修正（subtask 1084、P2・988）:
         * MascotService の起動時に呼ばれる再走査の入口。リスナーが
         * 先に接続していた場合、接続時の復元走査はサービス未起動で
         * すべて落ちていた（notify 系は isRunning で早期リターン
         * する）。サービス側が後から起動したら、こちらから有効な
         * 通知の復元照合を一度走らせることで、リスナー接続と
         * サービス起動のどちらが後でも照合が一度は走るようにする。
         * 未接続なら何もしない（接続時に通常の復元走査が走る）。
         * v3.9.22 レビュー4回目修正（subtask 1092、P2・988）: 取得に
         * 失敗した場合は復元を未完了として保持し、次に取得できた
         * 時点（定期存在確認の成功時）で照合する。
         */
        fun rescanBrowserActionRequests() {
            val instance = connectedInstance ?: return
            try {
                val actives = instance.fetchActiveNotifications()
                if (actives == null) {
                    browserActionRestorePending = true
                    // v3.9.22 レビュー5回目修正（subtask 1097、P2-1・
                    // 988）: 取得失敗時は再試行を必ず予約する。従来は
                    // フラグを立てて戻るだけで、リスナーが接続済みで
                    // 定期存在確認が止まっている状態では、取得が回復
                    // しても復元が走らなかった。定期存在確認の次回
                    // 実行が、取得できた時点で復元を照合してフラグを
                    // 下ろす（aliveRecheckRunnable 側の既存処理）。
                    instance.scheduleAliveRecheck()
                    return
                }
                instance.restoreBrowserActionRequests(actives)
                browserActionRestorePending = false
                // v3.9.95 レビュー修正: 再走査成功時にも追跡を合わせる。
                instance.resyncLiveChipsFromActive()
            } catch (_: Exception) {
            }
        }

        /**
         * v3.9.19: リスナーの健全性チェック（subtask 936、933 の
         * 再調査 §3／§6.1 の是正）。接続済みなら何もしない。
         * 未接続でも通知アクセスが未許可なら、再バインドを要求
         * しても効かないため何もしない（許可は端末側の操作でのみ
         * 変わる。対象パッケージの未設定・相違の扱いも従来どおりで、
         * ここでは一切触らない）。許可済みなのに未接続の場合だけ
         * requestRebind を呼ぶ。MascotService の起動時・開始時と、
         * 前面ポーリングへの相乗り（5分に間引き）から呼ばれる。
         */
        fun ensureListenerConnection(context: Context) {
            if (isListenerConnected) return
            if (!isNotificationAccessGranted(context)) return
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(context, SpeechListener::class.java)
                )
                Log.d("SpeechListener", "ensureListenerConnection: requestRebind")
            } catch (_: Exception) {
            }
        }

        /**
         * 通知アクセス（通知リスナー）の許可状態。MainActivity の
         * hasNotificationAccess と同じ照合（今のコンポーネントが
         * 有効リストにあるか）。
         */
        private fun isNotificationAccessGranted(context: Context): Boolean {
            return try {
                val flat = Settings.Secure.getString(
                    context.contentResolver, "enabled_notification_listeners"
                )
                // v4.0.11 (sub 4017): 旧クラス名の許可が残っていても
                // 今のリスナーは接続しないため、コンポーネント完全一致。
                LiveChipLogic.isListenerComponentEnabled(
                    flat,
                    context.packageName,
                    SpeechListener::class.java.name
                )
            } catch (_: Exception) {
                false
            }
        }

        /**
         * v4.0.11 (sub 4017): 他アプリのライブ通知の追跡を定期的に
         * 合わせ直す入口。投稿イベントの取りこぼしや、リスナー
         * 再接続直後の走査失敗からの自己回復用。未接続なら何も
         * しない（接続時に走査が走る）。
         */
        fun resyncLiveChips() {
            connectedInstance?.resyncLiveChipsFromActive()
        }
    }
}
