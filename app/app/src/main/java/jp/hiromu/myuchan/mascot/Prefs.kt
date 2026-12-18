package jp.hiromu.myuchan.mascot

import android.content.Context
import android.content.SharedPreferences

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

    internal fun edgePeekDiagnostic(context: Context, key: String): String? =
        prefs(context).getString(key, null)

    internal fun setEdgePeekDiagnostic(context: Context, key: String, value: String) {
        prefs(context).edit().putString(key, value).apply()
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
    /** v3.9.80: イヤホン接続時の音声自動再生（sub 3352）。既定 ON。 */
    private const val KEY_VOICE_AUTOPLAY_ENABLED = "voice_autoplay_enabled"
    /** v3.9.85: イヤホン接続中だけ再生するか（sub 3384）。既定 OFF＝スピーカーでも再生。 */
    private const val KEY_VOICE_EARPHONES_ONLY = "voice_earphones_only"
    /** v3.9.86: スマホ通知を煽りコメント付きで読み上げるか（sub 3405）。既定 ON。音声自動再生がオフの間は送らない。 */
    private const val KEY_NOTIFY_VOICE_ENABLED = "notify_voice_enabled"
    private const val KEY_DEVICE_TTS_ENABLED = "device_tts_enabled"
    /** v3.9.109: 声の再生音量（%、sub 3522）。既定80。 */
    private const val KEY_VOICE_VOLUME_PERCENT = "voice_volume_percent"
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
    private const val KEY_SUMMARY_TOTAL = "summary_total"
    // 中止・完了した要約の墓標。遅着パートを復活させない (sub 3663)。
    private const val KEY_SUMMARY_TOMBSTONE_ID = "summary_tombstone_id"

    /** v4.0.0: ドライブモード段1（sub 3679）。既定は手動のみ・ふつう。 */
    private const val KEY_DRIVE_PRESET = "drive_preset"
    private const val KEY_DRIVE_MORE = "drive_more"
    private const val KEY_DRIVE_AUTO_START = "drive_auto_start"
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
        prefs(context).edit().putBoolean(KEY_RESIDENT_ENABLED, enabled).apply()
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
        editor.commit()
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

    fun summaryTotal(context: Context): Int =
        prefs(context).getInt(KEY_SUMMARY_TOTAL, 0)

    /** 要約リクエストを開始する。送信が通るまでは再試行対象にする。 */
    fun setSummaryRequest(
        context: Context,
        requestId: String,
        sessionId: String?,
        startedAtMs: Long
    ) {
        prefs(context).edit()
            .putString(KEY_SUMMARY_REQUEST_ID, requestId)
            .putString(KEY_SUMMARY_SESSION_ID, sessionId)
            .putLong(KEY_SUMMARY_STARTED_AT_MS, startedAtMs)
            .putBoolean(KEY_SUMMARY_PENDING_SEND, true)
            .putInt(KEY_SUMMARY_PLAYED_PART, 0)
            .putInt(KEY_SUMMARY_TOTAL, 0)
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
            .commit()
    }

    fun summaryTombstoneId(context: Context): String? =
        prefs(context).getString(KEY_SUMMARY_TOMBSTONE_ID, null)
            ?.takeIf { it.isNotBlank() }

    fun setSummaryTombstone(context: Context, requestId: String?) {
        if (requestId.isNullOrBlank()) return
        prefs(context).edit()
            .putString(KEY_SUMMARY_TOMBSTONE_ID, requestId).commit()
    }

    fun clearSummaryRequest(context: Context) {
        prefs(context).edit()
            .remove(KEY_SUMMARY_REQUEST_ID)
            .remove(KEY_SUMMARY_SESSION_ID)
            .remove(KEY_SUMMARY_STARTED_AT_MS)
            .remove(KEY_SUMMARY_PENDING_SEND)
            .remove(KEY_SUMMARY_PLAYED_PART)
            .remove(KEY_SUMMARY_TOTAL)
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

    internal fun drivePreset(context: Context): DriveModeLogic.Preset =
        DriveModeLogic.Preset.fromKey(
            prefs(context).getString(KEY_DRIVE_PRESET, null)
        )

    internal fun setDrivePreset(context: Context, preset: DriveModeLogic.Preset) {
        prefs(context).edit().putString(KEY_DRIVE_PRESET, preset.key).commit()
    }

    /** おしゃべり内の追加スイッチ「もっと」。既定オフ。 */
    fun isDriveMore(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DRIVE_MORE, false)

    fun setDriveMore(context: Context, more: Boolean) {
        prefs(context).edit().putBoolean(KEY_DRIVE_MORE, more).commit()
    }

    /** 自動ON（インカム接続＋走行確定で開始）。既定は手動のみ。 */
    fun isDriveAutoStart(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DRIVE_AUTO_START, false)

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
    fun startDriveOuting(
        context: Context,
        outingId: String,
        nowMs: Long,
        origin: String
    ) {
        prefs(context).edit()
            .putBoolean(KEY_DRIVE_ACTIVE, true)
            .putString(KEY_DRIVE_OUTING_ID, outingId)
            .putString(KEY_DRIVE_ORIGIN, origin)
            .putLong(KEY_DRIVE_STARTED_AT_MS, nowMs)
            .putBoolean(KEY_DRIVE_CONFIRMED, false)
            .remove(KEY_DRIVE_DISCONNECTED_SINCE_MS)
            .remove(KEY_DRIVE_LAST_ENDED_MS)
            .remove(KEY_DRIVE_SPEECH_HISTORY)
            .remove(KEY_DRIVE_QUIET_UNTIL_MS)
            .commit()
    }

    /** おでかけ終了。プリセット等の設定は残す。 */
    fun endDriveOuting(context: Context) {
        prefs(context).edit()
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
