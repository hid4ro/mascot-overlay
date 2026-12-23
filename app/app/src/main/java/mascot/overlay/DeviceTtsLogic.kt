package mascot.overlay

import android.app.Notification

internal object DeviceTtsLogic {
    private const val MAX_LENGTH = 120
    private const val SUFFIX = "、以下略"
    private val url = Regex("""https?://[^\s。、！？「」『』（）]+""", RegexOption.IGNORE_CASE)

    fun shouldSpeak(
        relayConfigured: Boolean, enabled: Boolean, inCall: Boolean,
        ringerSilent: Boolean, manualPaused: Boolean = false
    ): Boolean = blockReason(
        relayConfigured, enabled, inCall, ringerSilent, manualPaused) == null

    fun blockReason(
        relayConfigured: Boolean, enabled: Boolean, inCall: Boolean,
        ringerSilent: Boolean, manualPaused: Boolean = false
    ): String? = when {
        relayConfigured -> "中継を設定している間は使いません"
        !enabled -> "スイッチがオフです"
        manualPaused -> "声を一時停止中です"
        inCall -> "通話中は読みません"
        ringerSilent -> "マナーモード・サイレントの間は読みません"
        else -> null
    }

    /**
     * ロック中は、ロック画面に中身が出る通知だけ読む。
     * PUBLIC は常に可。PRIVATE は端末の設定でロック画面に中身を
     * 出すことにしている時だけ。SECRET は読まない。ロック画面に
     * 通知を出さない設定の端末では、ロック中は何も読まない。
     */
    fun allowedOnLockScreen(
        locked: Boolean, visibility: Int, lockShowsPrivate: Boolean,
        lockShowsNotifications: Boolean = true
    ): Boolean = !locked || (lockShowsNotifications && (
        visibility == Notification.VISIBILITY_PUBLIC ||
            (visibility == Notification.VISIBILITY_PRIVATE && lockShowsPrivate)))

    fun utterance(
        appLabel: String, title: String, body: String, mediaArtist: String, mediaTitle: String
    ): String {
        val spoken = if (mediaArtist.isNotBlank() && mediaTitle.isNotBlank()) {
            url.replace(mediaArtist.trim(), "リンク") + "の" + url.replace(mediaTitle.trim(), "リンク")
        } else {
            val heading = title.trim()
            val detail = body.trim().takeUnless { it == heading }.orEmpty()
            listOf(appLabel.trim(), heading, detail).filter { it.isNotEmpty() }
                .joinToString("。") { url.replace(it, "リンク") }
        }
        if (spoken.length <= MAX_LENGTH) return spoken
        return spoken.take(MAX_LENGTH - SUFFIX.length).trimEnd { it.isHighSurrogate() } + SUFFIX
    }
}
