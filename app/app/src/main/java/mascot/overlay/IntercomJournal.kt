package mascot.overlay

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal enum class IntercomType(val wire: String) {
    CONNECTED("connected"), DISCONNECTED("disconnected"), SNAPSHOT("snapshot"),
    ADAPTER_ON("adapter_on"), ADAPTER_OFF("adapter_off"), SERVICE_STARTED("service_started"),
    SERVICE_STOPPED("service_stopped"), PERMISSION_MISSING("permission_missing"),
    DROPPED("dropped"), TEST("test"),
    // sub 3718: ドライブおでかけの開始・走行確定・終了。
    // 自動日記のバイク判定と共有するため接続記録へ相乗りする。
    DRIVE_OUTING_STARTED("drive_outing_started"),
    DRIVE_OUTING_CONFIRMED("drive_outing_confirmed"),
    DRIVE_OUTING_ENDED("drive_outing_ended"),
    WALK_OUTING_STARTED("walk_outing_started"),
    WALK_OUTING_ENDED("walk_outing_ended"),
    UNKNOWN(""); // Local placeholder only; never emitted as a wire type.

    val linkEvent: Boolean get() = this == CONNECTED || this == DISCONNECTED
}

internal enum class IntercomSource(val wire: String) {
    ACL("acl"), HFP("hfp"), MANIFEST("manifest"), SNAPSHOT("snapshot"), APP("app")
}

internal val intercomTimeZone: ZoneId = ZoneId.of("Asia/Tokyo")
internal val intercomShortTime = DateTimeFormatter.ofPattern("H:mm").withZone(intercomTimeZone)
private val wireTime = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSXXX")
    .withZone(intercomTimeZone)

internal data class IntercomStamp(
    val at: Instant,
    val elapsedMs: Long,
    val bootCount: Int
) {
    companion object {
        fun now(context: Context) = IntercomStamp(
            Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
            SystemClock.elapsedRealtime(),
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        )
    }
}

internal data class IntercomEntry(
    val installId: String,
    val seq: Long,
    val type: IntercomType,
    val source: IntercomSource,
    val stamp: IntercomStamp,
    val connected: Boolean? = null,
    val duplicateOf: Long? = null,
    val appVersion: String = BuildConfig.VERSION_NAME,
    val droppedFrom: Long? = null,
    val droppedTo: Long? = null,
    // sub 3718: ドライブおでかけ用。旧行には無いので nullable。
    val outingId: String? = null,
    val origin: String? = null,
    val confirmMethod: String? = null,
    val reason: String? = null,
    val journeyId: String? = null,
    val opaqueLine: String? = null
) {
    fun json(): JSONObject = opaqueLine?.let { JSONObject(it) } ?: JSONObject()
        .put("schema", "intercom-event/1")
        .put("install_id", installId)
        .put("seq", seq)
        .put("type", type.wire)
        .put("device", "intercom")
        .put("source", source.wire)
        .put("at", wireTime.format(stamp.at))
        .put("elapsed_ms", stamp.elapsedMs)
        .put("boot_count", stamp.bootCount)
        .put("connected", connected ?: JSONObject.NULL)
        .put("dup_of", duplicateOf ?: JSONObject.NULL)
        .put("app_version", appVersion)
        .apply {
            if (type == IntercomType.DROPPED) {
                put("from_seq", droppedFrom)
                put("to_seq", droppedTo)
            }
            if (outingId != null) put("outing_id", outingId)
            if (journeyId != null) put("journey_id", journeyId)
            if (origin != null) put("origin", origin)
            if (confirmMethod != null) put("confirm_method", confirmMethod)
            if (reason != null) put("reason", reason)
        }

    companion object {
        fun parse(line: String): IntercomEntry {
            val json = JSONObject(line)
            val wire = json.getString("type")
            val type = IntercomType.entries.firstOrNull { it != IntercomType.UNKNOWN && it.wire == wire }
            if (type == null) {
                // Keep the original row and its sequence; skip interpreting newer payload fields.
                return IntercomEntry(
                    json.getString("install_id"), json.getLong("seq"), IntercomType.UNKNOWN,
                    IntercomSource.APP,
                    IntercomStamp(runCatching { Instant.parse(json.optString("at")) }.getOrDefault(Instant.MAX), -1, -1),
                    opaqueLine = line
                )
            }
            return IntercomEntry(
                json.getString("install_id"), json.getLong("seq"),
                type,
                IntercomSource.entries.first { it.wire == json.getString("source") },
                IntercomStamp(
                    Instant.parse(json.getString("at")),
                    json.getLong("elapsed_ms"),
                    json.getInt("boot_count")
                ),
                if (json.isNull("connected")) null else json.getBoolean("connected"),
                if (json.isNull("dup_of")) null else json.getLong("dup_of"),
                json.getString("app_version"),
                if (json.has("from_seq")) json.getLong("from_seq") else null,
                if (json.has("to_seq")) json.getLong("to_seq") else null,
                json.optString("outing_id").takeIf { it.isNotEmpty() },
                json.optString("origin").takeIf { it.isNotEmpty() },
                json.optString("confirm_method").takeIf { it.isNotEmpty() },
                json.optString("reason").takeIf { it.isNotEmpty() },
                json.optString("journey_id").takeIf { it.isNotEmpty() }
            )
        }
    }
}

