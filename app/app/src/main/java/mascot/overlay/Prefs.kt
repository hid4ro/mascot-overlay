package mascot.overlay

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 設定の永続化（SharedPreferences）。
 * v2: サイズに加えて「表示位置（px, gravity TOP|START 基準）」と
 * 「退避中かどうか（hidden）」も保存し、プロセス再起動後も復元できるようにする。
 * v2.2: 本体タップで出す「定型メッセージ」候補リストも保存する。
 * v2.4: 自動送信（アクセシビリティ）/ 顕現中の通知自動消去 / ステータスチップ表示の
 * 3つのトグルを追加する。
 * v2.4.2: ステータスチップ廃止に伴い、そのトグルを削除した（既存端末に残っている
 * 保存値は未使用になるだけで害はない）。
 * v2.5.4〜v2.5.5: 幽霊化の切り分け用に「診断トグル」を追加していたが、
 * v2.6 で原因が確定し単一窓化で解消したため削除した（既存端末に残っている
 * diag_* の保存値は未使用になるだけで害はない）。
 * v3.5.2: 定型メッセージ候補と自動送信トグルを削除した（機能自体の削除に
 * 伴うもの。保存値 quick_messages_json / auto_send_enabled は未使用になる
 * だけで害はない）。ダブルタップのサイズ最小化状態（size_minimized）を追加。
 * v3.5.9: 隅フリック（有効/無効と隅ごとの割り当て動作）を追加した。
 * v3.6.0: 隅フリックを移動式（フリック方向の隅へ移動）へ作り直し、隅ごとの
 * 割り当て動作を廃止した（保存値 corner_flick_action_* は未使用になる
 * だけで害はない）。
 * v3.6.1: 上部滞在時の半透明化（top_fade_enabled）を追加した。
 * v3.7.0: 画面コンテンツ自動回避（screen_avoidance_enabled）を追加した。
 * v3.7.2: 詳細診断ログ（verbose_diag_log_enabled、既定 OFF）を追加した。
 * ON のときだけ、通知分類の診断ログに通知文面の冒頭を含める（仕様書 §55）。
 */
object Prefs {
    // v3.9.63 (sub 2206): 端に隠れた隅と吹き出しの操作方式を保存する。
    private const val KEY_EDGE_PEEK_CORNER = "edge_peek_corner"
    // v3.9.105 (sub 3487): 端隠れ中の上下位置（移動可能範囲内の比率。
    // -1 は未設定で隅の既定位置。回転後も比率で保つ）
    private const val KEY_EDGE_PEEK_Y_RATIO = "edge_peek_y_ratio"
    private const val KEY_BUBBLE_TOUCH_MODE = "bubble_touch_mode"

    internal const val KEY_CORNER_RELEASE_DIAGNOSTIC = "corner_release_diagnostic"
    internal const val KEY_PEEK_LAYOUT_DIAGNOSTIC = "peek_layout_diagnostic"
    // v3.9.78 (sub 3328): 吹き出し単タップで消える報告の切り分け用。
    // 本文は含めず、方式・隠れ状態・省略／展開・判定結果だけ残す。
    internal const val KEY_BUBBLE_TAP_DIAGNOSTIC = "bubble_tap_diagnostic"
    // v3.9.82 (sub 3364): 音声自動再生が実機で流れない報告の切り分け用。
    // 本文・鍵は含めず、ポーリング時刻・検知状態・取得／再生結果だけ残す。
    internal const val KEY_VOICE_DIAGNOSTIC = "voice_autoplay_diagnostic"
    // v3.9.85 (sub 3384): ライブ通知の昇格可否診断（canPostPromoted 等）。
    internal const val KEY_LIVE_NOTIFICATION_DIAGNOSTIC = "live_notification_diagnostic"
    // v3.9.86 (sub 3405): 通知読み上げの送信診断（時刻と結果だけ。本文・鍵なし）。
    internal const val KEY_NOTIFY_VOICE_DIAGNOSTIC = "notify_voice_diagnostic"
    internal const val KEY_DEVICE_TTS_DIAGNOSTIC = "device_tts_diagnostic"
    // v3.9.88 (sub 3415): 吹き出しページ追加元と重複判定の診断（本文なし）。
    internal const val KEY_BUBBLE_PAGE_DIAGNOSTIC = "bubble_page_diagnostic"
    // sub 4060: 前面サービスの位置種別が付いたかの診断。本文なし。
    internal const val KEY_FOREGROUND_LOCATION_DIAGNOSTIC =
        "foreground_location_diagnostic"

    internal fun edgePeekDiagnostic(context: Context, key: String): String? =
        prefs(context).getString(key, null)

    internal fun setEdgePeekDiagnostic(context: Context, key: String, value: String) {
        prefs(context).edit().putString(key, value).apply()
    }

    // sub 5437: ライブ表示の降車駅＋時刻。期限を過ぎたら読む側で捨てる。
    private const val KEY_TRANSIT_STATION = "transit_station"
    private const val KEY_TRANSIT_HOUR = "transit_hour"
    private const val KEY_TRANSIT_MINUTE = "transit_minute"
    private const val KEY_TRANSIT_EXPIRES = "transit_expires_at_ms"

    internal fun setTransitInfo(context: Context, info: TransitChipLogic.TransitInfo) {
        prefs(context).edit()
            .putString(KEY_TRANSIT_STATION, info.station)
            .putInt(KEY_TRANSIT_HOUR, info.hour)
            .putInt(KEY_TRANSIT_MINUTE, info.minute)
            .putLong(KEY_TRANSIT_EXPIRES, info.expiresAtMs)
            .apply()
    }

