package mascot.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextEventChipLogicTest {
    private val now = 1_700_000_000_000L
    private fun eventIn(minutes: Long, title: String? = "歯医者") =
        NextEventChipLogic.NextEvent(title, now + minutes * 60_000L)

    @Test fun showsFromThirtyMinutesBefore() {
        val display = NextEventChipLogic.display(
            eventIn(30), now, transitActive = false)!!
        assertEquals(30, display.remainingMinutes)
        assertEquals("予定まで30分", display.chipText)
        assertEquals("📅 歯医者まで残り30分", display.bodyText)
    }

    @Test fun hiddenBeforeWindowAndAfterStart() {
        assertNull(NextEventChipLogic.display(
            eventIn(31), now, transitActive = false))
        assertNull(NextEventChipLogic.display(
            eventIn(0), now, transitActive = false))
        assertNull(NextEventChipLogic.display(
            NextEventChipLogic.NextEvent("歯医者", now - 60_000L),
            now, transitActive = false))
        assertNull(NextEventChipLogic.display(
            null, now, transitActive = false))
    }

    @Test fun remainingMinutesCeil() {
        // 12分30秒前は「残り13分」、12分ちょうどで12分。
        val start = now + 12 * 60_000L + 30_000L
        assertEquals(13, NextEventChipLogic.remainingMinutes(start, now))
        assertEquals(12, NextEventChipLogic.remainingMinutes(
            now + 12 * 60_000L, now))
        assertEquals(1, NextEventChipLogic.remainingMinutes(
            now + 1_000L, now))
    }

    @Test fun transitSuppressesEvent() {
        // 降車駅表示が最優先。表示は1個だけ。
        assertNull(NextEventChipLogic.display(
            eventIn(10), now, transitActive = true))
    }

    @Test fun lockAndChipHaveNoTitle() {
        val display = NextEventChipLogic.display(
            eventIn(10, "秘密の予定"), now, transitActive = false)!!
        assertEquals("予定まで10分", display.chipText)
        assertEquals("📅 次の予定まで残り10分", display.lockText)
        assertTrue(!display.chipText.contains("秘密"))
        assertTrue(!display.lockText.contains("秘密"))
        assertTrue(display.bodyText.contains("秘密の予定"))
    }

    @Test fun blankTitleFallsBack() {
        val display = NextEventChipLogic.display(
            eventIn(5, "  "), now, transitActive = false)!!
        assertEquals("📅 次の予定まで残り5分", display.bodyText)
    }

    @Test fun pickNextSkipsStartedAllDayDeclined() {
        val picked = NextEventChipLogic.pickNext(
            listOf(
                NextEventChipLogic.Candidate(
                    "開始済み", now - 60_000L),
                NextEventChipLogic.Candidate(
                    "終日", now + 5 * 60_000L, allDay = true),
                NextEventChipLogic.Candidate(
                    "辞退", now + 6 * 60_000L, declined = true),
                NextEventChipLogic.Candidate(
                    "本命", now + 20 * 60_000L),
                NextEventChipLogic.Candidate(
                    "後", now + 60 * 60_000L)
            ), now)!!
        assertEquals("本命", picked.title)
    }

    @Test fun titleCleanedAndTruncated() {
        assertEquals("会議 準備", NextEventChipLogic.cleanTitle(
            " 会議\n 準備 "))
        assertNull(NextEventChipLogic.cleanTitle(null))
        assertNull(NextEventChipLogic.cleanTitle("   "))
        val long = NextEventChipLogic.cleanTitle("あ".repeat(30))!!
        assertEquals(25, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun tickDelay() {
        // 予定なしは1分ごとに再確認。
        assertEquals(NextEventChipLogic.IDLE_RECHECK_MS,
            NextEventChipLogic.nextTickDelayMs(null, now))
        // 45分前: 30分前まで15分だが上限1分で再確認。
        assertEquals(NextEventChipLogic.IDLE_RECHECK_MS,
            NextEventChipLogic.nextTickDelayMs(eventIn(45), now))
        // 30分30秒前: 30分前になる30秒後。
        assertEquals(30_000L, NextEventChipLogic.nextTickDelayMs(
            NextEventChipLogic.NextEvent(
                "x", now + 30 * 60_000L + 30_000L), now))
        // 12分30秒前: 残り分が13→12に変わる30秒後（+200ms）。
        assertEquals(30_200L, NextEventChipLogic.nextTickDelayMs(
            NextEventChipLogic.NextEvent(
                "x", now + 12 * 60_000L + 30_000L), now))
    }
}
