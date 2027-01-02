package mascot.overlay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * Owns the explicit Walk controls. No location, microphone, new network client,
 * automatic start, or Bluetooth-disconnect ending. The controls run on the main
 * thread; the Drive handoff may also come from the voice worker.
 */
internal object WalkOutingController {
    const val receiverReady = true
    const val ACTION_DIAGNOSTIC = "mascot.overlay.OUTING_DIAGNOSTIC_CHANGED"
    private const val ACTIVE_KEY = "walk_outing_active"
    private const val DIAGNOSTIC_KEY = "walk_outing_diagnostic"
    private val handler = Handler(Looper.getMainLooper())
    private var deadline: Runnable? = null
    private var restoringId: String? = null
    private var finishingId: String? = null

    private data class Active(
        val id: String, val journey: String?, val start: IntercomStamp,
        val pendingEnd: WalkHandoffEnd? = null
    )

    fun startedAt(context: Context): Instant? = synchronized(OutingModeLock) {
        active(context)?.takeUnless { it.id == finishingId }?.start?.at
    }

    fun closeForDriveStart(context: Context, driveBoundary: IntercomStamp) = synchronized(OutingModeLock) {
        if (!receiverReady) return@synchronized
        val app = context.applicationContext
        val current = active(app) ?: return@synchronized
        val end = walkEndAtDriveStart(current.start, driveBoundary)
        try {
            finish(app, current, end.boundary, end.reason, driveHasPriority = true)
        } catch (_: RuntimeException) {
            // Even a local writer failure must not stop the Drive start.
            // Preserve the recovery marker if the writer could not be queued.
            schedule(app, 30_000L)
            val at = walkDiagnosticTime.format(end.boundary.at)
            recordOutingDiagnostic(app, DIAGNOSTIC_KEY, "$at 散歩終了（ドライブ開始）: 記録処理を受け付けられませんでした")
        }
    }

    fun toggle(context: Context) = synchronized(OutingModeLock) {
        val app = context.applicationContext
        val now = IntercomStamp.now(app)
        val current = active(app)
        if (current == null) {
            start(app, now)
        } else if (Prefs.isDriveActive(app) && receiverReady) {
            Toast.makeText(app, "散歩の記録はドライブ開始で閉じたよ", Toast.LENGTH_SHORT).show()
            restore(app)
        } else {
            val capped = walkCapBoundary(current.start, now)
            finish(app, current, capped ?: now, if (capped == null) DriveModeLogic.END_MANUAL else DriveModeLogic.END_CAP)
        }
    }

    fun restore(context: Context) = synchronized(OutingModeLock) {
        // A review / disabled build must not enqueue rows or schedule new work.
        if (!receiverReady) return@synchronized
        val app = context.applicationContext
        val current = active(app) ?: return@synchronized
        if (current.id == restoringId || current.id == finishingId) return@synchronized
        restoringId = current.id
        // Capture the Drive boundary before the asynchronous journal lookup.
        // Drive may have ended by the time the writer calls us back.
        val savedDriveStarted = Prefs.driveStartedAtMs(app).takeIf { Prefs.isDriveActive(app) && it > 0L }
        IntercomRecorder.inspectWalkEnd(app, current.id, onFailure = {
            synchronized(OutingModeLock) {
                if (restoringId == current.id) restoringId = null
                if (active(app)?.id == current.id && finishingId != current.id)
                    schedule(app, 30_000L)
            }
        }) { alreadyEnded ->
            synchronized(OutingModeLock) restoreResult@ {
                if (restoringId == current.id) restoringId = null
                val latest = active(app) ?: return@restoreResult
                if (latest.id != current.id || finishingId == current.id) return@restoreResult
                val now = IntercomStamp.now(app)
                val liveDriveStarted = Prefs.driveStartedAtMs(app).takeIf { Prefs.isDriveActive(app) && it > 0L }
                val driveStarted = listOfNotNull(savedDriveStarted, liveDriveStarted).minOrNull()
                when (val plan = walkRestorePlan(latest.start, alreadyEnded, driveStarted, now, latest.pendingEnd)) {
                    WalkRestorePlan.Clear -> clearActive(app)
                    is WalkRestorePlan.End -> finish(app, latest, plan.end.boundary, plan.end.reason,
                        driveHasPriority = driveStarted != null || plan.end.reason == WALK_END_DRIVE_STARTED)
                    is WalkRestorePlan.Wait -> schedule(app, plan.delayMs)
                }
            }
        }
    }

