package mascot.overlay

import android.app.KeyguardManager
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * v3.9.86 (sub 3405): スマホ通知の読み上げ用に、通知イベントを
 * グロー中継の /notify/events へ送る。
 *
 * - 送るのは音声自動再生オン＋通知読み上げオンの間だけ。
 * - 自分自身・グループ要約・常駐／進行中通知は送らない。
 *   吹き出し対象アプリ（Muse）の通知も送らない（チャットの声と
 *   二重になるため）。
 * - 本文は中継（10分で失効、読み上げ後ackで削除）と自分の環境
 *   内だけで処理される。診断には時刻と結果だけを残し、本文・
 *   タイトル・鍵は残さない。
 * - 同一内容の再送は10分間アプリ側でも間引く（中継側の
 *   dedupe_key と二重の防壁）。
 * - v3.9.109 (sub 3521): 音楽通知は title/body のどちらが
 *   アーティスト名かアプリごとに逆で、推測すると逆転する。
 *   MediaSession の役割付きメタデータ（取れない時は
 *   MediaStyle の決まった並びだけ）を media_artist /
 *   media_title として別に送り、読み上げ側が推測しない。
 *   役割が確定できない通知では空のまま送る。除外条件は
 *   従来どおりで、読み上げ頻度は増やさない。
 */
internal object NotificationVoiceRelay {

    // 洪水・オフライン時に本文入りpayloadを溜め込まないよう上限付き
    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(20),
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val recentHashes = LinkedHashMap<String, Long>()
    private const val DEDUPE_WINDOW_MS = 10 * 60 * 1000L
    private const val MAX_RECENT = 100

    fun maybeRelay(context: Context, sbn: StatusBarNotification, title: String, body: String) =
        relay(context, sbn, title, body, allowTarget = false)

    /**
     * v3.9.86 (sub 3408): 承認待ち通知の読み上げ。吹き出し対象
     * アプリ（Muse）の通知でも、承認系だけは催促コメント付きで
     * 読むため対象除外を外して送る。承認らしい文面でなければ送らない。
     */
    fun maybeRelayApproval(context: Context, sbn: StatusBarNotification, title: String, body: String) {
        val hay = "$title $body"
        val approvalLike = listOf(
            "承認", "needs approval", "wants to", "対応が必要", "許可します"
        ).any { hay.contains(it, ignoreCase = true) }
        if (!approvalLike) return
        relay(context, sbn, "承認待ち", body.ifBlank { title }, allowTarget = true)
    }

