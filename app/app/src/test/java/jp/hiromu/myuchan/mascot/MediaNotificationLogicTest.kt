package jp.hiromu.myuchan.mascot

import org.junit.Assert.*
import org.junit.Test

/** v3.9.109 (sub 3521/3522): 音楽メタデータと声の音量。 */
class MediaNotificationLogicTest {
    @Test fun mediaStyleExtrasKeepArtistAndTitleRoles() {
        val info = MediaNotificationLogic.fromMediaStyleExtras("曲名テスト", "歌手テスト")
        assertEquals("歌手テスト", info.artist)
        assertEquals("曲名テスト", info.title)
    }

    @Test fun mediaStyleSameTextDoesNotDuplicate() {
        val info = MediaNotificationLogic.fromMediaStyleExtras("同じ文", "同じ文")
        assertEquals("", info.artist)
        assertEquals("同じ文", info.title)
    }

    @Test fun onlyMediaStyleTemplateIsTrusted() {
        assertTrue(
            MediaNotificationLogic.isMediaStyleTemplate(
                "android.app.Notification\$MediaStyle"
            )
        )
        assertFalse(
            MediaNotificationLogic.isMediaStyleTemplate(
                "android.app.Notification\$BigTextStyle"
            )
        )
        assertFalse(MediaNotificationLogic.isMediaStyleTemplate(null))
    }

    @Test fun sessionTrackMustOverlapNotificationText() {
        val info = MediaNotificationLogic.MediaInfo("歌手テスト", "曲名テスト")
        assertTrue(
            MediaNotificationLogic.matchesNotification(
                info, listOf("曲名テスト", "歌手テスト")
            )
        )
        // 逆の並びの通知でも、役割はメタデータ側が正。
        assertTrue(
            MediaNotificationLogic.matchesNotification(
                info, listOf("歌手テスト", "曲名テスト")
            )
        )
        assertFalse(
            MediaNotificationLogic.matchesNotification(
                info, listOf("新着のお知らせ", "セール開催中")
            )
        )
    }

    @Test fun voiceVolumeDefaultIsOneStepLowerAndClamped() {
        assertEquals(80, VoiceAutoplayLogic.VOICE_VOLUME_DEFAULT_PERCENT)
        assertEquals(0.8f, VoiceAutoplayLogic.voiceVolumeGain(80), 0.0001f)
        assertEquals(1.0f, VoiceAutoplayLogic.voiceVolumeGain(100), 0.0001f)
        assertEquals(0.3f, VoiceAutoplayLogic.voiceVolumeGain(0), 0.0001f)
        assertEquals(1.0f, VoiceAutoplayLogic.voiceVolumeGain(150), 0.0001f)
    }
}
