package mascot.overlay

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var settingsScroll: ScrollView
    private lateinit var intercomSettings: IntercomSettings
    private lateinit var setAdvancedOpen: (Boolean) -> Unit

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var permissionCardView: LinearLayout
    private lateinit var statusSize: TextView
    private lateinit var visibilityButton: Button
    private lateinit var serviceButton: Button
    private lateinit var permissionSummary: TextView
    private val permissionRows = mutableListOf<PermissionRow>()
    private lateinit var sizeText: TextView
    private lateinit var sizeSeek: SeekBar
    private val presets = mutableListOf<Pair<Int, Button>>()
    private lateinit var targetText: TextView
    private lateinit var targetInitial: TextView
    private lateinit var cornerTitle: TextView
    private lateinit var avoidancePermValue: TextView
    private val switchReaders = mutableListOf<Pair<Switch, () -> Boolean>>()
    private val diagrams = mutableListOf<GestureDiagram>()
    private var syncingSwitches = false
    private var resumed = false
    private var gesturesOpen = true
    private val motionDownloader by lazy { MotionPackDownloader.get(this) }
    private lateinit var motionStatus: TextView
    private lateinit var motionDownloadButton: Button
    private lateinit var cornerReleaseDiagnostic: TextView
    private lateinit var peekLayoutDiagnostic: TextView
    private lateinit var bubbleTapDiagnostic: TextView
    private lateinit var voiceDiagnostic: TextView
    private lateinit var deviceTtsSwitch: Switch
    private lateinit var deviceTtsNote: TextView
    private var earphoneGreetingDelayRow: RowViews? = null
    private var earphoneGreetingDeviceRow: RowViews? = null
    private var batteryOptimizationRow: RowViews? = null
    private lateinit var voiceVolumeText: TextView
    private lateinit var voiceVolumeSeek: SeekBar
    private val diagnosticListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_CORNER_RELEASE_DIAGNOSTIC || key == Prefs.KEY_PEEK_LAYOUT_DIAGNOSTIC ||
            key == Prefs.KEY_BUBBLE_TAP_DIAGNOSTIC || key == Prefs.KEY_BUBBLE_PAGE_DIAGNOSTIC || key == Prefs.KEY_VOICE_DIAGNOSTIC ||
            key == Prefs.KEY_LIVE_NOTIFICATION_DIAGNOSTIC ||
            key == Prefs.KEY_NOTIFY_VOICE_DIAGNOSTIC || key == Prefs.KEY_DEVICE_TTS_DIAGNOSTIC ||
            key == Prefs.KEY_FOREGROUND_LOCATION_DIAGNOSTIC
        ) {
            // v3.9.82 (sub 3364): 診断書き込みはネットワークスレッドからも
            // 来るため、UI更新は必ずメインスレッドへ逃がす。通知ボタンで
            // 声を切り替えた場合にスイッチ表示も追随させる。
            runOnUiThread {
                refreshEdgePeekDiagnostics()
                refreshDriveStatus()
                syncingSwitches = true
                switchReaders.forEach { (switch, read) -> switch.isChecked = read() }
                syncingSwitches = false
            }
        }
    }

    private val updateStatus = object : Runnable {
        override fun run() {
            refreshMascotStatus()
            refreshMotionStatus()
            refreshDriveStatus()
            refreshTalkStatus()
            refreshWalkStatus()
            refreshTravelStatus()
            settingsScroll.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = column().apply { setPadding(dp(16), dp(20), dp(16), dp(40)) }
        root.addView(header())
        root.addView(statusCard())
        root.addView(talkCard())
        root.addView(driveCard())
        root.addView(permissionCard())
        root.addView(appearanceCard())
        if (motionDownloader.pack.downloadManifest() != null) root.addView(motionPackCard())
        root.addView(notificationCard())
        root.addView(advancedCard())
        root.addView(gestureCard())
        root.addView(edgePeekDiagnosticsCard())
        settingsScroll = ScrollView(this).apply {
            setBackgroundColor(PAGE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) isForceDarkAllowed = false
            addView(root)
        }
        setContentView(settingsScroll)
        motionDownloader.start()
        refreshMotionStatus()
        openIntercomIfRequested(intent)
        requestNotificationPermissionIfNeeded()
        refreshStatus()
    }

    // v4.0.0 (sub 3679): ドライブモード段1。駐車時に手袋でも押せる
    // 大きなボタンで手動ON/OFFし、口数は3プリセット＋「もっと」。
    // 自動ONは既定オン (sub 5561)。インカム接続＋走行確定で始まる。
    private lateinit var driveStatusText: TextView
    private lateinit var driveToggleButton: Button
    private lateinit var talkToggleButton: Button
    private lateinit var talkStatusText: TextView

    private lateinit var walkStatusText: TextView
    private lateinit var walkToggleButton: Button
    private lateinit var travelStatusText: TextView
    private lateinit var travelToggleButton: Button

    // 統一おしゃべり設定（2027-01-02 本人希望）。頻度・文量は
    // ドライブ／旅行／散歩／日常で共通の1つ。散歩オンオフ・
    // 旅行オンオフとおしゃべり全体オフ（寝る時間用）も
    // 同じカードにまとめる。
    private val talkIntervalButtons =
        mutableListOf<Pair<Int?, Button>>()
    private val talkLengthButtons =
        mutableListOf<Pair<String?, Button>>()

    private fun talkIntervalLabel(sec: Int): String = when {
        sec < 60 -> "${sec}秒"
        sec % 60 == 0 -> "${sec / 60}分"
        else -> "${sec / 60}分${sec % 60}秒"
    }

    private fun addTalkIntervalSelector(card: LinearLayout) {
        card.addView(label("話しかける間隔（全モード共通）", bold = true),
            fullWidth(12))
        val allChoices: List<Int?> = listOf(null) +
            DriveModeLogic.TALK_INTERVAL_CHOICES_SEC
        // 8択なので4つずつ2段。おまかせはモード既定。
        allChoices.chunked(4).forEach { chunk ->
            val selectorRow = row()
            chunk.forEach { sec ->
                val button = actionButton(
                    if (sec == null) "おまかせ\nモード既定"
                    else talkIntervalLabel(sec),
                    height = 56
                ) {
                    Prefs.setTalkIntervalSec(this@MainActivity, sec)
                    MascotService.notifyVoiceAutoplayChanged(
                        this@MainActivity)
                    refreshTalkIntervalButtons()
                }
                button.textSize = if (sec == null) 12f else 14f
                talkIntervalButtons += sec to button
                selectorRow.addView(button, weighted())
            }
            card.addView(selectorRow, fullWidth(8))
        }
    }

    private fun refreshTalkIntervalButtons() {
        val current = Prefs.talkIntervalSec(this)
        talkIntervalButtons.forEach { (sec, button) ->
            val selected = sec == current
            button.isSelected = selected
            button.setTextColor(
                if (selected) 0xFF4E2A9E.toInt() else INK)
            button.background = buttonBackground(
                if (selected) SOFT else Color.WHITE, 14,
                if (selected) ACCENT else BORDER)
        }
    }

    private fun addTalkLengthSelector(card: LinearLayout) {
        card.addView(label("1回の文量（全モード共通）", bold = true),
            fullWidth(12))
        val selectorRow = row()
        val allChoices: List<Pair<String?, String>> =
            listOf(null to "おまかせ\nモード既定") +
                DriveModeLogic.TALK_LENGTH_CHOICES
        allChoices.forEachIndexed { index, (length, text) ->
            val button = actionButton(text, height = 56) {
                Prefs.setTalkLength(this@MainActivity, length)
                MascotService.notifyVoiceAutoplayChanged(
                    this@MainActivity)
                refreshTalkLengthButtons()
            }
            button.textSize = 12f
            talkLengthButtons += length to button
            selectorRow.addView(
                button, weighted(if (index == 0) 0 else 6))
        }
        card.addView(selectorRow, fullWidth(8))
    }

    private fun refreshTalkLengthButtons() {
        val current = Prefs.talkLength(this)
        talkLengthButtons.forEach { (length, button) ->
            val selected = length == current
            button.isSelected = selected
            button.setTextColor(
                if (selected) 0xFF4E2A9E.toInt() else INK)
            button.background = buttonBackground(
                if (selected) SOFT else Color.WHITE, 14,
                if (selected) ACCENT else BORDER)
        }
    }

    private fun talkCard() = settingsCard("おしゃべり").apply {
        talkStatusText = label("", 13f, MUTED)
        addView(talkStatusText, fullWidth(8))
        talkToggleButton = actionButton(
            "おしゃべりオフ（寝る時）", height = 72, radius = 20
        ) {
            Prefs.setTalkEnabled(
                this@MainActivity, !Prefs.isTalkEnabled(this@MainActivity))
            MascotService.notifyVoiceAutoplayChanged(this@MainActivity)
            refreshTalkStatus()
        }
        talkToggleButton.textSize = 18f
        addView(talkToggleButton, fullWidth(8))
        addView(
            label(
                "オフの間はドライブ・散歩・日常・旅行のおしゃべりを" +
                    "全部止めるよ。通知や返事の声は止まらないよ",
                13f, MUTED
            ),
            fullWidth(8)
        )
        walkStatusText = label("", 13f, MUTED)
        addView(walkStatusText, fullWidth(12))
        walkToggleButton = actionButton(
            "散歩開始", height = 88, radius = 20
        ) {
            WalkOutingController.toggle(this@MainActivity)
            refreshWalkStatus()
        }
        walkToggleButton.textSize = 20f
        addView(walkToggleButton, fullWidth(8))
        addView(
            label(
                "散歩中は近所のことや雑談で話しかけるよ。" +
                    "ドライブを始めると散歩は自動で閉じるよ",
                13f, MUTED
            ),
            fullWidth(8)
        )
        travelStatusText = label("", 13f, MUTED)
        addView(travelStatusText, fullWidth(12))
        travelToggleButton = actionButton(
            "旅行モードオフ", height = 72, radius = 20
        ) {
            Prefs.setTravelEnabled(
                this@MainActivity,
                !Prefs.isTravelEnabled(this@MainActivity))
            MascotService.notifyVoiceAutoplayChanged(this@MainActivity)
            refreshTravelStatus()
        }
        travelToggleButton.textSize = 18f
        addView(travelToggleButton, fullWidth(8))
        addView(
            label(
                "旅行はドライブへの上乗せだよ。オフの間は" +
                    "前方スポット一言や間隔の下限を止めて" +
                    "通常のドライブおしゃべりに戻るよ。" +
                    "突発遠出の自動昇格とカレンダーの仕込みも止まるよ",
                13f, MUTED
            ),
            fullWidth(8)
        )
        addTalkIntervalSelector(this)
        addTalkLengthSelector(this)
        addView(
            label(
                "旅行モードはドライブへの上乗せで、間隔も文量も" +
                    "この統一設定を使うよ。おまかせの時は" +
                    "ドライブ12秒・散歩2分・日常外出5分・家10分が目安だよ",
                13f, MUTED
            ),
            fullWidth(8)
        )
    }

    private fun refreshTalkStatus() {
        if (!::talkStatusText.isInitialized) return
        val enabled = Prefs.isTalkEnabled(this)
        talkStatusText.text = if (enabled) {
            "おしゃべり中だよ"
        } else {
            "おしゃべりオフ中（寝る時間用）"
        }
        talkToggleButton.text = if (enabled) {
            "おしゃべりオフ（寝る時）"
        } else {
            "おしゃべりオンに戻す"
        }
    }

    private fun refreshTravelStatus() {
        if (!::travelStatusText.isInitialized) return
        val enabled = Prefs.isTravelEnabled(this)
        travelStatusText.text = if (enabled) {
            "旅行モードはオンだよ（ドライブへの上乗せ）"
        } else {
            "旅行モードはオフだよ（通常ドライブのまま）"
        }
        travelToggleButton.text = if (enabled) {
            "旅行モードオフ"
        } else {
            "旅行モードオンに戻す"
        }
    }

    private fun refreshWalkStatus() {
        if (!::walkStatusText.isInitialized) return
        val started = WalkOutingController.startedAt(this)
        walkStatusText.text = if (started != null) {
            val minutes = ((System.currentTimeMillis() - started.toEpochMilli()) / 60_000L)
                .coerceAtLeast(0L)
            "散歩中（${minutes}分）"
        } else {
            "散歩は止まってるよ"
        }
        walkToggleButton.text = if (started != null) "散歩終了" else "散歩開始"
    }

    private fun driveCard() = settingsCard("ドライブモード").apply {
        driveStatusText = label("", 13f, MUTED)
        addView(driveStatusText, fullWidth(8))
        driveToggleButton = actionButton(
            "ドライブ開始", height = 88, radius = 20
        ) { toggleDriveMode() }
        driveToggleButton.textSize = 20f
        addView(driveToggleButton, fullWidth(8))
        addView(
            label(
                "駐車中に押してね。声はインカム（イヤホン）へ届くよ。" +
                    "通話中・ナビ案内中・深夜は話さないよ",
                13f, MUTED
            ),
            fullWidth(8)
        )
        addView(
            label(
                "旅行モードは別モードじゃなくてドライブへの上乗せだよ。" +
                    "間隔・文量・おしゃべりオフは上の「おしゃべり」" +
                    "カードの統一設定を使うよ",
                13f, MUTED
            ),
            fullWidth(8)
        )
        addPreferenceSwitch(
            this, "自動で始める",
            "インカム接続後に走り出したら自動開始（既定オン）。" +
                "手動で止めたら次回接続まで自動で戻らないよ。" +
                "位置の許可が無い時は自動開始しないよ",
            { Prefs.isDriveAutoStart(this@MainActivity) }, topMargin = 8
        ) {
            Prefs.setDriveAutoStart(this@MainActivity, it)
            MascotService.notifyVoiceAutoplayChanged(this@MainActivity)
            refreshDriveStatus()
        }
        addView(
            actionButton("位置の許可（走行判定用・任意）", height = 56) {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ),
                    REQUEST_DRIVE_LOCATION_PERMISSION
                )
            },
            fullWidth(8)
        )
    }

    private fun toggleDriveMode() {
        if (Prefs.isDriveActive(this)) {
            // sub 3718: 終了で outing_id / origin が消える前に捕捉する。
            val outingId = Prefs.driveOutingId(this)
            val origin = Prefs.driveOrigin(this)
            Prefs.endDriveOuting(this, manual = true)
            IntercomRecorder.appendDriveOuting(
                this, IntercomType.DRIVE_OUTING_ENDED,
                outingId, origin, reason = DriveModeLogic.END_MANUAL
            )
            Toast.makeText(this, "ドライブモードを止めたよ", Toast.LENGTH_SHORT)
                .show()
        } else {
            val outingId = java.util.UUID.randomUUID().toString()
            val boundary = IntercomStamp.now(this)
            if (!Prefs.startDriveOuting(this, outingId, boundary, DriveModeLogic.ORIGIN_MANUAL)) {
                Toast.makeText(this, "ドライブを開始できませんでした", Toast.LENGTH_SHORT).show()
                refreshDriveStatus()
                return
            }
            if (!MascotService.isRunning) {
                MascotService.start(this)
            }
            IntercomRecorder.appendDriveOuting(
                this, IntercomType.DRIVE_OUTING_STARTED,
                outingId, DriveModeLogic.ORIGIN_MANUAL, stamp = boundary
            )
            Toast.makeText(
                this,
                "ドライブモード開始。インカムで声が届くよ",
                Toast.LENGTH_SHORT
            ).show()
        }
        MascotService.notifyVoiceAutoplayChanged(this)
        refreshDriveStatus()
        refreshWalkStatus()
    }

    private fun refreshDriveStatus() {
        refreshTalkIntervalButtons()
        refreshTalkLengthButtons()
        refreshTalkStatus()
        if (!::driveStatusText.isInitialized) return
        val active = Prefs.isDriveActive(this)
        val locationDiagnostic =
            Prefs.foregroundLocationDiagnostic(this)
        val locationWarning = locationDiagnostic
            ?.takeIf {
                VoiceAutoplayLogic
                    .shouldShowForegroundLocationDiagnostic(
                        Prefs.isResidentEnabled(this), it) &&
                    it.contains("位置なしで常駐中") &&
                    (active || Prefs.isDriveAutoStart(this))
            }
        driveStatusText.text = (if (active) {
            val started = Prefs.driveStartedAtMs(this)
            val minutes = if (started > 0L) {
                ((System.currentTimeMillis() - started) / 60_000L)
                    .coerceAtLeast(0L)
            } else {
                0L
            }
            "おでかけ中（${minutes}分）" +
                (if (Prefs.isDriveConfirmed(this)) "・走行確定" else "")
        } else {
            "止まってるよ" +
                (if (Prefs.isDriveAutoStart(this)) "・自動開始オン" else "・手動のみ")
        }) + (locationWarning?.let { "\n$it" } ?: "")
        driveToggleButton.text =
            if (active) "ドライブ終了" else "ドライブ開始"
    }

    private fun motionPackCard() = settingsCard().apply {
        motionStatus = label("", 13f, MUTED)
        addView(motionStatus)
        motionDownloadButton = actionButton("今すぐ取得（モバイル通信でも）") {
            val progress = motionDownloader.pack.progress()
            if (progress.available < progress.total) {
                val remainingMb = "%.1f".format(progress.remainingBytes / 1_000_000.0)
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("残り約 ${remainingMb} MB を取得します。モバイル通信を使用する場合があります。")
                    .setNegativeButton("キャンセル", null)
                    .setPositiveButton("取得する") { _, _ -> motionDownloader.start(ignoreMetered = true) }
                    .show()
            }
        }
        addView(motionDownloadButton, fullWidth(8))
    }

    private fun refreshMotionStatus() {
        if (!::motionStatus.isInitialized) return
        val progress = motionDownloader.pack.progress()
        motionStatus.text =
            "追加モーション: ${progress.total}件中 ${progress.available}件 取得済み（Wi-Fi接続時に自動で取得）"
        motionDownloadButton.isEnabled = progress.available < progress.total
    }

    private fun header() = row().apply {
        setPadding(dp(4), dp(4), dp(4), dp(6))
        addView(SettingsIcon(this@MainActivity, SettingsIcon.Kind.MASCOT, ACCENT).apply {
            background = rounded(0xFFE2D6F7.toInt(), 24, Color.WHITE, 4)
            // The icon and adjacent title name the same app.
            contentDescription = "みゅーちゃんのアイコン"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
        addView(column().apply {
            addView(heading("みゅーちゃん常駐", 22f))
            addView(label("設定　v${BuildConfig.VERSION_NAME}", 13f, MUTED).apply {
                contentDescription = "設定　v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）"
            })
        }, weighted())
    }

    private fun statusCard() = settingsCard().apply {
        val status = row()
        statusDot = View(this@MainActivity)
        status.addView(statusDot, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
        statusText = heading("", 18f)
        status.addView(statusText, weighted())
        statusSize = label("", 13f, MUTED)
        status.addView(statusSize)
        addView(status)

        val actions = row()
        visibilityButton = actionButton("隠す", height = 64, action = ::toggleVisibility)
        val resetButton = actionButton("隅に戻す", height = 64) {
            val cornerLabel = Prefs.homeCornerLabel(Prefs.homeCorner(this@MainActivity))
            MascotService.resetPosition(this@MainActivity)
            Toast.makeText(this@MainActivity, "位置を${cornerLabel}に戻しました", Toast.LENGTH_SHORT).show()
        }
        setButtonIcon(resetButton, SettingsIcon.Kind.CORNER)
        serviceButton = actionButton("止める", height = 64, action = ::toggleService)
        addButtonGroup(actions, listOf(visibilityButton, resetButton, serviceButton))
        addView(actions, fullWidth(14))
    }

    private data class PermissionRow(val icon: SettingsIcon, val button: Button, val granted: () -> Boolean)

    private fun permissionCard() = settingsCard(color = 0xFFFFF7E8.toInt()).apply {
        permissionCardView = this
        addView(row().apply {
            addView(heading("許可"))
            permissionSummary = label("", 13f, AMBER).apply { setPaddingRelative(dp(8), 0, 0, 0) }
            addView(permissionSummary)
        })
        addView(permissionRow("通知を読む", null, ::hasNotificationAccess) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }, fullWidth(12))
        addView(permissionRow("ほかのアプリの上に出る", null, { Settings.canDrawOverlays(this@MainActivity) }) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }, fullWidth(2))
        addView(permissionRow("開いているアプリを知る", "通知元アプリを開いている間だけ隠れる", ::hasUsageAccess) {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                Toast.makeText(this@MainActivity, "一覧から「みゅーちゃん常駐」を選んで許可してください", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "設定画面を開けませんでした", Toast.LENGTH_SHORT).show()
            }
        }, fullWidth(2))
    }

    private fun permissionRow(title: String, desc: String?, granted: () -> Boolean, action: () -> Unit) =
        row().apply {
            minimumHeight = dp(48)
            val icon = SettingsIcon(this@MainActivity, SettingsIcon.Kind.MISSING, AMBER)
            addView(icon, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(10) })
            addView(rowLabels(title, desc, descColor = AMBER), weighted())
            val button = actionButton("許可する", INK, Color.WHITE, radius = 24, action = action)
            button.contentDescription = "${title}、許可する"
            addView(button, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            permissionRows += PermissionRow(icon, button, granted)
        }

    private fun appearanceCard() = settingsCard("見た目").apply {
        val sizeRow = row()
        val sizeLabel = label("大きさ", bold = true)
        sizeRow.addView(sizeLabel, weighted())
        sizeText = label("", color = ACCENT, bold = true)
        sizeRow.addView(sizeText)
        addView(sizeRow, fullWidth(16))

        sizeSeek = SeekBar(this@MainActivity).apply {
            id = View.generateViewId()
            sizeLabel.labelFor = id
            max = SETTINGS_MAX_SIZE - Prefs.MIN_SIZE_DP
            minimumHeight = dp(48)
            progressTintList = ColorStateList.valueOf(ACCENT)
            thumbTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(BORDER)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) changeSize(Prefs.MIN_SIZE_DP + progress)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    // A legacy size above the slider range initially puts the thumb at the maximum.
                    if (progress == max && Prefs.mascotSizeDp(this@MainActivity) > SETTINGS_MAX_SIZE) {
                        changeSize(SETTINGS_MAX_SIZE)
                    }
                }
            })
        }
        addView(sizeSeek)
        val presetRow = row()
        listOf(Prefs.MIN_SIZE_DP to "豆粒", 96 to "小さめ", 128 to "ふつう").forEach { (size, name) ->
            presets += size to actionButton(name) { changeSize(size) }
        }
        addButtonGroup(presetRow, presets.map { it.second })
        addView(presetRow, fullWidth(10))
        addPreferenceSwitch(
            this, "上のほうでは透ける", "触っている間と吹き出しの間は戻る",
            { Prefs.isTopFadeEnabled(this@MainActivity) }, topMargin = 16
        ) {
            Prefs.setTopFadeEnabled(this@MainActivity, it)
            MascotService.notifyTopFadeChanged(this@MainActivity)
        }
    }

    private fun changeSize(size: Int) {
        Prefs.setMascotSizeDp(this, size)
        MascotService.notifySizeChanged(this)
        refreshMascotStatus()
    }

    private fun notificationCard() = settingsCard("通知").apply {
        // Tapping the row opens the same picker as 詳しい設定 > 吹き出しにするアプリを変える.
        val target = row().apply {
            background = buttonBackground(SOFT, 16)
            minimumHeight = dp(56)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { showAppPicker() }
        }
        targetInitial = label("", 15f, ACCENT, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(Color.WHITE, 10)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        target.addView(targetInitial, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(12) })
        val texts = column()
        texts.addView(label("吹き出しにするアプリ", 13f, MUTED))
        targetText = label("", 15f, bold = true)
        texts.addView(targetText)
        target.addView(texts, weighted())
        target.addView(SettingsIcon(this@MainActivity, SettingsIcon.Kind.RIGHT, ACCENT), LinearLayout.LayoutParams(dp(18), dp(18)))
        addView(target, fullWidth(12))
        addPreferenceSwitch(
            this, "出たら通知欄から消す", "作業中などの状態の通知は残す",
            { Prefs.isAutoDismissEnabled(this@MainActivity) }, topMargin = 12
        ) { Prefs.setAutoDismissEnabled(this@MainActivity, it) }
        // sub 5439: 次の予定の残り分表示。予定は端末の中だけで読む。
        addView(
            actionButton("カレンダーの許可（次の予定の残り分表示用・任意）", height = 56) {
                requestPermissions(
                    arrayOf(Manifest.permission.READ_CALENDAR),
                    REQUEST_CALENDAR_PERMISSION
                )
            },
            fullWidth(12)
        )
        addView(
            label(
                "予定の30分前から、残り分をライブ表示に出すよ。" +
                    "降りる駅が出ている間はそっちが優先で、" +
                    "ロック画面では予定名は出さないよ",
                13f, MUTED
            ),
            fullWidth(8)
        )
    }

    private fun advancedCard() = settingsCard(inset = 0).apply {
        val advanced = column().apply { setPadding(dp(18), 0, dp(18), dp(18)) }
        setAdvancedOpen = addDisclosure(this, "詳しい設定", advanced, false)
        with(advanced) {
            addPreferenceSwitch(
                this, "画面のボタンを避ける", "ボタンの位置だけを読む。文字は読まない",
                { Prefs.isScreenAvoidanceEnabled(this@MainActivity) }
            ) {
                Prefs.setScreenAvoidanceEnabled(this@MainActivity, it)
                MascotService.notifyAvoidanceChanged(this@MainActivity)
            }
            val avoidance = actionRow(
                "ユーザー補助で画面回避を有効にする",
                "吹き出しとステータス表示の回避には Android 側の設定も必要です", "未有効"
            ) {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    Toast.makeText(this@MainActivity, "一覧から「みゅーちゃん常駐 画面回避」を選んで ON にしてください", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "設定画面を開けませんでした", Toast.LENGTH_SHORT).show()
                }
            }
            avoidancePermValue = requireNotNull(avoidance.value)
            addView(avoidance.root)
            addView(actionButton("残った「承認待ち」を消す", fill = Color.WHITE, action = ::chooseApprovalToClear).apply {
                background = buttonBackground(Color.WHITE, 14, BORDER)
            }, fullWidth(12))
            addPreferenceSwitch(
                this, "隅フリック", "ドラッグ中に画面の隅へ素早くフリックすると、その隅へ移動します",
                { Prefs.isCornerFlickEnabled(this@MainActivity) }
            ) { Prefs.setCornerFlickEnabled(this@MainActivity, it) }
            addPreferenceSwitch(
                this, "操作のたびに知らせる", "サイズ変更と長押しでの最小化・復帰を知らせます",
                { Prefs.isOperationToastEnabled(this@MainActivity) }
            ) { Prefs.setOperationToastEnabled(this@MainActivity, it) }
            addView(actionRow("中継", "グロー中継の送り先と読み取り鍵", null, ::showGlowRelaySettings).root)
            // v3.9.85 (sub 3384): 声の3状態。自動再生オン＋イヤホンだけオフ＝
            // スピーカー、オン＋オン＝イヤホンだけ、オフ＝オフ。
            // 常駐通知の「声切替」と同じ状態を共有する。
            addPreferenceSwitch(
                this, "音声自動再生",
                "届いた声を自動で再生します。スピーカー再生時はマナー・おやすみ・音量0で保留し、通話中は常に保留します。イヤホン接続中はマナーでも鳴ります",
                { Prefs.isVoiceAutoplayEnabled(this@MainActivity) }
            ) {
                Prefs.setVoiceAutoplayEnabled(this@MainActivity, it)
                MascotService.notifyVoiceAutoplayChanged(this@MainActivity)
            }
            // v3.9.109 (sub 3522): 声の音量。既定80%（従来100%から
            // 一段下げた）、30〜100%で調整。イヤホン／スピーカー共通。
            val voiceVolumeRow = row()
            val voiceVolumeLabel = label("声の音量", bold = true)
            voiceVolumeRow.addView(voiceVolumeLabel, weighted())
            voiceVolumeText = label(
                "${Prefs.voiceVolumePercent(this@MainActivity)}%",
                color = ACCENT, bold = true
            )
            voiceVolumeRow.addView(voiceVolumeText)
            addView(voiceVolumeRow, fullWidth(12))
            voiceVolumeSeek = SeekBar(this@MainActivity).apply {
                id = View.generateViewId()
                voiceVolumeLabel.labelFor = id
                max = VoiceAutoplayLogic.VOICE_VOLUME_MAX_PERCENT -
                    VoiceAutoplayLogic.VOICE_VOLUME_MIN_PERCENT
                progress = Prefs.voiceVolumePercent(this@MainActivity) -
                    VoiceAutoplayLogic.VOICE_VOLUME_MIN_PERCENT
                minimumHeight = dp(48)
                progressTintList = ColorStateList.valueOf(ACCENT)
                thumbTintList = ColorStateList.valueOf(ACCENT)
                progressBackgroundTintList = ColorStateList.valueOf(BORDER)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val percent = VoiceAutoplayLogic.VOICE_VOLUME_MIN_PERCENT + progress
                        Prefs.setVoiceVolumePercent(this@MainActivity, percent)
                        voiceVolumeText.text = "${percent}%"
                    }

                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            addView(voiceVolumeSeek)
            addView(
                label("イヤホン・スピーカー共通。次に再生する声から効きます", 13f, MUTED),
                fullWidth(2)
            )
            // sub 4845: 好きな時に声を一時停止する。常駐通知・
            // 再生中通知のボタンと同じ状態を共有する。
            addPreferenceSwitch(
                this, "声を一時停止",
                "オンの間は声を再生しません（ポッドキャスト等の間用）。その間に届いた声は溜まりますが、再開時に流す／要約／キュー削除を選べます",
                { Prefs.isVoiceManualPaused(this@MainActivity) }
            ) {
                MascotService.setVoiceManualPaused(this@MainActivity, it)
            }
            // sub 5247: 動画・ポッドキャストは声の間だけ一時停止。
            addPreferenceSwitch(
                this, "動画・ポッドキャストを一時停止",
                "動画やポッドキャスト、TikTok・Instagram・Xの再生は、声を流す間だけ止めて終わったら再開します（Instagramの音楽も止まります）。音楽アプリの曲は今までどおり裏で小さく流れます。オフなら全部裏で小さく流れます",
                { Prefs.isPauseVideoPodcastEnabled(this@MainActivity) }
            ) {
                Prefs.setPauseVideoPodcastEnabled(this@MainActivity, it)
            }
            // sub 5394: 再接続で自動作成された復帰要約をそのまま
            // 流すか、既存のキュー確認で選ぶか。既定ON（従来どおり）。
            addPreferenceSwitch(
                this, "再接続時に要約を自動で流す",
                "イヤホンを繋ぎ直した時、聞こえなかった間の要約を自動で流します。オフなら流す／要約／キュー削除を通知で選べます（答えない間は保留。原文の声が残っていない分は「流す」では流れません）",
                { Prefs.isReconnectSummaryAutoPlayEnabled(this@MainActivity) }
            ) {
                Prefs.setReconnectSummaryAutoPlayEnabled(this@MainActivity, it)
                MascotService.notifyVoiceAutoplayChanged(this@MainActivity)
            }
            addPreferenceSwitch(
                this, "イヤホン接続中だけ再生",
                "オフならイヤホンなしでもスピーカーで再生します。バイクインカムDT01でも鳴ります",
                { Prefs.isVoiceEarphonesOnly(this@MainActivity) }
            ) {
                Prefs.setVoiceEarphonesOnly(this@MainActivity, it)
                MascotService.notifyVoiceAutoplayChanged(this@MainActivity)
            }
            // v3.9.92 (sub 3434): イヤホンをその日初めてつけた時だけの挨拶。
            // v3.9.115 (sub 3616): 対象はペアリング済み機器から複数選択。
            // 未設定の間は従来どおり WF-1000XM5 が既定。
            addPreferenceSwitch(
                this, "イヤホン挨拶",
                "選んだイヤホンをその日初めてつけた時だけ、日付・天気・気温を優先して流します。溜まった音声は流すか通知で聞きます",
                { Prefs.isEarphoneStartEnabled(this@MainActivity) }
            ) {
                Prefs.setEarphoneStartEnabled(this@MainActivity, it)
                MascotService.notifyVoiceAutoplayChanged(this@MainActivity)
            }
            // v3.9.108 (sub 3518): 接続検知から挨拶までのラグ。
            // Bluetooth接続後、実際にイヤホンをつけるまでの時間ぶん待つ。
            earphoneGreetingDelayRow = actionRow(
                "イヤホン接続後のラグ",
                "接続を検知してから挨拶・溜まった音声を流すまでの待ち時間",
                greetingDelayLabel(Prefs.earphoneStartDelaySec(this@MainActivity)),
                ::showGreetingDelayPicker
            )
            addView(earphoneGreetingDelayRow!!.root)
            earphoneGreetingDeviceRow = actionRow(
                "イヤホン挨拶の対象",
                "ペアリング済みの機器から複数選べます。未設定の間はWF-1000XM5が対象です",
                Prefs.earphoneStartDeviceLabel(this@MainActivity),
                ::showGreetingDevicePicker
            )
            addView(earphoneGreetingDeviceRow!!.root)
            // v3.9.86 (sub 3405): スマホ通知の読み上げ。音声自動再生が
            // オンの間だけ、通知を中継へ送って煽りコメント付きで読む。
            addPreferenceSwitch(
                this, "スマホ通知も読み上げる",
                "音声自動再生がオンの間、スマホに来た通知を煽りコメント付きで読み上げます。通知の内容は中継と自分の環境内だけで処理され、中継の記録は読み上げ後まもなく消えます",
                { Prefs.isNotifyVoiceEnabled(this@MainActivity) }
            ) { Prefs.setNotifyVoiceEnabled(this@MainActivity, it) }
            deviceTtsSwitch = addSwitchRow(
                this, "端末の声で通知を読み上げる",
                "中継を設定していない端末で、端末に入っている読み上げの声を使います。ロック中は、ロック画面に中身が出る通知だけ読みます。",
                Prefs.isDeviceTtsEnabled(this@MainActivity)
            ) {
                Prefs.setDeviceTtsEnabled(this@MainActivity, it)
                refreshDeviceTts()
                refreshEdgePeekDiagnostics()
            }
            deviceTtsNote = label("中継を設定している間は使いません", 13f, MUTED)
            addView(deviceTtsNote)
            val deviceTtsTest = actionButton("試し読み") {
                val reason = DeviceTts.blockReason(this@MainActivity)
                if (reason != null) {
                    Toast.makeText(this@MainActivity, reason, Toast.LENGTH_SHORT).show()
                } else {
                    DeviceTts.speak(this@MainActivity, "通知の読み上げを試しています")
                }
            }
            addView(deviceTtsTest, fullWidth(4))
            // v4.0.24 (sub 5142): 深いDozeではWakeLockと
            // ネットワークが無視されるため、画面スリープ中も
            // 普通に流すには電池最適化の除外が効く。除外は
            // 本人がここから選んだ時だけシステムへ要求する。
            batteryOptimizationRow = actionRow(
                "画面スリープ中の再生",
                "電池の最適化から外すと、画面が消えたままでも声が届きやすくなります。電池の減りは少し増えます",
                VoiceAutoplayLogic.batteryOptimizationLabel(
                    isIgnoringBatteryOptimizations()),
                ::requestBatteryOptimizationExemption
            )
            addView(batteryOptimizationRow!!.root)
            // v3.9.82 (sub 3364): 音声自動再生の診断（最終確認時刻・検知・取得結果）。
            voiceDiagnostic = label("", 12f, MUTED)
            addView(voiceDiagnostic, fullWidth(4))
            intercomSettings = IntercomSettings(this@MainActivity)
            addView(intercomSettings.card.apply {
                background = rounded(Color.WHITE, 18, BORDER)
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }, fullWidth(8))
            addPreferenceSwitch(
                this, "詳しい記録", "オンの間は通知の分類診断ログに通知文面の冒頭も残します",
                { Prefs.isVerboseDiagLogEnabled(this@MainActivity) }
            ) { Prefs.setVerboseDiagLogEnabled(this@MainActivity, it) }
            val corner = actionRow("表示コーナー", null, null, ::showCornerPicker)
            cornerTitle = corner.title
            addView(corner.root)
            addView(actionRow("吹き出しにするアプリを変える", null, null, ::showAppPicker).root)
            // 仮置き(sub 2206)
            addView(actionRow("吹き出しのタップ", "従来／透過窓／転送", null, ::showBubbleTouchPicker).root)
            addView(actionRow("テスト表示", "吹き出しのサンプルを表示します", null, ::showTestBubble).root)
            addView(label("最小化中・端に隠れている間・ステータス表示中も不透明になります。", 13f, MUTED))
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean = try {
        (getSystemService(POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(packageName) == true
    } catch (_: Exception) {
        false
    }

    private fun requestBatteryOptimizationExemption() {
        if (isIgnoringBatteryOptimizations()) {
            Toast.makeText(
                this, "もう電池の最適化から外れているよ",
                Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try {
                startActivity(Intent(
                    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(
                    this, "電池の設定を開けなかったよ",
                    Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showTestBubble() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "先に「ほかのアプリの上に出る」を許可してください", Toast.LENGTH_LONG).show()
            return
        }
        if (!MascotService.isRunning) {
            MascotService.start(this)
        } else if (Prefs.isHidden(this)) {
            MascotService.show(this)
        }
        MascotService.showSpeech(this, "みゅーちゃん", "テスト表示だよ！ 吹き出しがちゃんと出てるかな？")
    }

    private data class Gesture(val kind: GestureDiagram.Kind, val title: String, val description: String)

    private fun gestureCard() = settingsCard(inset = 0).apply {
        val content = column().apply { setPadding(dp(18), 0, dp(18), dp(18)) }
        addDisclosure(this, "さわり方", content, true) { open ->
            gesturesOpen = open
            updateGesturePlayback()
        }
        listOf(
            Gesture(GestureDiagram.Kind.TAP, "1回タップ", "押した感じが出るだけ"),
            Gesture(GestureDiagram.Kind.DOUBLE_TAP, "ダブルタップ", "Muse を開く"),
            Gesture(GestureDiagram.Kind.DRAG, "ドラッグ", "動かすと隅へ吸いつく"),
            Gesture(GestureDiagram.Kind.PINCH, "ピンチ・ダブルタップ後に上下", "大きさを変える"),
            Gesture(GestureDiagram.Kind.HOLD, "長押し", "小さくする ⇄ 元の大きさ"),
            Gesture(GestureDiagram.Kind.EDGE, "上の隅で外へ払う", "端に隠れる。内へ払うと戻る"),
            Gesture(GestureDiagram.Kind.BUBBLE, "吹き出しを横に払う", "いっしょに動く")
        ).chunked(2).forEach { pair ->
            val gridRow = row().apply { gravity = Gravity.TOP }
            pair.forEachIndexed { index, gesture ->
                gridRow.addView(gestureTile(gesture), weighted(if (index == 0) 0 else 8))
            }
            if (pair.size == 1) gridRow.addView(View(this@MainActivity), weighted(8))
            content.addView(gridRow, fullWidth(8))
        }
        listOf(
            "設定で隠した後は、通知欄の「みゅーちゃんは待機中」から呼び戻せます。",
            "使用状況アクセスを許可すると、通知元アプリを閉じたときに自動で戻ります。",
            "透過窓で払うときは細い帯を使います。省略文は従来方式ではタップ、透過窓と転送では▾で展開できます。",
            "キャラの透明な余白は反応しません。端に隠れている間もダブルタップが使えます。",
            "Android 9以降は本体がアニメーションし、それより前は静止画がゆらぎます。",
            "待機・作業中・通常メッセージの動きはランダムです。作業中は8種類あり、処理中通知を最後に確認してから約30秒で待機に戻ります。状態は通知から読み取ります。",
            "文頭タグ（#乗り換えなど）の専用の動きは吹き出しが出ている間だけです。ブラウザ操作中は専用の動きと操作文が出ます。"
        ).forEach { content.addView(label(it, 13f, MUTED), fullWidth(8)) }
    }

    private fun edgePeekDiagnosticsCard() = settingsCard("端に隠す：診断").apply {
        cornerReleaseDiagnostic = label("", 12f, MUTED)
        peekLayoutDiagnostic = label("", 12f, MUTED)
        bubbleTapDiagnostic = label("", 12f, MUTED)
        addView(cornerReleaseDiagnostic, fullWidth(8))
        addView(peekLayoutDiagnostic, fullWidth(4))
        addView(bubbleTapDiagnostic, fullWidth(4))
    }

    private fun refreshDeviceTts() {
        val configured = RelayCredentials.hasSavedGlow(this)
        deviceTtsSwitch.isEnabled = !configured
        deviceTtsSwitch.alpha = if (configured) 0.4f else 1f
        deviceTtsNote.visibility = if (configured) View.VISIBLE else View.GONE
    }

    private fun refreshEdgePeekDiagnostics() {
        cornerReleaseDiagnostic.text = Prefs.edgePeekDiagnostic(this, Prefs.KEY_CORNER_RELEASE_DIAGNOSTIC)
            ?: "指を離したときの記録：まだありません"
        peekLayoutDiagnostic.text = Prefs.edgePeekDiagnostic(this, Prefs.KEY_PEEK_LAYOUT_DIAGNOSTIC)
            ?: "ひょっこり：まだ記録がありません"
        bubbleTapDiagnostic.text = listOfNotNull(
            Prefs.edgePeekDiagnostic(this, Prefs.KEY_BUBBLE_TAP_DIAGNOSTIC),
            Prefs.edgePeekDiagnostic(this, Prefs.KEY_BUBBLE_PAGE_DIAGNOSTIC)
        ).joinToString("\n").ifEmpty { "吹き出しタップ：まだ記録がありません" }
        if (::voiceDiagnostic.isInitialized) {
            val voiceText = listOfNotNull(
                Prefs.edgePeekDiagnostic(this, Prefs.KEY_VOICE_DIAGNOSTIC),
                Prefs.edgePeekDiagnostic(this, Prefs.KEY_LIVE_NOTIFICATION_DIAGNOSTIC),
                Prefs.edgePeekDiagnostic(this, Prefs.KEY_NOTIFY_VOICE_DIAGNOSTIC),
                // sub 4078: 常駐停止後は古い診断を出さない
                // （更新前の版が残した分も含む）。
                Prefs.foregroundLocationDiagnostic(this)
                    ?.takeIf {
                        VoiceAutoplayLogic
                            .shouldShowForegroundLocationDiagnostic(
                                Prefs.isResidentEnabled(this), it)
                    }
            ).joinToString("\n")
            val state = if (Prefs.isDeviceTtsEnabled(this)) "オン" else "オフ"
            val result = Prefs.edgePeekDiagnostic(this, Prefs.KEY_DEVICE_TTS_DIAGNOSTIC)
                ?: "まだ記録がありません"
            voiceDiagnostic.text = voiceText.ifEmpty {
                "音声自動再生：まだ記録がありません（常駐サービス開始後に15秒ごとに更新）"
            } + "\n端末の声：$state・$result"
        }
    }

    private fun gestureTile(gesture: Gesture) = column().apply {
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = rounded(SOFT, 16)
        val diagram = GestureDiagram(this@MainActivity, gesture.kind).apply { background = rounded(Color.WHITE, 12) }
        diagrams += diagram
        addView(diagram, LinearLayout.LayoutParams(-1, dp(64)))
        addView(label(gesture.title, 13f, MUTED), fullWidth(8))
        addView(label(gesture.description, bold = true), fullWidth(2))
    }

    override fun onStart() {
        super.onStart()
        intercomSettings.start()
        Prefs.registerDiagnosticListener(this, diagnosticListener)
        refreshEdgePeekDiagnostics()
    }

    override fun onResume() {
        super.onResume()
        // sub 4060: 設定画面が前に出た時に前面サービスの種別を
        // 付け直す。裏起動で location が付かなかった分をここで拾う。
        MascotService.notifyVoiceAutoplayChanged(this)
        batteryOptimizationRow?.value?.text =
            VoiceAutoplayLogic.batteryOptimizationLabel(
                isIgnoringBatteryOptimizations())
        refreshDriveStatus()
        refreshWalkStatus()
        refreshDeviceTts()
        refreshStatus()
        refreshMotionStatus()
        intercomSettings.resume()
        resumed = true
        updateGesturePlayback()
        settingsScroll.postDelayed(updateStatus, 500)
    }

    override fun onPause() {
        resumed = false
        updateGesturePlayback()
        settingsScroll.removeCallbacks(updateStatus)
        super.onPause()
    }

    private fun updateGesturePlayback() {
        diagrams.forEach { it.setPlaying(resumed && gesturesOpen) }
    }

    override fun onStop() {
        Prefs.unregisterDiagnosticListener(this, diagnosticListener)
        intercomSettings.stop()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIntercomIfRequested(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == IntercomSettings.REQUEST_PERMISSION) {
            intercomSettings.permissionResult(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        }
        if (requestCode == REQUEST_DRIVE_LOCATION_PERMISSION) {
            // sub 4060: 位置許可が付いた直後にも種別を付け直す。
            MascotService.notifyVoiceAutoplayChanged(this)
            refreshDriveStatus()
        }
        if (requestCode == REQUEST_CALENDAR_PERMISSION) {
            if (grantResults.firstOrNull() ==
                PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(
                    this,
                    "次の予定の残り分を表示するよ",
                    Toast.LENGTH_SHORT
                ).show()
                MascotService.notifyVoiceAutoplayChanged(this)
            } else {
                Toast.makeText(
                    this,
                    "許可が無い間は予定の残り分は出さないよ",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        if (requestCode == REQUEST_GREETING_DEVICE_PERMISSION) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                showGreetingDevicePicker()
            } else {
                Toast.makeText(
                    this,
                    "機器を選ぶには「付近のデバイス」の許可が必要です",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openIntercomIfRequested(intent: Intent) {
        if (!intent.getBooleanExtra(MascotService.EXTRA_OPEN_INTERCOM, false)) return
        intent.removeExtra(MascotService.EXTRA_OPEN_INTERCOM)
        setAdvancedOpen(true)
        settingsScroll.post {
            val bounds = android.graphics.Rect()
            intercomSettings.card.getDrawingRect(bounds)
            settingsScroll.offsetDescendantRectToMyCoords(intercomSettings.card, bounds)
            settingsScroll.smoothScrollTo(0, bounds.top)
        }
    }

    // v3.9.83 (sub 3369): ペアリングコードを中継サーバーで交換して
    // 宛先と読み取り鍵を受け取る。失敗時は null（コード違い・期限
    // 切れ・通信失敗を区別しない）。鍵はログにも画面にも出さない。
    private fun exchangePairingCode(
        enteredUrl: java.net.URL, code: String
    ): RelayCredentials.Config? {
        return try {
            val exchangeUrl = RelayFallbackLogic.resolve(
                enteredUrl, "/pairing/exchange")
            val connection = exchangeUrl.openConnection()
                as java.net.HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 5_000
                connection.readTimeout = 10_000
                connection.setRequestProperty(
                    "Content-Type", "application/json")
                // 既定UAだと Cloudflare のエッジに弾かれることがある。
                connection.setRequestProperty(
                    "User-Agent", MascotService.GLOW_RELAY_USER_AGENT)
                connection.doOutput = true
                val payload = org.json.JSONObject()
                    .put("code", code).toString()
                connection.outputStream.use {
                    it.write(payload.toByteArray(Charsets.UTF_8))
                }
                if (connection.responseCode !=
                    java.net.HttpURLConnection.HTTP_OK) {
                    return null
                }
                val body = connection.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (total < buffer.size) {
                        val read = input.read(buffer, total, buffer.size - total)
                        if (read < 0) break
                        total += read
                    }
                    if (total >= buffer.size) return null
                    String(buffer, 0, total, Charsets.UTF_8)
                }
                val json = org.json.JSONObject(body)
                if (!json.optBoolean("ok")) return null
                val url = RelayCredentials.httpsUrl(json.optString("url"))
                    ?: return null
                // 交換先と違うオリジンの宛先は受け付けない（以後の
                // ポーリングで読み取り鍵が別ホストへ送られるのを防ぐ）。
                if (url.host != enteredUrl.host || url.port != enteredUrl.port) {
                    return null
                }
                val readKey = json.optString("read_key")
                if (!RelayCredentials.validKey(readKey)) return null
                RelayCredentials.Config(url, readKey)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun showGlowRelaySettings() {
        val purpose = RelayCredentials.Purpose.GLOW
        val saved = RelayCredentials.read(this, purpose)
        val address = EditText(this).apply {
            hint = "宛先（https://…/state）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            // v3.9.83 (sub 3369): 未設定時は既定の中継先を入れておく。
            // ペアリングコードの交換先もこの宛先のホストから導く。
            setText(saved?.url?.toExternalForm() ?: DEFAULT_RELAY_STATE_URL)
        }
        // v3.9.83 (sub 3369): ペアリングコード入力。ぼくが発行した
        // 8桁コード（10分有効・1回限り）を入れると読み取り鍵を
        // 受け取って暗号化保存する。鍵そのものを手で写す必要はない。
        // 予備中継URLと自動切替（sub3770）。主が落ちたら予備へ、
        // 復旧したら予備の残りを捌いて主へ戻る。自動切替を切ると
        // 宛先欄の先へ手動固定になる（従来の手動切替）。
        // 鍵は主と共用。既知ペアでは予備URLが自動で入る。
        val standbyAddress = EditText(this).apply {
            hint = "予備中継URL（任意、https://…/state）"
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setText(saved?.standbyUrl?.toExternalForm().orEmpty())
        }
        val autoFailoverSwitch = Switch(this).apply {
            text = "主が落ちたら予備へ自動切替"
            isChecked = saved?.autoFailover ?: true
        }
        val pairingCode = EditText(this).apply {
            hint = "ペアリングコード（8桁）"
            inputType = InputType.TYPE_CLASS_NUMBER
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine()
        }
        val pairingButton = Button(this).apply {
            text = "コードで設定する"
        }
        val key = EditText(this).apply {
            hint = if (saved == null) "読み取り鍵" else "読み取り鍵（保存済み）"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setSingleLine()
        }
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(pairingCode)
            addView(pairingButton)
            addView(address)
            addView(standbyAddress)
            addView(autoFailoverSwitch)
            addView(key)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("グロー中継の送り先")
            .setView(fields)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("保存", null)
        if (saved != null) {
            builder.setNeutralButton("消す") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("グロー中継の宛先と読み取り鍵を消しますか？")
                    .setNegativeButton("やめる", null)
                    .setPositiveButton("消す") { _, _ ->
                        if (RelayCredentials.clear(this, purpose)) {
                            refreshDeviceTts()
                            MascotService.notifyGlowRelaySettingsChanged(this)
                        } else {
                            Toast.makeText(this, "中継の設定を消せませんでした", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .show()
            }
        }
        val dialog = builder.show()
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        pairingButton.setOnClickListener {
            val code = pairingCode.text.toString().trim()
            if (!code.matches(Regex("\\d{8}"))) {
                pairingCode.error = "8桁のコードを入力してください"
                return@setOnClickListener
            }
            val enteredUrl = RelayCredentials.httpsUrl(address.text.toString())
            if (enteredUrl == null) {
                address.error = "HTTPS の宛先を入力してください"
                return@setOnClickListener
            }
            pairingButton.isEnabled = false
            pairingButton.text = "確認中…"
            // 交換中は保存・消す・キャンセルとの競合を避ける。
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false
            dialog.setCancelable(false)
            Thread {
                val config = exchangePairingCode(enteredUrl, code)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    // v4.0.5 P2-4: 予備URLの引き継ぎは同じホストへの
                    // 再ペアリングの時だけ。自前中継へペアリングし
                    // 直した時に新しい鍵と通知本文が旧予備ホストへ
                    // 送られる組み合わせを作らない。自動切替は
                    // ダイアログのスイッチの現在値を使う。
                    val inheritedStandbyUrl =
                        RelayFallbackLogic.inheritStandbyOnPairing(
                            saved?.url?.host,
                            saved?.standbyUrl?.toExternalForm(),
                            config?.url?.host
                        )?.let { RelayCredentials.httpsUrl(it) }
                    if (config != null &&
                        RelayCredentials.save(
                            this, purpose,
                            RelayCredentials.Config(
                                config.url, config.key,
                                inheritedStandbyUrl,
                                autoFailoverSwitch.isChecked,
                                standbyOptOut =
                                    inheritedStandbyUrl == null &&
                                        saved?.standbyOptOut == true &&
                                        saved?.url?.host == config.url.host)
                        )
                    ) {
                        refreshDeviceTts()
                        MascotService.notifyGlowRelaySettingsChanged(this)
                        Toast.makeText(
                            this, "中継の設定が入ったよ", Toast.LENGTH_SHORT
                        ).show()
                        dialog.dismiss()
                    } else {
                        pairingButton.isEnabled = true
                        pairingButton.text = "コードで設定する"
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = true
                        dialog.setCancelable(true)
                        pairingCode.error =
                            "コードが合わないか期限切れだよ。新しいコードをもらってね"
                    }
                }
            }.start()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val enteredUrl = RelayCredentials.httpsUrl(address.text.toString())
            if (enteredUrl == null) {
                address.error = "HTTPS の宛先を入力してください"
                return@setOnClickListener
            }
            val url = if (enteredUrl.path.isNullOrEmpty() || enteredUrl.path == "/") {
                java.net.URL(enteredUrl, "/state")
            } else {
                enteredUrl
            }
            val enteredKey = key.text.toString().trim()
            val readKey = enteredKey.ifEmpty {
                saved?.takeIf {
                    it.url.toExternalForm() == url.toExternalForm() ||
                        it.standbyUrl?.toExternalForm() ==
                            url.toExternalForm()
                }?.key.orEmpty()
            }
            if (!RelayCredentials.validKey(readKey)) {
                key.error = "読み取り鍵を入力してください"
                return@setOnClickListener
            }
            val standbyText = standbyAddress.text.toString().trim()
            val standbyUrl = if (standbyText.isEmpty()) {
                null
            } else {
                val parsed = RelayCredentials.httpsUrl(standbyText)
                if (parsed == null) {
                    standbyAddress.error =
                        "HTTPS の予備中継URLを入力してください"
                    return@setOnClickListener
                }
                if (parsed.path.isNullOrEmpty() || parsed.path == "/") {
                    java.net.URL(parsed, "/state")
                } else {
                    parsed
                }
            }
            // 主と予備が同URLでは切替も drain も意味が無い（P3）。
            if (standbyUrl != null &&
                standbyUrl.toExternalForm() == url.toExternalForm()
            ) {
                standbyAddress.error = "予備中継URLが主と同じだよ"
                return@setOnClickListener
            }
            if (RelayCredentials.save(
                    this, purpose,
                    RelayCredentials.Config(
                        url, readKey, standbyUrl,
                        autoFailoverSwitch.isChecked,
                        // 予備URL欄を空にして保存したら明示の
                        // オプトアウトとして既知ペア補完を止める（P3）。
                        standbyOptOut = standbyUrl == null)
                )
            ) {
                refreshDeviceTts()
                MascotService.notifyGlowRelaySettingsChanged(this)
                dialog.dismiss()
            } else {
                key.error = "中継の設定を保存できませんでした"
            }
        }
    }

    private fun chooseApprovalToClear() {
        // v3.9.22: ブラウザ対応必須の要求も同じ一覧で解除できるようにする
        // v3.9.22 レビュー修正（subtask 1076）: 一覧は種別つきで持ち、
        // 解除時にも種別を渡す。承認とブラウザ対応必須で同じ要求IDが
        // あっても、選んだ側だけが解除される。一覧の表示にも種別を
        // 出して取り違えを防ぐ。
        // v3.9.27 レビュー修正（subtask 1264、P2-3）: 対応待ちタグも
        // 同じ一覧に加える。終了タグが届かなかった場合に、未解決IDを
        // 確認して個別に解除できる非常口。通常の解除は終了タグだけ
        // で、ここは本人が手動で消すための経路。
        // 種別: 0=承認、1=ブラウザ対応必須、2=対応待ちタグ
        val entries =
            MascotService.pendingApprovalIds.map { Triple(it, 0, it) } +
                MascotService.pendingBrowserActionIds.map {
                    Triple(it, 1, "$it（ブラウザ対応必須）")
                } +
                MascotService.pendingWaitingTagIds.map {
                    Triple(it, 2, "$it（対応待ちタグ）")
                }
        if (entries.isEmpty()) {
            Toast.makeText(this, "承認待ち・ブラウザ対応必須・対応待ちの表示はありません", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = entries.map { it.third }
        AlertDialog.Builder(this)
            .setTitle("解除する要求を選ぶ")
            .setItems(labels.toTypedArray()) { _, index ->
                val (id, kind, _) = entries[index]
                AlertDialog.Builder(this)
                    .setTitle("承認待ちの表示を解除")
                    .setMessage("要求 $id の表示を解除します。この操作はマスコットの表示だけに反映されます。")
                    .setNegativeButton("キャンセル", null)
                    .setPositiveButton("表示を解除") { _, _ ->
                        when (kind) {
                            2 -> MascotService.clearLocalWaitingTag(this, id)
                            else -> MascotService.clearLocalApproval(
                                this, id, kind == 1
                            )
                        }
                    }
                    .show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun hasUsageAccess(): Boolean {
        return try {
            val appOps = getSystemService(AppOpsManager::class.java)?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
            )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
            )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    /**
     * v3.5.2: 通知アクセス（通知リスナー）の許可状態。
     * v4.0.11 (sub 4017): v4.0.9 のパッケージ改名で旧クラス名の
     * 許可が残っていても今のリスナーは接続しないため、
     * パッケージ名の部分一致ではなくコンポーネント完全一致で見る
     * （許可済みに見えて実際は未接続、を防ぐ）。
     */
    private fun hasNotificationAccess(): Boolean {
        return try {
            val flat = Settings.Secure.getString(
                contentResolver, "enabled_notification_listeners"
            )
            LiveChipLogic.isListenerComponentEnabled(
                flat, packageName, SpeechListener::class.java.name
            )
        } catch (e: Exception) {
            false
        }
    }

    // v3.9.63 (sub 2206): 操作方式の仮選択。 // 仮置き(sub 2206)
    private fun greetingDelayLabel(sec: Int): String =
        if (sec <= 0) "なし" else "${sec}秒"

    /** v3.9.108 (sub 3518): 接続検知から挨拶までのラグ秒数を選ぶ。 */
    private fun showGreetingDelayPicker() {
        val options = intArrayOf(0, 5, 10, 12, 15, 20, 30)
        val labels = options.map { greetingDelayLabel(it) }.toTypedArray()
        AlertDialog.Builder(this)
.setTitle("イヤホン接続後のラグ")
            .setSingleChoiceItems(
                labels, options.indexOf(Prefs.earphoneStartDelaySec(this))
            ) { dialog, which ->
                Prefs.setEarphoneStartDelaySec(this, options[which])
                earphoneGreetingDelayRow?.value?.text =
                    greetingDelayLabel(options[which])
                MascotService.notifyVoiceAutoplayChanged(this)
                dialog.dismiss()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /**
     * イヤホン挨拶の対象をペアリング済み機器から複数選ぶ (sub 3616)。
     * 未設定の間は WF-1000XM5 らしい機器を初期チェックにして既定を
     * 引き継ぐ。保存は「選ぶ」を押した時だけ。
     */
    @android.annotation.SuppressLint("MissingPermission")
    private fun showGreetingDevicePicker() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                REQUEST_GREETING_DEVICE_PERMISSION
            )
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val devices = try {
            adapter?.bondedDevices.orEmpty().map { device ->
                VoiceAutoplayLogic.SelectedDevice(
                    device.address, device.name ?: "名前のない機器"
                )
            }.sortedWith(
                compareByDescending<VoiceAutoplayLogic.SelectedDevice> {
                    VoiceAutoplayLogic.normalizeDeviceName(it.name)
                        .contains("WF1000XM5")
                }.thenBy { it.name.lowercase() }
            )
        } catch (_: SecurityException) {
            emptyList()
        }
        if (devices.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("イヤホン挨拶の対象")
                .setMessage("先にスマホの Bluetooth 設定でイヤホンとペアリングしてください")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("Bluetooth 設定") { _, _ ->
                    startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
                .show()
            return
        }
        val saved = Prefs.earphoneStartDevices(this)
        val checked = BooleanArray(devices.size) { index ->
            if (saved == null) {
                VoiceAutoplayLogic.normalizeDeviceName(devices[index].name)
                    .contains("WF1000XM5")
            } else {
                saved.any { it.address == devices[index].address }
            }
        }
        val labels = devices.map {
            "${it.name}\n…${it.address.orEmpty().takeLast(6)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("イヤホン挨拶の対象")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("選ぶ") { _, _ ->
                val selected = devices.filterIndexed { index, _ -> checked[index] }
                // ペアリング一覧に無い保存済み選択は黙って落とさない。
                val preserved = saved.orEmpty().filter { kept ->
                    devices.none { it.address == kept.address }
                }
                Prefs.setEarphoneStartDevices(this, selected + preserved)
                earphoneGreetingDeviceRow?.value?.text =
                    Prefs.earphoneStartDeviceLabel(this)
                MascotService.notifyVoiceAutoplayChanged(this)
            }
            .show()
    }

    private fun showBubbleTouchPicker() {
        val modes = Prefs.BubbleTouchMode.values()
        val labels = arrayOf("従来（C）", "下へ通す・透過窓（A）", "下へ通す・転送（B、ユーザー補助が必要）")
        AlertDialog.Builder(this)
            .setTitle("吹き出しのタップ")
            .setSingleChoiceItems(labels, modes.indexOf(Prefs.bubbleTouchMode(this))) { dialog, which ->
                Prefs.setBubbleTouchMode(this, modes[which])
                MascotService.notifyBubbleTouchChanged(this)
                dialog.dismiss()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /** v3.5: 表示コーナー（ホームコーナー）の選択ダイアログ。 */
    private fun showCornerPicker() {
        val corners = intArrayOf(
        Prefs.CORNER_BOTTOM_RIGHT,
        Prefs.CORNER_BOTTOM_LEFT,
        Prefs.CORNER_TOP_RIGHT,
        Prefs.CORNER_TOP_LEFT
    )
        val labels = corners.map { Prefs.homeCornerLabel(it)}.toTypedArray()
        val current = Prefs.homeCorner(this)
        AlertDialog.Builder(this)
        .setTitle("表示コーナー（ホームコーナー）")
        .setSingleChoiceItems(labels, corners.indexOf(current)) { dialog, which ->
            val corner = corners[which]
            Prefs.setHomeCorner(this, corner)
            // 選んだらその場でホームコーナーへ移動して結果を見せる
            MascotService.resetPosition(this)
            Toast.makeText(
            this,
            "表示コーナーを${Prefs.homeCornerLabel(corner)}にしました",
            Toast.LENGTH_SHORT
        ).show()
            refreshStatus()
            dialog.dismiss()
        }
        .setNegativeButton("キャンセル", null)
        .show()
    }

    private fun toggleVisibility() {
        if (!MascotService.isRunning) {
            toggleService()
            return
        }
        if (Prefs.isHidden(this)) {
            MascotService.show(this)
            Toast.makeText(this, "呼び戻しました", Toast.LENGTH_SHORT).show()
        } else {
            MascotService.hide(this)
            Toast.makeText(this, "通知に引っ込みました", Toast.LENGTH_SHORT).show()
        }
        refreshMascotStatus()
    }

    private fun toggleService() {
        if (MascotService.isRunning) {
            MascotService.stop(this)
            Toast.makeText(this, "常駐を止めました", Toast.LENGTH_SHORT).show()
        } else {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "先に「ほかのアプリの上に出る」を許可してください", Toast.LENGTH_LONG).show()
                return
            }
            MascotService.start(this)
            Toast.makeText(this, "常駐を開始しました", Toast.LENGTH_SHORT).show()
        }
        refreshMascotStatus()
    }

    private fun showAppPicker() {
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.applicationInfo }
            .filter { it.packageName != packageName }
            .distinctBy { it.packageName }
            .map { it.packageName to pm.getApplicationLabel(it).toString() }
            .sortedBy { it.second.lowercase() }

        if (apps.isEmpty()) {
            Toast.makeText(this, "選択できるアプリが見つかりませんでした", Toast.LENGTH_LONG).show()
            return
        }
        val labels = apps.map { "${it.second}（${it.first}）"}.toTypedArray()
        AlertDialog.Builder(this)
        .setTitle("通知元アプリを選択")
        .setItems(labels) { dialog, which ->
            val (pkg, label) = apps[which]
            Prefs.setTargetPackage(this, pkg, label)
            refreshStatus()
            dialog.dismiss()
        }
        .setNegativeButton("キャンセル", null)
        .show()
    }

    private fun appLabel(pkg: String): String =
    try {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (e: Exception) {
        "アプリ名不明"
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=
            PackageManager.PERMISSION_GRANTED
        ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
    }

    private fun refreshStatus() {
        refreshMascotStatus()
        var missing = 0
        permissionRows.forEach { permission ->
            val granted = permission.granted()
            if (!granted) missing++
            permission.icon.setIcon(
                if (granted) SettingsIcon.Kind.CHECK else SettingsIcon.Kind.MISSING,
                if (granted) 0xFF3FB27F.toInt() else AMBER
            )
            permission.icon.contentDescription = if (granted) "許可済み" else "未許可"
            permission.button.visibility = if (granted) View.GONE else View.VISIBLE
        }
        permissionSummary.text = if (missing == 0) "そろっています" else "あと ${missing} つ"
        permissionCardView.background = rounded(if (missing == 0) Color.WHITE else 0xFFFFF7E8.toInt(), 24)

        val pkg = Prefs.targetPackage(this)
        // With no app chosen, no notification becomes a bubble, so say so instead of naming Muse.
        val app = when (pkg) {
            null -> "まだ選んでいません"
            "com.facebook.aura" -> Prefs.targetAppLabel(this) ?: "Muse"
            else -> Prefs.targetAppLabel(this) ?: appLabel(pkg)
        }
        targetText.text = app
        targetText.setTextColor(if (pkg == null) AMBER else INK)
        targetText.contentDescription = if (pkg == null) "$app。タップして選ぶ" else "$app（$pkg）。タップして変える"
        targetInitial.text = if (pkg == null) "?" else app.take(1).uppercase()
        avoidancePermValue.text = if (MascotService.isAvoidanceServiceEnabled(this)) "有効" else "未有効"
        cornerTitle.text = "表示コーナー　${Prefs.homeCornerLabel(Prefs.homeCorner(this))}"

        syncingSwitches = true
        switchReaders.forEach { (switch, read) -> switch.isChecked = read() }
        syncingSwitches = false
    }

    private fun refreshMascotStatus() {
        val running = MascotService.isRunning
        val manuallyHidden = Prefs.isHidden(this)
        val shown = running && MascotService.isOverlayShown && !manuallyHidden && !MascotService.isSuppressed
        val state = when {
            !running -> "止まっているよ"
            !shown -> "隠れているよ"
            else -> "画面にいるよ"
        }
        if (statusText.text != state) {
            statusText.text = state
            val (dot, halo) = when {
                !running -> 0xFFB3A9C2.toInt() to 0xFFECE7F3.toInt()
                !shown -> 0xFFE0A33A.toInt() to 0xFFFBEFD9.toInt()
                else -> 0xFF3FB27F.toInt() to 0xFFD6F2E4.toInt()
            }
            statusDot.background = rounded(dot, 9, halo, 4)
        }

        // Automatic suppression lifts when the foreground app closes. The button
        // still controls the manual hide preference through toggleVisibility().
        val canShow = !running || manuallyHidden
        val visibilityLabel = if (canShow) "出す" else "隠す"
        if (visibilityButton.text != visibilityLabel || visibilityButton.compoundDrawables[1] == null) {
            visibilityButton.text = visibilityLabel
            setButtonIcon(visibilityButton, if (canShow) SettingsIcon.Kind.SHOW else SettingsIcon.Kind.HIDE)
        }
        val serviceLabel = if (running) "止める" else "動かす"
        if (serviceButton.text != serviceLabel || serviceButton.compoundDrawables[1] == null) {
            serviceButton.text = serviceLabel
            serviceButton.setTextColor(if (running) STOP_INK else INK)
            serviceButton.background = buttonBackground(if (running) STOP_FILL else SOFT, 16)
            setButtonIcon(serviceButton, if (running) SettingsIcon.Kind.STOP else SettingsIcon.Kind.PLAY,
                if (running) STOP_ACCENT else ACCENT)
        }

        val effectiveSize = "${Prefs.effectiveSizeDp(this)}dp"
        if (statusSize.text != effectiveSize) statusSize.text = effectiveSize
        val size = Prefs.mascotSizeDp(this)
        val sizeLabel = "${size}dp"
        if (sizeText.text != sizeLabel) {
            sizeText.text = sizeLabel
            sizeSeek.progress = size.coerceAtMost(SETTINGS_MAX_SIZE) - Prefs.MIN_SIZE_DP
            presets.forEach { (preset, button) ->
                val selected = size == preset
                button.isSelected = selected
                button.setTextColor(if (selected) 0xFF4E2A9E.toInt() else INK)
                button.background = buttonBackground(if (selected) SOFT else Color.WHITE, 14,
                    if (selected) ACCENT else BORDER)
            }
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun fullWidth(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun weighted(start: Int = 0) = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(start) }

    private fun rounded(fill: Int, radius: Int, stroke: Int? = null, strokeWidth: Int = 2) =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(strokeWidth), stroke)
        }

    private fun label(value: String, size: Float = 14f, color: Int = INK, bold: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun heading(value: String, size: Float = 16f) = label(value, size, bold = true).apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isAccessibilityHeading = true
    }

    internal fun settingsCard(title: String) = settingsCard().apply { addView(heading(title)) }

    private fun settingsCard(color: Int = Color.WHITE, inset: Int = 18) = column().apply {
        background = rounded(color, 24)
        val padding = dp(inset)
        setPadding(padding, padding, padding, padding)
        layoutParams = fullWidth(14)
    }

    private fun buttonBackground(fill: Int, radius: Int, stroke: Int? = null) =
        RippleDrawable(ColorStateList.valueOf(0x226A3FC9), rounded(fill, radius, stroke), null)

    private fun actionButton(
        title: String, fill: Int = SOFT, ink: Int = INK, height: Int = 48, radius: Int = 16,
        action: () -> Unit
    ) = Button(this).apply {
        text = title
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ink)
        isAllCaps = false
        stateListAnimator = null
        background = buttonBackground(fill, radius)
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(height)
        minimumHeight = dp(height)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setOnClickListener { action() }
    }

    private fun setButtonIcon(button: Button, kind: SettingsIcon.Kind, color: Int = ACCENT) {
        val icon = SettingsIcon.drawable(kind, color)
        icon.setBounds(0, 0, dp(22), dp(22))
        button.compoundDrawablePadding = dp(4)
        button.setCompoundDrawables(null, icon, null, null)
    }

    private fun addButtonGroup(parent: LinearLayout, buttons: List<Button>) {
        buttons.forEachIndexed { index, button ->
            parent.addView(button, weighted(if (index == 0) 0 else 8).apply { height = -1 })
        }
    }

    private fun addDisclosure(
        parent: LinearLayout, title: String, content: View, initiallyOpen: Boolean,
        onChanged: (Boolean) -> Unit = {}
    ): (Boolean) -> Unit {
        var open = initiallyOpen
        val button = actionButton(title, Color.WHITE, height = 60, radius = 24) { }
        button.textSize = 16f
        button.gravity = Gravity.CENTER_VERTICAL or Gravity.START
        button.setPaddingRelative(dp(18), dp(8), dp(18), dp(8))
        val setOpen: (Boolean) -> Unit = { expanded ->
            open = expanded
            content.visibility = if (expanded) View.VISIBLE else View.GONE
            val chevron = SettingsIcon.drawable(
                if (expanded) SettingsIcon.Kind.UP else SettingsIcon.Kind.DOWN, ACCENT
            )
            chevron.setBounds(0, 0, dp(18), dp(18))
            button.setCompoundDrawablesRelative(null, null, chevron, null)
            button.contentDescription = if (expanded) "${title}、展開中" else "${title}、閉じています"
            onChanged(expanded)
        }
        button.setOnClickListener { setOpen(!open) }
        parent.addView(button, fullWidth())
        parent.addView(content, fullWidth())
        setOpen(initiallyOpen)
        return setOpen
    }

    internal fun divider() = View(this).apply {
        setBackgroundColor(BORDER)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1))
    }

    private fun rowLabels(title: String, desc: String?, descColor: Int = MUTED) = column().apply {
        addView(label(title, bold = true))
        if (desc != null) addView(label(desc, 13f, descColor), fullWidth(2))
    }

    internal class RowViews(val root: LinearLayout, val title: TextView, val value: TextView?)

    internal fun actionRow(title: String, desc: String?, value: String?, onClick: () -> Unit): RowViews {
        val root = row().apply {
            minimumHeight = dp(48)
            setPadding(dp(2), dp(6), dp(2), dp(6))
            background = buttonBackground(Color.WHITE, 12)
            setOnClickListener { onClick() }
        }
        val labels = rowLabels(title, desc)
        root.addView(labels, weighted())
        val valueView = value?.let {
            label(it, 13f, ACCENT).apply {
                maxWidth = dp(100)
                setPaddingRelative(dp(8), 0, 0, 0)
                root.addView(this)
            }
        }
        root.addView(SettingsIcon(this, SettingsIcon.Kind.RIGHT, ACCENT), LinearLayout.LayoutParams(dp(18), dp(18)))
        return RowViews(root, labels.getChildAt(0) as TextView, valueView)
    }

    private fun addPreferenceSwitch(
        parent: LinearLayout, title: String, desc: String, read: () -> Boolean,
        topMargin: Int = 0, change: (Boolean) -> Unit
    ) {
        val switch = addSwitchRow(parent, title, desc, read(), topMargin, change)
        switchReaders += switch to read
    }

    internal fun addSwitchRow(
        parent: LinearLayout, title: String, desc: String?, initial: Boolean,
        topMargin: Int = 0, onChange: (Boolean) -> Unit
    ): Switch {
        val row = row().apply {
            minimumHeight = dp(48)
            setPadding(0, dp(4), 0, dp(4))
        }
        row.addView(rowLabels(title, desc).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }, weighted())
        val switch = Switch(this).apply {
            contentDescription = listOfNotNull(title, desc).joinToString("。")
            minimumHeight = dp(48)
            minimumWidth = dp(52)
            switchMinWidth = dp(52)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ACCENT, 0xFFD9D0E6.toInt())
            )
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> if (!syncingSwitches) onChange(checked) }
        }
        row.addView(switch, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
        row.setOnClickListener { if (switch.isEnabled) switch.performClick() }
        row.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        parent.addView(row, fullWidth(topMargin))
        return switch
    }

    internal fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private companion object {
        const val REQUEST_GREETING_DEVICE_PERMISSION = 3
        const val REQUEST_DRIVE_LOCATION_PERMISSION = 4
        const val REQUEST_CALENDAR_PERMISSION = 5
        const val PAGE = 0xFFEFE9F7.toInt()
        const val ACCENT = 0xFF6A3FC9.toInt()
        const val SOFT = 0xFFF3EDFC.toInt()
        const val INK = 0xFF2A2238.toInt()
        const val MUTED = 0xFF6B6178.toInt()
        const val AMBER = 0xFF8A5A12.toInt()
        const val BORDER = 0xFFE6DEF2.toInt()
        const val STOP_FILL = 0xFFFDECF3.toInt()
        const val STOP_INK = 0xFF9C2A5C.toInt()
        const val STOP_ACCENT = 0xFFC2457C.toInt()
        const val SETTINGS_MAX_SIZE = Prefs.MAX_SIZE_DP
        // v3.9.83 (sub 3369): 中継の既定の宛先。鍵は含まない。
        const val DEFAULT_RELAY_STATE_URL =
            "https://glow-relay.hid4ro.workers.dev/state"
    }
}