/** このクラスには記録用の単一スレッドからだけアクセスする。 */
internal class IntercomJournal(context: Context) {
    private val directory = File(context.filesDir, "intercom")
    private val log = AtomicFile(File(directory, "events.jsonl"))
    private val prefs = IntercomPrefs.file(context)
    private val entries = ArrayList<IntercomEntry>()
    val installId: String
    private var lastSeq: Long
    var ackedSeq = prefs.getLong("acked_seq", 0)
        private set

    init {
        directory.mkdirs()
        recover()
        installId = entries.firstOrNull()?.installId
            ?: prefs.getString("install_id", null)
            ?: UUID.randomUUID().toString()
        lastSeq = maxOf(prefs.getLong("last_seq", 0), entries.lastOrNull()?.seq ?: 0)
        check(prefs.edit().putString("install_id", installId).putLong("last_seq", lastSeq).commit())
        val cutoff = Instant.now().minusSeconds(30 * 24 * 60 * 60L)
        rewriteIfNeeded(entries.filter { it.seq > ackedSeq || !it.stamp.at.isBefore(cutoff) })
    }

    val latestSeq: Long get() = lastSeq
    val pendingCount: Int get() = entries.count { it.seq > ackedSeq }

    fun recent() = entries.asReversed().asSequence()
        .filter { it.duplicateOf == null && it.type != IntercomType.UNKNOWN }.take(20).toList()

    fun hasWalkEnd(outingId: String): Boolean = IntercomSequence.hasWalkEnd(entries, outingId)

    fun pending() = IntercomSequence.pending(entries, ackedSeq)

    fun firstUnsupportedPendingSeq() = IntercomSequence.firstUnsupportedPendingSeq(entries, ackedSeq)

    data class Link(val connected: Boolean?, val connectedSince: Instant?, val lastConnectedAt: Instant?)

    fun link(bootCount: Int): Link = IntercomSequence.link(entries, bootCount)

    fun append(
        type: IntercomType,
        source: IntercomSource,
        stamp: IntercomStamp,
        connected: Boolean? = null,
        outingId: String? = null,
        origin: String? = null,
        confirmMethod: String? = null,
        reason: String? = null,
        journeyId: String? = null
    ): IntercomEntry? {
        require(type != IntercomType.UNKNOWN)
        if (type == IntercomType.SNAPSHOT && link(stamp.bootCount).connected == connected) {
            val snapshot = entries.lastOrNull { it.type == IntercomType.SNAPSHOT }
            if (snapshot != null && snapshot.connected == connected &&
                snapshot.stamp.bootCount == stamp.bootCount &&
                stamp.elapsedMs - snapshot.stamp.elapsedMs in 0 until SNAPSHOT_REPEAT_MS
            ) return null
        }
        val dup = if (type.linkEvent) IntercomSequence.duplicateOf(entries, type, stamp) else null
        val entry = IntercomEntry(
            installId, lastSeq + 1, type, source, stamp, connected, dup,
            outingId = outingId, origin = origin,
            confirmMethod = confirmMethod, reason = reason, journeyId = journeyId
        )
        val compacted = IntercomSequence.withRoomFor(entries, entry, ackedSeq)
        if (compacted == null) {
            appendLine(entry)
        } else {
            // 行の削除と、その番号を知らせる記録を一度に確定する。
            rewrite(compacted)
            persistSeq(compacted.last().seq)
        }
        return entry
    }

