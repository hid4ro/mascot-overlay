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
            "#乗り換え 次は府中だよ【降車:府中 18:12】", at(18, 5))!!
        assertEquals("府中", info.station)
        assertEquals("府中 18:12", info.chipText())
        assertEquals("🚃 府中駅 18:12着", info.bodyText())
        assertTrue(info.expiresAtMs > at(18, 12))
    }

    @Test fun naturalStationThenTime() {
        val info = TransitChipLogic.parse(
            "#乗り換え あと3駅で府中駅に18:12着だよ", at(18, 5))!!
        assertEquals("府中", info.station)
        assertEquals(18, info.hour)
    }

    @Test fun naturalTimeThenStation() {
        val info = TransitChipLogic.parse(
            "#次発 18:12に府中駅で降りてね", at(18, 5))!!
        assertEquals("府中", info.station)
    }

    @Test fun noTagNoParse() {
        assertNull(TransitChipLogic.parse(
            "府中駅に18:12着だよ", at(18, 5)))
    }

    @Test fun pastArrivalRejected() {
        assertNull(TransitChipLogic.parse(
            "【降車:府中 17:00】", at(18, 5)))
    }

    @Test fun tooFarAheadRejected() {
        assertNull(TransitChipLogic.parse(
            "【降車:府中 23:00】", at(18, 5)))
    }

    @Test fun expiry() {
        val info = TransitChipLogic.parse(
            "#乗り換え 【降車:府中 18:12】", at(18, 5))!!
        assertTrue(TransitChipLogic.isActive(info.expiresAtMs, at(18, 14)))
        assertTrue(!TransitChipLogic.isActive(info.expiresAtMs, at(18, 16)))
    }

    @Test fun departureTimeNotPicked() {
        val info = TransitChipLogic.parse(
            "#乗り換え 新宿駅18:12発、府中駅18:45着", at(18, 5))!!
        assertEquals("府中", info.station)
        assertEquals(45, info.minute)
    }

    @Test fun transferThenAlightPicksLast() {
        val info = TransitChipLogic.parse(
            "#乗り換え 18:05に国分寺駅着、府中駅には18:32着", at(17, 55))!!
        assertEquals("府中", info.station)
    }

    @Test fun markerWithoutTagIgnored() {
        assertNull(TransitChipLogic.parse(
            "相談だよ【降車:府中 18:12】", at(18, 5)))
    }

    @Test fun stationCommaTime() {
        val info = TransitChipLogic.parse(
            "#乗り換え 次は府中駅、18:12着", at(18, 5))!!
        assertEquals("府中", info.station)
    }
}
