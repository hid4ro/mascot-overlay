package jp.hiromu.myuchan.mascot

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

internal object IntercomPrefs {
    fun file(context: Context) = context.getSharedPreferences("intercom_preferences", Context.MODE_PRIVATE)

    fun isEnabled(context: Context) = file(context).getBoolean("recording_enabled", false)

    fun setEnabled(context: Context, enabled: Boolean) {
        file(context).edit().putBoolean("recording_enabled", enabled).apply()
    }

    /** 記録対象の機器 (sub 3616 で複数選択化)。 */
    data class Device(val address: String, val name: String)

    /**
     * 記録対象の一覧。新しい複数選択キーが無い間は、従来の単一選択
     * （device_address / device_name）をそのまま初期選択として引き継ぐ。
     * アップデートで対象が空になったり外れたりしないための移行。
     */
    fun devices(context: Context): List<Device> {
        val prefs = file(context)
        if (prefs.contains(KEY_DEVICES)) {
            return decodeDevices(
                prefs.getStringSet(KEY_DEVICES, emptySet()).orEmpty()
            )
        }
        return legacyDevice(
            prefs.getString("device_address", null),
            prefs.getString("device_name", null)
        )
    }

    fun addresses(context: Context): Set<String> =
        devices(context).map { it.address }.toSet()

    fun address(context: Context) = devices(context).firstOrNull()?.address
    fun deviceName(context: Context) = devices(context).firstOrNull()?.name

    /** 設定画面に出す記録対象の短い表示。 */
    fun deviceLabel(context: Context): String? {
        val devices = devices(context)
        if (devices.isEmpty()) return null
        val first = devices.first().name
        return if (devices.size == 1) first else "$first 他${devices.size - 1}台"
    }

    fun select(context: Context, address: String, name: String) =
        selectMultiple(context, listOf(Device(address, name)))

    fun selectMultiple(context: Context, devices: List<Device>) {
        val editor = file(context).edit()
            .putStringSet(KEY_DEVICES, encodeDevices(devices))
        // 旧キーも先頭に合わせておく（旧版へ戻した時の互換）。
        val first = devices.firstOrNull()
        if (first != null) {
            editor.putString("device_address", first.address)
                .putString("device_name", first.name)
        } else {
            editor.remove("device_address").remove("device_name")
        }
        editor.apply()
    }

    internal fun encodeDevices(devices: List<Device>): Set<String> =
        devices.map { "${it.address}\t${it.name}" }.toSet()

    internal fun decodeDevices(entries: Set<String>): List<Device> =
        entries.mapNotNull { entry ->
            val parts = entry.split("\t", limit = 2)
            val address = parts.getOrNull(0)?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            Device(address, parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: address)
        }.sortedBy { it.name.lowercase() }

    internal fun legacyDevice(address: String?, name: String?): List<Device> =
        if (address.isNullOrBlank()) emptyList()
        else listOf(Device(address, name?.takeIf { it.isNotBlank() } ?: address))

    private const val KEY_DEVICES = "device_addresses"

    fun saysGoodbye(context: Context) = file(context).getBoolean("connection_message", false)

    fun setSaysGoodbye(context: Context, enabled: Boolean) {
        file(context).edit().putBoolean("connection_message", enabled).apply()
    }

    fun reserveGoodbye(context: Context, stamp: IntercomStamp): Boolean {
        val prefs = file(context)
        val lastTime = prefs.getLong("last_goodbye_elapsed", -1L)
        val lastBoot = prefs.getInt("last_goodbye_boot", -1)
        val wallTime = stamp.at.toEpochMilli()
        val elapsed = stamp.elapsedMs - lastTime
        val wallElapsed = wallTime - prefs.getLong("last_goodbye_wall", 0L)
        val age = if (stamp.bootCount == lastBoot && lastTime >= 0 && elapsed >= 0) elapsed else wallElapsed
        if (age in 0 until 60 * 60 * 1_000L) return false
        prefs.edit()
            .putLong("last_goodbye_elapsed", stamp.elapsedMs)
            .putInt("last_goodbye_boot", stamp.bootCount)
            .putLong("last_goodbye_wall", wallTime)
            .apply()
        return true
    }

    fun hasPermission(context: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun adapter(context: Context) = context.getSystemService(BluetoothManager::class.java)?.adapter
}