    fun acknowledge(seq: Long): Boolean {
        if (!IntercomSequence.acceptsAck(ackedSeq, lastSeq, seq)) return false
        if (seq == ackedSeq) return true
        if (!prefs.edit().putLong("acked_seq", seq).commit()) return false
        ackedSeq = seq
        return true
    }

    fun clearSent() {
        rewriteIfNeeded(entries.filter { it.seq > ackedSeq })
    }

    private fun appendLine(entry: IntercomEntry) {
        RandomAccessFile(log.baseFile, "rw").use { file ->
            val start = file.length()
            file.seek(start)
            try {
                file.write(encoded(entry))
                file.fd.sync()
            } catch (failure: Exception) {
                file.setLength(start)
                throw failure
            }
        }
        entries.add(entry)
        persistSeq(entry.seq)
    }

    private fun persistSeq(seq: Long) {
        lastSeq = seq
        // 起動時に末尾の seq と照合するので、追記後のプロセス終了でも重複しない。
        prefs.edit().putLong("last_seq", lastSeq).commit()
    }

    private fun recover() {
        val bytes = try {
            log.readFully()
        } catch (e: FileNotFoundException) {
            if (log.baseFile.exists()) throw e
            return
        }
        val length = bytes.indexOfLast { it == '\n'.code.toByte() } + 1
        bytes.copyOf(length).toString(StandardCharsets.UTF_8).lineSequence()
            .filter { it.isNotEmpty() }.forEach { entries.add(IntercomEntry.parse(it)) }
        if (length < bytes.size) {
            RandomAccessFile(log.baseFile, "rw").use { file ->
                file.setLength(length.toLong())
                file.fd.sync()
            }
        }
    }

    private fun rewriteIfNeeded(kept: List<IntercomEntry>) {
        if (kept.size == entries.size) return
        rewrite(kept)
    }

    private fun rewrite(kept: List<IntercomEntry>) {
        val output = log.startWrite()
        try {
            kept.forEach { output.write(encoded(it)) }
            output.flush()
            output.fd.sync()
            log.finishWrite(output)
        } catch (failure: Exception) {
            log.failWrite(output)
            throw failure
        }
        entries.clear()
        entries.addAll(kept)
    }

    private fun encoded(entry: IntercomEntry) =
        ((entry.opaqueLine ?: entry.json().toString()) + "\n").toByteArray(Charsets.UTF_8)

    companion object {
        private const val SNAPSHOT_REPEAT_MS = 60 * 60 * 1_000L
    }
}


internal object IntercomSequence {
    private const val JOURNAL_LIMIT = 5_000
    private const val BATCH_LIMIT = 200
    private const val DUPLICATE_WINDOW_MS = 10_000L

    fun hasWalkEnd(entries: List<IntercomEntry>, outingId: String): Boolean =
        entries.any { it.type == IntercomType.WALK_OUTING_ENDED && it.outingId == outingId }

    fun link(entries: List<IntercomEntry>, bootCount: Int): IntercomJournal.Link {
        var connected: Boolean? = null
        var since: Instant? = null
        var lastConnectedAt: Instant? = null
        var previousBoot: Int? = null
        for (event in entries) {
            if (event.duplicateOf != null || event.type == IntercomType.UNKNOWN ||
                event.type == IntercomType.WALK_OUTING_STARTED || event.type == IntercomType.WALK_OUTING_ENDED
            ) continue
            if (event.stamp.bootCount != previousBoot) {
                connected = null
                since = null
                previousBoot = event.stamp.bootCount
            }
            val state = when (event.type) {
                IntercomType.CONNECTED -> true
                IntercomType.DISCONNECTED, IntercomType.ADAPTER_OFF -> false
                IntercomType.SNAPSHOT -> event.connected
                IntercomType.PERMISSION_MISSING -> null
                else -> continue
            }
            if (state == true && connected != true) {
                since = event.stamp.at
                lastConnectedAt = since
            } else if (state != true) {
                since = null
            }
            connected = state
        }
        return if (previousBoot == bootCount) IntercomJournal.Link(connected, since, lastConnectedAt)
        else IntercomJournal.Link(null, null, lastConnectedAt)
    }

