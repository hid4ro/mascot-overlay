package mascot.overlay

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import java.util.Locale

/**
 * sub 5247: 他メディアの種別推測。音楽は今までどおり裏で
 * 小さく（ダッキング）、動画・ポッドキャストは声の間だけ
 * 一時停止させて終わったら再開させるための判定。
 *
 * 推測が外れた時の害を小さくするため保守的に倒す:
 * - 既知の動画／ポッドキャストアプリだけ無条件で一時停止型
 * - 既知の音楽アプリは、ポッドキャストの強い手がかり
 *   （ジャンル・タイトル等の語、15分以上の長さ）がある時だけ
 *   一時停止型。それ以外はダッキングのまま
 * - 未知のアプリは、語の手がかりか15分以上の長さ、または
 *   10分以上でアーティスト／アルバムが無い時だけ一時停止型
 * - セッションが取れない・再生中でない時はダッキング（従来）
 *
 * タイトル等のメタデータはこの判定の中だけで使い、
 * ログ・診断・中継へは出さない。
 */
object MediaKindLogic {
    enum class Kind { DUCK, PAUSE }

    data class SessionInfo(
        val packageName: String,
        val playing: Boolean,
        val durationMs: Long,
        val title: String,
        val album: String,
        val artist: String,
        val genre: String,
        val buffering: Boolean = false,
        val subtitle: String = ""
    )

    private val VIDEO_PACKAGES = setOf(
        "com.google.android.youtube",
        "com.netflix.mediaclient",
        "com.amazon.avod.thirdpartyclient",
        "com.disney.disneyplus",
        "jp.happyon.android", // Hulu Japan
        "tv.abema",
        "jp.co.tver.android.smartphone",
        "jp.unext.mediaplayer",
        "jp.co.danime.animestore",
        "jp.nicovideo.nicoandroid",
        "tv.twitch.android.app",
        "com.bilibili.app.in",
        "com.mxtech.videoplayer.ad",
        "org.videolan.vlc",
        // sub 5264 本人決定: 短いSNS動画も止める側。
        // 音楽再生中（Instagramの音楽等）でも止まるのは決定の範囲。
        "com.zhiliaoapp.musically", // TikTok (global)
        "com.ss.android.ugc.trill", // TikTok (Asia/Japan)
        "com.zhiliaoapp.musically.go", // TikTok Lite
        "com.ss.android.ugc.tiktok.lite", // TikTok Lite (Asia)
        "com.tiktok.lite.go", // TikTok Lite - Faster TikTok
        "com.instagram.android", // Instagram
        "com.instagram.lite", // Instagram Lite
        "com.twitter.android" // X
    )

    private val PODCAST_PACKAGES = setOf(
        "com.google.android.apps.podcasts",
        "au.com.shiftyjelly.pocketcasts",
        "fm.player.podcastaddict",
        "com.bambuna.podcastaddict",
        "com.podcast.podcast",
        "com.snackable.podcast",
        "jp.co.voicy.android",
        "com.himalaya.app"
    )

    private val MUSIC_PACKAGES = setOf(
        "com.spotify.music",
        "com.google.android.apps.youtube.music",
        "com.apple.android.music",
        "com.amazon.mp3",
        "jp.linecorp.linemusic.android",
        "fm.awa.lPlayer",
        "com.skysoft.kkbox.android",
        "jp.co.recochoku.android.player",
        "com.aspiro.tidal",
        "deezer.android.app",
        "com.maxmpz.audioplayer",
        "com.google.android.music"
    )

    private val SPOKEN_WORDS = listOf(
        "podcast", "ポッドキャスト", "episode", "エピソード",
        "ラジオ", "radio", "spoken", "audiobook",
        "オーディオブック", "朗読", "講演", "セミナー"
    )

    private const val YOUTUBE_MUSIC_PACKAGE =
        "com.google.android.apps.youtube.music"

    private val EPISODE_PATTERN = Regex(
        """第\s*\d+\s*[回話]|#\s*\d+|\bep\.?\s*\d+|\bepisode\s*\d+|\bvol\.?\s*\d+""",
        RegexOption.IGNORE_CASE)

    // 英字の語は単語境界で見る（Radioheadのradio等で誤判定しない）。
    private fun containsSpokenWord(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return SPOKEN_WORDS.any { word ->
            if (word.all { it.code < 128 }) {
                Regex("""\b${Regex.escape(word)}\b""")
                    .containsMatchIn(lower)
            } else {
                word in lower
            }
        }
    }

    const val LONG_MS = 15 * 60 * 1000L
    const val MEDIUM_MS = 10 * 60 * 1000L

