package mascot.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class TransitChipLogicTest {
    private fun at(hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, hour)
        cal.set(Calendar.MINUTE, minute)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    @Test fun structuredMarker() {
        val info = TransitChipLogic.parse(
            "#乗り換え 次はAだよ【降車:A 9:24】", at(9, 17))!!
        assertEquals("A", info.station)
        assertEquals("A 9:24", info.chipText())
        assertEquals("🚃 A駅 9:24着", info.bodyText())
        assertTrue(info.expiresAtMs > at(9, 24))
    }

    @Test fun naturalStationThenTime() {
        val info = TransitChipLogic.parse(
            "#乗り換え あと3駅でA駅に9:24着だよ", at(9, 17))!!
        assertEquals("A", info.station)
        assertEquals(9, info.hour)
    }

    @Test fun naturalTimeThenStation() {
        val info = TransitChipLogic.parse(
            "#次発 9:24にA駅で降りてね", at(9, 17))!!
        assertEquals("A", info.station)
    }

    @Test fun noTagNoParse() {
        assertNull(TransitChipLogic.parse(
            "A駅に9:24着だよ", at(9, 17)))
    }

    @Test fun pastArrivalRejected() {
        assertNull(TransitChipLogic.parse(
            "【降車:A 8:12】", at(9, 17)))
    }

    @Test fun tooFarAheadRejected() {
        assertNull(TransitChipLogic.parse(
            "【降車:A 14:12】", at(9, 17)))
    }

    @Test fun expiry() {
        val info = TransitChipLogic.parse(
            "#乗り換え 【降車:A 9:24】", at(9, 17))!!
        assertTrue(TransitChipLogic.isActive(info.expiresAtMs, at(9, 26)))
        assertTrue(!TransitChipLogic.isActive(info.expiresAtMs, at(9, 28)))
    }

    @Test fun departureTimeNotPicked() {
        val info = TransitChipLogic.parse(
            "#乗り換え B駅9:24発、A駅9:57着", at(9, 17))!!
        assertEquals("A", info.station)
        assertEquals(57, info.minute)
    }

    @Test fun transferThenAlightPicksLast() {
        val info = TransitChipLogic.parse(
            "#乗り換え 9:17にC駅着、A駅には9:44着", at(9, 7))!!
        assertEquals("A", info.station)
    }

    @Test fun markerWithoutTagIgnored() {
        assertNull(TransitChipLogic.parse(
            "相談だよ【降車:A 9:24】", at(9, 17)))
    }

    @Test fun stationCommaTime() {
        val info = TransitChipLogic.parse(
            "#乗り換え 次はA駅、9:24着", at(9, 17))!!
        assertEquals("A", info.station)
    }

    // sub 5541: 通知文頭の # が見出しとして消費され、# 無しで届く実例。
    @Test fun structuredMarkerWithoutHash() {
        val info = TransitChipLogic.parse(
            "乗り換え 次はAだよ【降車:A 9:24】", at(9, 13))!!
        assertEquals("A", info.station)
        assertEquals("A 9:24", info.chipText())
    }

    @Test fun naturalWithoutHash() {
        val info = TransitChipLogic.parse(
            "乗り換え あと3駅でA駅に9:24着だよ", at(9, 17))!!
        assertEquals("A", info.station)
        assertEquals(9, info.hour)
    }

    @Test fun nextDepartureWithoutHash() {
        val info = TransitChipLogic.parse(
            "次発 9:24にA駅で降りてね", at(9, 17))!!
        assertEquals("A", info.station)
    }

    @Test fun hashAndNoHashBothParse() {
        val withHash = TransitChipLogic.parse(
            "#乗り換え 【降車:A 9:24】", at(9, 17))!!
        val withoutHash = TransitChipLogic.parse(
            "乗り換え 【降車:A 9:24】", at(9, 17))!!
        assertEquals(withHash, withoutHash)
    }
}
