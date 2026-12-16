package jp.hiromu.myuchan.mascot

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

    private fun event(
        seq: Long, elapsed: Long = seq, type: IntercomType = IntercomType.TEST
    ) = IntercomEntry("installation", seq, type, IntercomSource.ACL, stamp(elapsed), appVersion = "3.9.60")

    private fun stamp(elapsed: Long, boot: Int = 1) =
        IntercomStamp(Instant.EPOCH.plusMillis(elapsed), elapsed, boot)
}
