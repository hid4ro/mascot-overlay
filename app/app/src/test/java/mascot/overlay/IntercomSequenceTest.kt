package mascot.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class IntercomSequenceTest {
    @Test fun duplicateReferencesFirstObservationAndNeverCrossesReboot() {
        val original = event(1, elapsed = 1_000, type = IntercomType.CONNECTED)
        val copy = event(2, elapsed = 6_000, type = IntercomType.CONNECTED).copy(
            source = IntercomSource.HFP, duplicateOf = 1
        )
        val seen = listOf(original, copy)
        assertEquals(1L, IntercomSequence.duplicateOf(seen, IntercomType.CONNECTED, stamp(11_000)))
        assertNull(IntercomSequence.duplicateOf(seen, IntercomType.CONNECTED, stamp(11_001)))
        assertNull(IntercomSequence.duplicateOf(seen, IntercomType.CONNECTED, stamp(7_000, 2)))
        assertNull(IntercomSequence.duplicateOf(seen, IntercomType.DISCONNECTED, stamp(7_000)))
    }

    @Test fun compactionKeepsFiveThousandRowsAndRecordsMissingSequenceRange() {
        val entries = (1L..5_000L).map { event(it) }
        assertNull(IntercomSequence.withRoomFor(entries.dropLast(1), event(5_000), 0))
        val compacted = checkNotNull(IntercomSequence.withRoomFor(entries, event(5_001), 0))
        assertEquals(5_000, compacted.size)
        assertEquals(3L, compacted.first().seq)
        val marker = compacted.last()
        assertEquals(5_002L, marker.seq)
        assertEquals(IntercomType.DROPPED, marker.type)
        assertEquals(1L, marker.droppedFrom)
        assertEquals(2L, marker.droppedTo)
        val batch = IntercomSequence.pending(compacted, 0)
        assertEquals(200, batch.size)
        assertEquals(marker, batch.first())
        assertEquals(3L, batch[1].seq)
    }

    @Test fun compactionReportsNoncontiguousBoundsAndCarriesUnsentDropMarker() {
        val olderMarker = event(4, type = IntercomType.DROPPED).copy(droppedFrom = 1L, droppedTo = 2L)
        val entries = listOf(olderMarker, event(6)) + (7L..5_004L).map { event(it) }
        val compacted = checkNotNull(IntercomSequence.withRoomFor(entries, event(5_005), 0))
        assertEquals(1L, compacted.last().droppedFrom)
        assertEquals(6L, compacted.last().droppedTo)
        assertEquals(7L, compacted.first().seq)
    }

    @Test fun acknowledgementCanOnlyMoveForwardWithinTheJournal() {
        assertTrue(IntercomSequence.acceptsAck(10, 200, 10))
        assertTrue(IntercomSequence.acceptsAck(10, 200, 150))
        assertFalse(IntercomSequence.acceptsAck(10, 200, 9))
        assertFalse(IntercomSequence.acceptsAck(10, 200, 201))
    }

    @Test fun intercomDeviceSelectionMigrationAndRoundTrip() {
        // 旧単一選択は初期選択として引き継がれる (sub 3616)
        assertEquals(
            listOf(IntercomPrefs.Device("AA:01", "DT01")),
            IntercomPrefs.legacyDevice("AA:01", "DT01")
        )
        assertEquals(emptyList<IntercomPrefs.Device>(),
            IntercomPrefs.legacyDevice(null, null))
        val devices = listOf(
            IntercomPrefs.Device("AA:01", "DT01"),
            IntercomPrefs.Device("AA:02", "Other Intercom")
        )
        assertEquals(
            devices.sortedBy { it.name.lowercase() },
            IntercomPrefs.decodeDevices(IntercomPrefs.encodeDevices(devices))
        )
        assertEquals(emptyList<IntercomPrefs.Device>(),
            IntercomPrefs.decodeDevices(emptySet()))
    }

    @Test fun driveOutingEntryJsonRoundTripAndOldLineParse() {
        val outingId = "22222222-2222-4222-8222-222222222222"
        val confirmed = event(7, type = IntercomType.DRIVE_OUTING_CONFIRMED)
            .copy(
                source = IntercomSource.APP,
                outingId = outingId,
                origin = DriveModeLogic.ORIGIN_AUTO,
                confirmMethod = DriveModeLogic.CONFIRM_SPEED
            )
        val json = confirmed.json()
        assertEquals("drive_outing_confirmed", json.getString("type"))
        assertEquals(outingId, json.getString("outing_id"))
        assertEquals("auto", json.getString("origin"))
        assertEquals("speed", json.getString("confirm_method"))
        assertFalse(json.has("reason"))
        val parsed = IntercomEntry.parse(json.toString())
        assertEquals(confirmed.outingId, parsed.outingId)
        assertEquals(confirmed.origin, parsed.origin)
        assertEquals(confirmed.confirmMethod, parsed.confirmMethod)
        assertNull(parsed.reason)

        val ended = event(8, type = IntercomType.DRIVE_OUTING_ENDED)
            .copy(
                source = IntercomSource.APP,
                outingId = outingId,
                origin = DriveModeLogic.ORIGIN_MANUAL,
                reason = DriveModeLogic.END_MANUAL
            )
        val endedJson = ended.json()
        assertEquals("manual", endedJson.getString("reason"))
        assertFalse(endedJson.has("confirm_method"))
        assertEquals(
            DriveModeLogic.END_MANUAL,
            IntercomEntry.parse(endedJson.toString()).reason
        )

        // 旧行（おでかけ項目なし）は従来どおり読める。
        val old = event(1, type = IntercomType.CONNECTED)
        val oldJson = old.json()
        assertFalse(oldJson.has("outing_id"))
        val oldParsed = IntercomEntry.parse(oldJson.toString())
        assertNull(oldParsed.outingId)
        assertNull(oldParsed.origin)
        assertNull(oldParsed.confirmMethod)
        assertNull(oldParsed.reason)
    }

    @Test fun walkJourneyIdRoundTripsAndLegacyRowHasNoJourneyId() {
        val walk = event(3, type = IntercomType.WALK_OUTING_ENDED).copy(
            outingId = "01234567-89ab-cdef-0123-456789abcdef",
            journeyId = "00000000-0000-4000-8000-000000000002",
            origin = DriveModeLogic.ORIGIN_MANUAL, reason = DriveModeLogic.END_MANUAL
        )
        assertEquals(walk, IntercomEntry.parse(walk.json().toString()))
        val old = event(4, type = IntercomType.CONNECTED)
        assertFalse(old.json().has("journey_id"))
        assertEquals(old, IntercomEntry.parse(old.json().toString()))
    }

    @Test fun walkQueueReportsRejectedInputAndDoesNotEnqueueUntilReceiverReady() {
        val boundary = stamp(900, 1)
        val submitted = mutableListOf<IntercomStamp>()
        val type = IntercomType.WALK_OUTING_STARTED
        val origin = DriveModeLogic.ORIGIN_MANUAL
        val outing = "01234567-89ab-cdef-0123-456789abcdef"
        val journey = "00000000-0000-4000-8000-000000000002"
        fun enqueue(id: String, ready: Boolean, journeyId: String? = null) =
            enqueueWalkRecord(type, boundary, id, origin, journeyId, null, ready) { original, _ ->
                submitted.add(original)
            }
        val invalidIds = listOf("", "walk-a", outing.uppercase(), outing.dropLast(1),
            "$outing ", "$outing\n", outing.replaceFirst('a', 'g'), outing.replace("-", ""))
        for (invalid in invalidIds) {
            assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(invalid, true))
            assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(outing, true, invalid))
            assertFalse(isValidOptionalIntercomJourneyId(invalid))
        }
        assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(outing, false, "trip-a"))
        assertEquals(WalkRecordResult.RECEIVER_NOT_READY, enqueue(outing, false))
        assertTrue(submitted.isEmpty())
        assertEquals(WalkRecordResult.QUEUED, enqueue(outing, true))
        assertEquals(WalkRecordResult.QUEUED, enqueue(outing, true, journey))
        assertEquals(listOf(boundary, boundary), submitted)
    }

    @Test fun optionalDriveJourneyIdAcceptsLegacyAndLowercaseUuidOnly() {
        assertTrue(isValidOptionalIntercomJourneyId(null))
        assertTrue(isValidOptionalIntercomJourneyId("01234567-89ab-cdef-0123-456789abcdef"))
        assertFalse(isValidOptionalIntercomJourneyId("01234567-89AB-CDEF-0123-456789ABCDEF"))
        assertFalse(isValidOptionalIntercomJourneyId("trip-a"))
    }

    @Test fun driveRetainsRecordWithoutInvalidJourneyIdButRejectsMalformedOutingId() {
        val id = "01234567-89ab-cdef-0123-456789abcdef"
        val origin = DriveModeLogic.ORIGIN_MANUAL
        assertNull(driveOutingInputRejection(id, origin))
        assertEquals("外出IDの形式が不正です", driveOutingInputRejection(id.uppercase(), origin))
        assertNull(driveJourneyIdForRecording(null))
        assertEquals(id, driveJourneyIdForRecording(id))
        val row = event(3, type = IntercomType.DRIVE_OUTING_STARTED).copy(
            outingId = id, origin = origin, journeyId = driveJourneyIdForRecording("trip-a"))
        assertEquals(id, row.json().getString("outing_id"))
        assertFalse(row.json().has("journey_id"))
    }

    @Test fun walkCapUsesDeadlineNotLateWakeAndDoesNotEndAtARest() {
        val at = Instant.parse("2026-12-19T00:00:00Z")
        val start = IntercomStamp(at, 50L, 7)
        val cap = DriveModeLogic.OUTING_MAX_MS
        assertNull(walkCapBoundary(start, IntercomStamp(at.plusSeconds(3_600), 3_600_050L, 7)))
        assertNull(walkCapBoundary(start, IntercomStamp(at.plusMillis(cap - 1), cap + 49L, 7)))
        assertEquals(IntercomStamp(at.plusMillis(cap), cap + 50L, 7),
            walkCapBoundary(start, IntercomStamp(at.plusMillis(cap + 9_000), cap + 9_050L, 7)))
        assertEquals(IntercomStamp(at.plusMillis(cap), 0L, -1),
            walkCapBoundary(start, IntercomStamp(at.plusMillis(cap + 2_000), 1_000L, 8)))
    }

    @Test fun driveHandoffClosesWalkAtSharedBoundaryUnlessCapAlreadyPassed() {
        val at = Instant.parse("2026-12-19T00:00:00Z")
        val walk = IntercomStamp(at, 500L, 7)
        val drive = IntercomStamp(at.plusSeconds(25), 25_500L, 7)
        assertEquals(WalkHandoffEnd(drive, "drive_started"), walkEndAtDriveStart(walk, drive))
        val capMs = DriveModeLogic.OUTING_MAX_MS
        val afterCap = IntercomStamp(at.plusMillis(capMs + 1L), 501L + capMs, 7)
        assertEquals(WalkHandoffEnd(IntercomStamp(at.plusMillis(capMs), 500L + capMs, 7), "cap"),
            walkEndAtDriveStart(walk, afterCap))
    }

    @Test fun restoreWithDriveOnlyUsesSavedBoundaryNotRestartTime() {
        val at = Instant.parse("2026-12-19T00:00:00Z")
        val start = IntercomStamp(at, 500L, 7)
        val driveAt = at.plusSeconds(25)
        val now = IntercomStamp(at.plusSeconds(600), 1_000L, 8)
        val rows = listOf(event(1, type = IntercomType.WALK_OUTING_STARTED).copy(outingId = "walk"))
        val ended = IntercomSequence.hasWalkEnd(rows, "walk")
        assertFalse(ended)
        assertEquals(WalkRestorePlan.End(WalkHandoffEnd(
            IntercomStamp(driveAt, 0L, -1), "drive_started")),
            walkRestorePlan(start, ended, driveAt.toEpochMilli(), now))
    }

    @Test fun restoreWithEndedOnlyOrBothSavedClearsMarkerWithoutAnotherEnd() {
        val at = Instant.parse("2026-12-19T00:00:00Z")
        val start = IntercomStamp(at, 500L, 7)
        val now = IntercomStamp(at.plusSeconds(600), 1_000L, 8)
        val driveAt = at.plusSeconds(25).toEpochMilli()
        val ended = event(2, type = IntercomType.WALK_OUTING_ENDED).copy(outingId = "walk")
        val rows = listOf(ended) + (3L..30L).map { event(it) }
        val found = IntercomSequence.hasWalkEnd(rows, "walk")
        assertTrue(found) // even outside the newest 20 rows
        assertFalse(IntercomSequence.hasWalkEnd(rows, "other"))
        assertEquals(WalkRestorePlan.Clear, walkRestorePlan(start, found, null, now))
        assertEquals(WalkRestorePlan.Clear, walkRestorePlan(start, found, driveAt, now))
    }

    @Test fun restoreRespectsCapAndNeverEndsBeforeWalkStarts() {
        val at = Instant.parse("2026-12-19T00:00:00Z")
        val start = IntercomStamp(at, 500L, 7)
        val now = IntercomStamp(at.plusSeconds(600), 1_000L, 8)
        val earlyDrive = IntercomStamp(at.minusSeconds(1), 400L, 7)
        assertEquals(WalkHandoffEnd(start, "drive_started"), walkEndAtDriveStart(start, earlyDrive))
        assertEquals(WalkRestorePlan.End(WalkHandoffEnd(start, "drive_started")),
            walkRestorePlan(start, false, earlyDrive.at.toEpochMilli(), now))
        val capAt = at.plusMillis(DriveModeLogic.OUTING_MAX_MS)
        assertEquals(WalkRestorePlan.End(WalkHandoffEnd(IntercomStamp(capAt, 0L, -1), "cap")),
            walkRestorePlan(start, false, capAt.plusSeconds(1).toEpochMilli(), now))
        assertEquals(WalkRestorePlan.Wait(DriveModeLogic.OUTING_MAX_MS - 600_000L),
            walkRestorePlan(start, false, null, now))
    }

    @Test fun restoreReusesDurablePendingEndAfterProcessDeathAndDriveStops() {
        val at = Instant.parse("2026-12-19T00:00:00Z")
        val start = IntercomStamp(at, 500L, 7)
        val now = IntercomStamp(at.plusSeconds(700), 100L, 8)
        for (reason in listOf("manual", "cap", "drive_started")) {
            val end = WalkHandoffEnd(IntercomStamp(at.plusSeconds(40), 40_500L, 7), reason)
            val marker = org.json.JSONObject().put("end", walkPendingEndJson(end))
            val restored = readWalkPendingEnd(org.json.JSONObject(marker.toString()))
            assertEquals(end, restored)
            assertEquals(WalkRestorePlan.End(end), walkRestorePlan(start, false, null, now, restored))
            assertEquals(WalkRestorePlan.End(end),
                walkRestorePlan(start, false, at.plusSeconds(80).toEpochMilli(), now, restored))
            assertEquals(WalkRestorePlan.Clear, walkRestorePlan(start, true, null, now, restored))
        }
    }

    @Test fun restorePendingEndReaderToleratesOldMarkersAndRejectsInvalidReasons() {
        val stamp = IntercomStamp(Instant.parse("2026-12-19T00:00:00Z"), 0L, -1)
        val invalid = walkPendingEndJson(WalkHandoffEnd(stamp, "invalid"))
        assertEquals(null, readWalkPendingEnd(org.json.JSONObject()))
        assertEquals(null, readWalkPendingEnd(org.json.JSONObject().put("end", invalid)))
    }

    @Test fun walkReasonMatchesLifecycleAndRelayPayload() {
        val boundary = stamp(900, 1)
        val origin = DriveModeLogic.ORIGIN_MANUAL
        val start = IntercomType.WALK_OUTING_STARTED
        val end = IntercomType.WALK_OUTING_ENDED
        val outing = "00000000-0000-4000-8000-000000000001"
        val journey = "00000000-0000-4000-8000-000000000002"
        val emitted = mutableListOf<IntercomEntry>()
        fun enqueue(type: IntercomType, reason: String?, ready: Boolean = true) =
            enqueueWalkRecord(type, boundary, outing, origin, journey, reason, ready) { original, validated ->
                emitted.add(event(3, type = type).copy(
                    stamp = original, outingId = outing, origin = origin, journeyId = journey,
                    reason = validated
                ))
            }

        assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(end, null))
        assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(end, ""))
        assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(end, "unknown"))
        assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(start, "manual"))
        assertEquals(WalkRecordResult.INVALID_INPUT, enqueue(start, "drive_started"))
        assertEquals(WalkRecordResult.RECEIVER_NOT_READY, enqueue(end, "drive_started", ready = false))
        assertEquals(WalkRecordResult.RECEIVER_NOT_READY, enqueue(end, "cap", ready = false))
        assertTrue(emitted.isEmpty())

        assertEquals(WalkRecordResult.QUEUED, enqueue(start, null))
        assertEquals(WalkRecordResult.QUEUED, enqueue(end, "manual"))
        assertEquals(WalkRecordResult.QUEUED, enqueue(end, "cap"))
        assertEquals(WalkRecordResult.QUEUED, enqueue(end, "drive_started"))
        assertFalse(emitted[0].json().has("reason"))
        assertEquals("manual", IntercomEntry.parse(emitted[1].json().toString()).reason)
        assertEquals("cap", IntercomEntry.parse(emitted[2].json().toString()).reason)
        assertEquals("drive_started", IntercomEntry.parse(emitted[3].json().toString()).reason)
        emitted.forEach {
            assertEquals(boundary, it.stamp)
            assertEquals(journey, it.json().getString("journey_id"))
            assertFalse(it.json().has("confirm_method"))
        }
    }

    @Test fun lateWalkOnOlderBootKeepsItsStampWithoutChangingConnection() {
        val connected = event(1, elapsed = 6_000, type = IntercomType.CONNECTED).copy(
            stamp = stamp(6_000, 2)
        )
        val walk = event(2, elapsed = 900, type = IntercomType.WALK_OUTING_STARTED)
        val recovered = IntercomEntry.parse(walk.json().toString())
        assertEquals(walk.stamp, recovered.stamp)
        assertEquals(listOf(1L, 2L), IntercomSequence.pending(listOf(connected, recovered), 0).map { it.seq })
        val link = IntercomSequence.link(listOf(connected, recovered), 2)
        assertEquals(true, link.connected)
        assertEquals(connected.stamp.at, link.connectedSince)
    }

    @Test fun unknownRowSurvivesReadbackWithoutSilentlyAcknowledgingItOrDroppingSuffix() {
        val first = event(1, type = IntercomType.CONNECTED)
        val wire = event(2).json().put("type", "future_event").put("at", "future-time")
            .put("future_field", "preserved").toString()
        val unknown = IntercomEntry.parse(wire)
        val later = event(3, type = IntercomType.DISCONNECTED)
        val rows = listOf(first, unknown, later)
        assertEquals(IntercomType.UNKNOWN, unknown.type)
        assertEquals(wire, unknown.opaqueLine)
        assertEquals(2L, IntercomSequence.firstUnsupportedPendingSeq(rows, 1))
        assertEquals(listOf(first), IntercomSequence.pending(rows, 0))
        assertTrue(IntercomSequence.pending(rows, 1).isEmpty())
        // The saved suffix remains readable after a compatible sender accepts seq 2.
        assertEquals(listOf(later), IntercomSequence.pending(rows, 2))
        assertEquals(false, IntercomSequence.link(rows, 1).connected)
    }

    @Test fun journalCapEvictsUnknownWithExplicitGapAndStillRecordsNewRow() {
        val unknown = futureRow(1)
        val rows = listOf(unknown) + (2L..5_000L).map { event(it) }
        val compacted = checkNotNull(IntercomSequence.withRoomFor(rows, event(5_001), 0))
        val marker = compacted.last()
        assertEquals(5_000, compacted.size)
        assertEquals(5_001L, compacted[compacted.lastIndex - 1].seq)
        assertEquals(IntercomType.DROPPED, marker.type)
        assertEquals(1L, marker.droppedFrom)
        assertEquals(2L, marker.droppedTo)
        assertEquals(marker, IntercomSequence.pending(compacted, 0).first())
        assertNull(IntercomSequence.firstUnsupportedPendingSeq(compacted, 0))
    }

    @Test fun gapNoticeCanPrecedeRetainedUnknownWithoutSendingPastIt() {
        val rows = (1L..5_000L).map { if (it == 1L || it == 5L) futureRow(it) else event(it) }
        val compacted = checkNotNull(IntercomSequence.withRoomFor(rows, event(5_001), 0))
        val marker = compacted.last()
        assertEquals(5_002L, marker.seq)
        assertEquals(1L, marker.droppedFrom)
        assertEquals(2L, marker.droppedTo)
        assertEquals(listOf(5_002L, 3L, 4L), IntercomSequence.pending(compacted, 0).map { it.seq })
        assertEquals(5L, IntercomSequence.firstUnsupportedPendingSeq(compacted, 0))
        assertTrue(IntercomSequence.pending(compacted, 4).isEmpty())
        assertTrue(compacted.any { it.seq == 5_001L })
    }

    @Test fun unknownRowUsesItsTimestampWhenAvailableAndOtherwiseKeepsFallback() {
        assertEquals(Instant.EPOCH.plusMillis(9), futureRow(9).stamp.at)
        val invalid = event(9).json().put("type", "future_event").put("at", "future-time")
        assertEquals(Instant.MAX, IntercomEntry.parse(invalid.toString()).stamp.at)
    }

    private fun futureRow(seq: Long) =
        IntercomEntry.parse(event(seq).json().put("type", "future_event").toString())

    private fun event(
        seq: Long, elapsed: Long = seq, type: IntercomType = IntercomType.TEST
    ) = IntercomEntry("installation", seq, type, IntercomSource.ACL, stamp(elapsed), appVersion = "3.9.60")

    private fun stamp(elapsed: Long, boot: Int = 1) =
        IntercomStamp(Instant.EPOCH.plusMillis(elapsed), elapsed, boot)
}
