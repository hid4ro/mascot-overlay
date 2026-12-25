package mascot.overlay

import mascot.overlay.LiveChipLogic.Match.FALLBACK
import mascot.overlay.LiveChipLogic.Match.NAVIGATION
import mascot.overlay.LiveChipLogic.Match.PRIMARY
import mascot.overlay.LiveChipLogic.Match.PROGRESS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveChipLogicTest {
    // v3.9.95 (sub 3446): 主判定を優先する。
    @Test fun matchesPromotedFlagFirst() {
        assertEquals(PRIMARY, LiveChipLogic.match(36, false, true, false, false))
        assertEquals(PRIMARY, LiveChipLogic.match(36, false, true, true, true))
        assertEquals(PRIMARY, LiveChipLogic.match(37, false, true, false, false, true))
    }

    @Test fun fallbackRequiresRequestAndPromotableNotShortText() {
        // sub 4045: 短文だけでは絶対に昇格しない（確実な誤検知）。
        // 短文は昇格の必須条件でもないので条件にしない。予備判定は
        // ongoing＋昇格要求＋昇格条件を満たす時だけ。
        assertNull(LiveChipLogic.match(36, false, false, true, true))
        assertNull(
            LiveChipLogic.match(36, false, false, true, false,
                promotable = true)
        )
        assertEquals(
            FALLBACK,
            LiveChipLogic.match(
                36, false, false, true, true, promotable = true)
        )
        // 継続中でなければ要求＋条件でも譲らない。
        assertNull(
            LiveChipLogic.match(
                36, false, false, false, true, promotable = true)
        )
    }

    // sub 4045: 予備判定だけの譲りは期限付き。再走査・更新で
    // 期限は延びず、主判定・ナビ・進捗は期限の対象外。
    @Test fun fallbackYieldExpiresWithoutPrimary() {
        val tracker = LiveChipLogic.Tracker()
        val ttl = LiveChipLogic.FALLBACK_YIELD_TTL_MS
        assertTrue(tracker.update("a", FALLBACK, nowMs = 1_000L))
        assertEquals(1, tracker.countsAt(1_000L + ttl - 1).fallback)
        // 更新・再走査を跨いでも開始時刻は延びない。
        tracker.update("a", FALLBACK, nowMs = 1_000L + ttl - 1)
        tracker.replace(mapOf("a" to FALLBACK),
            nowMs = 1_000L + ttl - 1)
        val expired = tracker.countsAt(1_000L + ttl)
        assertEquals(0, expired.fallback)
        assertEquals(1, expired.fallbackExpired)
        assertFalse(expired.active)
        // 主判定に変われば期限なしで譲る。
        tracker.update("a", PRIMARY, nowMs = 1_000L + ttl)
        assertTrue(tracker.countsAt(1_000L + ttl * 10).active)
        // ナビ・進捗も期限なし。
        val nav = LiveChipLogic.Tracker()
        nav.update("n", NAVIGATION, nowMs = 0L)
        nav.update("p", PROGRESS, nowMs = 0L)
        assertTrue(nav.countsAt(ttl * 10).active)
        assertEquals(0, nav.countsAt(ttl * 10).fallbackExpired)
    }

    @Test fun ignoresNotificationsWithoutEitherMatch() {
        assertNull(LiveChipLogic.match(36, false, false, true, false))
        assertNull(LiveChipLogic.match(36, false, false, false, true))
        assertNull(
            LiveChipLogic.match(36, false, false, false, false,
                promotable = true)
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
            "他アプリのライブ通知 1件（主判定 0件／予備判定 1件／ナビ 0件／進捗 0件）・譲り あり",
            LiveChipLogic.diagnosticSuffix(LiveChipLogic.Counts(0, 1), yielding = true)
        )
        assertEquals(
            "他アプリのライブ通知 0件（主判定 0件／予備判定 0件／ナビ 0件／進捗 0件）・譲り なし",
            LiveChipLogic.diagnosticSuffix(LiveChipLogic.Counts(), yielding = false)
        )
        // リスナー未接続は「0件」ではなく未確認として出す。
        assertEquals(
            "他アプリのライブ通知 未確認（リスナー未接続）・譲り なし",
            LiveChipLogic.diagnosticSuffix(null, yielding = false)
        )
    }

    // v4.0.11 (sub 4017): ナビ分類・ProgressStyle の継続中通知は
    // 昇格印が無くても譲る。継続中でないもの・音楽等は譲らない。
    @Test fun matchesNavigationAndProgressStyleOngoing() {
        assertEquals(
            NAVIGATION,
            LiveChipLogic.match(36, false, false, true, false,
                category = "navigation")
        )
        assertEquals(
            PROGRESS,
            LiveChipLogic.match(36, false, false, true, false,
                template = "android.app.Notification\$ProgressStyle")
        )
        // グループ要約だけでは譲らない（子通知側で拾う）。
        assertNull(
            LiveChipLogic.match(36, false, true, true, true,
                category = "navigation", isGroupSummary = true)
        )
        // Android 16 未満ではナビ・進捗でも何もしない。
        assertNull(
            LiveChipLogic.match(35, false, false, true, false,
                category = "navigation")
        )
        assertNull(
            LiveChipLogic.match(36, false, false, false, false,
                category = "navigation")
        )
        assertNull(
            LiveChipLogic.match(36, false, false, true, false,
                category = "transport",
                template = "android.app.Notification\$MediaStyle")
        )
        assertNull(
            LiveChipLogic.match(36, true, false, true, false,
                category = "navigation")
        )
    }

    // v4.0.11 (sub 4017): 旧クラス名の許可が残っていても、今の
    // リスナーコンポーネントが有効でなければ未許可と判定する。
    @Test fun listenerComponentEnabledRequiresExactComponent() {
        val pkg = "jp.hiromu.myuchan.mascot"
        val cls = "mascot.overlay.SpeechListener"
        assertTrue(
            LiveChipLogic.isListenerComponentEnabled("$pkg/$cls", pkg, cls)
        )
        assertTrue(
            LiveChipLogic.isListenerComponentEnabled(
                "com.example/com.example.Listener:$pkg/$cls", pkg, cls
            )
        )
        // v4.0.9 改名前の旧クラス名だけが残っている形。
        assertFalse(
            LiveChipLogic.isListenerComponentEnabled(
                "$pkg/jp.hiromu.myuchan.mascot.SpeechListener", pkg, cls
            )
        )
        assertFalse(
            LiveChipLogic.isListenerComponentEnabled(
                "com.example/$cls", pkg, cls
            )
        )
        // 短縮形はパッケージ相対。別クラスを指す形は許可済みにしない。
        assertFalse(
            LiveChipLogic.isListenerComponentEnabled(
                "$pkg/.mascot.overlay.SpeechListener", pkg, cls
            )
        )
        assertFalse(LiveChipLogic.isListenerComponentEnabled(null, pkg, cls))
        assertFalse(LiveChipLogic.isListenerComponentEnabled("", pkg, cls))
        // 短縮形（.SpeechListener）はパッケージ相対として一致する。
        assertTrue(
            LiveChipLogic.isListenerComponentEnabled(
                "$pkg/.SpeechListener", pkg,
                "jp.hiromu.myuchan.mascot.SpeechListener"
            )
        )
    }

    // sub 4045: 診断に発信元・カテゴリ・template・extra 内訳と
    // 診断時刻が出る（本文なし）。
    @Test fun diagnosticSuffixShowsDetailsAndTime() {
        val tracker = LiveChipLogic.Tracker()
        val detail = LiveChipLogic.Detail(
            sourcePackage = "com.example.music",
            category = "transport",
            template = "android.app.Notification\$MediaStyle",
            promoted = false, ongoing = true, requested = true,
            hasShortCriticalText = false, promotable = true
        )
        tracker.update("a", FALLBACK, "com.example.music", detail)
        assertEquals(listOf(detail), tracker.details)
        val text = LiveChipLogic.diagnosticSuffix(
            tracker.counts, yielding = true, tracker.details,
            diagnosticTime = "20:06:18")
        assertTrue(text.contains("com.example.music"))
        assertTrue(text.contains("カテゴリ transport"))
        assertTrue(text.contains("template MediaStyle"))
        assertTrue(text.contains("昇格印なし"))
        assertTrue(text.contains("昇格要求あり"))
        assertTrue(text.contains("短文なし"))
        assertTrue(text.contains("昇格条件あり"))
        assertTrue(text.contains("診断 20:06:18"))
        tracker.update("a", null)
        assertTrue(tracker.details.isEmpty())
    }
}