    private fun relay(
        context: Context, sbn: StatusBarNotification,
        title: String, body: String, allowTarget: Boolean
    ) {
        val app = context.applicationContext
        if (sbn.packageName == app.packageName) return
        val notification = sbn.notification ?: return
        val flags = notification.flags
        if ((flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((flags and Notification.FLAG_ONGOING_EVENT) != 0) return
        if ((flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return
        if (sbn.isOngoing) return
        // 吹き出し対象アプリ（Muse）はチャットの声で読むため除外。
        // 承認読み上げ（allowTarget）だけは例外（sub 3408）。
        if (!allowTarget && sbn.packageName == Prefs.targetPackage(app)) return
        if (title.isEmpty() && body.isEmpty()) return
        val deviceEnabled = Prefs.isDeviceTtsEnabled(app)
        // 保存の有無だけを見る（通知ごとにメインスレッドで復号しない）。
        val relayConfigured = RelayCredentials.hasSavedGlow(app)
        if (!relayConfigured) {
            // 承認待ちを含む吹き出し対象は端末の声では読まない。
            if (!deviceEnabled || allowTarget) return
            val locked = app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: true
            // 端末の「ロック画面に通知の中身を出す」設定。読めない時は出さない側に倒す。
            val lockShowsPrivate = locked && try {
                android.provider.Settings.Secure.getInt(
                    app.contentResolver, "lock_screen_allow_private_notifications", 0
                ) == 1
            } catch (_: Exception) {
                false
            }
            val lockShowsNotifications = !locked || try {
                android.provider.Settings.Secure.getInt(
                    app.contentResolver, "lock_screen_show_notifications", 1
                ) != 0
            } catch (_: Exception) {
                true
            }
            if (!DeviceTtsLogic.allowedOnLockScreen(
                    locked, notification.visibility, lockShowsPrivate, lockShowsNotifications)
            ) {
                DeviceTts.recordLocked(app)
                return
            }
        } else {
            if (!Prefs.isVoiceAutoplayEnabled(app)) return
            if (!Prefs.isNotifyVoiceEnabled(app)) return
        }

        val dedupeKey = sha256Hex(
            listOf(sbn.packageName, sbn.key ?: "", title, body).joinToString("|")
        )
        val now = System.currentTimeMillis()
        synchronized(recentHashes) {
            val last = recentHashes[dedupeKey]
            if (last != null && now - last < DEDUPE_WINDOW_MS) return
            recentHashes[dedupeKey] = now
            while (recentHashes.size > MAX_RECENT) {
                recentHashes.remove(recentHashes.keys.first())
            }
        }

        val appLabel = try {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString()
        } catch (_: Exception) {
            if (relayConfigured) sbn.packageName else ""
        }
        val media = if (allowTarget) {
            MediaNotificationLogic.MediaInfo("", "")
        } else {
            extractMediaInfo(app, sbn, title, body)
        }
        if (!relayConfigured) {
            // sub 4845: 手動一時停止中は端末の声でも読まない。
            if (Prefs.isVoiceManualPaused(app)) return
            DeviceTts.speak(app, DeviceTtsLogic.utterance(
                appLabel, title, body, media.artist, media.title
            ))
            return
        }
        val payload = JSONObject()
            .put("dedupe_key", dedupeKey)
            .put("app_label", appLabel.take(80))
            .put("package_name", sbn.packageName)
            .put("title", title.take(200))
            .put("body", body.take(500))
            .put("media_artist", media.artist.take(200))
            .put("media_title", media.title.take(200))
            .put("posted_at_ms", sbn.postTime)
            .toString()
        executor.execute { post(app, payload) }
    }

    private fun post(context: Context, payload: String) {
        val saved = RelayCredentials.read(context, RelayCredentials.Purpose.GLOW)
        // v4.0.5 P2-4: 保持中の現在宛先は保存済み設定（主／予備）と
        // URL・鍵が一致する時だけ使う。設定を消した・替えた後に
        // 古い宛先へ鍵と通知本文を送らない。保存済み設定が無ければ
        // 保持中の宛先があっても送らない。
        val active = RelayCredentials.activeGlowConfig
        val config = if (saved != null && active != null &&
            RelayFallbackLogic.isActiveConfigCurrent(
                saved.url.toExternalForm(), saved.key,
                saved.standbyUrl?.toExternalForm(),
                active.url.toExternalForm(), active.key
            )
        ) {
            active
        } else {
            saved
        }
        if (config == null) {
            diagnostic(context, "中継設定が無いため送れない")
            return
        }
        val code = postOnce(config, payload)
        if (code != null && code !in 500..599) {
            diagnostic(context, when (code) {
                201 -> "通知を中継へ送った"
                200 -> "重複のため中継で間引いた"
                429 -> "中継の通知キューが満杯"
                else -> "通知の送信に失敗（HTTP $code）"
            })
            return
        }
        // v4.0.5 P2-2: 再送は反対側へ。予備切替中に予備が
        // 5xx/接続失敗なら主へも同じ dedupe_key で再送する
        // （従来は主→予備の一方向だけだった）。
        val standby = saved?.standbyConfig()
        val retryUrl = RelayFallbackLogic.retryDestinationUrl(
            saved?.url?.toExternalForm(),
            standby?.url?.toExternalForm(),
            config.url.toExternalForm()
        )
        val retryConfig = when (retryUrl) {
            null -> null
            saved?.url?.toExternalForm() -> saved
            else -> standby
        }
        if (retryConfig != null) {
            val retry = postOnce(retryConfig, payload)
            diagnostic(context, when (retry) {
                201, 200 -> "通知を反対側の中継へ送った"
                null -> "反対側の中継への送信に失敗（接続）"
                else -> "反対側の中継への送信に失敗（HTTP $retry）"
            })
        } else {
            diagnostic(context,
                if (code == null) "中継への送信に失敗（接続）"
                else "中継への送信に失敗（HTTP $code）")
        }
    }

    /** 1回送る。HTTPコード、接続失敗は null。 */
    private fun postOnce(
        config: RelayCredentials.Config, payload: String
    ): Int? {
        var connection: HttpURLConnection? = null
        return try {
            val url = config.resolve("/notify/events")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Relay-Read-Key", config.key)
            }
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            connection.responseCode
        } catch (e: Exception) {
            Log.w("NotificationVoiceRelay", "post failed: ${e.javaClass.simpleName}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun diagnostic(context: Context, result: String) {
        val time = SimpleDateFormat("M/d H:mm:ss", Locale.JAPAN).format(Date())
        Prefs.setEdgePeekDiagnostic(
            context, Prefs.KEY_NOTIFY_VOICE_DIAGNOSTIC,
            "通知読み上げ $time $result"
        )
    }

    /**
     * v3.9.109 (sub 3521): 音楽通知のアーティスト名・曲名を
     * 役割付きで取る。優先順は MediaSession のメタデータ、
     * 次に MediaStyle 通知の決まった並び（EXTRA_TITLE=曲名、
     * EXTRA_TEXT=アーティスト名）。それ以外の通知では
     * title/body の役割を推測せず空を返す。
     * セッションの曲が通知の文面と重ならない場合は、別の曲の
     * 宣伝通知などに今の再生曲を誤って付けないよう空を返す。
     * 診断・ログには名前を残さない。
     */
    private fun extractMediaInfo(
        context: Context, sbn: StatusBarNotification,
        title: String, body: String
    ): MediaNotificationLogic.MediaInfo {
        val empty = MediaNotificationLogic.MediaInfo("", "")
        val notification = sbn.notification ?: return empty
        val extras = notification.extras ?: return empty
        val template = extras.getString(Notification.EXTRA_TEMPLATE)
        val isMediaStyle = MediaNotificationLogic.isMediaStyleTemplate(template)
        val hasSessionToken = extras.containsKey(Notification.EXTRA_MEDIA_SESSION)
        val isTransport = notification.category == Notification.CATEGORY_TRANSPORT
        if (!isMediaStyle && !hasSessionToken && !isTransport) return empty

        val extraTitle = extras.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString()?.trim().orEmpty()
        val extraText = extras.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()?.trim().orEmpty()
        val extraSubText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
            ?.toString()?.trim().orEmpty()
        val haystacks = listOf(title, body, extraTitle, extraText, extraSubText)

        // MediaSession（通知リスナー権限で取得できる）。
        try {
            val manager = context.getSystemService(MediaSessionManager::class.java)
            val sessions = manager?.getActiveSessions(
                ComponentName(context, SpeechListener::class.java)
            ).orEmpty()
                .filter { it.packageName == sbn.packageName }
                .sortedByDescending {
                    if (it.playbackState?.state == PlaybackState.STATE_PLAYING) 1 else 0
                }
            for (session in sessions) {
                val metadata = session.metadata ?: continue
                val artist = listOf(
                    MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                    MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE
                ).firstNotNullOfOrNull {
                    metadata.getString(it)?.trim()?.takeIf { v -> v.isNotEmpty() }
                }.orEmpty()
                val track = listOf(
                    MediaMetadata.METADATA_KEY_TITLE,
                    MediaMetadata.METADATA_KEY_DISPLAY_TITLE
                ).firstNotNullOfOrNull {
                    metadata.getString(it)?.trim()?.takeIf { v -> v.isNotEmpty() }
                }.orEmpty()
                val info = MediaNotificationLogic.MediaInfo(artist, track)
                if ((artist.isNotEmpty() || track.isNotEmpty()) &&
                    MediaNotificationLogic.matchesNotification(info, haystacks)
                ) {
                    return info
                }
            }
        } catch (_: Exception) {
            // 権限なし・セッションなし等は空で続行する。
        }

        // MediaStyle の並びだけは役割が決まっているので使える。
        // EXTRA_SUB_TEXT はアルバム名のことが多くアーティスト名
        // として使わない。
        if (isMediaStyle) {
            return MediaNotificationLogic.fromMediaStyleExtras(extraTitle, extraText)
        }
        return empty
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/**
 * v3.9.109 (sub 3521): 音楽メタデータの純粋ロジック。
 * 役割が確定した情報だけを通し、推測で付けない。
 */
internal object MediaNotificationLogic {
    data class MediaInfo(val artist: String, val title: String)

    fun isMediaStyleTemplate(template: String?): Boolean =
        template == "android.app.Notification\$MediaStyle"

    /** MediaStyle: EXTRA_TITLE=曲名、EXTRA_TEXT=アーティスト名。 */
    fun fromMediaStyleExtras(extraTitle: String, extraText: String): MediaInfo {
        val track = extraTitle.trim()
        val artist = extraText.trim()
        return if (track.isNotEmpty() && artist == track) {
            MediaInfo("", track)
        } else {
            MediaInfo(artist, track)
        }
    }

    private fun normalize(text: String): String =
        text.lowercase().replace(Regex("\\s+"), " ").trim()

    /** 短い文字列の偶然の部分一致で誤判定しないための重なり判定。 */
    fun overlaps(a: String, b: String): Boolean {
        val x = normalize(a)
        val y = normalize(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        val shorter = minOf(x.length, y.length)
        return shorter >= 2 && (x.contains(y) || y.contains(x))
    }

    /** セッションの曲がこの通知の文面と重なるか。 */
    fun matchesNotification(info: MediaInfo, haystacks: List<String>): Boolean =
        haystacks.any { hay ->
            overlaps(info.artist, hay) || overlaps(info.title, hay)
        }
}