    fun classify(info: SessionInfo): Kind {
        val pkg = info.packageName.lowercase(Locale.ROOT)
        // 既知の動画・ポッドキャストはバッファリング中も止める
        // （本人が止めた分は PAUSED で来るので巻き込まない）。
        if (pkg in VIDEO_PACKAGES || pkg in PODCAST_PACKAGES) {
            return if (info.playing || info.buffering) {
                Kind.PAUSE
            } else {
                Kind.DUCK
            }
        }
        if (!info.playing) return Kind.DUCK
        // ジャンルの語は強い手がかり。タイトル／アルバムの語は
        // 曲名にも出る（Radio Ga Ga等）ので長さと組み合わせる。
        val genreWord = containsSpokenWord(info.genre)
        val titleWord = containsSpokenWord(
            info.title + " " + info.album)
        val spoken = genreWord ||
            (titleWord && info.durationMs >= MEDIUM_MS)
        if (pkg in MUSIC_PACKAGES) {
            // 音楽アプリ内のポッドキャストだけ拾う。
            // 長い曲・ミックスは30分以上で初めて止める。
            if (spoken || info.durationMs >= 2 * LONG_MS) {
                return Kind.PAUSE
            }
            if (pkg == YOUTUBE_MUSIC_PACKAGE) {
                // sub 5265: 本人はYouTube Musicでポッドキャストを
                // 聴くので、音楽と混同しないよう手がかりを増やす。
                // 番組名側（アーティスト／アルバム／サブタイトル）に
                // ポッドキャスト等の語があれば短い回でも止める。
                val showWord = containsSpokenWord(
                    info.artist + " " + info.album + " " +
                        info.subtitle)
                if (showWord) return Kind.PAUSE
                // 回数表記（第○回・#○・Ep.○等）は5分以上で止める。
                if (info.durationMs >= 5 * 60_000L &&
                    EPISODE_PATTERN.containsMatchIn(info.title)) {
                    return Kind.PAUSE
                }
                // 15分以上はポッドキャスト寄り（長い曲は稀）。
                // 10分以上でアルバムが無いものも番組寄り。
                if (info.durationMs >= LONG_MS) return Kind.PAUSE
                if (info.durationMs >= MEDIUM_MS &&
                    info.album.isBlank()) return Kind.PAUSE
                // 線引き: 10分未満で語も回数表記も無い短い回は
                // 曲と区別できないためダッキングのまま。
            }
            return Kind.DUCK
        }
        if (spoken || info.durationMs >= LONG_MS) return Kind.PAUSE
        if (info.durationMs >= MEDIUM_MS &&
            info.artist.isBlank() && info.album.isBlank()) {
            return Kind.PAUSE
        }
        return Kind.DUCK
    }

    /** 複数再生中なら一時停止型を優先する。 */
    fun classifyAll(sessions: List<SessionInfo>): Kind =
        if (sessions.any { classify(it) == Kind.PAUSE }) {
            Kind.PAUSE
        } else {
            Kind.DUCK
        }
}

/** MediaSession から再生中セッションの推測材料だけを取る。 */
object MediaKindDetector {
    fun currentKind(context: Context): MediaKindLogic.Kind {
        return try {
            val manager = context.getSystemService(
                MediaSessionManager::class.java) ?: return MediaKindLogic.Kind.DUCK
            val sessions = manager.getActiveSessions(
                ComponentName(context, SpeechListener::class.java)
            ).orEmpty()
                .filter { it.packageName != context.packageName }
                .map { session ->
                    val md = session.metadata
                    fun str(vararg keys: String): String =
                        keys.firstNotNullOfOrNull {
                            md?.getString(it)?.trim()
                                ?.takeIf { v -> v.isNotEmpty() }
                        }.orEmpty()
                    MediaKindLogic.SessionInfo(
                        packageName = session.packageName.orEmpty(),
                        playing = session.playbackState?.state ==
                            PlaybackState.STATE_PLAYING,
                        buffering = session.playbackState?.state ==
                            PlaybackState.STATE_BUFFERING ||
                            session.playbackState?.state ==
                            PlaybackState.STATE_CONNECTING,
                        durationMs = md?.getLong(
                            MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
                        title = str(
                            MediaMetadata.METADATA_KEY_TITLE,
                            MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                        album = str(MediaMetadata.METADATA_KEY_ALBUM),
                        artist = str(
                            MediaMetadata.METADATA_KEY_ARTIST,
                            MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                        genre = str(MediaMetadata.METADATA_KEY_GENRE),
                        subtitle = str(
                            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                            MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
                            MediaMetadata.METADATA_KEY_AUTHOR)
                    )
                }
            MediaKindLogic.classifyAll(sessions)
        } catch (_: Exception) {
            // 通知リスナー未許可等は従来どおりダッキング。
            MediaKindLogic.Kind.DUCK
        }
    }
}
