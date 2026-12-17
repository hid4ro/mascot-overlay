package jp.hiromu.myuchan.mascot

import jp.hiromu.myuchan.mascot.LiveChipLogic.Match.FALLBACK
import jp.hiromu.myuchan.mascot.LiveChipLogic.Match.PRIMARY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveChipLogicTest {
    // v3.9.95 (sub 3446): 主判定を優先し、予備判定には ongoing と
    // 昇格要求／チップ短文のどちらかを求める。
    @Test fun matchesPromotedFlagFirst() {
        assertEquals(PRIMARY, LiveChipLogic.match(36, false, true, false, false))
        assertEquals(PRIMARY, LiveChipLogic.match(36, false, true, true, true))
        assertEquals(PRIMARY, LiveChipLogic.match(37, false, true, false, false, true))
    }

    @Test fun matchesOngoingPromotionRequestOrShortText() {
        assertEquals(FALLBACK, LiveChipLogic.match(36, false, false, true, true))
        assertEquals(
            FALLBACK,
            LiveChipLogic.match(36, false, false, true, false, hasShortCriticalText = true)
        )
    }

    @Test fun ignoresNotificationsWithoutEitherMatch() {
        assertNull(LiveChipLogic.match(36, false, false, true, false))
        assertNull(LiveChipLogic.match(36, false, false, false, true))
        assertNull(
            LiveChipLogic.match(36, false, false, false, false, hasShortCriticalText = true)
        )
        // Android 16 未満では昇格自体が無いので何もしない。
        assertNull(LiveChipLogic.match(35, false, true, true, true, true))
    }

    @Test fun ignoresOwnPackage() {
        assertNull(LiveChipLogic.match(36, true, true, true, true, true))
        assertNull(LiveChipLogic.match(36, true, false, true, true))
    }

    // 付け替えや件数の増減で、空かどうかが変わった時だけ通知する。
    @Test fun reportsOnlyChangesBetweenEmptyAndNonempty() {
        val tracker = LiveChipLogic.Tracker()
        assertTrue(tracker.update("a", PRIMARY))
        assertFalse(tracker.update("a", FALLBACK))
        assertFalse(tracker.update("b", PRIMARY))
        assertEquals(LiveChipLogic.Counts(1, 1), tracker.counts)
        assertTrue(tracker.counts.active)
        assertFalse(tracker.update("a", null))
        assertTrue(tracker.update("b", null))
        assertFalse(tracker.update("a", null))
        assertEquals(LiveChipLogic.Counts(), tracker.counts)
        assertFalse(tracker.counts.active)
    }

    // 再接続では一覧を置き換え、取得失敗時は前の件数を保つ。
    @Test fun replacesSuccessfulScanAndKeepsFailedScan() {
        val tracker = LiveChipLogic.Tracker()
        assertTrue(tracker.replace(mapOf("a" to PRIMARY)))
        assertFalse(tracker.replace(null))
        assertEquals(LiveChipLogic.Counts(1, 0), tracker.counts)
        assertFalse(tracker.replace(mapOf("b" to FALLBACK)))
        assertFalse(tracker.update("a", null))
        assertEquals(LiveChipLogic.Counts(0, 1), tracker.counts)
        assertTrue(tracker.replace(emptyMap()))
        assertFalse(tracker.counts.active)
    }

    // 再出現したら復帰を取り消し、次に消えてから2秒数え直す。
    @Test fun restoresOnlyAfterTwoSecondsWithoutOtherLiveUpdates() {
        val delay = LiveChipLogic.RestoreDelay()
        assertFalse(delay.canRestore(10_000L))
        delay.onActiveChanged(false, 1_000L)
        assertFalse(delay.canRestore(2_999L))
        assertTrue(delay.canRestore(3_000L))

        delay.onActiveChanged(true, 2_999L)
        assertFalse(delay.canRestore(3_000L))
        delay.onActiveChanged(false, 3_100L)
        assertFalse(delay.canRestore(5_099L))
        assertTrue(delay.canRestore(5_100L))
    }

    @Test fun diagnosticSuffixShowsCountsAndYieldingOnly() {
        assertEquals(
            "他アプリのライブ通知 1件（主判定 0件／予備判定 1件）・譲り あり",
            LiveChipLogic.diagnosticSuffix(LiveChipLogic.Counts(0, 1), yielding = true)
        )
        assertEquals(
            "他アプリのライブ通知 0件（主判定 0件／予備判定 0件）・譲り なし",
            LiveChipLogic.diagnosticSuffix(LiveChipLogic.Counts(), yielding = false)
        )
        // リスナー未接続は「0件」ではなく未確認として出す。
        assertEquals(
            "他アプリのライブ通知 未確認（リスナー未接続）・譲り なし",
            LiveChipLogic.diagnosticSuffix(null, yielding = false)
        )
    }
}
