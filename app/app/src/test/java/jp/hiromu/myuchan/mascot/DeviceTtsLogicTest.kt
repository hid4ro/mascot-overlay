package jp.hiromu.myuchan.mascot

import android.app.Notification
import org.junit.Assert.*
import org.junit.Test

class DeviceTtsLogicTest {
    @Test fun onlyEnabledWithoutRelayCallOrSilentModeCanSpeak() {
        val flags = listOf(false, true)
        for (relay in flags) for (enabled in flags) {
            for (call in flags) for (silent in flags) {
                assertEquals(
                    listOf(relay, enabled, call, silent) == listOf(false, true, false, false),
                    DeviceTtsLogic.shouldSpeak(relay, enabled, call, silent)
                )
            }
        }
    }

    @Test fun lockedReadsOnlyWhatTheLockScreenShows() {
        assertTrue(DeviceTtsLogic.allowedOnLockScreen(true, Notification.VISIBILITY_PUBLIC, false))
        assertFalse(DeviceTtsLogic.allowedOnLockScreen(true, Notification.VISIBILITY_PRIVATE, false))
        assertTrue(DeviceTtsLogic.allowedOnLockScreen(true, Notification.VISIBILITY_PRIVATE, true))
        assertFalse(DeviceTtsLogic.allowedOnLockScreen(true, Notification.VISIBILITY_SECRET, false))
        assertFalse(DeviceTtsLogic.allowedOnLockScreen(true, Notification.VISIBILITY_SECRET, true))
    }

    @Test fun lockedReadsNothingWhenLockScreenHidesNotifications() {
        assertFalse(DeviceTtsLogic.allowedOnLockScreen(true, Notification.VISIBILITY_PUBLIC, true, false))
        assertFalse(DeviceTtsLogic.allowedOnLockScreen(true, Notification.VISIBILITY_PRIVATE, true, false))
        assertTrue(DeviceTtsLogic.allowedOnLockScreen(false, Notification.VISIBILITY_PRIVATE, false, false))
    }

    @Test fun allVisibilitiesAreAllowedWhileUnlocked() {
        assertTrue(DeviceTtsLogic.allowedOnLockScreen(false, Notification.VISIBILITY_PUBLIC, false))
        assertTrue(DeviceTtsLogic.allowedOnLockScreen(false, Notification.VISIBILITY_PRIVATE, false))
        assertTrue(DeviceTtsLogic.allowedOnLockScreen(false, Notification.VISIBILITY_SECRET, false))
    }

    @Test fun musicNeedsBothRoles() {
        assertEquals("歌手の曲名", DeviceTtsLogic.utterance("音楽", "曲", "歌", "歌手", "曲名"))
        assertEquals("音楽。曲。歌", DeviceTtsLogic.utterance("音楽", "曲", "歌", "", "曲名"))
        assertEquals("音楽。曲。歌", DeviceTtsLogic.utterance("音楽", "曲", "歌", "歌手", ""))
    }

    @Test fun skipsBlankPartsAndRepeatedBody() {
        assertEquals("", DeviceTtsLogic.utterance("", " ", "", "", ""))
        assertEquals("通知。本文", DeviceTtsLogic.utterance("通知", "", "本文", "", ""))
        assertEquals("件名", DeviceTtsLogic.utterance("", "件名", "", "", ""))
        assertEquals("通知。件名", DeviceTtsLogic.utterance("通知", "件名", " 件名 ", "", ""))
    }

    @Test fun replacesUrlsBeforeLimitingLength() {
        assertEquals(
            "通知。リンク。こちら リンク。次",
            DeviceTtsLogic.utterance(
                "通知", "https://example.org/" + "a".repeat(150), "こちら HTTP://example.org。次", "", ""
            )
        )
    }

    @Test fun artistUrlDoesNotHideTrackTitle() {
        assertEquals(
            "リンクの曲名",
            DeviceTtsLogic.utterance("", "", "", "https://example.org", "曲名")
        )
    }

    @Test fun abbreviationFitsInsideLimit() {
        val full = "あ".repeat(120)
        assertEquals(full, DeviceTtsLogic.utterance("", "", full, "", ""))
        assertEquals("あ".repeat(116) + "、以下略", DeviceTtsLogic.utterance("", "", full + "い", "", ""))
    }
}