    // A future trip caller can pass the same journey UUID to this and the Drive path.
    fun start(context: Context, boundary: IntercomStamp, journeyId: String? = null) = synchronized(OutingModeLock) {
        val app = context.applicationContext
        if (active(app) != null) return@synchronized
        if (receiverReady && Prefs.isDriveActive(app)) {
            val at = walkDiagnosticTime.format(boundary.at)
            recordOutingDiagnostic(app, DIAGNOSTIC_KEY, "$at 散歩開始: ドライブを終了してから開始してください")
            handler.post { Toast.makeText(app, "ドライブを終了してから散歩を始めてね", Toast.LENGTH_SHORT).show() }
            return@synchronized
        }
        val current = Active(UUID.randomUUID().toString(), journeyId, boundary)
        val result = IntercomRecorder.appendWalkOuting(
            app, IntercomType.WALK_OUTING_STARTED, boundary, current.id, DriveModeLogic.ORIGIN_MANUAL,
            journeyId = journeyId, receiverReady = receiverReady
        )
        if (result == WalkRecordResult.QUEUED) {
            IntercomPrefs.file(app).edit().putString(ACTIVE_KEY, JSONObject()
                .put("id", current.id).put("journey", current.journey)
                .put("at", boundary.at.toString()).put("elapsed", boundary.elapsedMs)
                .put("boot", boundary.bootCount).toString()).apply()
            schedule(app, walkRemainingMs(boundary, IntercomStamp.now(app)))
            Toast.makeText(app, "散歩モードを始めたよ", Toast.LENGTH_SHORT).show()
        }
        diagnose(app, "散歩開始", boundary.at, result)
    }