    internal fun transitInfo(context: Context, nowMs: Long): TransitChipLogic.TransitInfo? {
        val station = prefs(context).getString(KEY_TRANSIT_STATION, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        val expires = prefs(context).getLong(KEY_TRANSIT_EXPIRES, 0L)
        if (!TransitChipLogic.isActive(expires, nowMs)) {
            clearTransitInfo(context)
            return null
        }
        return TransitChipLogic.TransitInfo(
            station,
            prefs(context).getInt(KEY_TRANSIT_HOUR, 0),
            prefs(context).getInt(KEY_TRANSIT_MINUTE, 0),
            expires
        )
    }

    internal fun clearTransitInfo(context: Context) {
        prefs(context).edit()
            .remove(KEY_TRANSIT_STATION).remove(KEY_TRANSIT_HOUR)
            .remove(KEY_TRANSIT_MINUTE).remove(KEY_TRANSIT_EXPIRES)
            .apply()
    }

    internal fun foregroundLocationDiagnostic(context: Context): String? =
        prefs(context).getString(KEY_FOREGROUND_LOCATION_DIAGNOSTIC, null)

    internal fun setForegroundLocationDiagnostic(
        context: Context, value: String?
    ) {
        val editor = prefs(context).edit()
        if (value.isNullOrBlank()) {
            editor.remove(KEY_FOREGROUND_LOCATION_DIAGNOSTIC)
        } else {
            editor.putString(KEY_FOREGROUND_LOCATION_DIAGNOSTIC, value)
        }
        editor.apply()
    }

    // sub 4045: クラッシュ・確認固着の切り分け診断。本文・通知文面・
    // 例外メッセージは含めず、時刻・場所・例外クラス名・遷移だけ残す。
    private const val KEY_VOICE_DECISION_HISTORY = "voice_decision_history"
    private const val KEY_VOICE_LAST_EXCEPTION = "voice_last_exception"
    private const val KEY_LAST_EXIT_DIAGNOSTIC = "last_exit_diagnostic"
    private const val MAX_DECISION_HISTORY = 12

    // sub 4078: 診断の時刻には日付を付ける（古い診断か
    // どうかを後から見分けられるようにする）。
    internal fun diagnosticTimeText(epochMs: Long): String =
        SimpleDateFormat("M/d H:mm:ss", Locale.JAPAN)
            .format(Date(epochMs))

    private fun diagTime(): String =
        diagnosticTimeText(System.currentTimeMillis())

    /** 確認 decision の遷移履歴（本文なし、直近12件）。 */
    internal fun voiceDecisionHistory(context: Context): String? =
        prefs(context).getString(KEY_VOICE_DECISION_HISTORY, null)

    internal fun appendVoiceDecisionHistory(
        context: Context, entry: String
    ) {
        try {
            val lines = (voiceDecisionHistory(context)
                ?.split("\n")?.filter { it.isNotBlank() }
                ?: emptyList()) + "${diagTime()} $entry"
            prefs(context).edit().putString(
                KEY_VOICE_DECISION_HISTORY,
                lines.takeLast(MAX_DECISION_HISTORY).joinToString("\n")
            ).apply()
        } catch (_: Exception) {
        }
    }

    internal fun voiceLastException(context: Context): String? =
        prefs(context).getString(KEY_VOICE_LAST_EXCEPTION, null)

    /** 例外は握り潰さず、クラス名だけ診断へ残す (sub 4045)。 */
    internal fun recordVoiceException(
        context: Context, where: String, throwable: Throwable
    ) {
        try {
            prefs(context).edit().putString(
                KEY_VOICE_LAST_EXCEPTION,
                "${diagTime()} $where: " +
                    throwable.javaClass.simpleName
            ).apply()
        } catch (_: Exception) {
        }
    }

    internal fun lastExitDiagnostic(context: Context): String? =
        prefs(context).getString(KEY_LAST_EXIT_DIAGNOSTIC, null)

    internal fun setLastExitDiagnostic(context: Context, value: String) {
        try {
            prefs(context).edit()
                .putString(KEY_LAST_EXIT_DIAGNOSTIC, value).apply()
        } catch (_: Exception) {
        }
    }

    private var uncaughtHandlerInstalled = false

    /**
     * 未捕捉例外をクラス名＋先頭フレームだけ記録して、本来の
     * ハンドラへ委譲する (sub 4045)。例外メッセージは本文を含み
     * 得るため残さない。
     */
    internal fun installUncaughtExceptionRecorder(context: Context) {
        synchronized(this) {
            if (uncaughtHandlerInstalled) return
            uncaughtHandlerInstalled = true
        }
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                prefs(appContext).edit().putString(
                    KEY_LAST_EXIT_DIAGNOSTIC,
                    "${diagTime()} " + uncaughtDiagnosticText(throwable)
                ).commit()
            } catch (_: Exception) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(
                    android.os.Process.myPid())
            }
        }
    }

    /**
     * 未捕捉例外の診断文 (sub 4051 P1)。先頭フレームに加えて、
     * mascot.overlay で始まる最初のフレームと原因例外クラスを
     * 残す。例外メッセージは本文を含み得るため残さない。
     */
    internal fun uncaughtDiagnosticText(throwable: Throwable): String {
        fun frameText(frame: StackTraceElement?): String =
            if (frame == null) {
                "不明"
            } else {
                "${frame.className}.${frame.methodName}:" +
                    frame.lineNumber
            }
        val chain = generateSequence(throwable) { it.cause }.toList()
        val overlayFrame = chain.asSequence()
            .flatMap { it.stackTrace.asSequence() }
            .firstOrNull { it.className.startsWith("mascot.overlay") }
        val cause = throwable.cause
        return "未捕捉例外 ${throwable.javaClass.simpleName} " +
            "at ${frameText(throwable.stackTrace.firstOrNull())} " +
            "overlay=${frameText(overlayFrame)} " +
            "cause=${cause?.javaClass?.simpleName ?: "なし"}"
    }

    internal fun registerDiagnosticListener(
        context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) = prefs(context).registerOnSharedPreferenceChangeListener(listener)

    internal fun unregisterDiagnosticListener(
        context: Context, listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) = prefs(context).unregisterOnSharedPreferenceChangeListener(listener)

    enum class BubbleTouchMode { C, A, B }

    fun edgePeekCorner(context: Context): Int =
        prefs(context).getInt(KEY_EDGE_PEEK_CORNER, -1)

    fun setEdgePeekCorner(context: Context, corner: Int) {
        prefs(context).edit().putInt(KEY_EDGE_PEEK_CORNER, corner).apply()
    }

    fun edgePeekYRatio(context: Context): Float =
        prefs(context).getFloat(KEY_EDGE_PEEK_Y_RATIO, -1f)

    fun setEdgePeekYRatio(context: Context, ratio: Float) {
        prefs(context).edit().putFloat(KEY_EDGE_PEEK_Y_RATIO, ratio.coerceIn(0f, 1f)).apply()
    }

    fun clearEdgePeekYRatio(context: Context) {
        prefs(context).edit().remove(KEY_EDGE_PEEK_Y_RATIO).apply()
    }

    fun bubbleTouchMode(context: Context): BubbleTouchMode {
        val saved = prefs(context).getString(KEY_BUBBLE_TOUCH_MODE, null)
        return BubbleTouchMode.values().firstOrNull { it.name == saved } ?: BubbleTouchMode.C
    }

    fun setBubbleTouchMode(context: Context, mode: BubbleTouchMode) {
        prefs(context).edit().putString(KEY_BUBBLE_TOUCH_MODE, mode.name).apply()
    }

    private const val FILE = "settings"
    private const val KEY_TARGET_PACKAGE = "target_package"
    private const val KEY_TARGET_APP_LABEL = "target_app_label"
    private const val KEY_MASCOT_SIZE_DP = "mascot_size_dp"
    private const val KEY_POS_X = "pos_x_px"
    private const val KEY_POS_Y = "pos_y_px"
    private const val KEY_HIDDEN = "mascot_hidden"
    private const val KEY_RESIDENT_ENABLED = "resident_enabled"
    private const val KEY_AUTO_DISMISS_ENABLED = "auto_dismiss_enabled"
    private const val KEY_SIZE_MINIMIZED = "size_minimized"
    private const val KEY_HOME_CORNER = "home_corner"
    private const val KEY_CORNER_ID = "corner_id"
    private const val KEY_CORNER_FLICK_ENABLED = "corner_flick_enabled"
    private const val KEY_TOP_FADE_ENABLED = "top_fade_enabled"
    private const val KEY_SCREEN_AVOIDANCE_ENABLED = "screen_avoidance_enabled"
    private const val KEY_OPERATION_TOAST_ENABLED = "operation_toast_enabled"
    private const val KEY_VERBOSE_DIAG_LOG_ENABLED = "verbose_diag_log_enabled"
    /** v3.9.6: 既読化したブラウザ完了タスクのキー（subtask 666）。 */
    private const val KEY_READ_BROWSER_TASKS = "read_browser_task_ids"
    private const val MAX_READ_BROWSER_TASKS = 256
    /** v3.9.15: 未読メッセージの件数（subtask 843）。 */
    private const val KEY_UNREAD_MESSAGE_COUNT = "unread_message_count"
    /** sub 5392: うたた寝グロー用に最後に通知が来た壁時計時刻（ms）。 */
    private const val KEY_LAST_NOTIFICATION_AT_MS = "last_notification_at_ms"
    /** v3.9.80: イヤホン接続時の音声自動再生（sub 3352）。既定 ON。 */
    private const val KEY_VOICE_AUTOPLAY_ENABLED = "voice_autoplay_enabled"
    /** v3.9.85: イヤホン接続中だけ再生するか（sub 3384）。既定 OFF＝スピーカーでも再生。 */
    private const val KEY_VOICE_EARPHONES_ONLY = "voice_earphones_only"
    /** sub 4845: 本人が好きな時に声を一時停止しているか。既定 OFF。 */
    private const val KEY_VOICE_MANUAL_PAUSED = "voice_manual_paused"
    /** sub 5136: 一時停止を始めた時刻。再起動・画面スリープを
     *  またいでも止めていた長さが分かるよう永続化する。 */
    private const val KEY_VOICE_MANUAL_PAUSED_AT_MS =
        "voice_manual_paused_at_ms"
    /** sub 5136: 直近の一時停止の長さ（不明は -1）。設定画面が
     *  先に保存してからサービスへ通知する経路でも、再開時に
     *  確認が要るかを判定できるよう残す。 */
    private const val KEY_VOICE_MANUAL_PAUSE_LAST_DURATION_MS =
        "voice_manual_pause_last_duration_ms"
    private const val KEY_SUMMARY_TIMEOUT_GRACE =
        "summary_timeout_grace"
    /** v3.9.86: スマホ通知を煽りコメント付きで読み上げるか（sub 3405）。既定 ON。音声自動再生がオフの間は送らない。 */
    private const val KEY_NOTIFY_VOICE_ENABLED = "notify_voice_enabled"
    private const val KEY_DEVICE_TTS_ENABLED = "device_tts_enabled"
    /** v3.9.109: 声の再生音量（%、sub 3522）。既定80。 */
    private const val KEY_VOICE_VOLUME_PERCENT = "voice_volume_percent"
    /** sub 5247: 動画・ポッドキャスト推測時は声の間だけ相手を
     *  一時停止する。既定 ON。オフなら従来どおり全てダッキング。 */
    private const val KEY_PAUSE_VIDEO_PODCAST = "pause_video_podcast"
    /** sub 5394: 再接続時に中継が自動作成した復帰要約を、確認なしで
     *  そのまま流すか。既定 ON（v4.0.31 までの挙動）。OFF の間は
     *  自動採用せず、既存のキュー確認（流す／要約／キュー削除、
     *  無回答は保留）で選んでもらう。 */
    private const val KEY_RECONNECT_SUMMARY_AUTO_PLAY =
        "reconnect_summary_auto_play"
    /** sub 5394: OFF の間に確認待ち・保留へ回した復帰要約の
     *  リクエストID。確認で「要約」を選んだ時にこの既存依頼を
     *  採用するために、再起動をまたいで保持する。採用・流す・
     *  キュー削除・墓標化で消える。保留（無回答含む）では残す。 */
    private const val KEY_PENDING_GATE_SUMMARY_REQUEST_ID =
        "pending_gate_summary_request_id"
    /** sub 5452: 前の要約の後続（trailing）らしいため gate
     *  summary として採用しなかった依頼ID。通常クリップへ
     *  変換される分はそのまま流れ、本物の要約だった場合は
     *  パート到着時の孤児採用／確認で救済する。墓標とは別で、
     *  再起動をまたいでも GET 同期で採用し直さないよう残す。 */
    private const val KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID =
        "gate_summary_trailing_suspect_id"
    /** v4.0.40: trailing 疑いは複数件持つ。1件だけだと疑いが
     *  2連続した時に先の疑いが上書きされ、GET 同期で採用し直
     *  されて要約排他が立ち通常クリップまで止まり得た。旧単一
     *  キーは読み取り時に合流させる。 */
    private const val KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS =
        "gate_summary_trailing_suspect_ids"
    /** v4.0.40: status=done を初めて確認した時刻と対象
     *  リクエストID。確定パート数が来ない旧中継での60秒猶予
     *  （保険）の起点で、再起動をまたいでも残す。別の要約の
     *  起点を流用しないようIDと一体で持つ。v4.0.41 でも
     *  確定数不明時の保険として使うため残す。 */
    private const val KEY_SUMMARY_DONE_FIRST_SEEN_REQUEST_ID =
        "summary_done_first_seen_request_id"
    private const val KEY_SUMMARY_DONE_FIRST_SEEN_AT_MS =
        "summary_done_first_seen_at_ms"
    /** v4.0.42: 一度観測した確定パート数（final_part_count）と
     *  対象リクエストID。主で確定数を見た後に再起動し、予備が
     *  null を返しても確定数を忘れて60秒猶予へ落ちないよう
     *  IDと一体で永続化する。null 観測では消さず、次の要約
     *  開始（setSummaryRequest）でだけ消す。 */
    private const val KEY_SUMMARY_FINAL_PART_COUNT_REQUEST_ID =
        "summary_final_part_count_request_id"
    private const val KEY_SUMMARY_FINAL_PART_COUNT =
        "summary_final_part_count"
    /** sub 5452: 直近の要約が完了（再生完了／要約を終わる）した
     *  時刻。完了直後に現れた未処理依頼を trailing 連鎖分と
     *  みなす文脈判定に使う。 */
    private const val KEY_LAST_SUMMARY_COMPLETED_AT_MS =
        "last_summary_completed_at_ms"
    /** v3.9.80: 再生完了した音声クリップID（ack失敗時の二重再生防止）。 */
    private const val KEY_VOICE_PLAYED_IDS = "voice_played_clip_ids"
    // sub3770: 本予備の境界で同じIDが両方に残り得るため200件。
    private const val MAX_VOICE_PLAYED_IDS = 500
    /** v3.9.85: イヤホン切断で止め、次にイヤホンがつながるまで待つクリップID群（sub 3384）。 */
    private const val KEY_VOICE_EARPHONE_HOLD_CLIP_ID = "voice_earphone_hold_clip_id"
    /** v3.9.92: WF-1000XM5初接続時の挨拶（sub 3434）。既定 ON。 */
    private const val KEY_EARPHONE_START_ENABLED = "earphone_start_enabled"
    /** v3.9.115: イヤホン挨拶の対象機器（複数選択、sub 3616）。
     *  キーが無い間は未設定＝従来の WF-1000XM5 既定。空集合は対象なし。 */
    private const val KEY_EARPHONE_START_DEVICES = "earphone_start_devices"
    /** v3.9.108: 接続検知から挨拶再生までのラグ秒数（sub 3518）。既定12秒。 */
    private const val KEY_EARPHONE_START_DELAY_SEC = "earphone_start_delay_sec"
    private const val KEY_EARPHONE_START_COMPLETED_DATE = "earphone_start_completed_date"
    private const val KEY_EARPHONE_START_PENDING_DATE = "earphone_start_pending_date"
    private const val KEY_EARPHONE_START_CONNECTED_AT_MS = "earphone_start_connected_at_ms"
    private const val KEY_EARPHONE_START_EVENT_SENT_DATE = "earphone_start_event_sent_date"
    /** v3.9.93: 挨拶再生の試行記録（繰り返し防止、sub 3434）。 */
    private const val KEY_EARPHONE_START_ATTEMPT_DATE = "earphone_start_attempt_date"
    private const val KEY_EARPHONE_START_ATTEMPT_COUNT = "earphone_start_attempt_count"
    private const val KEY_EARPHONE_START_ATTEMPT_AT_MS = "earphone_start_attempt_at_ms"
    private const val KEY_EARPHONE_START_PLAYED_EVENT_SENT_DATE =
        "earphone_start_played_event_sent_date"
    private const val KEY_EARPHONE_QUEUE_PROMPT_DATE = "earphone_queue_prompt_date"
    private const val KEY_EARPHONE_QUEUE_PROMPT_COUNT = "earphone_queue_prompt_count"
    private const val KEY_EARPHONE_QUEUE_PROMPT_STARTED_AT_MS =
        "earphone_queue_prompt_started_at_ms"
    private const val KEY_EARPHONE_QUEUE_HELD_IDS = "earphone_queue_held_ids"
    private const val KEY_EARPHONE_QUEUE_DECISION_DATE = "earphone_queue_decision_date"
    private const val KEY_EARPHONE_QUEUE_DECISION = "earphone_queue_decision"
    private const val KEY_EARPHONE_QUEUE_PROMPT_PLAYED_DATE =
        "earphone_queue_prompt_played_date"
    /** v3.9.94: 挨拶時以外にも出す溜まった音声の確認セッション（sub 3434）。 */
    private const val KEY_QUEUE_PROMPT_SESSION_ID = "queue_prompt_session_id"
    private const val KEY_QUEUE_PROMPT_TRIGGER = "queue_prompt_trigger"
    private const val KEY_QUEUE_PROMPT_PLAYED_KEY = "queue_prompt_played_key"
    private const val KEY_QUEUE_PROMPT_SHOWN_SESSION_ID =
        "queue_prompt_shown_session_id"
    private const val KEY_QUEUE_PROMPT_LAST_ANSWER_AT_MS =
        "queue_prompt_last_answer_at_ms"
    private const val KEY_QUEUE_APPROVED_IDS = "queue_approved_ids"
    // sub 4051 (くろこ先生 #2164 P0-1/P0-2): 確認の予約は
    // 「確認の借り」として永続化し、聞こえる期間の開始時刻も残す。
    private const val KEY_PENDING_QUEUE_TRIGGER_DEBT =
        "pending_queue_trigger_debt"
    private const val KEY_AUDIBLE_PERIOD_STARTED_AT_MS =
        "audible_period_started_at_ms"
    // sub 5260: 確認対象にする溜まりの窓の下限（聞こえな
    // かった期間の開始）。これ以前の再生待ち新着は確認対象外。
    private const val KEY_BACKLOG_WINDOW_START_MS =
        "backlog_window_start_ms"
    /** v3.9.116: 要約ブリーフィングの進行状態（sub 3652）。
     *  decision="summary" の間、原文 heldIds はそのまま保持し、
     *  リクエストID・開始時刻・送信未了・再生済みパートを残す。
     *  再生済みパートは ack で一覧から消えるため、完了判定用に
     *  ここへ記録する。 */
    private const val KEY_SUMMARY_REQUEST_ID = "summary_request_id"
    private const val KEY_SUMMARY_SESSION_ID = "summary_session_id"
    private const val KEY_SUMMARY_STARTED_AT_MS = "summary_started_at_ms"
    private const val KEY_SUMMARY_PENDING_SEND = "summary_pending_send"
    private const val KEY_SUMMARY_PLAYED_PART = "summary_played_part"
    // v4.0.65: いま流している要約パート番号 (0=再生中でない)。
    private const val KEY_SUMMARY_CURRENT_PART =
        "summary_current_part"
    private const val KEY_SUMMARY_TOTAL = "summary_total"
    // sub 5394: 要約作成の進捗（生成済みパート数）。総数は
    // KEY_SUMMARY_TOTAL、再生済みは KEY_SUMMARY_PLAYED_PART を
    // 共用し、対象リクエストIDと一体で持つ（別の要約の進捗を
    // 出さないため）。常駐（ライブ）通知はクリップ一覧を持たない
    // ので、再生ループがここへ記録した値を読む。
    private const val KEY_SUMMARY_PROGRESS_REQUEST_ID =
        "summary_progress_request_id"
    private const val KEY_SUMMARY_PROGRESS_GENERATED =
        "summary_progress_generated"
    // 中止・完了した要約の墓標。遅着パートを復活させない (sub 3663)。
    private const val KEY_SUMMARY_TOMBSTONE_ID = "summary_tombstone_id"
    // 墓標は直近複数件持つ (sub 4031)。1件だけだと次の要約の
    // 墓標で上書きされ、前の遅着パートが採用され得た。
    private const val KEY_SUMMARY_TOMBSTONE_IDS = "summary_tombstone_ids"
    // 仮墓標 (v4.0.42): 確定数不明・空一覧・60秒猶予だけの
    // 完了。1番パート遅着を一度だけ救済するため、通常墓標と
    // 別に持つ。救済・中止・辞退で外れ、通常墓標に戻る。
    private const val KEY_SUMMARY_PROVISIONAL_TOMBSTONE_IDS =
        "summary_provisional_tombstone_ids"
    // 要約終了直後の保留放出ゲート (sub 4031)。予算は主・予備
    // 両 pass で共有するため Prefs に置く。
    private const val KEY_SUMMARY_RELEASE_WATERMARK_MS =
        "summary_release_watermark_ms"
    private const val KEY_SUMMARY_RELEASE_BUDGET_CLIPS =
        "summary_release_budget_clips"
    private const val KEY_SUMMARY_RELEASE_BUDGET_MS =
        "summary_release_budget_ms"
    private const val KEY_SUMMARY_RELEASE_UNTIL_MS =
        "summary_release_until_ms"
    private const val KEY_SUMMARY_RELEASE_JOIN_HELD =
        "summary_release_join_held"
    // sub 5260: 新着枠の起点・到着上限・残予算。
    private const val KEY_SUMMARY_RELEASE_FRESH_AFTER_MS =
        "summary_release_fresh_after_ms"
    private const val KEY_SUMMARY_RELEASE_CUTOFF_MS =
        "summary_release_cutoff_ms"
    private const val KEY_SUMMARY_RELEASE_FRESH_BUDGET_CLIPS =
        "summary_release_fresh_budget_clips"
    private const val KEY_SUMMARY_RELEASE_FRESH_BUDGET_MS =
        "summary_release_fresh_budget_ms"
    // 予備側で確認回しになった分の、所有者による確認開始待ち。
    private const val KEY_SUMMARY_RELEASE_PROMPT_PENDING =
        "summary_release_prompt_pending"
    // 要約の進捗ハートビート（パート再生・未再生パート観測の
    // 時刻）。生成停滞の早期解除に使う (sub 4020 レビュー P2-2)。
    private const val KEY_SUMMARY_LAST_PROGRESS_AT_MS =
        "summary_last_progress_at_ms"
    // 要約中に後回しにした挨拶の、挨拶後確認を抑制する日付
    // (sub 4020 レビュー P1)。要約完了時に付ける。
    private const val KEY_SUMMARY_SUPPRESS_GREETING_PROMPT_DATE =
        "summary_suppress_greeting_prompt_date"

    /** v4.0.0: ドライブモード段1（sub 3679）。既定は手動のみ・ふつう。 */
    private const val KEY_TALK_INTERVAL_DRIVE_SEC =
        "talk_interval_drive_sec"
    private const val KEY_TALK_INTERVAL_WALK_SEC =
        "talk_interval_walk_sec"
    private const val KEY_TALK_INTERVAL_EVERYDAY_OUTING_SEC =
        "talk_interval_everyday_outing_sec"
    private const val KEY_TALK_INTERVAL_EVERYDAY_HOME_SEC =
        "talk_interval_everyday_home_sec"
    // 文量設定（talk_lengths、2027-01-02）。キーが無い＝
    // おまかせ（モード既定）。travel はドライブへの上乗せ分。
    private const val KEY_TALK_LENGTH_DRIVE = "talk_length_drive"
    private const val KEY_TALK_LENGTH_TRAVEL = "talk_length_travel"
    private const val KEY_TALK_LENGTH_WALK = "talk_length_walk"
    private const val KEY_TALK_LENGTH_EVERYDAY_OUTING =
        "talk_length_everyday_outing"
    private const val KEY_TALK_LENGTH_EVERYDAY_HOME =
        "talk_length_everyday_home"
    // 統一おしゃべり設定（2027-01-02）。間隔・文量は全モード
    // 共通の1つ、talk_enabled は寝る時間用のおしゃべり全体オフ。
    private const val KEY_TALK_ENABLED = "talk_enabled"
    // 旅行モード（ドライブへの上乗せ）のオンオフ。既定オン。
    private const val KEY_TRAVEL_ENABLED = "travel_enabled"
    private const val KEY_TALK_INTERVAL_SEC = "talk_interval_sec"
    private const val KEY_TALK_LENGTH = "talk_length"
    private const val KEY_DRIVE_PRESET = "drive_preset"
    private const val KEY_DRIVE_MORE = "drive_more"
    private const val KEY_DRIVE_AUTO_START = "drive_auto_start"
    private const val KEY_DRIVE_AUTO_SUPPRESSED = "drive_auto_suppressed_until_reconnect"
    private const val KEY_DRIVE_ACTIVE = "drive_active"
    private const val KEY_DRIVE_OUTING_ID = "drive_outing_id"
    private const val KEY_DRIVE_STARTED_AT_MS = "drive_started_at_ms"
    private const val KEY_DRIVE_CONFIRMED = "drive_confirmed"
    private const val KEY_DRIVE_ORIGIN = "drive_origin"
    private const val KEY_DRIVE_DISCONNECTED_SINCE_MS =
        "drive_disconnected_since_ms"
    private const val KEY_DRIVE_LAST_ENDED_MS = "drive_last_ended_ms"
    private const val KEY_DRIVE_SPEECH_HISTORY = "drive_speech_history"
    private const val KEY_DRIVE_QUIET_UNTIL_MS = "drive_quiet_until_ms"

    /** v3.5: 表示コーナー（ホームコーナー）の値。初回配置と「位置を戻す」の行き先。 */
    const val CORNER_BOTTOM_RIGHT = 0
    const val CORNER_BOTTOM_LEFT = 1
    const val CORNER_TOP_RIGHT = 2
    const val CORNER_TOP_LEFT = 3

    const val DEFAULT_SIZE_DP = 180

    /**
     * v2.3: 下限を 100dp → 64dp に引き下げ（本人の希望で「もっと小さく」）。
     * この値はマスコット表示幅（透過余白込み）。キャラ不透明部の実表示幅は約88%で、
     * 下限64dp のとき実表示は幅約57dp（概ね60dp級）になる。対応表は仕様書 12.3 参照。
     */
    const val MIN_SIZE_DP = 64
    const val MAX_SIZE_DP = 180

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun targetPackage(context: Context): String? =
        prefs(context).getString(KEY_TARGET_PACKAGE, null)?.takeIf { it.isNotBlank() }

    fun targetAppLabel(context: Context): String? =
        prefs(context).getString(KEY_TARGET_APP_LABEL, null)?.takeIf { it.isNotBlank() }

    fun setTargetPackage(context: Context, pkg: String, label: String) {
        prefs(context).edit()
            .putString(KEY_TARGET_PACKAGE, pkg)
            .putString(KEY_TARGET_APP_LABEL, label)
            .apply()
    }

    fun isOperationToastEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_OPERATION_TOAST_ENABLED, true)

    fun setOperationToastEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OPERATION_TOAST_ENABLED, enabled).apply()
    }

    fun mascotSizeDp(context: Context): Int =
        prefs(context).getInt(KEY_MASCOT_SIZE_DP, DEFAULT_SIZE_DP)
            .coerceIn(MIN_SIZE_DP, MAX_SIZE_DP)

    fun setMascotSizeDp(context: Context, dp: Int) {
        // v3.5.2: 通常サイズを明示的に設定したら最小化は解除する
        // （ピンチ確定と設定スライダーの両方がここを通る）。
        prefs(context).edit()
            .putInt(KEY_MASCOT_SIZE_DP, dp.coerceIn(MIN_SIZE_DP, MAX_SIZE_DP))
            .putBoolean(KEY_SIZE_MINIMIZED, false)
            .apply()
    }

    /**
     * v3.5.2: ダブルタップによるサイズ最小化の状態。最小化中は表示サイズが
     * MIN_SIZE_DP になり、通常サイズ（mascot_size_dp）は保持されたままに
     * なる。もう一度ダブルタップすると通常サイズへ戻る。
     */
    fun isSizeMinimized(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SIZE_MINIMIZED, false)

    fun setSizeMinimized(context: Context, minimized: Boolean) {
        prefs(context).edit().putBoolean(KEY_SIZE_MINIMIZED, minimized).apply()
    }

    /** v3.5.2: 実際に表示するサイズ（最小化中は MIN_SIZE_DP）。 */
    fun effectiveSizeDp(context: Context): Int =
        if (isSizeMinimized(context)) MIN_SIZE_DP else mascotSizeDp(context)

    /** 保存済み位置X(px)。未保存なら -1。 */
    fun posX(context: Context): Int = prefs(context).getInt(KEY_POS_X, -1)

    /** 保存済み位置Y(px)。未保存なら -1。 */
    fun posY(context: Context): Int = prefs(context).getInt(KEY_POS_Y, -1)

    /** 退避中（オーバーレイ非表示・呼び戻し通知表示中）かどうか。 */
    fun isHidden(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDDEN, false)

    fun setHidden(context: Context, hidden: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDDEN, hidden).apply()
    }

    /**
     * ユーザーが常駐を有効にしたかどうか。
     * START_STICKY でプロセスが再作成されたときに「勝手に復活してよいか」の判定に使う。
     * ユーザーが明示停止した場合は false になり、自動復活しない。
     */
    fun isResidentEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RESIDENT_ENABLED, false)

    fun setResidentEnabled(context: Context, enabled: Boolean) {
        val editor = prefs(context).edit()
            .putBoolean(KEY_RESIDENT_ENABLED, enabled)
        if (!enabled) {
            // sub 4078: 常駐を止めたら「位置つき／位置なしで
            // 常駐中」の診断を消す。止めた後も古い診断表示が
            // 設定画面・ドライブ画面に残って、今も常駐して
            // いるように見えるのを防ぐ。
            editor.remove(KEY_FOREGROUND_LOCATION_DIAGNOSTIC)
        }
        editor.apply()
    }

    /**
     * v2.4 機能2: 顕現中に届いた対象アプリ通知を、吹き出し表示後に通知欄から消す。
     * 初期値は ON（本人の選択）。退避中・抑制中はこの設定に関わらず消さない。
     */
    fun isAutoDismissEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_DISMISS_ENABLED, true)

    fun setAutoDismissEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_DISMISS_ENABLED, enabled).apply()
    }

    /**
     * v3.5: 表示コーナー（ホームコーナー）。マスコットの既定位置の隅で、
     * 初回配置と設定画面の「位置を戻す」が従う。既定は右下（従来どおり）。
     * ドラッグで動かした位置は従来どおり別途保存され、この値では上書きしない。
     */
    fun homeCorner(context: Context): Int =
        prefs(context).getInt(KEY_HOME_CORNER, CORNER_BOTTOM_RIGHT)
            .takeIf { it in CORNER_BOTTOM_RIGHT..CORNER_TOP_LEFT } ?: CORNER_BOTTOM_RIGHT

    fun setHomeCorner(context: Context, corner: Int) {
        prefs(context).edit()
            .putInt(KEY_HOME_CORNER, corner.coerceIn(CORNER_BOTTOM_RIGHT, CORNER_TOP_LEFT))
            .apply()
    }

    /**
     * v3.9.0: 四隅配置（仕様書 §64）での現在の隅ID。値域はホームコーナーと
     * 同じ CORNER_* 定数（0=右下 / 1=左下 / 2=右上 / 3=左上）。
     * 保存するのは隅IDだけで、実座標は画面サイズ・本体サイズ・キーボード
     * 状態から毎回計算する（Codex先生の設計回答どおり）。未保存は -1 で、
     * 初回は旧保存座標（pos_x_px / pos_y_px）から最寄りの隅へ変換する。
     */
    fun cornerId(context: Context): Int =
        prefs(context).getInt(KEY_CORNER_ID, -1)
            .takeIf { it in CORNER_BOTTOM_RIGHT..CORNER_TOP_LEFT } ?: -1

    fun setCornerId(context: Context, corner: Int) {
        prefs(context).edit()
            .putInt(KEY_CORNER_ID, corner.coerceIn(CORNER_BOTTOM_RIGHT, CORNER_TOP_LEFT))
            .remove(KEY_POS_X)
            .remove(KEY_POS_Y)
            .apply()
    }

    /** ホームコーナーの表示名（設定画面用）。 */
    fun homeCornerLabel(corner: Int): String = when (corner) {
        CORNER_BOTTOM_LEFT -> "左下"
        CORNER_TOP_RIGHT -> "右上"
        CORNER_TOP_LEFT -> "左上"
        else -> "右下"
    }

    /**
     * v3.5.9: 隅フリックの有効/無効。初期値は有効。無効の間はドラッグ終了時の
     * 隅フリック判定そのものを行わない。
     */
    fun isCornerFlickEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CORNER_FLICK_ENABLED, true)

    fun setCornerFlickEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CORNER_FLICK_ENABLED, enabled).apply()
    }

    /**
     * v3.6.1: 上部滞在時の半透明化の有効/無効。有効な間、マスコットが
     * 画面上部にアイドル状態で滞在していると本体が半透明になり、下の
     * ウィジェットや文字が読めるようになる（仕様書 §45）。
     * v3.6.2: 初期値を無効（OFF）へ変更した（本人の決定。半透明化は
     * 「マスコットが文字に被る」という誤読ベースの対策だったため）。
     * 既存インストールの保存済み設定値は移行しない（デフォルト変更のみ
     * で、保存値がある端末では従来どおり保存値が使われる）。
     */
    fun isTopFadeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TOP_FADE_ENABLED, false)

    fun setTopFadeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_TOP_FADE_ENABLED, enabled).apply()
    }

    /**
     * v3.7.0: 画面コンテンツ自動回避の有効/無効（仕様書 §53）。
     * 初期値は無効（OFF）。ON のときだけ ScreenAvoidanceService が
     * 他アプリの操作要素の矩形を検出し、小窓（吹き出し・ステータス）が
     * それらを避けて配置される。本体は動かさない。実際に効くには、
     * これとは別にユーザーが Android のユーザー補助設定でサービスを
     * 有効化する必要がある。OFF の間は v3.6.8 の挙動と完全に同じ。
     */
    fun isScreenAvoidanceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SCREEN_AVOIDANCE_ENABLED, false)

    fun setScreenAvoidanceEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SCREEN_AVOIDANCE_ENABLED, enabled).apply()
    }

    /**
     * v3.7.2: 詳細診断ログの有効/無効（仕様書 §55）。既定は OFF。
     * OFF の間、通知分類の診断ログ（SpeechListener）には分類結果・
     * ガード理由・タイトル／本文の文字数などのメタデータだけを残し、
     * 通知文面そのものは記録しない。実機での分類切り分け調査のために
     * 本人が明示的に ON にした場合だけ、文面の冒頭もログに含める。
     */
    fun isVerboseDiagLogEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VERBOSE_DIAG_LOG_ENABLED, false)

    fun setVerboseDiagLogEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VERBOSE_DIAG_LOG_ENABLED, enabled).apply()
    }

    // v3.6.0: 隅ごとの割り当て動作（cornerFlickAction 等）は移動式への
    // 作り直しに伴い削除した（上記ヘッダー参照）。

    // v2.6: 診断トグルのアクセサは削除した（上記ヘッダー参照）。

    // ---------- v3.9.6: ブラウザ完了の既読化（subtask 666） ----------
    // 既読にしたタスクキーを順序付きで永続化する（上限256件、古い順に破棄）。
    // 区切りは制御文字 U+001F（キー自体には現れない）。

    private fun readBrowserTaskIdList(context: Context): MutableList<String> {
        val raw = prefs(context).getString(KEY_READ_BROWSER_TASKS, null)
            ?: return mutableListOf()
        return raw.split('\u001F').filter { it.isNotEmpty() }.toMutableList()
    }

    fun readBrowserTaskIds(context: Context): Set<String> =
        readBrowserTaskIdList(context).toSet()

    fun addReadBrowserTaskIds(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val list = readBrowserTaskIdList(context)
        for (id in ids) {
            list.remove(id)
            list.add(id)
        }
        while (list.size > MAX_READ_BROWSER_TASKS) list.removeAt(0)
        prefs(context).edit()
            .putString(KEY_READ_BROWSER_TASKS, list.joinToString("\u001F"))
            .apply()
    }

    /** タスクが再び実行中になったら既読を取り消す（次の完了を再表示するため）。 */
    fun forgetReadBrowserTaskId(context: Context, id: String) {
        val list = readBrowserTaskIdList(context)
        if (list.remove(id)) {
            prefs(context).edit()
                .putString(KEY_READ_BROWSER_TASKS, list.joinToString("\u001F"))
                .apply()
        }
    }

    // ---------- v3.9.15: 未読メッセージの件数（subtask 843） ----------
    /** チャットを開くまで残る未読件数。プロセス再作成後も復元する。 */
    fun unreadMessageCount(context: Context): Int =
        prefs(context).getInt(KEY_UNREAD_MESSAGE_COUNT, 0).coerceAtLeast(0)

    fun setUnreadMessageCount(context: Context, count: Int) {
        prefs(context).edit()
            .putInt(KEY_UNREAD_MESSAGE_COUNT, count.coerceAtLeast(0))
            .apply()
    }

    // ---------- sub 5392: うたた寝グロー（最後の通知時刻） ----------

    /**
     * 最後に通知が来た壁時計時刻（ms）。未記録なら 0。
     * プロセス再作成をまたいでも「約2時間通知が来ていない」状態を
     * 引き継げるよう永続化する。0 の時は呼び出し側が通常の明るさ
     * として扱う（初回起動直後にいきなり暗くしない）。
     */
    fun lastNotificationAtMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_NOTIFICATION_AT_MS, 0L)

    fun setLastNotificationAtMs(context: Context, atMs: Long) {
        prefs(context).edit()
            .putLong(KEY_LAST_NOTIFICATION_AT_MS, atMs.coerceAtLeast(0L))
            .apply()
    }

    // ---------- v3.9.80: イヤホンで音声自動再生（sub 3352） ----------

    /**
     * イヤホン接続中に音声クリップを自動再生するか。既定は ON
     * （本人の依頼で入れた機能のため）。OFF の間は取得も再生もしない。
     * バイクインカム DT01 でも鳴らす（v3.9.81 sub 3358）。
     */
    fun isVoiceAutoplayEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOICE_AUTOPLAY_ENABLED, true)

    fun setVoiceAutoplayEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE_AUTOPLAY_ENABLED, enabled).apply()
    }

    /**
     * v3.9.85 (sub 3384): 声の3状態のうち「イヤホンだけ」かどうか。
     * voice_autoplay_enabled との組み合わせで
     * スピーカー（ON・OFF）／イヤホンだけ（ON・ON）／オフ（OFF・任意）を表す。
     * 既定は OFF（イヤホンなしでもスピーカー再生、本人の回答済み）。
     */
    fun isVoiceEarphonesOnly(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOICE_EARPHONES_ONLY, false)

    fun setVoiceEarphonesOnly(context: Context, earphonesOnly: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOICE_EARPHONES_ONLY, earphonesOnly).apply()
    }

    /**
     * sub 4845: 本人の一時停止（ポッドキャスト等の間止めておく）。
     * 声3状態とは別に持ち、再開したら元の状態のまま戻る。
     * プロセス再起動後も一時停止のままにする（勝手に鳴り出さない）。
     */
    fun isVoiceManualPaused(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOICE_MANUAL_PAUSED, false)

    fun voiceManualPausedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_VOICE_MANUAL_PAUSED_AT_MS, 0L)

    fun voiceManualPauseLastDurationMs(context: Context): Long =
        prefs(context).getLong(
            KEY_VOICE_MANUAL_PAUSE_LAST_DURATION_MS, 0L)

    /** sub 5136: 再開判定に使った直近の長さは消費する。
     *  同じ再開通知が重なって届いても確認を立て直さない。 */
    fun clearVoiceManualPauseLastDuration(context: Context) {
        prefs(context).edit()
            .putLong(KEY_VOICE_MANUAL_PAUSE_LAST_DURATION_MS, 0L)
            .apply()
    }

    fun setVoiceManualPaused(
        context: Context, paused: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val p = prefs(context)
        val wasPaused = p.getBoolean(KEY_VOICE_MANUAL_PAUSED, false)
        val pausedAtMs = p.getLong(KEY_VOICE_MANUAL_PAUSED_AT_MS, 0L)
        val editor = p.edit().putBoolean(KEY_VOICE_MANUAL_PAUSED, paused)
        if (paused) {
            // 既に止めている間は開始時刻を上書きしない。旧版から
            // 引き継いだ開始時刻不明の一時停止は、ここで初めて
            // 時刻を付け直すと長さが短く見えるため付けない
            // （再開時は不明＝長かった扱いで確認へ回す）。
            if (!wasPaused) {
                editor.putLong(KEY_VOICE_MANUAL_PAUSED_AT_MS, nowMs)
            }
        } else if (wasPaused) {
            val durationMs = if (pausedAtMs > 0L) {
                (nowMs - pausedAtMs).coerceAtLeast(0L)
            } else {
                -1L
            }
            editor.putLong(
                KEY_VOICE_MANUAL_PAUSE_LAST_DURATION_MS, durationMs)
            editor.putLong(KEY_VOICE_MANUAL_PAUSED_AT_MS, 0L)
            editor.apply()
            // sub 5136 レビュー: 再開通知がサービスへ届かなく
            // ても確認が消えないよう、遷移時点で確認の借りを
            // 書き、止める前の承認もここで取り消す。
            if (VoiceAutoplayLogic.manualPauseResumeNeedsPrompt(
                    pausedAtMs, nowMs, durationMs)) {
                clearQueueApprovedIds(context)
                if (pendingQueueTriggerDebt(context) !=
                    VoiceAutoplayLogic.QueuePromptTrigger
                        .SPEAKER_ON.name) {
                    setPendingQueueTriggerDebt(
                        context,
                        VoiceAutoplayLogic.QueuePromptTrigger
                            .AUDIBLE_RESTORED.name)
                }
            }
            return
        }
        editor.apply()
    }

    /**
     * sub 4845: 手動一時停止で要約を長く止めた場合、再開後に
     * 60分タイムアウトで即保留へ戻さないための猶予期限。
     * 対象リクエストIDと一体で持ち、別の要約には効かせない。
     */
    fun summaryTimeoutGraceUntilMs(
        context: Context, requestId: String?
    ): Long {
        if (requestId == null) return 0L
        val raw = prefs(context).getString(
            KEY_SUMMARY_TIMEOUT_GRACE, null) ?: return 0L
        val parts = raw.split("|", limit = 2)
        if (parts.size != 2 || parts[0] != requestId) return 0L
        return parts[1].toLongOrNull() ?: 0L
    }

    fun setSummaryTimeoutGrace(
        context: Context, requestId: String?, untilMs: Long
    ) {
        if (requestId == null) return
        prefs(context).edit()
            .putString(KEY_SUMMARY_TIMEOUT_GRACE, "$requestId|$untilMs")
            .apply()
    }

    /** v3.9.86 (sub 3405): 通知読み上げ。既定 ON（本人の依頼で入れた機能）。 */
    fun isNotifyVoiceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIFY_VOICE_ENABLED, true)

    fun setNotifyVoiceEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTIFY_VOICE_ENABLED, enabled).apply()
    }

    /** 中継未設定時の端末読み上げ。既定オフ。 */
    fun isDeviceTtsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DEVICE_TTS_ENABLED, false)

    fun setDeviceTtsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEVICE_TTS_ENABLED, enabled).apply()
        if (!enabled) DeviceTts.shutdown(context)
    }

    /**
     * v3.9.109 (sub 3522): 声の再生音量（30〜100%、既定80%）。
     * 従来は MediaPlayer 既定の100%で、一段下げてほしいという
     * 本人の希望で既定を80%にした。イヤホン／スピーカー共通
     * （再生プレイヤーは経路で分かれておらず、経路別にすると
     * 切り替えのたびに音量感が変わって分かりにくいため）。
     */
    fun voiceVolumePercent(context: Context): Int =
        prefs(context).getInt(
            KEY_VOICE_VOLUME_PERCENT, VoiceAutoplayLogic.VOICE_VOLUME_DEFAULT_PERCENT
        ).coerceIn(
            VoiceAutoplayLogic.VOICE_VOLUME_MIN_PERCENT,
            VoiceAutoplayLogic.VOICE_VOLUME_MAX_PERCENT
        )

    fun setVoiceVolumePercent(context: Context, percent: Int) {
        prefs(context).edit().putInt(
            KEY_VOICE_VOLUME_PERCENT,
            percent.coerceIn(
                VoiceAutoplayLogic.VOICE_VOLUME_MIN_PERCENT,
                VoiceAutoplayLogic.VOICE_VOLUME_MAX_PERCENT
            )
        ).apply()
    }

    fun isPauseVideoPodcastEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSE_VIDEO_PODCAST, true)

    fun setPauseVideoPodcastEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_PAUSE_VIDEO_PODCAST, enabled).apply()
    }

    /**
     * sub 5394: 「再接続時に要約を自動で流す」。既定 ON で
     * v4.0.31 までの自動採用のまま。OFF にしても、既に採用済みで
     * 再生中の要約は止めない（次に自動作成された分から確認へ回る）。
     */
    fun isReconnectSummaryAutoPlayEnabled(context: Context): Boolean =
        prefs(context).getBoolean(
            KEY_RECONNECT_SUMMARY_AUTO_PLAY,
            VoiceAutoplayLogic.DEFAULT_RECONNECT_SUMMARY_AUTO_PLAY)

    fun setReconnectSummaryAutoPlayEnabled(
        context: Context, enabled: Boolean
    ) {
        prefs(context).edit()
            .putBoolean(KEY_RECONNECT_SUMMARY_AUTO_PLAY, enabled)
            .apply()
    }

    /** 確認待ち・保留中の復帰要約リクエストID。無ければ null。 */
    fun pendingGateSummaryRequestId(context: Context): String? =
        prefs(context)
            .getString(KEY_PENDING_GATE_SUMMARY_REQUEST_ID, null)
            ?.takeIf { it.isNotBlank() }

    fun setPendingGateSummaryRequestId(
        context: Context, requestId: String?
    ) {
        val editor = prefs(context).edit()
        if (requestId.isNullOrBlank()) {
            editor.remove(KEY_PENDING_GATE_SUMMARY_REQUEST_ID)
        } else {
            editor.putString(
                KEY_PENDING_GATE_SUMMARY_REQUEST_ID, requestId)
        }
        // 落ちても確認待ちの要約が消えないよう commit で確定する。
        editor.commit()
    }

    /** trailing 疑いで採用しなかった復帰要約の依頼ID群
     *  (sub 5452、v4.0.40 で複数件化。旧単一キーは合流)。 */
    fun gateSummaryTrailingSuspectIds(context: Context): List<String> {
        val raw = prefs(context)
            .getString(KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS, null)
        val list = raw?.split('\u001F')
            ?.filter { it.isNotBlank() } ?: emptyList()
        val single = prefs(context)
            .getString(KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID, null)
            ?.takeIf { it.isNotBlank() }
        return if (single != null && single !in list) {
            list + single
        } else {
            list
        }
    }

    /** 疑いを1件追加する。null は全消去（旧呼び出し互換）。 */
    fun setGateSummaryTrailingSuspectId(
        context: Context, requestId: String?
    ) {
        val editor = prefs(context).edit()
        if (requestId.isNullOrBlank()) {
            editor.remove(KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID)
            editor.remove(KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS)
        } else {
            val merged = VoiceAutoplayLogic.mergeSummaryTombstones(
                gateSummaryTrailingSuspectIds(context), requestId)
            editor.putString(
                KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID, requestId)
            editor.putString(
                KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS,
                merged.joinToString("\u001F"))
        }
        editor.commit()
    }

    /** 疑いを1件だけ外す（採用・墓標化した分の救済終了）。 */
    fun removeGateSummaryTrailingSuspectId(
        context: Context, requestId: String?
    ) {
        if (requestId.isNullOrBlank()) return
        val remaining = gateSummaryTrailingSuspectIds(context)
            .filter { it != requestId }
        val editor = prefs(context).edit()
        if (remaining.isEmpty()) {
            editor.remove(KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID)
            editor.remove(KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS)
        } else {
            editor.putString(
                KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID,
                remaining.last())
            editor.putString(
                KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS,
                remaining.joinToString("\u001F"))
        }
        editor.commit()
    }

    /** done 初回確認時刻（対象が違えば0、v4.0.40）。
     *  再起動をまたいでも猶予を数え直さない。 */
    fun summaryDoneFirstSeenAtMs(
        context: Context, requestId: String?
    ): Long =
        if (requestId != null && prefs(context).getString(
                KEY_SUMMARY_DONE_FIRST_SEEN_REQUEST_ID, null) ==
            requestId
        ) {
            prefs(context)
                .getLong(KEY_SUMMARY_DONE_FIRST_SEEN_AT_MS, 0L)
        } else {
            0L
        }

    fun setSummaryDoneFirstSeenAtMs(
        context: Context, requestId: String?, atMs: Long
    ) {
        val editor = prefs(context).edit()
        if (requestId.isNullOrBlank() || atMs <= 0L) {
            // 別の要約の起点は消さない。
            if (requestId == null || prefs(context).getString(
                    KEY_SUMMARY_DONE_FIRST_SEEN_REQUEST_ID, null) ==
                requestId
            ) {
                editor.remove(KEY_SUMMARY_DONE_FIRST_SEEN_REQUEST_ID)
                editor.remove(KEY_SUMMARY_DONE_FIRST_SEEN_AT_MS)
            }
        } else {
            editor.putString(
                KEY_SUMMARY_DONE_FIRST_SEEN_REQUEST_ID, requestId)
            editor.putLong(KEY_SUMMARY_DONE_FIRST_SEEN_AT_MS, atMs)
        }
        editor.commit()
    }

    /** 保持済み確定パート数（対象が違えば null、v4.0.42）。 */
    fun summaryFinalPartCount(
        context: Context, requestId: String?
    ): Int? =
        if (requestId != null && prefs(context).getString(
                KEY_SUMMARY_FINAL_PART_COUNT_REQUEST_ID, null) ==
            requestId &&
            prefs(context).contains(KEY_SUMMARY_FINAL_PART_COUNT)
        ) {
            prefs(context)
                .getInt(KEY_SUMMARY_FINAL_PART_COUNT, -1)
                .takeIf { it >= 0 }
        } else {
            null
        }

    /**
     * 確定パート数の観測を記録し、有効な確定数を返す
     * (v4.0.42)。非null観測は依頼IDと一体で永続化して
     * 上書きし、null観測では保持値を消さずそのまま返す。
     * 消去は次の要約開始（setSummaryRequest）だけ。
     */
    fun recordSummaryFinalPartCount(
        context: Context,
        requestId: String,
        observedFinalPartCount: Int?
    ): Int? {
        val storedRequestId = prefs(context).getString(
            KEY_SUMMARY_FINAL_PART_COUNT_REQUEST_ID, null)
        val stored = summaryFinalPartCount(context, storedRequestId)
        val effective = VoiceAutoplayLogic
            .summaryFinalPartCountAfterObservation(
                storedRequestId, stored, requestId,
                observedFinalPartCount)
        // 同一依頼では max 保持（減らさない）。保存値も
        // effective で書く（小さい観測で上書きしない）。
        if (effective != null &&
            (storedRequestId != requestId || stored != effective)
        ) {
            prefs(context).edit()
                .putString(
                    KEY_SUMMARY_FINAL_PART_COUNT_REQUEST_ID, requestId)
                .putInt(KEY_SUMMARY_FINAL_PART_COUNT, effective)
                .commit()
        }
        return effective
    }

    /** 直近の要約完了時刻（無ければ0、sub 5452）。 */
    fun lastSummaryCompletedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_SUMMARY_COMPLETED_AT_MS, 0L)

    fun setLastSummaryCompletedAtMs(context: Context, nowMs: Long) {
        prefs(context).edit()
            .putLong(KEY_LAST_SUMMARY_COMPLETED_AT_MS, nowMs)
            .commit()
    }

    /** 再生完了したクリップID（古い順、上限500件。本予備の両側で二重再生を防ぐため、キュー上限50件×2側より十分大きく取る）。区切りは U+001F。 */
    fun voicePlayedClipIds(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_VOICE_PLAYED_IDS, null) ?: return emptyList()
        return raw.split('\u001F').filter { it.isNotEmpty() }
    }

    /**
     * イヤホンで聞いている途中に外れて止めたクリップのID群。
     * どこまで再生が進んでいても再生済みにせず、スピーカーで
     * 流し直さず次にイヤホンがつながるまで待つ（sub 3384）。
     * 保留分は後続を塞がないため、後続も切断で止まった場合に
     * 先の保留を上書きしないよう複数保持する。区切りは U+001F。
     * 旧形式の単一IDもそのまま1件として読める。
     * サービス再起動をまたいでもスピーカーで鳴らないよう端末に残す。
     */
    fun voiceEarphoneHoldClipIds(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_VOICE_EARPHONE_HOLD_CLIP_ID, null)
            ?: return emptySet()
        return raw.split('\u001F').filterTo(linkedSetOf()) { it.isNotBlank() }
    }

    fun setVoiceEarphoneHoldClipIds(context: Context, ids: Collection<String>) {
        val editor = prefs(context).edit()
        val cleaned = ids.filterTo(linkedSetOf()) { it.isNotBlank() }
        if (cleaned.isEmpty()) {
            editor.remove(KEY_VOICE_EARPHONE_HOLD_CLIP_ID)
        } else {
            editor.putString(
                KEY_VOICE_EARPHONE_HOLD_CLIP_ID,
                cleaned.joinToString("\u001F")
            )
        }
        editor.apply()
    }

    fun addVoiceEarphoneHoldClipId(context: Context, id: String) {
        if (id.isBlank()) return
        setVoiceEarphoneHoldClipIds(
            context,
            voiceEarphoneHoldClipIds(context) + id
        )
    }

    fun removeVoiceEarphoneHoldClipId(context: Context, id: String) {
        val current = voiceEarphoneHoldClipIds(context)
        if (id in current) {
            setVoiceEarphoneHoldClipIds(context, current - id)
        }
    }


    // ---------- v3.9.92: イヤホン挨拶と溜まった音声の確認（sub 3434） ----------

    fun isEarphoneStartEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EARPHONE_START_ENABLED, true)

    fun setEarphoneStartEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_EARPHONE_START_ENABLED, enabled).commit()
    }

    /** 接続検知から挨拶再生までのラグ（秒、0〜30、既定12）。 */
    fun earphoneStartDelaySec(context: Context): Int =
        prefs(context).getInt(
            KEY_EARPHONE_START_DELAY_SEC,
            VoiceAutoplayLogic.GREETING_DELAY_DEFAULT_SEC
        ).coerceIn(0, VoiceAutoplayLogic.GREETING_DELAY_MAX_SEC)

    fun setEarphoneStartDelaySec(context: Context, sec: Int) {
        prefs(context).edit().putInt(
            KEY_EARPHONE_START_DELAY_SEC,
            sec.coerceIn(0, VoiceAutoplayLogic.GREETING_DELAY_MAX_SEC)
        ).commit()
    }

    /**
     * 挨拶対象の選択 (sub 3616)。未設定なら null（WF-1000XM5 既定）、
     * 設定済みなら選択一覧（空なら対象なし）。保存形式は
     * 「アドレス\t名前」の集合。アドレスが取れない機器は名前だけ残す。
     */
    internal fun earphoneStartDevices(
        context: Context
    ): List<VoiceAutoplayLogic.SelectedDevice>? {
        val prefs = prefs(context)
        if (!prefs.contains(KEY_EARPHONE_START_DEVICES)) return null
        return prefs.getStringSet(KEY_EARPHONE_START_DEVICES, emptySet())
            .orEmpty()
            .map { entry ->
                val parts = entry.split("\t", limit = 2)
                if (parts.size == 2) {
                    VoiceAutoplayLogic.SelectedDevice(
                        parts[0].takeIf { it.isNotBlank() }, parts[1]
                    )
                } else {
                    VoiceAutoplayLogic.SelectedDevice(null, entry)
                }
            }
            .filter { it.name.isNotBlank() || !it.address.isNullOrBlank() }
            .sortedBy { it.name.lowercase() }
    }

    internal fun setEarphoneStartDevices(
        context: Context,
        devices: List<VoiceAutoplayLogic.SelectedDevice>
    ) {
        val entries = devices.map { "${it.address.orEmpty()}\t${it.name}" }.toSet()
        prefs(context).edit()
            .putStringSet(KEY_EARPHONE_START_DEVICES, entries)
            .commit()
    }

    /** 設定画面に出す挨拶対象の短い表示。 */
    fun earphoneStartDeviceLabel(context: Context): String {
        val devices = earphoneStartDevices(context)
            ?: return "WF-1000XM5（既定）"
        if (devices.isEmpty()) return "未選択"
        val first = devices.first().name
        return if (devices.size == 1) first else "$first 他${devices.size - 1}台"
    }

    fun earphoneStartCompletedDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_START_COMPLETED_DATE, null)

    fun earphoneStartPendingDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_START_PENDING_DATE, null)

    fun earphoneStartConnectedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_EARPHONE_START_CONNECTED_AT_MS, 0L)

    fun earphoneStartEventSentDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_START_EVENT_SENT_DATE, null)

    fun setEarphoneStartPending(context: Context, serviceDate: String, connectedAtMs: Long) {
        prefs(context).edit()
            .putString(KEY_EARPHONE_START_PENDING_DATE, serviceDate)
            .putLong(KEY_EARPHONE_START_CONNECTED_AT_MS, connectedAtMs)
            .remove(KEY_EARPHONE_START_EVENT_SENT_DATE)
            .commit()
    }

    /** 再接続時に接続時刻だけ更新する（生成依頼の送信済みは残す）。 */
    fun refreshEarphoneStartConnectedAt(context: Context, connectedAtMs: Long) {
        prefs(context).edit()
            .putLong(KEY_EARPHONE_START_CONNECTED_AT_MS, connectedAtMs)
            .commit()
    }

    fun setEarphoneStartEventSentDate(context: Context, serviceDate: String) {
        prefs(context).edit()
            .putString(KEY_EARPHONE_START_EVENT_SENT_DATE, serviceDate)
            .commit()
    }

    fun earphoneStartAttemptDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_START_ATTEMPT_DATE, null)

    fun earphoneStartAttemptCount(context: Context): Int =
        prefs(context).getInt(KEY_EARPHONE_START_ATTEMPT_COUNT, 0)

    fun earphoneStartAttemptAtMs(context: Context): Long =
        prefs(context).getLong(KEY_EARPHONE_START_ATTEMPT_AT_MS, 0L)

    /**
     * 挨拶再生の試行を再生開始前に永続化する（v3.9.93、sub 3434）。
     * 早期中断（切断の揺れ・フォーカス喪失・開始失敗）でも試行として
     * 数え、15秒ポーリングや再接続のたびに最初から繰り返さない。
     */
    fun recordEarphoneStartAttempt(
        context: Context, serviceDate: String, nowMs: Long
    ): Int {
        val count = if (earphoneStartAttemptDate(context) == serviceDate) {
            earphoneStartAttemptCount(context) + 1
        } else {
            1
        }
        prefs(context).edit()
            .putString(KEY_EARPHONE_START_ATTEMPT_DATE, serviceDate)
            .putInt(KEY_EARPHONE_START_ATTEMPT_COUNT, count)
            .putLong(KEY_EARPHONE_START_ATTEMPT_AT_MS, nowMs)
            .commit()
        return count
    }

    fun earphoneStartPlayedEventSentDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_START_PLAYED_EVENT_SENT_DATE, null)

    fun setEarphoneStartPlayedEventSentDate(context: Context, serviceDate: String) {
        prefs(context).edit()
            .putString(KEY_EARPHONE_START_PLAYED_EVENT_SENT_DATE, serviceDate)
            .commit()
    }

    fun completeEarphoneStart(context: Context, serviceDate: String) {
        // connectedAt は greeting_played 再送の dedupe 種として残す。
        prefs(context).edit()
            .putString(KEY_EARPHONE_START_COMPLETED_DATE, serviceDate)
            .remove(KEY_EARPHONE_START_PENDING_DATE)
            .remove(KEY_EARPHONE_START_EVENT_SENT_DATE)
            .commit()
    }

    fun clearEarphoneStartPending(context: Context) {
        prefs(context).edit()
            .remove(KEY_EARPHONE_START_PENDING_DATE)
            .remove(KEY_EARPHONE_START_CONNECTED_AT_MS)
            .remove(KEY_EARPHONE_START_EVENT_SENT_DATE)
            .commit()
    }

    fun earphoneQueuePromptDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_QUEUE_PROMPT_DATE, null)

    fun earphoneQueuePromptCount(context: Context): Int =
        prefs(context).getInt(KEY_EARPHONE_QUEUE_PROMPT_COUNT, 0)

    fun earphoneQueuePromptStartedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_EARPHONE_QUEUE_PROMPT_STARTED_AT_MS, 0L)

    fun earphoneQueueHeldIds(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_EARPHONE_QUEUE_HELD_IDS, null)
            ?: return emptySet()
        return raw.split('\u001F').filterTo(linkedSetOf()) { it.isNotBlank() }
    }

    fun earphoneQueueDecisionDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_QUEUE_DECISION_DATE, null)

    fun earphoneQueueDecision(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_QUEUE_DECISION, null)

    fun queuePromptSessionId(context: Context): String? =
        prefs(context).getString(KEY_QUEUE_PROMPT_SESSION_ID, null)

    fun queuePromptTrigger(context: Context): String? =
        prefs(context).getString(KEY_QUEUE_PROMPT_TRIGGER, null)

    fun queuePromptPlayedKey(context: Context): String? =
        prefs(context).getString(KEY_QUEUE_PROMPT_PLAYED_KEY, null)

    /** キュー確認通知を実際に提示したセッション（sub 3657）。 */
    fun queuePromptShownSessionId(context: Context): String? =
        prefs(context).getString(KEY_QUEUE_PROMPT_SHOWN_SESSION_ID, null)

    /**
     * キュー確認通知の初回提示を記録する（sub 3657）。無回答
     * タイムアウトはセッション開始ではなく提示時点から数えるため、
     * 初回提示の時だけ開始時刻を今へ置き直す。再提示では変えない。
     */
    fun markQueuePromptShown(context: Context, sessionId: String) {
        if (queuePromptShownSessionId(context) == sessionId) return
        prefs(context).edit()
            .putString(KEY_QUEUE_PROMPT_SHOWN_SESSION_ID, sessionId)
            .putLong(
                KEY_EARPHONE_QUEUE_PROMPT_STARTED_AT_MS,
                System.currentTimeMillis()
            )
            .commit()
    }

    fun queuePromptLastAnswerAtMs(context: Context): Long =
        prefs(context).getLong(KEY_QUEUE_PROMPT_LAST_ANSWER_AT_MS, 0L)

    fun queueApprovedIds(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_QUEUE_APPROVED_IDS, null)
            ?: return emptySet()
        return raw.split('\u001F').filterTo(linkedSetOf()) { it.isNotBlank() }
    }

    fun setQueueApprovedIds(context: Context, ids: Collection<String>) {
        val editor = prefs(context).edit()
        val cleaned = ids.filterTo(linkedSetOf()) { it.isNotBlank() }
        if (cleaned.isEmpty()) {
            editor.remove(KEY_QUEUE_APPROVED_IDS)
        } else {
            editor.putString(KEY_QUEUE_APPROVED_IDS, cleaned.joinToString("\u001F"))
        }
        editor.commit()
    }

    fun addQueueApprovedIds(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        setQueueApprovedIds(context, queueApprovedIds(context) + ids)
    }

    fun clearQueueApprovedIds(context: Context) {
        if (queueApprovedIds(context).isNotEmpty()) {
            setQueueApprovedIds(context, emptySet())
        }
    }

    /** 確認の借り（未消費の確認トリガー）。null は借りなし (sub 4051)。 */
    fun pendingQueueTriggerDebt(context: Context): String? =
        prefs(context).getString(KEY_PENDING_QUEUE_TRIGGER_DEBT, null)
            ?.takeIf { it.isNotBlank() }

    fun setPendingQueueTriggerDebt(context: Context, trigger: String?) {
        val editor = prefs(context).edit()
        if (trigger.isNullOrBlank()) {
            editor.remove(KEY_PENDING_QUEUE_TRIGGER_DEBT)
        } else {
            editor.putString(KEY_PENDING_QUEUE_TRIGGER_DEBT, trigger)
        }
        // 落ちても借りが消えないよう commit で確定する。
        editor.commit()
    }

    /** いまの聞こえる期間の開始時刻 (sub 4051)。0 は未記録。 */
    fun audiblePeriodStartedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_AUDIBLE_PERIOD_STARTED_AT_MS, 0L)

    fun setAudiblePeriodStartedAtMs(context: Context, startedAtMs: Long) {
        prefs(context).edit()
            .putLong(KEY_AUDIBLE_PERIOD_STARTED_AT_MS, startedAtMs)
            .commit()
    }

    fun backlogWindowStartMs(context: Context): Long =
        prefs(context).getLong(KEY_BACKLOG_WINDOW_START_MS, 0L)

    fun setBacklogWindowStartMs(context: Context, startedAtMs: Long) {
        prefs(context).edit()
            .putLong(KEY_BACKLOG_WINDOW_START_MS, startedAtMs)
            .commit()
    }

    /**
     * 溜まった音声の確認セッションを開始する（v3.9.94で一般化）。
     * updateGreetingDate は挨拶直後の確認の時だけ true にし、
     * イヤホン接続・スピーカーオン・ミュート解除の確認で
     * 挨拶分の1日1回記録を上書きしない。
     */
    fun setEarphoneQueuePrompt(
        context: Context,
        serviceDate: String,
        count: Int,
        heldIds: Collection<String>,
        startedAtMs: Long,
        sessionId: String,
        trigger: String,
        updateGreetingDate: Boolean
    ) {
        val editor = prefs(context).edit()
        editor.putInt(KEY_EARPHONE_QUEUE_PROMPT_COUNT, count)
        editor.putLong(KEY_EARPHONE_QUEUE_PROMPT_STARTED_AT_MS, startedAtMs)
        // 新しいセッションは未提示に戻す。同じセッションへの合流
        // （merge）では提示済み記録とタイムアウト起点を保持する。
        if (queuePromptSessionId(context) != sessionId) {
            editor.remove(KEY_QUEUE_PROMPT_SHOWN_SESSION_ID)
        }
        editor.putString(
            KEY_EARPHONE_QUEUE_HELD_IDS,
            heldIds.filter { it.isNotBlank() }.joinToString("\u001F")
        )
        editor.putString(KEY_EARPHONE_QUEUE_DECISION_DATE, serviceDate)
        editor.putString(KEY_EARPHONE_QUEUE_DECISION, "pending")
        editor.putString(KEY_QUEUE_PROMPT_SESSION_ID, sessionId)
        editor.putString(KEY_QUEUE_PROMPT_TRIGGER, trigger)
        if (updateGreetingDate) {
            editor.putString(KEY_EARPHONE_QUEUE_PROMPT_DATE, serviceDate)
        }
        val previousDecision = earphoneQueueDecision(context)
        val previousSession = queuePromptSessionId(context)
        editor.commit()
        if (previousDecision != "pending" ||
            previousSession != sessionId
        ) {
            appendVoiceDecisionHistory(
                context,
                "decision=pending trigger=$trigger " +
                    "held=${heldIds.size}")
        }
    }

    /** 既に確認済みの保留セットで挨拶直後の確認を出さない日の記録。 */
    fun markEarphoneQueueGreetingPromptDate(context: Context, serviceDate: String) {
        prefs(context).edit()
            .putString(KEY_EARPHONE_QUEUE_PROMPT_DATE, serviceDate)
            .commit()
    }

    fun setEarphoneQueueDecision(
        context: Context,
        serviceDate: String,
        decision: String,
        heldIds: Collection<String>? = null,
        lastAnswerAtMs: Long? = null
    ) {
        val previousDecision = earphoneQueueDecision(context)
        val editor = prefs(context).edit()
            .putString(KEY_EARPHONE_QUEUE_DECISION_DATE, serviceDate)
            .putString(KEY_EARPHONE_QUEUE_DECISION, decision)
        if (lastAnswerAtMs != null) {
            editor.putLong(KEY_QUEUE_PROMPT_LAST_ANSWER_AT_MS, lastAnswerAtMs)
        }
        if (heldIds != null) {
            val cleaned = heldIds.filter { it.isNotBlank() }
            if (cleaned.isEmpty()) {
                editor.remove(KEY_EARPHONE_QUEUE_HELD_IDS)
            } else {
                editor.putString(
                    KEY_EARPHONE_QUEUE_HELD_IDS,
                    cleaned.joinToString("\u001F")
                )
            }
        }
        editor.commit()
        if (previousDecision != decision) {
            appendVoiceDecisionHistory(
                context,
                "decision=$decision held=" +
                    earphoneQueueHeldIds(context).size)
        }
    }

    fun earphoneQueuePromptPlayedDate(context: Context): String? =
        prefs(context).getString(KEY_EARPHONE_QUEUE_PROMPT_PLAYED_DATE, null)

    fun markEarphoneQueuePromptPlayed(
        context: Context,
        playedKey: String,
        greetingDate: String? = null
    ) {
        val editor = prefs(context).edit()
            .putString(KEY_QUEUE_PROMPT_PLAYED_KEY, playedKey)
        if (greetingDate != null) {
            editor.putString(KEY_EARPHONE_QUEUE_PROMPT_PLAYED_DATE, greetingDate)
        }
        editor.commit()
    }

    /** 溜まった音声が無く、件数確認を出さずに済んだ日の記録。 */
    fun markEarphoneQueuePromptDone(context: Context, serviceDate: String, count: Int) {
        prefs(context).edit()
            .putString(KEY_EARPHONE_QUEUE_PROMPT_DATE, serviceDate)
            .putInt(KEY_EARPHONE_QUEUE_PROMPT_COUNT, count)
            .putString(KEY_EARPHONE_QUEUE_PROMPT_PLAYED_DATE, serviceDate)
            .putString(KEY_EARPHONE_QUEUE_DECISION_DATE, serviceDate)
            .putString(KEY_EARPHONE_QUEUE_DECISION, "none")
            .remove(KEY_EARPHONE_QUEUE_HELD_IDS)
            .commit()
    }

    fun clearEarphoneQueuePrompt(context: Context) {
        prefs(context).edit()
            .remove(KEY_EARPHONE_QUEUE_PROMPT_DATE)
            .remove(KEY_EARPHONE_QUEUE_PROMPT_COUNT)
            .remove(KEY_EARPHONE_QUEUE_PROMPT_STARTED_AT_MS)
            .remove(KEY_EARPHONE_QUEUE_HELD_IDS)
            .commit()
    }

    fun summaryRequestId(context: Context): String? =
        prefs(context).getString(KEY_SUMMARY_REQUEST_ID, null)
            ?.takeIf { it.isNotBlank() }

    fun summarySessionId(context: Context): String? =
        prefs(context).getString(KEY_SUMMARY_SESSION_ID, null)

    fun summaryStartedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_SUMMARY_STARTED_AT_MS, 0L)

    fun summaryPendingSend(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SUMMARY_PENDING_SEND, false)

    fun summaryPlayedPart(context: Context): Int =
        prefs(context).getInt(KEY_SUMMARY_PLAYED_PART, 0)

    /** いま流している要約パート番号。別要約の残りは0。 */
    fun summaryCurrentPart(context: Context): Int =
        if (prefs(context).getString(
                KEY_SUMMARY_PROGRESS_REQUEST_ID, null) ==
            summaryRequestId(context) &&
            summaryRequestId(context) != null
        ) {
            prefs(context)
                .getInt(KEY_SUMMARY_CURRENT_PART, 0)
                .coerceAtLeast(0)
        } else {
            0
        }

    /**
     * 再生中パート番号を記録する (v4.0.65)。パート開始で番号、
     * 終了で0。進行中リクエストと違う分は記録しない。
     * 一時停止・再開では触らないので番号は維持される。
     */
    fun setSummaryCurrentPart(
        context: Context,
        clipRequestId: String?,
        part: Int
    ) {
        val active = summaryRequestId(context) ?: return
        if (clipRequestId != null && clipRequestId != active) return
        prefs(context).edit()
            .putString(KEY_SUMMARY_PROGRESS_REQUEST_ID, active)
            .putInt(KEY_SUMMARY_CURRENT_PART, part.coerceAtLeast(0))
            .commit()
    }

    /**
     * 確定パート数 (final_part_count) へ表示総数を合わせる
     * (v4.0.65)。total_parts が確定数より大きくても表示は
     * 確定数を正とし、生成済みも確定数で頭打ちにする。
     */
    fun alignSummaryTotalToFinal(
        context: Context,
        requestId: String?,
        finalPartCount: Int
    ): Boolean {
        if (requestId.isNullOrBlank() ||
            summaryRequestId(context) != requestId ||
            finalPartCount < 0
        ) {
            return false
        }
        val generated = minOf(
            summaryGeneratedParts(context), finalPartCount)
        if (summaryTotal(context) == finalPartCount &&
            summaryGeneratedParts(context) == generated
        ) {
            return false
        }
        prefs(context).edit()
            .putString(KEY_SUMMARY_PROGRESS_REQUEST_ID, requestId)
            .putInt(KEY_SUMMARY_TOTAL, finalPartCount)
            .putInt(KEY_SUMMARY_PROGRESS_GENERATED, generated)
            .commit()
        return true
    }

    fun summaryTotal(context: Context): Int =
        prefs(context).getInt(KEY_SUMMARY_TOTAL, 0)

    /** 生成済みパート数（進行中リクエスト分だけ。別要約のは0）。 */
    fun summaryGeneratedParts(context: Context): Int =
        if (prefs(context).getString(
                KEY_SUMMARY_PROGRESS_REQUEST_ID, null) ==
            summaryRequestId(context) &&
            summaryRequestId(context) != null
        ) {
            prefs(context)
                .getInt(KEY_SUMMARY_PROGRESS_GENERATED, 0)
                .coerceAtLeast(0)
        } else {
            0
        }

    /**
     * 分かった生成進捗を記録する（クリップ一覧・中継の
     * total_parts / generated_parts のどちらからでも）。
     * 同じ要約の進捗は巻き戻さず、大きい方を残す（v4.0.64:
     * 予備・旧中継の小さい値や欠落で後ろへ戻さない）。
     * 値が変わったら true（通知の出し直し用）。
     */
    fun updateSummaryProgress(
        context: Context,
        requestId: String?,
        generatedParts: Int,
        totalParts: Int
    ): Boolean {
        if (requestId.isNullOrBlank() ||
            summaryRequestId(context) != requestId
        ) {
            return false
        }
        val generated = maxOf(
            summaryGeneratedParts(context), generatedParts, 0)
        val total = maxOf(summaryTotal(context), totalParts, 0)
        if (generated == summaryGeneratedParts(context) &&
            total == summaryTotal(context) &&
            prefs(context).getString(
                KEY_SUMMARY_PROGRESS_REQUEST_ID, null) == requestId
        ) {
            return false
        }
        prefs(context).edit()
            .putString(KEY_SUMMARY_PROGRESS_REQUEST_ID, requestId)
            .putInt(KEY_SUMMARY_PROGRESS_GENERATED, generated)
            .putInt(KEY_SUMMARY_TOTAL, total)
            .commit()
        return true
    }

    fun summaryLastProgressAtMs(context: Context): Long =
        prefs(context).getLong(KEY_SUMMARY_LAST_PROGRESS_AT_MS, 0L)

    /** 進捗ハートビートを打つ。進行中リクエストが無ければ無視。 */
    fun touchSummaryProgress(context: Context, nowMs: Long) {
        if (summaryRequestId(context) == null) return
        if (nowMs - summaryLastProgressAtMs(context) < 60_000L) return
        prefs(context).edit()
            .putLong(KEY_SUMMARY_LAST_PROGRESS_AT_MS, nowMs)
            .apply()
    }

    fun summarySuppressGreetingPromptDate(context: Context): String? =
        prefs(context).getString(
            KEY_SUMMARY_SUPPRESS_GREETING_PROMPT_DATE, null)

    fun setSummarySuppressGreetingPromptDate(
        context: Context, serviceDate: String
    ) {
        prefs(context).edit()
            .putString(
                KEY_SUMMARY_SUPPRESS_GREETING_PROMPT_DATE, serviceDate)
            .commit()
    }

    /** 要約リクエストを開始する。送信が通るまでは再試行対象にする。 */
    fun setSummaryRequest(
        context: Context,
        requestId: String,
        sessionId: String?,
        startedAtMs: Long
    ) {
        // 前提 (2027-01-02 レビュー): 要約の作り直しは必ず
        // 新しいリクエストIDで来る。進捗・確定数の0戻しは
        // この前提で、同一IDの再送では前回数が残り得る。
        // sub 5452: trailing 疑いで弾いた依頼を本人の選択・
        // パート到着で採用する場合は、その分の疑い記録だけ
        // ここで消す（v4.0.40: 他の疑いは残す）。
        removeGateSummaryTrailingSuspectId(context, requestId)
        // 新しい要約の done 猶予は前回の起点を引き継がない。
        setSummaryDoneFirstSeenAtMs(context, null, 0L)
        prefs(context).edit()
            // v4.0.42: 前の要約の確定パート数はここでだけ消す
            // （null観測では消さない）。
            .remove(KEY_SUMMARY_FINAL_PART_COUNT_REQUEST_ID)
            .remove(KEY_SUMMARY_FINAL_PART_COUNT)
            .putString(KEY_SUMMARY_REQUEST_ID, requestId)
            .putString(KEY_SUMMARY_SESSION_ID, sessionId)
            .putLong(KEY_SUMMARY_STARTED_AT_MS, startedAtMs)
            .putBoolean(KEY_SUMMARY_PENDING_SEND, true)
            .putInt(KEY_SUMMARY_PLAYED_PART, 0)
            .putInt(KEY_SUMMARY_CURRENT_PART, 0)
            .putInt(KEY_SUMMARY_TOTAL, 0)
            .putString(KEY_SUMMARY_PROGRESS_REQUEST_ID, requestId)
            .putInt(KEY_SUMMARY_PROGRESS_GENERATED, 0)
            .putLong(KEY_SUMMARY_LAST_PROGRESS_AT_MS, startedAtMs)
            .commit()
    }

    /** 送信成否の記録。既に別のリクエストへ替わっていたら触らない。 */
    fun setSummaryPendingSend(
        context: Context,
        requestId: String,
        pending: Boolean
    ) {
        if (summaryRequestId(context) != requestId) return
        prefs(context).edit()
            .putBoolean(KEY_SUMMARY_PENDING_SEND, pending)
            .commit()
    }

    /**
     * 要約パートの再生進捗を記録する。clipRequestId が付いていて
     * 進行中リクエストと違う場合は前の要約の残りなので記録しない。
     */
    fun recordSummaryProgress(
        context: Context,
        clipRequestId: String?,
        part: Int,
        total: Int
    ) {
        val active = summaryRequestId(context) ?: return
        if (clipRequestId != null && clipRequestId != active) return
        if (part <= 0 && total <= 0) return
        prefs(context).edit()
            .putInt(
                KEY_SUMMARY_PLAYED_PART,
                maxOf(summaryPlayedPart(context), part)
            )
            .putInt(KEY_SUMMARY_TOTAL, maxOf(summaryTotal(context), total))
            .putString(
                KEY_SUMMARY_PROGRESS_REQUEST_ID, active)
            .putInt(
                KEY_SUMMARY_PROGRESS_GENERATED,
                maxOf(summaryGeneratedParts(context), part))
            .putLong(
                KEY_SUMMARY_LAST_PROGRESS_AT_MS,
                System.currentTimeMillis())
            .commit()
    }

    fun summaryTombstoneId(context: Context): String? =
        prefs(context).getString(KEY_SUMMARY_TOMBSTONE_ID, null)
            ?.takeIf { it.isNotBlank() }

    /** 墓標集合（古い順）。旧単一キーだけある場合はそれを含む。 */
    fun summaryTombstoneIds(context: Context): List<String> {
        val raw = prefs(context)
            .getString(KEY_SUMMARY_TOMBSTONE_IDS, null)
        val list = raw?.split('\u001F')
            ?.filter { it.isNotBlank() } ?: emptyList()
        val single = summaryTombstoneId(context)
        return if (single != null && single !in list) {
            list + single
        } else {
            list
        }
    }

    fun setSummaryTombstone(context: Context, requestId: String?) {
        if (requestId.isNullOrBlank()) return
        val merged = VoiceAutoplayLogic.mergeSummaryTombstones(
            summaryTombstoneIds(context), requestId)
        prefs(context).edit()
            .putString(KEY_SUMMARY_TOMBSTONE_ID, requestId)
            .putString(
                KEY_SUMMARY_TOMBSTONE_IDS,
                merged.joinToString("\u001F"))
            .apply {
                // sub 5394: 墓標化した復帰要約は確認待ちからも外す
                // （別の確認待ち要約は触らない）。
                if (pendingGateSummaryRequestId(context) == requestId) {
                    remove(KEY_PENDING_GATE_SUMMARY_REQUEST_ID)
                }
                // sub 5452: 墓標化した分は trailing 疑いの救済
                // （パート到着で採用）対象からも外す（v4.0.40:
                // 他の疑いは残す）。
                // 通常墓標化（中止・辞退・確定完了）で仮墓標の
                // 救済は終わる。仮完了時はこの後に仮墓標を付ける。
                val remainingProvisional =
                    summaryProvisionalTombstoneIds(context)
                        .filter { it != requestId }
                if (remainingProvisional.isEmpty()) {
                    remove(KEY_SUMMARY_PROVISIONAL_TOMBSTONE_IDS)
                } else {
                    putString(
                        KEY_SUMMARY_PROVISIONAL_TOMBSTONE_IDS,
                        remainingProvisional.joinToString("\u001F"))
                }
                val remainingSuspects =
                    gateSummaryTrailingSuspectIds(context)
                        .filter { it != requestId }
                if (remainingSuspects.isEmpty()) {
                    remove(KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID)
                    remove(KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS)
                } else {
                    putString(
                        KEY_GATE_SUMMARY_TRAILING_SUSPECT_ID,
                        remainingSuspects.last())
                    putString(
                        KEY_GATE_SUMMARY_TRAILING_SUSPECT_IDS,
                        remainingSuspects.joinToString("\u001F"))
                }
            }
            .commit()
    }

    /** 仮墓標集合（古い順、v4.0.42）。 */
    fun summaryProvisionalTombstoneIds(context: Context): List<String> {
        val raw = prefs(context)
            .getString(KEY_SUMMARY_PROVISIONAL_TOMBSTONE_IDS, null)
        return raw?.split('\u001F')?.filter { it.isNotBlank() }
            ?: emptyList()
    }

    /** 仮完了として仮墓標を付ける（通常墓標は付けた後）。 */
    fun setSummaryProvisionalTombstone(
        context: Context, requestId: String?
    ) {
        if (requestId.isNullOrBlank()) return
        val merged = VoiceAutoplayLogic.mergeSummaryTombstones(
            summaryProvisionalTombstoneIds(context), requestId)
        prefs(context).edit()
            .putString(
                KEY_SUMMARY_PROVISIONAL_TOMBSTONE_IDS,
                merged.joinToString("\u001F"))
            .commit()
    }

    /**
     * 仮墓標の救済採用で墓標ごと外す (v4.0.42)。一度だけの
     * 救済で、次に完了・中止すれば通常墓標が付き直す。
     */
    fun removeSummaryTombstone(context: Context, requestId: String?) {
        if (requestId.isNullOrBlank()) return
        val remaining = summaryTombstoneIds(context)
            .filter { it != requestId }
        val remainingProvisional =
            summaryProvisionalTombstoneIds(context)
                .filter { it != requestId }
        val editor = prefs(context).edit()
        if (remaining.isEmpty()) {
            editor.remove(KEY_SUMMARY_TOMBSTONE_ID)
            editor.remove(KEY_SUMMARY_TOMBSTONE_IDS)
        } else {
            editor.putString(
                KEY_SUMMARY_TOMBSTONE_ID, remaining.last())
            editor.putString(
                KEY_SUMMARY_TOMBSTONE_IDS,
                remaining.joinToString("\u001F"))
        }
        if (remainingProvisional.isEmpty()) {
            editor.remove(KEY_SUMMARY_PROVISIONAL_TOMBSTONE_IDS)
        } else {
            editor.putString(
                KEY_SUMMARY_PROVISIONAL_TOMBSTONE_IDS,
                remainingProvisional.joinToString("\u001F"))
        }
        editor.commit()
    }

    /** 要約終了直後の放出ゲート。無ければ null (sub 4031)。 */
    internal fun summaryReleaseGate(
        context: Context
    ): VoiceAutoplayLogic.SummaryReleaseGate? {
        val untilMs = prefs(context)
            .getLong(KEY_SUMMARY_RELEASE_UNTIL_MS, 0L)
        if (untilMs <= 0L) return null
        return VoiceAutoplayLogic.SummaryReleaseGate(
            watermarkMs = prefs(context)
                .getLong(KEY_SUMMARY_RELEASE_WATERMARK_MS, 0L),
            budgetClips = prefs(context)
                .getInt(KEY_SUMMARY_RELEASE_BUDGET_CLIPS, 0),
            budgetMs = prefs(context)
                .getLong(KEY_SUMMARY_RELEASE_BUDGET_MS, 0L),
            untilMs = untilMs,
            joinHeld = prefs(context)
                .getBoolean(KEY_SUMMARY_RELEASE_JOIN_HELD, false),
            freshAfterMs = prefs(context)
                .getLong(KEY_SUMMARY_RELEASE_FRESH_AFTER_MS, 0L),
            cutoffMs = prefs(context)
                .getLong(KEY_SUMMARY_RELEASE_CUTOFF_MS, 0L),
            // 旧版が書いたゲートには新着枠キーが無い。既定は
            // 新着枠満額（消費済み0とは区別できる）。
            freshBudgetClips = prefs(context).getInt(
                KEY_SUMMARY_RELEASE_FRESH_BUDGET_CLIPS,
                VoiceAutoplayLogic.FRESH_AUTO_RELEASE_MAX_CLIPS),
            freshBudgetMs = prefs(context).getLong(
                KEY_SUMMARY_RELEASE_FRESH_BUDGET_MS,
                VoiceAutoplayLogic.FRESH_AUTO_RELEASE_MAX_MS)
        )
    }

    internal fun setSummaryReleaseGate(
        context: Context,
        gate: VoiceAutoplayLogic.SummaryReleaseGate
    ) {
        prefs(context).edit()
            .putLong(KEY_SUMMARY_RELEASE_WATERMARK_MS, gate.watermarkMs)
            .putInt(KEY_SUMMARY_RELEASE_BUDGET_CLIPS, gate.budgetClips)
            .putLong(KEY_SUMMARY_RELEASE_BUDGET_MS, gate.budgetMs)
            .putLong(KEY_SUMMARY_RELEASE_UNTIL_MS, gate.untilMs)
            .putBoolean(KEY_SUMMARY_RELEASE_JOIN_HELD, gate.joinHeld)
            .putLong(
                KEY_SUMMARY_RELEASE_FRESH_AFTER_MS, gate.freshAfterMs)
            .putLong(KEY_SUMMARY_RELEASE_CUTOFF_MS, gate.cutoffMs)
            .putInt(
                KEY_SUMMARY_RELEASE_FRESH_BUDGET_CLIPS,
                gate.freshBudgetClips)
            .putLong(
                KEY_SUMMARY_RELEASE_FRESH_BUDGET_MS,
                gate.freshBudgetMs)
            .commit()
    }

    fun clearSummaryReleaseGate(context: Context) {
        prefs(context).edit()
            .remove(KEY_SUMMARY_RELEASE_WATERMARK_MS)
            .remove(KEY_SUMMARY_RELEASE_BUDGET_CLIPS)
            .remove(KEY_SUMMARY_RELEASE_BUDGET_MS)
            .remove(KEY_SUMMARY_RELEASE_UNTIL_MS)
            .remove(KEY_SUMMARY_RELEASE_JOIN_HELD)
            .remove(KEY_SUMMARY_RELEASE_FRESH_AFTER_MS)
            .remove(KEY_SUMMARY_RELEASE_CUTOFF_MS)
            .remove(KEY_SUMMARY_RELEASE_FRESH_BUDGET_CLIPS)
            .remove(KEY_SUMMARY_RELEASE_FRESH_BUDGET_MS)
            .remove(KEY_SUMMARY_RELEASE_PROMPT_PENDING)
            .commit()
    }

    fun summaryReleasePromptPending(context: Context): Boolean =
        prefs(context)
            .getBoolean(KEY_SUMMARY_RELEASE_PROMPT_PENDING, false)

    fun setSummaryReleasePromptPending(
        context: Context,
        pending: Boolean
    ) {
        prefs(context).edit()
            .putBoolean(KEY_SUMMARY_RELEASE_PROMPT_PENDING, pending)
            .commit()
    }

    fun clearSummaryRequest(context: Context) {
        prefs(context).edit()
            .remove(KEY_SUMMARY_REQUEST_ID)
            .remove(KEY_SUMMARY_SESSION_ID)
            .remove(KEY_SUMMARY_STARTED_AT_MS)
            .remove(KEY_SUMMARY_PENDING_SEND)
            .remove(KEY_SUMMARY_PLAYED_PART)
            .remove(KEY_SUMMARY_TOTAL)
            .remove(KEY_SUMMARY_PROGRESS_REQUEST_ID)
            .remove(KEY_SUMMARY_PROGRESS_GENERATED)
            .remove(KEY_SUMMARY_LAST_PROGRESS_AT_MS)
            .remove(KEY_SUMMARY_DONE_FIRST_SEEN_REQUEST_ID)
            .remove(KEY_SUMMARY_DONE_FIRST_SEEN_AT_MS)
            .commit()
    }

    fun addVoicePlayedClipId(context: Context, id: String) {
        val merged = VoiceAutoplayLogic.mergePlayedIds(
            voicePlayedClipIds(context), listOf(id), MAX_VOICE_PLAYED_IDS
        )
        prefs(context).edit()
            .putString(KEY_VOICE_PLAYED_IDS, merged.joinToString("\u001F"))
            .apply()
    }

    // ---------- v4.0.0: ドライブモード段1（sub 3679） ----------

    internal fun drivePreset(context: Context): DriveModeLogic.Preset {
        // 口数ボタンは統一設定へ置き換えて撤去済み。保存済み
        // プリセットを移行・再利用せず、生成側互換のため
        // おしゃべり＋もっと相当を常に返す（レビュー指摘）。
        return DriveModeLogic.Preset.TALKATIVE
    }

    internal fun setDrivePreset(context: Context, preset: DriveModeLogic.Preset) {
        prefs(context).edit().putString(KEY_DRIVE_PRESET, preset.key).commit()
    }

    /** おしゃべり内の追加スイッチ「もっと」。未設定一式なら既定オン。 */
    fun isDriveMore(context: Context): Boolean = true

    fun setDriveMore(context: Context, more: Boolean) {
        prefs(context).edit().putBoolean(KEY_DRIVE_MORE, more).commit()
    }

    // 統一おしゃべり設定（2027-01-02 本人希望）。間隔・文量は
    // ドライブ／旅行／散歩／日常外出／日常在宅で共通の1つ。
    // 未選択（null）はおまかせでモード既定。旧モード別設定・
    // 旧口数プリセットは移行しない（2027-01-02 レビュー指摘:
    // ドライブ用の値を家・日常まで明示間隔にしない）。全員
    // おまかせから始める。
    fun isTalkEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TALK_ENABLED, true)

    fun setTalkEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_TALK_ENABLED, enabled).commit()
    }

    /** 旅行モードのオンオフ（既定オン）。オフでは旅行の
     * 上乗せ（前方スポット・間隔下限・実機未確認オフ）と
     * 自動昇格・カレンダー仕込みを止め、通常ドライブに戻る。 */
    fun isTravelEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TRAVEL_ENABLED, true)

    fun setTravelEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_TRAVEL_ENABLED, enabled).commit()
    }

    private fun explicitTalkIntervalSec(
        context: Context, key: String, choices: List<Int>
    ): Int? {
        val p = prefs(context)
        return DriveModeLogic.explicitIntervalSec(
            if (p.contains(key)) p.getInt(key, 0) else null,
            choices
        )
    }

    fun talkIntervalSec(context: Context): Int? =
        explicitTalkIntervalSec(
            context, KEY_TALK_INTERVAL_SEC,
            DriveModeLogic.TALK_INTERVAL_CHOICES_SEC)

    // 旧呼び出し互換。全部、統一値を返す。
    fun driveTalkIntervalSec(context: Context): Int? =
        talkIntervalSec(context)
    fun walkTalkIntervalSec(context: Context): Int? =
        talkIntervalSec(context)
    fun everydayOutingTalkIntervalSec(context: Context): Int? =
        talkIntervalSec(context)
    fun everydayHomeTalkIntervalSec(context: Context): Int? =
        talkIntervalSec(context)

    /** sec=null は「おまかせ」。旧モード別キーも消して戻す。 */
    fun setTalkIntervalSec(context: Context, sec: Int?) {
        val editor = prefs(context).edit()
        if (sec == null) {
            editor.remove(KEY_TALK_INTERVAL_SEC)
                .remove(KEY_TALK_INTERVAL_DRIVE_SEC)
                .remove(KEY_TALK_INTERVAL_WALK_SEC)
                .remove(KEY_TALK_INTERVAL_EVERYDAY_OUTING_SEC)
                .remove(KEY_TALK_INTERVAL_EVERYDAY_HOME_SEC)
        } else {
            editor.putInt(KEY_TALK_INTERVAL_SEC, sec)
        }
        editor.commit()
    }

    fun setTalkIntervalSec(context: Context, kind: String, sec: Int?) =
        setTalkIntervalSec(context, sec)

    private fun talkLengthKey(kind: String): String? = when (kind) {
        "drive" -> KEY_TALK_LENGTH_DRIVE
        "travel" -> KEY_TALK_LENGTH_TRAVEL
        "walk" -> KEY_TALK_LENGTH_WALK
        "everyday_outing" -> KEY_TALK_LENGTH_EVERYDAY_OUTING
        "everyday_home" -> KEY_TALK_LENGTH_EVERYDAY_HOME
        else -> null
    }

    fun talkLength(context: Context): String? {
        val p = prefs(context)
        if (!p.contains(KEY_TALK_LENGTH)) return null
        return DriveModeLogic.explicitTalkLength(
            p.getString(KEY_TALK_LENGTH, null))
    }

    /** 旧呼び出し互換。kind によらず統一値を返す。 */
    fun talkLength(context: Context, kind: String): String? =
        talkLength(context)

    /** length=null は「おまかせ」。旧モード別キーも消して戻す。 */
    fun setTalkLength(context: Context, length: String?) {
        val editor = prefs(context).edit()
        if (length == null) {
            editor.remove(KEY_TALK_LENGTH)
            for (kind in DriveModeLogic.TALK_LENGTH_KINDS) {
                talkLengthKey(kind)?.let { editor.remove(it) }
            }
        } else {
            editor.putString(KEY_TALK_LENGTH, length)
        }
        editor.commit()
    }

    fun setTalkLength(context: Context, kind: String, length: String?) =
        setTalkLength(context, length)

    /** 自動ON（インカム接続＋走行確定で開始）。既定オン (sub 5561)。 */
    fun isDriveAutoStart(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DRIVE_AUTO_START, true)

    /** 手動オフ後、次回インカム接続まで自動開始を止める印。 */
    fun isDriveAutoSuppressed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DRIVE_AUTO_SUPPRESSED, false)

    fun setDriveAutoSuppressed(context: Context, suppressed: Boolean) {
        if (isDriveAutoSuppressed(context) == suppressed) return
        prefs(context).edit()
            .putBoolean(KEY_DRIVE_AUTO_SUPPRESSED, suppressed).commit()
    }

    fun setDriveAutoStart(context: Context, auto: Boolean) {
        prefs(context).edit().putBoolean(KEY_DRIVE_AUTO_START, auto).commit()
    }

    fun isDriveActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DRIVE_ACTIVE, false)

    fun driveOutingId(context: Context): String? =
        prefs(context).getString(KEY_DRIVE_OUTING_ID, null)
            ?.takeIf { it.isNotBlank() }

    fun driveStartedAtMs(context: Context): Long =
        prefs(context).getLong(KEY_DRIVE_STARTED_AT_MS, 0L)

    fun isDriveConfirmed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DRIVE_CONFIRMED, false)

    /**
     * おでかけの開始方法 "auto" / "manual"（sub 3718）。
     * v4.0.2以前に始まったおでかけには無いので null。その場合は
     * 接続記録へおでかけイベントを出さない（捏造しない）。
     */
    fun driveOrigin(context: Context): String? =
        prefs(context).getString(KEY_DRIVE_ORIGIN, null)
            ?.takeIf {
                it == DriveModeLogic.ORIGIN_AUTO ||
                    it == DriveModeLogic.ORIGIN_MANUAL
            }

    fun driveDisconnectedSinceMs(context: Context): Long =
        prefs(context).getLong(KEY_DRIVE_DISCONNECTED_SINCE_MS, 0L)

    fun driveLastEndedMs(context: Context): Long =
        prefs(context).getLong(KEY_DRIVE_LAST_ENDED_MS, 0L)

    fun driveSpeechHistory(context: Context): List<Pair<Long, Int>> =
        DriveModeLogic.decodeSpeechHistory(
            prefs(context).getString(KEY_DRIVE_SPEECH_HISTORY, null)
        )

    /** おでかけ開始。発話履歴と間隔は新しいおでかけで数え直す。 */
    internal fun startDriveOuting(
        context: Context,
        outingId: String,
        boundary: IntercomStamp,
        origin: String
    ): Boolean = synchronized(OutingModeLock) {
        if (isDriveActive(context)) return@synchronized false
        prefs(context).edit()
            .putBoolean(KEY_DRIVE_ACTIVE, true)
            .putString(KEY_DRIVE_OUTING_ID, outingId)
            .putString(KEY_DRIVE_ORIGIN, origin)
            .putLong(KEY_DRIVE_STARTED_AT_MS, boundary.at.toEpochMilli())
            .putBoolean(KEY_DRIVE_CONFIRMED, false)
            .remove(KEY_DRIVE_DISCONNECTED_SINCE_MS)
            .remove(KEY_DRIVE_LAST_ENDED_MS)
            .remove(KEY_DRIVE_SPEECH_HISTORY)
            .remove(KEY_DRIVE_QUIET_UNTIL_MS)
            .putBoolean(KEY_DRIVE_AUTO_SUPPRESSED, false)
            .commit()
        // Queue any Walk end before callers can enqueue Drive start. A rejected
        // Walk row must not block an already accepted Drive start.
        WalkOutingController.closeForDriveStart(context, boundary)
        // SharedPreferences already updates the in-memory state even if commit
        // reports a disk write failure. Keep the existing Drive start behavior.
        true
    }

    /**
     * おでかけ終了。プリセット等の設定は残す。手動終了
     * (manual=true) は次回インカム接続まで自動開始を止める。
     */
    fun endDriveOuting(context: Context, manual: Boolean = false) {
        prefs(context).edit()
            .putBoolean(KEY_DRIVE_AUTO_SUPPRESSED, manual)
            .putBoolean(KEY_DRIVE_ACTIVE, false)
            .remove(KEY_DRIVE_OUTING_ID)
            .remove(KEY_DRIVE_ORIGIN)
            .remove(KEY_DRIVE_STARTED_AT_MS)
            .putBoolean(KEY_DRIVE_CONFIRMED, false)
            .remove(KEY_DRIVE_DISCONNECTED_SINCE_MS)
            .commit()
    }

    fun setDriveConfirmed(context: Context, confirmed: Boolean) {
        if (isDriveConfirmed(context) == confirmed) return
        prefs(context).edit()
            .putBoolean(KEY_DRIVE_CONFIRMED, confirmed).commit()
    }

    fun setDriveDisconnectedSinceMs(context: Context, sinceMs: Long) {
        if (driveDisconnectedSinceMs(context) == sinceMs) return
        val editor = prefs(context).edit()
        if (sinceMs > 0L) {
            editor.putLong(KEY_DRIVE_DISCONNECTED_SINCE_MS, sinceMs)
        } else {
            editor.remove(KEY_DRIVE_DISCONNECTED_SINCE_MS)
        }
        editor.commit()
    }

    /** ドライブ発話の終了を記録する（間隔・総量上限の材料）。 */
    fun recordDriveSpeech(context: Context, endedMs: Long, durationMs: Long) {
        val history = DriveModeLogic.appendSpeechHistory(
            driveSpeechHistory(context), endedMs, durationMs
        )
        prefs(context).edit()
            .putLong(KEY_DRIVE_LAST_ENDED_MS, endedMs)
            .putString(
                KEY_DRIVE_SPEECH_HISTORY,
                DriveModeLogic.encodeSpeechHistory(history)
            )
            .commit()
    }

    fun driveQuietUntilMs(context: Context): Long =
        prefs(context).getLong(KEY_DRIVE_QUIET_UNTIL_MS, 0L)

    fun setDriveQuietUntilMs(context: Context, untilMs: Long) {
        prefs(context).edit()
            .putLong(KEY_DRIVE_QUIET_UNTIL_MS, untilMs).commit()
    }
}
