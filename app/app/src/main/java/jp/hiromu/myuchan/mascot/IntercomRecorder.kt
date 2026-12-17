package jp.hiromu.myuchan.mascot

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** 記録の追加、削除、送信済み番号の更新は同じスレッドで順に行う。 */
internal object IntercomRecorder {
    const val ACTION_CHANGED = "jp.hiromu.myuchan.mascot.INTERCOM_CHANGED"
    private val writer = Executors.newSingleThreadScheduledExecutor()
    private val network = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    internal enum class Failure(val label: String) {
        AUTH("鍵が違います"), UNREACHABLE("宛先に届きません"), BUSY("混み合っています")
    }

    internal data class State(
        val configured: Boolean = false,
        val connected: Boolean? = null,
        val connectedSince: Instant? = null,
        val lastConnectedAt: Instant? = null,
        val liveConnection: IntercomEntry? = null,
        val pending: Int = 0,
        val ackedSeq: Long = 0L,
        val recent: List<IntercomEntry> = emptyList(),
        val failure: Failure? = null,
        val retryAt: Long = 0L
    )

    @Volatile var state = State()
        private set

    private var journal: IntercomJournal? = null
    private var config: RelayCredentials.Config? = null
    private var liveConnection: IntercomEntry? = null
    private var lastFailure: Failure? = null
    private var failedAttempts = 0
    private var retryAt = 0L
    private var retry: ScheduledFuture<*>? = null
    private var sending = false
    private var permissionMissingRecorded = false

    fun prepare(context: Context) = operate(context) { app, _ -> sendPending(app) }

    fun settingsChanged(context: Context) = operate(context) { app, log ->
        val saved = RelayCredentials.read(app, RelayCredentials.Purpose.INTERCOM)
        if (!sameDestination(config, saved)) {
            config = saved
            resetRetry()
        }
        publish(app, log)
        sendPending(app)
    }

    fun append(
        context: Context,
        type: IntercomType,
        source: IntercomSource,
        stamp: IntercomStamp = IntercomStamp.now(context),
        connected: Boolean? = null,
        complete: () -> Unit = {},
        outingId: String? = null,
        origin: String? = null,
        confirmMethod: String? = null,
        reason: String? = null
    ) {
        operate(context, complete) { app, log ->
            if (source != IntercomSource.APP && permissionMissingRecorded) {
                permissionMissingRecorded = false
                IntercomPrefs.file(app).edit().remove("missing_recorded").apply()
            }
            val entry = log.append(
                type, source, stamp, connected,
                outingId = outingId, origin = origin,
                confirmMethod = confirmMethod, reason = reason
            ) ?: return@operate
            if (type == IntercomType.CONNECTED && entry.duplicateOf == null) {
                liveConnection = entry
            }
            publish(app, log)
            sendPending(app)
        }
    }

    /**
     * ドライブおでかけの開始・走行確定・終了を接続記録へ相乗り
     * させる (sub 3718)。新規ポーリングやGETは増やさず、既存の
     * 蓄積・再送・送信にそのまま乗る。outingId / origin が
     * 揃わない時（v4.0.2以前に始まったおでかけ等）は中継の
     * validator に弾かれる形を作らないため出さない。
     */
    fun appendDriveOuting(
        context: Context,
        type: IntercomType,
        outingId: String?,
        origin: String?,
        confirmMethod: String? = null,
        reason: String? = null
    ) {
        if (outingId.isNullOrBlank() ||
            (origin != DriveModeLogic.ORIGIN_AUTO &&
                origin != DriveModeLogic.ORIGIN_MANUAL)
        ) {
            return
        }
        append(
            context, type, IntercomSource.APP,
            outingId = outingId, origin = origin,
            confirmMethod = confirmMethod, reason = reason
        )
    }

    fun observePermission(context: Context, granted: Boolean, complete: () -> Unit = {}) {
        operate(context, complete) { app, log ->
            if (granted) {
                permissionMissingRecorded = false
                IntercomPrefs.file(app).edit().remove("missing_recorded").apply()
            } else if (!permissionMissingRecorded) {
                log.append(IntercomType.PERMISSION_MISSING, IntercomSource.APP, IntercomStamp.now(app))
                permissionMissingRecorded = true
                IntercomPrefs.file(app).edit().putBoolean("missing_recorded", true).apply()
                publish(app, log)
                sendPending(app)
            }
        }
    }

    fun sendNow(context: Context) = operate(context) { app, _ ->
        retry?.cancel(false)
        retry = null
        retryAt = 0
        sendPending(app)
    }

    fun eraseSent(context: Context) = operate(context) { app, log ->
        log.clearSent()
        publish(app, log)
    }