    fun acceptsAck(current: Long, lastSeq: Long, candidate: Long): Boolean = candidate in current..lastSeq

    fun withRoomFor(
        entries: List<IntercomEntry>,
        entry: IntercomEntry,
        ackedSeq: Long
    ): List<IntercomEntry>? {
        if (entries.size < JOURNAL_LIMIT) return null
        val removeCount = entries.size - (JOURNAL_LIMIT - 2)
        val removed = entries.take(removeCount)
        val marker = IntercomEntry(
            entry.installId, entry.seq + 1, IntercomType.DROPPED, IntercomSource.APP, entry.stamp,
            droppedFrom = removed.minOf { prior ->
                prior.droppedFrom?.takeIf { prior.seq > ackedSeq } ?: prior.seq
            },
            droppedTo = removed.last().seq
        )
        return entries.drop(removeCount) + entry + marker
    }

    fun firstUnsupportedPendingSeq(entries: List<IntercomEntry>, ackedSeq: Long): Long? =
        entries.firstOrNull { it.seq > ackedSeq && it.type == IntercomType.UNKNOWN }?.seq

    fun pending(entries: List<IntercomEntry>, ackedSeq: Long): List<IntercomEntry> {
        // Do not upload opaque fields or skip a sequence the receiver has not accepted.
        val stopAt = firstUnsupportedPendingSeq(entries, ackedSeq)
        val unsent = entries.asSequence().filter { it.seq > ackedSeq }
        val prefix = unsent.filter { stopAt == null || it.seq < stopAt }
        val firstAvailableSeq = prefix.firstOrNull()?.seq ?: stopAt ?: return emptyList()
        if (firstAvailableSeq == ackedSeq + 1) return prefix.take(BATCH_LIMIT).toList()
        // A compaction marker has a new seq, but may describe only an earlier gap.
        // Let those notices through; the ACK guard still cannot cross a retained opaque row.
        val eligibleNotices = unsent.filter { entry ->
            stopAt == null || (entry.droppedTo?.let { it < stopAt } == true)
        }
        val gapNotices = gapNotices(eligibleNotices, firstAvailableSeq, ackedSeq)
        // 先頭の欠番を示す dropped を先に送り、残りの枠で通常の記録を送る。
        val notices = gapNotices.mapTo(HashSet()) { it.seq }
        return gapNotices + prefix.filter { it.seq !in notices }
            .take(BATCH_LIMIT - notices.size).toList()
    }

    private fun gapNotices(
        unsent: Sequence<IntercomEntry>,
        firstAvailableSeq: Long,
        ackedSeq: Long
    ): List<IntercomEntry> {
        val candidates = unsent.filter { it.type == IntercomType.DROPPED }
            .sortedBy { it.droppedFrom }.toList()
        var missing = ackedSeq + 1
        val notices = ArrayList<IntercomEntry>()
        for (candidate in candidates) {
            if (missing >= firstAvailableSeq || notices.size == BATCH_LIMIT) break
            val from = candidate.droppedFrom ?: continue
            val to = candidate.droppedTo ?: continue
            if (from <= missing && missing <= to) {
                notices.add(candidate)
                missing = to + 1
            }
        }
        return notices
    }

    fun duplicateOf(
        entries: List<IntercomEntry>,
        type: IntercomType,
        stamp: IntercomStamp
    ): Long? {
        val previous = entries.lastOrNull { it.type.linkEvent || it.type == IntercomType.ADAPTER_OFF }
            ?: return null
        if (previous.type != type || previous.stamp.bootCount != stamp.bootCount) return null
        val origin = previous.duplicateOf?.let { seq -> entries.lastOrNull { it.seq == seq } } ?: previous
        return origin.seq.takeIf { stamp.elapsedMs - origin.stamp.elapsedMs in 0..DUPLICATE_WINDOW_MS }
    }
}
