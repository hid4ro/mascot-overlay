package mascot.overlay

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.util.Log

@SuppressLint("MissingPermission")
internal class IntercomMonitor(private val context: Context, private val handler: Handler) {
    private var registered = false
    private var active = false
    private var receivedPermission: Boolean? = null
    private var selectedAddresses: Set<String> = emptySet()
    // 接続中の選択機器。複数選択時は全台はずれた時だけ切断として
    // 記録する集約判定に使う (sub 3616 レビュー指摘)。
    private val connectedAddresses = mutableSetOf<String>()
    private var proxy: BluetoothProfile? = null
    private var proxyType = 0
    private var pendingProfile = 0
    private var profileGeneration = 0
    private var destroyed = false

    private val snapshot = object : Runnable {
        override fun run() {
            if (!active) return
            try {
                snapshotNow()
            } catch (e: Exception) {
                Prefs.recordVoiceException(
                    context, "intercomSnapshot", e)
            } finally {
                if (active) {
                    handler.removeCallbacks(this)
                    handler.postDelayed(this, SNAPSHOT_INTERVAL_MS)
                }
            }
        }
    }
    private val profileTimeout = Runnable {
        try {
            if (pendingProfile == BluetoothProfile.HEADSET) requestProfile(BluetoothProfile.A2DP)
            else {
                pendingProfile = 0
                profileGeneration++
            }
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                context, "intercomProfileTimeout", e)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                onReceiveInternal(context, intent)
            } catch (e: Exception) {
                Prefs.recordVoiceException(
                    context, "intercomReceiver", e)
            }
        }

        private fun onReceiveInternal(context: Context, intent: Intent) {
            if (!active || !updatePermission()) return
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> when (
                    intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                ) {
                    BluetoothAdapter.STATE_OFF -> {
                        record(IntercomType.ADAPTER_OFF, IntercomSource.APP)
                        closeProfile()
                    }
                    BluetoothAdapter.STATE_ON -> {
                        record(IntercomType.ADAPTER_ON, IntercomSource.APP)
                        snapshotNow()
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val address = intent.intercomAddress()
                    if (address != null && address in selectedAddresses) {
                        aclEventType(intent.action)?.let {
                            onLinkEvent(it, IntercomSource.ACL, address)
                        }
                    }
                }
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                    val address = intent.intercomAddress()
                    if (address == null || address !in selectedAddresses) return
                    when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                        BluetoothProfile.STATE_CONNECTED ->
                            onLinkEvent(IntercomType.CONNECTED, IntercomSource.HFP, address)
                        BluetoothProfile.STATE_DISCONNECTED ->
                            onLinkEvent(IntercomType.DISCONNECTED, IntercomSource.HFP, address)
                    }
                }
            }
        }
    }

    fun start() {
        refresh()
    }

    fun refresh() {
        try {
            refreshInternal()
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                context, "intercomRefresh", e)
        }
    }

    private fun refreshInternal() {
        if (destroyed) return
        val enabled = IntercomPrefs.isEnabled(context)
        if (!enabled) {
            if (active) record(IntercomType.SERVICE_STOPPED, IntercomSource.APP)
            active = false
            receivedPermission = null
            handler.removeCallbacks(snapshot)
            closeProfile()
            unregister()
            return
        }

        val addresses = IntercomPrefs.addresses(context)
        val wasActive = active
        val previousPermission = receivedPermission
        val changedDevice = selectedAddresses != addresses
        selectedAddresses = addresses
        active = true

        if (!wasActive) record(IntercomType.SERVICE_STARTED, IntercomSource.APP)
        val permitted = updatePermission()
        if (!permitted) {
            unregister()
            closeProfile()
        } else {
            register()
        }
        if (changedDevice && addresses.isEmpty()) {
            // 全選択を外したら接続中のまま固定されないよう1回記録する。
            connectedAddresses.clear()
            record(IntercomType.SNAPSHOT, IntercomSource.SNAPSHOT, connected = false)
        }
        if (!wasActive || previousPermission != permitted || changedDevice) {
            handler.removeCallbacks(snapshot)
            handler.post(snapshot)
        }
    }

    fun stop() {
        try {
            stopInternal()
        } catch (e: Exception) {
            Prefs.recordVoiceException(context, "intercomStop", e)
        }
    }

    private fun stopInternal() {
        if (active) record(IntercomType.SERVICE_STOPPED, IntercomSource.APP)
        destroyed = true
        active = false
        unregister()
        handler.removeCallbacks(snapshot)
        closeProfile()
    }

    private fun updatePermission(): Boolean {
        val granted = IntercomPrefs.hasPermission(context)
        if (receivedPermission != granted) {
            receivedPermission = granted
            IntercomRecorder.observePermission(context, granted)
        }
        return granted
    }

    private fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            registered = true
        } catch (e: RuntimeException) {
            Log.w("IntercomMonitor", "Unable to register Bluetooth receiver", e)
        }
    }

    private fun unregister() {
        if (!registered) return
        context.unregisterReceiver(receiver)
        registered = false
    }

    /**
     * 接続・切断イベントの集約 (sub 3616)。複数選択時は、どれか
     * 1台でもつながっていれば接続中とし、全台はずれた時だけ
     * DISCONNECTED を記録する。接続中集合が未確定な切断は
     * snapshot で実状態を確認してから記録する。
     */
    private fun onLinkEvent(type: IntercomType, source: IntercomSource, address: String) {
        when (type) {
            IntercomType.CONNECTED -> {
                connectedAddresses.add(address)
                record(type, source)
            }
            IntercomType.DISCONNECTED -> {
                val wasTracked = connectedAddresses.remove(address)
                when {
                    connectedAddresses.isNotEmpty() -> Unit // まだ他が接続中
                    selectedAddresses.size <= 1 -> record(type, source)
                    wasTracked -> record(type, source) // 最後の1台がはずれた
                    else -> snapshotNow() // 未確定: 実状態で判定
                }
            }
            else -> record(type, source)
        }
    }

    private fun snapshotNow() {
        if (!active) return
        if (!updatePermission()) {
            closeProfile()
            unregister()
            return
        }
        register()
        if (selectedAddresses.isEmpty()) return
        val adapter = IntercomPrefs.adapter(context) ?: return
        try {
            if (!adapter.isEnabled) {
                record(IntercomType.SNAPSHOT, IntercomSource.SNAPSHOT, connected = false)
                return
            }
            val current = proxy
            if (current != null) {
                val connectedNow = current.connectedDevices
                    .map { it.address }
                    .filter { it in selectedAddresses }
                connectedAddresses.clear()
                connectedAddresses.addAll(connectedNow)
                record(
                    IntercomType.SNAPSHOT, IntercomSource.SNAPSHOT,
                    connectedNow.isNotEmpty()
                )
            } else if (pendingProfile == 0) {
                requestProfile(BluetoothProfile.HEADSET)
            }
        } catch (_: SecurityException) {
            updatePermission()
        }
    }

    private fun requestProfile(profile: Int) {
        val adapter = IntercomPrefs.adapter(context) ?: return
        val generation = ++profileGeneration
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(type: Int, connectedProxy: BluetoothProfile) {
                handler.post {
                    try {
                        if (!active || generation != profileGeneration) {
                            releaseProxy(adapter, type, connectedProxy)
                            return@post
                        }
                        handler.removeCallbacks(profileTimeout)
                        pendingProfile = 0
                        proxy = connectedProxy
                        proxyType = type
                        snapshotNow()
                    } catch (e: Exception) {
                        Prefs.recordVoiceException(
                            context, "intercomProfileConnected", e)
                    }
                }
            }

            override fun onServiceDisconnected(type: Int) {
                handler.post {
                    try {
                        if (generation != profileGeneration) return@post
                        val old = proxy
                        proxy = null
                        proxyType = 0
                        if (old != null) releaseProxy(adapter, type, old)
                        if (active && updatePermission() && type == BluetoothProfile.HEADSET) {
                            requestProfile(BluetoothProfile.A2DP)
                        }
                    } catch (e: Exception) {
                        Prefs.recordVoiceException(
                            context, "intercomProfileDisconnected", e)
                    }
                }
            }
        }
        handler.removeCallbacks(profileTimeout)
        pendingProfile = profile
        val requested = try {
            adapter.getProfileProxy(context.applicationContext, listener, profile)
        } catch (_: SecurityException) {
            updatePermission()
            false
        }
        if (requested) {
            handler.postDelayed(profileTimeout, PROFILE_TIMEOUT_MS)
        } else if (profile == BluetoothProfile.HEADSET && updatePermission()) {
            requestProfile(BluetoothProfile.A2DP)
        } else {
            pendingProfile = 0
        }
    }

    private fun closeProfile() {
        ++profileGeneration
        pendingProfile = 0
        handler.removeCallbacks(profileTimeout)
        val current = proxy
        if (current != null) {
            IntercomPrefs.adapter(context)?.let { releaseProxy(it, proxyType, current) }
        }
        proxy = null
        proxyType = 0
    }

    private fun releaseProxy(adapter: BluetoothAdapter, type: Int, current: BluetoothProfile) {
        try {
            adapter.closeProfileProxy(type, current)
        } catch (e: RuntimeException) {
            Log.w("IntercomMonitor", "Unable to close Bluetooth profile", e)
        }
    }

    private fun record(type: IntercomType, source: IntercomSource, connected: Boolean? = null) {
        try {
            IntercomRecorder.append(context, type, source, connected = connected)
        } catch (e: Exception) {
            Prefs.recordVoiceException(context, "intercomRecord", e)
        }
    }

    companion object {
        private const val SNAPSHOT_INTERVAL_MS = 15 * 60 * 1_000L
        private const val PROFILE_TIMEOUT_MS = 5_000L
    }
}

class IntercomBootstrapReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            onReceiveInternal(context, intent)
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                context, "intercomBootstrapReceiver", e)
        }
    }

    private fun onReceiveInternal(context: Context, intent: Intent) {
        val type = aclEventType(intent.action) ?: return
        if (!IntercomPrefs.isEnabled(context)) return
        if (!IntercomPrefs.hasPermission(context)) {
            val pending = goAsync()
            IntercomRecorder.observePermission(context, granted = false, complete = pending::finish)
            return
        }
        val addresses = IntercomPrefs.addresses(context)
        if (intent.intercomAddress() !in addresses) return
        // 複数選択時の切断は他が接続中か分からないため、常駐側の
        // snapshot 集約に任せてここでは記録しない (sub 3616)。
        if (type == IntercomType.DISCONNECTED && addresses.size > 1) return
        val pending = goAsync()
        IntercomRecorder.append(context, type, IntercomSource.MANIFEST, complete = pending::finish)
    }
}

private fun aclEventType(action: String?): IntercomType? = when (action) {
    BluetoothDevice.ACTION_ACL_CONNECTED -> IntercomType.CONNECTED
    BluetoothDevice.ACTION_ACL_DISCONNECTED -> IntercomType.DISCONNECTED
    else -> null
}

@Suppress("DEPRECATION")
private fun Intent.intercomAddress(): String? = try {
    val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
    } else {
        getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
    }
    device?.address
} catch (_: RuntimeException) {
    null
}
