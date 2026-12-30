package mascot.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaKindLogicTest {
    private fun info(
        pkg: String, playing: Boolean = true, durationMs: Long = 0,
        title: String = "", album: String = "", artist: String = "",
        genre: String = "", buffering: Boolean = false,
        subtitle: String = ""
    ) = MediaKindLogic.SessionInfo(
        pkg, playing, durationMs, title, album, artist, genre,
        buffering, subtitle)

    @Test fun videoAppPauses() {
        assertEquals(MediaKindLogic.Kind.PAUSE,
            MediaKindLogic.classify(info("com.google.android.youtube")))
        assertEquals(MediaKindLogic.Kind.PAUSE,
            MediaKindLogic.classify(info("tv.abema")))
    }

    @Test fun snsShortVideoPauses() {
        // sub 5264: TikTok・Instagram・X（Lite含む）は短くても止める。
        for (pkg in listOf(
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill",
            "com.zhiliaoapp.musically.go", "com.ss.android.ugc.tiktok.lite",
            "com.tiktok.lite.go", "com.instagram.android",
            "com.instagram.lite", "com.twitter.android")) {
            assertEquals(pkg, MediaKindLogic.Kind.PAUSE,
                MediaKindLogic.classify(info(pkg, durationMs = 30_000L)))
            // 本人が止めた分（再生中でない）は巻き込まない。
            assertEquals(pkg, MediaKindLogic.Kind.DUCK,
                MediaKindLogic.classify(info(pkg, playing = false)))
        }
    }

    @Test fun podcastAppPauses() {
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info("au.com.shiftyjelly.pocketcasts")))
    }

    @Test fun musicAppDucks() {
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info("com.spotify.music", durationMs = 3 * 60_000L,
                title = "Song", artist = "Artist")))
    }

    @Test fun spotifyPodcastPauses() {
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info("com.spotify.music", durationMs = 40 * 60_000L)))
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info("com.spotify.music", durationMs = 5 * 60_000L,
                genre = "Podcast")))
        // 長い曲・ミックス（20分）は音楽としてダッキング維持。
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info("com.spotify.music", durationMs = 20 * 60_000L,
                title = "Long Mix", artist = "Artist")))
    }

    @Test fun unknownLongPausesShortDucks() {
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info("com.example.player", durationMs = 30 * 60_000L)))
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info("com.example.player", durationMs = 3 * 60_000L,
                artist = "Artist", album = "Album")))
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info("com.example.player", durationMs = 12 * 60_000L)))
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info("com.example.player", durationMs = 12 * 60_000L,
                artist = "Artist")))
    }

    @Test fun bufferingVideoPauses() {
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info("com.instagram.android", playing = false,
                buffering = true)))
    }

    @Test fun youtubeMusicPodcastVsMusic() {
        val ytm = "com.google.android.apps.youtube.music"
        // 音楽: 短い曲・アルバムありはダッキング。
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info(ytm, durationMs = 4 * 60_000L, title = "Song",
                album = "Album", artist = "Artist")))
        // 番組名に語があれば短い回でも止める。
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info(ytm, durationMs = 6 * 60_000L, title = "今日の話",
                artist = "○○ポッドキャスト")))
        // 回数表記＋5分以上。
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info(ytm, durationMs = 8 * 60_000L,
                title = "第42回 テーマ", artist = "番組名")))
        // 15分以上・10分以上アルバムなしは止める。
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info(ytm, durationMs = 20 * 60_000L, title = "話",
                album = "番組", artist = "番組")))
        assertEquals(MediaKindLogic.Kind.PAUSE, MediaKindLogic.classify(
            info(ytm, durationMs = 12 * 60_000L, title = "話",
                artist = "番組")))
        // 線引き: 10分未満・語も回数も無い短い回はダッキング。
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info(ytm, durationMs = 7 * 60_000L, title = "短い話",
                artist = "番組")))
        // アーティスト名の部分一致（Radiohead）では止めない。
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info(ytm, durationMs = 4 * 60_000L, title = "Creep",
                album = "Pablo Honey", artist = "Radiohead")))
        // 他の音楽アプリの長い曲（20分）は従来どおりダッキング。
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info("com.spotify.music", durationMs = 20 * 60_000L,
                title = "Long Mix", album = "Mix", artist = "DJ")))
    }

    @Test fun notPlayingDucks() {
        assertEquals(MediaKindLogic.Kind.DUCK, MediaKindLogic.classify(
            info("com.google.android.youtube", playing = false)))
    }

    @Test fun pauseWinsAcrossSessions() {
        assertEquals(MediaKindLogic.Kind.PAUSE,
            MediaKindLogic.classifyAll(listOf(
                info("com.spotify.music", durationMs = 180_000L),
                info("com.netflix.mediaclient"))))
        assertEquals(MediaKindLogic.Kind.DUCK,
            MediaKindLogic.classifyAll(emptyList()))
    }
}