    private fun finish(
        app: Context, current: Active, boundary: IntercomStamp, reason: String,
        driveHasPriority: Boolean = false
    ) = synchronized(OutingModeLock) {
        if (!receiverReady) return@synchronized
        val latest = active(app) ?: return@synchronized
        if (latest.id != current.id || finishingId == current.id) return@synchronized
        val end = latest.pendingEnd ?: WalkHandoffEnd(boundary, reason)
        val label = when (end.reason) {
            DriveModeLogic.END_CAP -> "散歩終了（上限）"
            WALK_END_DRIVE_STARTED -> "散歩終了（ドライブ開始）"
            else -> "散歩終了（手動）"
        }
        // Persist the original end before enqueue: the writer or the process may
        // stop before saving, and Drive may no longer be active at the next wake.
        val stored = runCatching {
            val prefs = IntercomPrefs.file(app)
            val marker = JSONObject(prefs.getString(ACTIVE_KEY, null) ?: return@synchronized)
            marker.put("end", walkPendingEndJson(end))
            prefs.edit().putString(ACTIVE_KEY, marker.toString()).commit()
        }.getOrDefault(false)
        if (!stored) {
            schedule(app, 30_000L)
            recordOutingDiagnostic(app, DIAGNOSTIC_KEY,
                "${walkDiagnosticTime.format(end.boundary.at)} $label: 終了の控えを保存できませんでした")
            return@synchronized
        }
        val result = try {
            IntercomRecorder.appendWalkOuting(
                app, IntercomType.WALK_OUTING_ENDED, end.boundary, latest.id, DriveModeLogic.ORIGIN_MANUAL,
                journeyId = latest.journey, reason = end.reason, receiverReady = receiverReady,
                afterSave = {
                    synchronized(OutingModeLock) {
                        if (finishingId == current.id) finishingId = null
                        if (active(app)?.id == current.id) {
                            clearActive(app)
                            if (!driveHasPriority && end.reason != WALK_END_DRIVE_STARTED) handler.post {
                                Toast.makeText(app, "散歩モードを止めたよ", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onFailure = {
                    synchronized(OutingModeLock) {
                        if (finishingId == current.id) finishingId = null
                        if (active(app)?.id == current.id) {
                            schedule(app, 30_000L)
                            recordOutingDiagnostic(app, DIAGNOSTIC_KEY,
                                "${walkDiagnosticTime.format(end.boundary.at)} $label: 保存できませんでした")
                        }
                    }
                }
            )
        } catch (_: RuntimeException) {
            schedule(app, 30_000L)
            recordOutingDiagnostic(app, DIAGNOSTIC_KEY,
                "${walkDiagnosticTime.format(end.boundary.at)} $label: 記録処理を受け付けられませんでした")
            return@synchronized
        }
        if (result == WalkRecordResult.QUEUED) {
            // Do not remove the persisted active marker until the end row is
            // durable. The writer callback takes this lock after we release it.
            finishingId = current.id
            deadline?.let { handler.removeCallbacks(it) }
            deadline = null
        }
        // For any rejection leave the pending end available to restore.
        diagnose(app, label, end.boundary.at, result)
    }

    private fun clearActive(app: Context) {
        IntercomPrefs.file(app).edit().remove(ACTIVE_KEY).apply()
        deadline?.let { handler.removeCallbacks(it) }
        deadline = null
    }

    private fun schedule(app: Context, delayMs: Long) {
        deadline?.let { handler.removeCallbacks(it) }
        val callback = object : Runnable {
            override fun run() {
                synchronized(OutingModeLock) {
                    if (deadline !== this) return@synchronized
                    deadline = null
                    restore(app)
                }
            }
        }
        deadline = callback
        handler.postDelayed(callback, delayMs.coerceAtLeast(1L))
    }

    private fun active(context: Context): Active? {
        val raw = IntercomPrefs.file(context).getString(ACTIVE_KEY, null) ?: return null
        return runCatching {
            val row = JSONObject(raw)
            Active(row.getString("id"), if (row.isNull("journey")) null else row.getString("journey"),
                IntercomStamp(Instant.parse(row.getString("at")), row.getLong("elapsed"), row.getInt("boot")),
                readWalkPendingEnd(row))
        }.getOrNull()
    }

    private fun diagnose(context: Context, label: String, at: Instant, result: WalkRecordResult) {
        val detail = when (result) {
            WalkRecordResult.QUEUED -> "記録処理を受け付けました（保存・送信は未確認）"
            WalkRecordResult.RECEIVER_NOT_READY -> "中継準備中のため記録していません"
            WalkRecordResult.INVALID_INPUT -> "入力が不正なため記録していません"
        }
        val stamp = walkDiagnosticTime.format(at)
        recordOutingDiagnostic(context, DIAGNOSTIC_KEY, "$stamp $label: $detail")
    }
}

// Shared lock for switching active modes and enqueuing the Walk boundary.
internal object OutingModeLock

internal const val WALK_END_DRIVE_STARTED = "drive_started"

internal data class WalkHandoffEnd(val boundary: IntercomStamp, val reason: String)

internal fun walkPendingEndJson(end: WalkHandoffEnd): JSONObject = JSONObject()
    .put("at", end.boundary.at.toString())
    .put("elapsed", end.boundary.elapsedMs)
    .put("boot", end.boundary.bootCount)
    .put("reason", end.reason)

internal fun readWalkPendingEnd(marker: JSONObject): WalkHandoffEnd? {
    val end = marker.optJSONObject("end") ?: return null
    return runCatching {
        val reason = end.getString("reason")
        require(reason == DriveModeLogic.END_MANUAL || reason == DriveModeLogic.END_CAP ||
            reason == WALK_END_DRIVE_STARTED)
        WalkHandoffEnd(
            IntercomStamp(Instant.parse(end.getString("at")), end.getLong("elapsed"), end.getInt("boot")),
            reason
        )
    }.getOrNull()
}

internal fun walkEndAtDriveStart(start: IntercomStamp, driveBoundary: IntercomStamp): WalkHandoffEnd {
    val bounded = if (driveBoundary.at.isBefore(start.at) ||
        (start.bootCount >= 0 && driveBoundary.bootCount == start.bootCount &&
            driveBoundary.elapsedMs < start.elapsedMs)) start else driveBoundary
    val cap = walkCapBoundary(start, bounded)
    // A deadline that already passed still ends at the cap, even if its
    // callback did not run. Otherwise reuse the exact Drive start stamp.
    return if (cap != null && !cap.at.isAfter(bounded.at))
        WalkHandoffEnd(cap, DriveModeLogic.END_CAP)
    else WalkHandoffEnd(bounded, WALK_END_DRIVE_STARTED)
}

internal sealed class WalkRestorePlan {
    object Clear : WalkRestorePlan()
    data class End(val end: WalkHandoffEnd) : WalkRestorePlan()
    data class Wait(val delayMs: Long) : WalkRestorePlan()
}

internal fun walkRestorePlan(
    start: IntercomStamp,
    alreadyEnded: Boolean,
    driveStartedAtMs: Long?,
    now: IntercomStamp,
    pendingEnd: WalkHandoffEnd? = null
): WalkRestorePlan {
    if (alreadyEnded) return WalkRestorePlan.Clear
    if (pendingEnd != null) return WalkRestorePlan.End(pendingEnd)
    if (driveStartedAtMs != null && driveStartedAtMs > 0L) {
        // Only the wall time was persisted for Drive; never fabricate boot or
        // elapsed time from the time at which we happened to restore.
        val boundary = IntercomStamp(Instant.ofEpochMilli(driveStartedAtMs), 0L, -1)
        return WalkRestorePlan.End(walkEndAtDriveStart(start, boundary))
    }
    val cap = walkCapBoundary(start, now)
    return if (cap != null) WalkRestorePlan.End(WalkHandoffEnd(cap, DriveModeLogic.END_CAP))
        else WalkRestorePlan.Wait(walkRemainingMs(start, now))
}

private val walkDiagnosticTime =
    java.time.format.DateTimeFormatter.ofPattern("M/d H:mm").withZone(intercomTimeZone)

private fun sameWalkBoot(start: IntercomStamp, now: IntercomStamp): Boolean =
    start.bootCount >= 0 && start.bootCount == now.bootCount && now.elapsedMs >= start.elapsedMs

internal fun walkRemainingMs(start: IntercomStamp, now: IntercomStamp): Long {
    val elapsed = if (sameWalkBoot(start, now)) now.elapsedMs - start.elapsedMs
        else (now.at.toEpochMilli() - start.at.toEpochMilli()).coerceAtLeast(0L)
    return (DriveModeLogic.OUTING_MAX_MS - elapsed).coerceAtLeast(0L)
}

// Reuse the existing outing safety cap. Idling is not an end condition.
// Use the deadline, not the time the process happens to wake up to check it.
internal fun walkCapBoundary(start: IntercomStamp, now: IntercomStamp): IntercomStamp? {
    if (walkRemainingMs(start, now) > 0L) return null
    val cap = DriveModeLogic.OUTING_MAX_MS
    val at = start.at.plusMillis(cap)
    return if (sameWalkBoot(start, now)) IntercomStamp(at, start.elapsedMs + cap, start.bootCount)
        else IntercomStamp(at, 0L, -1)
}
