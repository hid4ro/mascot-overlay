package mascot.overlay

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.ceil
import java.time.format.DateTimeFormatter

internal class IntercomSettings(private val activity: MainActivity) {
    val card = activity.settingsCard("インカムの記録（バイク日記）")
    private val enabled: Switch
    private val status = LinearLayout(activity)
    private val statusDot = View(activity)
    private val statusTitle = TextView(activity)
    private val statusText = TextView(activity)
    private val deviceRow: MainActivity.RowViews
    private val destinationRow: MainActivity.RowViews
    private val recordsRow: MainActivity.RowViews
    private val walkRow: MainActivity.RowViews
    private val walkDivider: View
    private val walkHint = TextView(activity)
    private val outingDiagnostic = TextView(activity)
    private val goodbye: Switch
    private val goodbyeRow: View
    private var syncing = false
    private var permissionDenied = false
    private var waitingForSettings = false
    private val purpose = RelayCredentials.Purpose.INTERCOM
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refresh()
        }
    }

    init {
        enabled = activity.addSwitchRow(
            card, "インカムの接続を記録する",
            "つながった時刻とはずれた時刻だけを残します。位置や会話は記録しません",
            IntercomPrefs.isEnabled(activity)
        ) { checked ->
            if (!syncing) {
                if (checked) askPermission()
                else {
                    permissionDenied = false
                    setEnabled(false)
                }
            }
        }
        setupStatus()
        deviceRow = activity.actionRow("記録する機器", null, "未選択") { chooseDevice() }
        destinationRow = activity.actionRow("送り先", null, "未設定") { setupDestination() }
        recordsRow = activity.actionRow("記録を見る", "最近の20件と、送れたかどうか", null) { showRecords() }
        listOf(deviceRow, destinationRow, recordsRow).forEach {
            card.addView(activity.divider())
            card.addView(it.root)
        }
        card.addView(activity.divider())
        goodbye = activity.addSwitchRow(
            card, "つながったときのひとこと",
            "インカムがつながると、みゅーちゃんが吹き出しで見送ります",
            IntercomPrefs.saysGoodbye(activity)
        ) { checked ->
            if (!syncing) IntercomPrefs.setSaysGoodbye(activity, checked)
        }
        goodbyeRow = card.getChildAt(card.childCount - 1)
        walkDivider = activity.divider()
        card.addView(walkDivider)
        walkRow = activity.actionRow("散歩の記録", null, "オフ") {
            WalkOutingController.toggle(activity)
            refresh()
        }
        card.addView(walkRow.root)
        card.addView(walkHint.apply {
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
        })
        card.addView(outingDiagnostic.apply {
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
        })
        card.addView(TextView(activity).apply {
            text = "送れていない記録は端末に残り、通信が戻ると自動で送ります。"
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
        })
        refresh()
    }

    fun start() {
        val filter = IntentFilter(IntercomRecorder.ACTION_CHANGED).apply {
            addAction(WalkOutingController.ACTION_DIAGNOSTIC)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            activity.registerReceiver(receiver, filter)
        }
    }

    fun stop() {
        activity.unregisterReceiver(receiver)
    }

    fun resume() {
        if (waitingForSettings) {
            waitingForSettings = false
            if (IntercomPrefs.hasPermission(activity)) enableWithPermission()
            else permissionDenied = true
        }
        if (IntercomPrefs.isEnabled(activity)) {
            IntercomRecorder.prepare(activity)
            MascotService.notifyIntercomSettingsChanged(activity)
        }
        WalkOutingController.restore(activity)
        refresh()
    }

    fun permissionResult(granted: Boolean) {
        if (granted) enableWithPermission()
        else {
            permissionDenied = true
            refresh()
        }
    }

    private fun askPermission() {
        if (IntercomPrefs.hasPermission(activity)) {
            enableWithPermission()
        } else {
            val prefs = IntercomPrefs.file(activity)
            val asked = prefs.getBoolean("permission_requested", false)
            if (asked && !activity.shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                waitingForSettings = true
                activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", activity.packageName, null)
                })
            } else {
                prefs.edit().putBoolean("permission_requested", true).apply()
                activity.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_PERMISSION)
            }
            refresh()
        }
    }

    private fun enableWithPermission() {
        permissionDenied = false
        IntercomRecorder.observePermission(activity, true)
        setEnabled(true)
        if (IntercomPrefs.devices(activity).isEmpty()) chooseDevice()
    }

    private fun setEnabled(checked: Boolean) {
        IntercomPrefs.setEnabled(activity, checked)
        MascotService.notifyIntercomSettingsChanged(activity)
        refresh()
    }

    fun refresh() {
        val active = IntercomPrefs.isEnabled(activity)
        val permitted = IntercomPrefs.hasPermission(activity)
        val name = IntercomPrefs.deviceLabel(activity)
        val state = IntercomRecorder.state
        syncing = true
        enabled.isChecked = active
        goodbye.isChecked = IntercomPrefs.saysGoodbye(activity)
        syncing = false

        val walkVisible = WalkOutingController.receiverReady
        val walkVisibility = if (walkVisible) View.VISIBLE else View.GONE
        walkDivider.visibility = walkVisibility
        walkRow.root.visibility = walkVisibility
        walkHint.visibility = walkVisibility
        if (walkVisible) {
            val start = WalkOutingController.startedAt(activity)
            walkRow.value?.text = if (start == null) "オフ" else "記録中"
            walkHint.text = if (start == null) "タップで開始"
                else "タップで終了（${intercomShortTime.format(start)} から）"
        }
        val diagnosticPrefs = IntercomPrefs.file(activity)
        val diagnostics = listOfNotNull(
            if (walkVisible) diagnosticPrefs.getString("walk_outing_diagnostic", null) else null,
            diagnosticPrefs.getString("drive_outing_diagnostic", null)
        )
        outingDiagnostic.text = diagnostics.joinToString("\n")
        outingDiagnostic.visibility = if (diagnostics.isEmpty()) View.GONE else View.VISIBLE

        deviceRow.value?.text = name ?: "未選択"
        destinationRow.value?.text = if (state.configured) "設定済み" else "未設定"
        val rows = listOf(status, deviceRow.root, destinationRow.root, recordsRow.root)
        rows.forEach { row ->
            row.alpha = if (active) 1f else 0.45f
            row.isEnabled = active
        }
        goodbyeRow.alpha = if (active) 1f else 0.45f
        goodbye.isEnabled = active

        val strip = when {
            (!permitted && active) || (permissionDenied && !active) -> Strip(
                "記録が止まっています",
                "「付近のデバイス」の許可が必要です。触ると許可の画面を開きます",
                0xFFFDECEA.toInt(), 0xFFB42318.toInt(), ::askPermission
            )
            !active -> Strip("記録はオフです", "スイッチを入れると接続の記録が始まります")
            name == null -> Strip(
                "機器を選んでください",
                "ペアリング済みの機器から選ぶまで記録しません",
                action = ::chooseDevice
            )
            !state.configured -> Strip(
                "送り先が未設定です",
                "記録は端末に貯めています（${state.pending}件）",
                action = ::setupDestination
            )
            state.pending > 0 && state.failure != null -> {
                val minutes = ceil((state.retryAt - SystemClock.elapsedRealtime()) / 60_000.0)
                    .toInt().coerceAtLeast(0)
                val retry = if (minutes == 0) "まもなく送ります" else "次は ${minutes}分後に送ります"
                Strip(
                    "送れていない記録があります",
                    "未送信 ${state.pending}件　$retry",
                    0xFFFFF4DB.toInt(), 0xFF8A5A00.toInt()
                ) { IntercomRecorder.sendNow(activity) }
            }
            state.connected == true -> {
                val since = state.connectedSince?.let { "${intercomShortTime.format(it)}から　" }.orEmpty()
                Strip(
                    "つながっています", "$name　${since}未送信 ${state.pending}件",
                    0xFFE6F4EC.toInt(), 0xFF1E7A46.toInt()
                )
            }
            state.connected == false -> Strip(
                "はずれています",
                state.lastConnectedAt?.let { "最後につながったのは ${recentTime.format(it)}" }
                    ?: "つながった記録はまだありません"
            )
            else -> Strip("接続状態を確認中です", "未送信 ${state.pending}件")
        }
        status.background = rounded(strip.background, 14)
        statusDot.background = rounded(strip.color, 5)
        statusTitle.setTextColor(strip.color)
        statusText.setTextColor(strip.color)
        statusTitle.text = strip.title
        statusText.text = strip.description
        status.setOnClickListener(strip.action?.let { action -> View.OnClickListener { action() } })
        status.isClickable = active && strip.action != null
    }

    private fun setupStatus() {
        status.orientation = LinearLayout.HORIZONTAL
        status.gravity = Gravity.CENTER_VERTICAL
        status.setPadding(dp(14), dp(12), dp(14), dp(12))
        status.addView(statusDot, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
            marginEnd = dp(12)
        })
        statusTitle.textSize = 14f
        statusTitle.typeface = Typeface.DEFAULT_BOLD
        statusText.textSize = 13f
        statusText.setPadding(0, dp(3), 0, 0)
        val labels = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusTitle)
            addView(statusText)
        }
        status.addView(labels, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(status, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })
    }

    private data class Device(val name: String, val address: String) {
        val likelyIntercom = name.contains("DT-01", ignoreCase = true) ||
            name.contains("DT01", ignoreCase = true)
    }

    @SuppressLint("MissingPermission")
    private fun chooseDevice() {
        if (!IntercomPrefs.hasPermission(activity)) {
            askPermission()
            return
        }
        val devices = try {
            IntercomPrefs.adapter(activity)?.bondedDevices.orEmpty().map { device ->
                Device(device.name ?: "名前のない機器", device.address)
            }.sortedWith(compareByDescending<Device> { it.likelyIntercom }.thenBy { it.name.lowercase() })
        } catch (_: SecurityException) {
            refresh()
            return
        }
        if (devices.isEmpty()) {
            AlertDialog.Builder(activity)
                .setTitle("記録する機器")
                .setMessage("先にスマホの Bluetooth 設定でインカムとペアリングしてください")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("Bluetooth 設定") { _, _ ->
                    activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
                .show()
            return
        }
        val saved = IntercomPrefs.addresses(activity)
        // 未選択の間だけ、インカムらしい名前を初期チェックにする
        // （保存は「選ぶ」を押した時だけ。従来の単一選択は saved に
        // 入っているのでそのまま引き継がれる、sub 3616）。
        val checked = BooleanArray(devices.size) { index ->
            if (saved.isNotEmpty()) devices[index].address in saved
            else devices[index].likelyIntercom
        }
        val labels = devices.map {
            val suffix = "…${it.address.takeLast(6)}"
            val match = if (it.likelyIntercom) "　インカムらしい名前" else ""
            "${it.name}\n$suffix$match"
        }.toTypedArray()
        AlertDialog.Builder(activity).setTitle("記録する機器")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("選ぶ") { _, _ ->
                val selected = devices.filterIndexed { index, _ -> checked[index] }
                    .map { IntercomPrefs.Device(it.address, it.name) }
                // ペアリング一覧に無い保存済み選択は黙って落とさない。
                val preserved = IntercomPrefs.devices(activity).filter { kept ->
                    devices.none { it.address == kept.address }
                }
                IntercomPrefs.selectMultiple(activity, selected + preserved)
                MascotService.notifyIntercomSettingsChanged(activity)
                refresh()
            }
            .show()
    }

    private fun setupDestination() {
        val saved = RelayCredentials.read(activity, purpose)
        val url = EditText(activity).apply {
            hint = "宛先"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(saved?.url?.toExternalForm().orEmpty())
        }
        val key = EditText(activity).apply {
            hint = if (saved == null) "鍵" else "••••（保存済み）"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val paste = Button(activity).apply {
            text = "貼り付け"
            setOnClickListener {
                val clip: ClipData? = activity.getSystemService(ClipboardManager::class.java)?.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    key.setText(clip.getItemAt(0).coerceToText(activity))
                    key.setSelection(key.length())
                }
            }
        }
        val result = TextView(activity).apply {
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val fields = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(TextView(activity).apply {
                text = "日記の中継の宛先と鍵を、1回だけ貼り付けます。鍵はこの端末の中だけに保存し、画面には出しません。"
                textSize = 13f
            })
            addView(url)
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(key, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(paste)
            })
            addView(result)
        }
        val dialog = AlertDialog.Builder(activity).setTitle("送り先")
            .setView(fields)
            .setNeutralButton("消す", null)
            .setNegativeButton("送ってみる", null)
            .setPositiveButton("保存", null)
            .show()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val erase = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        val test = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun destination(): RelayCredentials.Config? {
            val parsed = RelayCredentials.httpsUrl(url.text.toString())
            if (parsed == null) {
                url.error = "HTTPS の宛先を入力してください"
                return null
            }
            val value = key.text.toString().trim().ifEmpty {
                saved?.takeIf { it.url.toExternalForm() == parsed.toExternalForm() }?.key.orEmpty()
            }
            if (!RelayCredentials.validKey(value)) {
                key.error = "鍵を入力してください"
                return null
            }
            return RelayCredentials.Config(parsed, value)
        }
        fun showResult(text: String, success: Boolean) {
            result.text = text
            result.setTextColor(if (success) 0xFF1E7A46.toInt() else 0xFFB42318.toInt())
            result.background = rounded(if (success) 0xFFE6F4EC.toInt() else 0xFFFDECEA.toInt(), 14)
            result.visibility = View.VISIBLE
        }
        erase.isEnabled = saved != null
        erase.setOnClickListener {
            AlertDialog.Builder(activity)
                .setMessage("日記の中継の宛先と鍵を消しますか？")
                .setNegativeButton("やめる", null)
                .setPositiveButton("消す") { _, _ ->
                    if (RelayCredentials.clear(activity, purpose)) {
                        IntercomRecorder.settingsChanged(activity)
                        dialog.dismiss()
                    } else showResult("送り先を消せませんでした", false)
                }
                .show()
        }
        test.setOnClickListener {
            val config = destination() ?: return@setOnClickListener
            test.isEnabled = false
            result.visibility = View.GONE
            IntercomRecorder.test(activity, config) { failure ->
                if (dialog.isShowing) {
                    test.isEnabled = true
                    if (failure == null) showResult("送れました", true)
                    else showResult("送れませんでした（${failure.label}）", false)
                }
            }
        }
        save.setOnClickListener {
            val config = destination() ?: return@setOnClickListener
            if (RelayCredentials.save(activity, purpose, config)) {
                IntercomRecorder.settingsChanged(activity)
                dialog.dismiss()
            } else showResult("送り先を保存できませんでした", false)
        }
    }

    private fun showRecords() {
        val state = IntercomRecorder.state
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(16))
        }
        if (state.recent.isEmpty()) content.addView(TextView(activity).apply { text = "記録はまだありません" })
        state.recent.forEach { entry ->
            val sent = entry.seq <= state.ackedSeq
            content.addView(TextView(activity).apply {
                text = "${recordTime.format(entry.stamp.at)}　${eventLabel(entry)}"
                textSize = 14f
                setPadding(0, dp(8), 0, 0)
            })
            content.addView(TextView(activity).apply {
                text = if (sent) "送信済み" else "未送信"
                textSize = 13f
                setTextColor(if (sent) 0xFF1E7A46.toInt() else 0xFF8A5A00.toInt())
            })
        }
        AlertDialog.Builder(activity)
            .setTitle("記録を見る")
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton("端末の記録を消す") { _, _ ->
                AlertDialog.Builder(activity)
                    .setMessage("端末にある送信済みの記録を消しますか？")
                    .setNegativeButton("やめる", null)
                    .setPositiveButton("消す") { _, _ -> IntercomRecorder.eraseSent(activity) }
                    .show()
            }
            .setPositiveButton("閉じる", null)
            .show()
    }

    private fun eventLabel(entry: IntercomEntry): String = when (entry.type) {
        IntercomType.CONNECTED -> "つながった"
        IntercomType.DISCONNECTED -> "はずれた"
        IntercomType.SNAPSHOT -> if (entry.connected == true) "状態の確認：つながっている" else "状態の確認：はずれている"
        IntercomType.ADAPTER_OFF -> "Bluetooth が切れた"
        IntercomType.ADAPTER_ON -> "Bluetooth が入った"
        IntercomType.SERVICE_STARTED -> "常駐を開始"
        IntercomType.SERVICE_STOPPED -> "常駐が止まった"
        IntercomType.PERMISSION_MISSING -> "許可がない"
        IntercomType.DROPPED -> "古い記録を消した"
        IntercomType.TEST -> "送ってみた"
        IntercomType.DRIVE_OUTING_STARTED -> "ドライブ開始"
        IntercomType.DRIVE_OUTING_CONFIRMED -> "ドライブ走行確定"
        IntercomType.DRIVE_OUTING_ENDED -> "ドライブ終了"
        IntercomType.WALK_OUTING_STARTED -> "散歩開始"
        IntercomType.WALK_OUTING_ENDED -> "散歩終了"
        IntercomType.UNKNOWN -> "未対応の記録"
    }

    private fun description(text: String) = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTextColor(TEXT_SECONDARY)
        setPadding(dp(24), dp(8), dp(24), dp(8))
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun dp(value: Int) = activity.dp(value)

    private data class Strip(
        val title: String,
        val description: String,
        val background: Int = 0xFFEEF0F5.toInt(),
        val color: Int = 0xFF1F2430.toInt(),
        val action: (() -> Unit)? = null
    )

    companion object {
        const val REQUEST_PERMISSION = 2
        private val TEXT_SECONDARY = 0xFF5A6070.toInt()
        private val recordTime = DateTimeFormatter.ofPattern("M/d H:mm:ss").withZone(intercomTimeZone)
        private val recentTime = DateTimeFormatter.ofPattern("M/d H:mm").withZone(intercomTimeZone)
    }
}
