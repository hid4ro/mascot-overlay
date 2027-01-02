package mascot.overlay

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** 通知専用。初期化・発話完了のコールバックもメインスレッドで処理する。 */
internal object DeviceTts {
    private val main = Handler(Looper.getMainLooper())
    private val waiting = ArrayDeque<String>()
    private var engine: TextToSpeech? = null
    private var generation = 0L
    private var ready = false
    private var sequence = 0L
    private var current: String? = null
    private var focus: AudioFocusRequest? = null
    // sub 5247: 一時停止型の返却猶予と粘着判定。
    private var focusPauseType = false
    private var pauseStickyUntilMs = 0L
    private val attributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    fun speak(context: Context, text: String) {
        val app = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { speak(app, text) }
            return
        }
        guarded(app) {
            if (!allowed(app)) return@guarded
            if (waiting.size >= 5) waiting.removeFirst()
            waiting.addLast(text)
            if (engine == null) {
                val token = ++generation
                engine = TextToSpeech(app) { status ->
                    // コンストラクタ内で失敗が通知される場合も、代入後に扱う。
                    main.post {
                        if (token == generation) guarded(app) { initialize(app, status) }
                    }
                }
            } else {
                playNext(app)
            }
        }
    }

    internal fun recordLocked(context: Context) = diagnostic(context, "保留（ロック中）")

    fun blockReason(context: Context): String? {
        val audio = context.getSystemService(AudioManager::class.java)
        return DeviceTtsLogic.blockReason(
            relayConfigured = RelayCredentials.hasSavedGlow(context),
            enabled = Prefs.isDeviceTtsEnabled(context),
            inCall = audio?.mode != AudioManager.MODE_NORMAL,
            ringerSilent = audio?.ringerMode != AudioManager.RINGER_MODE_NORMAL,
            manualPaused = Prefs.isVoiceManualPaused(context)
        )
    }

    private fun allowed(app: Context): Boolean {
        val speak = blockReason(app) == null
        if (!speak) diagnostic(app, "保留")
        return speak
    }

    private fun initialize(app: Context, status: Int) {
        check(status == TextToSpeech.SUCCESS)
        val tts = checkNotNull(engine)
        when (tts.setLanguage(Locale.JAPANESE)) {
            TextToSpeech.LANG_MISSING_DATA, TextToSpeech.LANG_NOT_SUPPORTED -> {
                shutdown(app)
                diagnostic(app, "声なし（端末に日本語の声がありません）")
                return
            }
        }
        check(tts.setAudioAttributes(attributes) == TextToSpeech.SUCCESS)
        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {}
            override fun onDone(utteranceId: String) = finish(utteranceId, "読んだ")
            override fun onError(utteranceId: String) = finish(utteranceId, "失敗")
            override fun onStop(utteranceId: String, interrupted: Boolean) =
                finish(utteranceId, "保留")

            private fun finish(id: String, result: String) {
                main.post {
                    if (id != current) return@post
                    guarded(app) {
                        current = null
                        releaseFocus(app)
                        diagnostic(app, result)
                        playNext(app)
                    }
                }
            }
        }
        check(tts.setOnUtteranceProgressListener(listener) == TextToSpeech.SUCCESS)
        ready = true
        playNext(app)
    }

    // エンジンに渡すのは1件ずつ。待ちの間に通話やマナーに変わったら読まない。
    private fun playNext(app: Context) {
        if (!ready || current != null || waiting.isEmpty()) return
        if (!allowed(app)) {
            waiting.clear()
            return
        }
        val id = (++sequence).toString()
        val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
        val request = AudioFocusRequest.Builder(
            // sub 5247: 動画・ポッドキャスト推測時は一時停止型。
            if (System.currentTimeMillis() < pauseStickyUntilMs ||
                (Prefs.isPauseVideoPodcastEnabled(app) &&
                MediaKindDetector.currentKind(app) ==
                MediaKindLogic.Kind.PAUSE)) {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            } else {
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            })
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
                if (change < 0 && id == current) {
                    shutdown(app)
                    diagnostic(app, "保留")
                }
            }, main)
            .build()
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            waiting.clear()
            diagnostic(app, "保留")
            return
        }
        focus = request
        focusPauseType = System.currentTimeMillis() <
            pauseStickyUntilMs ||
            (Prefs.isPauseVideoPodcastEnabled(app) &&
                MediaKindDetector.currentKind(app) ==
                MediaKindLogic.Kind.PAUSE)
        current = id
        val result = checkNotNull(engine).speak(waiting.removeFirst(), TextToSpeech.QUEUE_ADD, null, id)
        check(result == TextToSpeech.SUCCESS)
    }

    private fun releaseFocus(app: Context, immediate: Boolean = false) {
        val request = focus ?: return
        focus = null
        val audio = app.getSystemService(AudioManager::class.java)
        if (focusPauseType && !immediate) {
            // 次の発話が繋ぎ目で判定に倒れないよう猶予＋粘着。
            pauseStickyUntilMs = System.currentTimeMillis() + 1500L
            main.postDelayed({
                audio?.abandonAudioFocusRequest(request)
            }, 1500L)
        } else {
            pauseStickyUntilMs = 0L
            audio?.abandonAudioFocusRequest(request)
        }
        focusPauseType = false
    }

    fun shutdown(context: Context) {
        val app = context.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { shutdown(app) }
            return
        }
        generation++
        waiting.clear()
        current = null
        ready = false
        val tts = engine
        engine = null
        runCatching { tts?.stop() }.onFailure { diagnostic(app, "失敗") }
        runCatching { tts?.shutdown() }.onFailure { diagnostic(app, "失敗") }
        runCatching { releaseFocus(app, immediate = true) }.onFailure { diagnostic(app, "失敗") }
    }

    private fun guarded(app: Context, action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            shutdown(app)
            diagnostic(app, "失敗")
        }
    }

    private fun diagnostic(app: Context, result: String) {
        try {
            val time = SimpleDateFormat("M/d H:mm:ss", Locale.JAPAN).format(Date())
            Prefs.setEdgePeekDiagnostic(app, Prefs.KEY_DEVICE_TTS_DIAGNOSTIC, "$time $result")
        } catch (_: Exception) {
        }
    }
}