    fun test(context: Context, destination: RelayCredentials.Config, result: (Failure?) -> Unit) {
        operate(context, onFailure = { main.post { result(Failure.UNREACHABLE) } }) { app, log ->
            val entry = checkNotNull(log.append(IntercomType.TEST, IntercomSource.APP, IntercomStamp.now(app)))
            publish(app, log)
            network.execute {
                val response = post(destination, entry.installId, listOf(entry))
                operate(app, onFailure = { main.post { result(Failure.UNREACHABLE) } }) { _, current ->
                    if (response.ackedSeq != null && sameDestination(config, destination)) {
                        current.acknowledge(response.ackedSeq)
                    }
                    publish(app, current)
                    sendPending(app)
                    main.post { result(response.failure) }
                }
            }
        }
    }

    private fun operate(
        context: Context,
        complete: () -> Unit = {},
        onFailure: () -> Unit = {},
        task: (Context, IntercomJournal) -> Unit
    ) {
        val app = context.applicationContext
        writer.execute {
            try {
                val log = journal ?: IntercomJournal(app).also {
                    journal = it
                    config = RelayCredentials.read(app, RelayCredentials.Purpose.INTERCOM)
                    permissionMissingRecorded = IntercomPrefs.file(app).getBoolean("missing_recorded", false)
                    publish(app, it)
                }
                task(app, log)
            } catch (e: Exception) {
                Log.w("IntercomRecorder", "Unable to handle intercom records: ${e.javaClass.simpleName}")
                onFailure()
            } finally {
                complete()
            }
        }
    }

    private fun publish(context: Context, log: IntercomJournal) {
        val link = log.link(IntercomStamp.now(context).bootCount)
        state = State(
            configured = config != null,
            connected = link.connected,
            connectedSince = link.connectedSince,
            lastConnectedAt = link.lastConnectedAt,
            liveConnection = liveConnection,
            pending = log.pendingCount,
            ackedSeq = log.ackedSeq,
            recent = log.recent(),
            failure = lastFailure,
            retryAt = retryAt
        )
        context.sendBroadcast(Intent(ACTION_CHANGED).setPackage(context.packageName))
    }

    private fun sendPending(context: Context) {
        val log = journal ?: return
        val destination = config ?: return
        if (sending || SystemClock.elapsedRealtime() < retryAt) return
        val batch = log.pending()
        if (batch.isEmpty()) return
        sending = true
        network.execute {
            val response = post(destination, log.installId, batch)
            operate(context) { app, current ->
                sending = false
                if (destination !== config) {
                    sendPending(app)
                    return@operate
                }
                val ack = response.ackedSeq
                if (ack != null && ack > current.ackedSeq && current.acknowledge(ack)) {
                    resetRetry()
                    publish(app, current)
                    sendPending(app)
                } else if (batch.last().seq <= current.ackedSeq) {
                    resetRetry()
                    publish(app, current)
                    sendPending(app)
                } else {
                    lastFailure = response.failure ?: Failure.UNREACHABLE
                    val delay = RETRY_MS[failedAttempts.coerceAtMost(RETRY_MS.lastIndex)]
                    failedAttempts = (failedAttempts + 1).coerceAtMost(RETRY_MS.lastIndex)
                    retryAt = SystemClock.elapsedRealtime() + delay
                    retry = writer.schedule({ sendPending(app) }, delay, TimeUnit.MILLISECONDS)
                    publish(app, current)
                }
            }
        }
    }

    private fun resetRetry() {
        retry?.cancel(false)
        retry = null
        retryAt = 0
        failedAttempts = 0
        lastFailure = null
    }

    private fun sameDestination(a: RelayCredentials.Config?, b: RelayCredentials.Config?): Boolean =
        a?.url?.toExternalForm() == b?.url?.toExternalForm() && a?.key == b?.key

    private data class Response(val ackedSeq: Long? = null, val failure: Failure? = null)

    private fun post(destination: RelayCredentials.Config, installId: String, events: List<IntercomEntry>): Response {
        return try {
            val eventLines = JSONArray()
            events.forEach { eventLines.put(it.json()) }
            var body = requestBody(installId, eventLines)
            while (body.size > BODY_LIMIT && eventLines.length() > 1) {
                eventLines.remove(eventLines.length() - 1)
                body = requestBody(installId, eventLines)
            }
            val connection = endpoint(destination.url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("X-Device-Key", destination.key)
                connection.setRequestProperty("User-Agent", MascotService.GLOW_RELAY_USER_AGENT)
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
                when (connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                        if (json.getBoolean("ok")) Response(ackedSeq = json.getLong("acked_seq"))
                        else Response(failure = Failure.UNREACHABLE)
                    }
                    401, 403 -> Response(failure = Failure.AUTH)
                    429 -> Response(failure = Failure.BUSY)
                    else -> Response(failure = Failure.UNREACHABLE)
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            Response(failure = Failure.UNREACHABLE)
        }
    }

    private fun requestBody(installId: String, events: JSONArray) = JSONObject()
        .put("install_id", installId).put("events", events).toString().toByteArray(Charsets.UTF_8)

    private fun endpoint(url: URL): URL =
        URI("https", null, url.host, url.port, "/intercom/events", null, null).toURL()

    private const val BODY_LIMIT = 64 * 1_024
    private val RETRY_MS = longArrayOf(30_000, 120_000, 600_000, 1_800_000)
}
