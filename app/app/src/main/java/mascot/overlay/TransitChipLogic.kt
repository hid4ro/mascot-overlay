package mascot.overlay

import java.util.Calendar
import java.util.Locale

/**
 * sub 5437: 乗り換え・降車案内から「降りる駅名＋時刻」を拾い、
 * ライブ通知チップへ出すための純粋ロジック。
 *
 * 案内側（location-station-gate / station_alerts_detail）の約束:
 * 降りる駅と到着時刻が分かる案内には、文頭タグ #乗り換え / #次発 の
 * （通知文頭の # が見出しとして消費され「乗り換え …」で届く場合も含む）
 * 本文末尾へ「【降車:駅名 HH:MM】」を1つ入れる（例: 【降車:A 9:24】）。
 * マーカーが無い旧案内でも、タグ付き本文の自然文
 * （「A駅に9:24着」「9:24にA駅で降りて」等）を保守的に拾う。
 * 発時刻（「9:24発」）は到着ではないので拾わない。候補が複数ある
 * 時は最も遅い到着（＝最終降車側）を採る。駅名か時刻が欠けたら出さない。
 */
object TransitChipLogic {

    data class TransitInfo(
        val station: String,
        val hour: Int,
        val minute: Int,
        val expiresAtMs: Long
    ) {
        fun timeText(): String =
            String.format(Locale.JAPAN, "%d:%02d", hour, minute)
        fun chipText(): String = "$station ${timeText()}"
        fun bodyText(): String = "🚃 ${station}駅 ${timeText()}着"
    }

    const val EXPIRY_GRACE_MS = 3 * 60 * 1000L
    const val MAX_AHEAD_MS = 3 * 60 * 60 * 1000L

    private val STRUCTURED = Regex(
        """【降車[:：]\s*([^\s】]{1,12}?)(?:駅)?\s+(\d{1,2})[:：](\d{2})(?!\d)】"""
    )
    // 駅名は助詞・句読点で区切る（「あと3駅でA駅」の左側を巻き込まない）。
    // 到着の接尾辞（着/到着）を必須にし、発時刻を拾わない。
    private val STATION_THEN_TIME = Regex(
        """([一-龥ぁ-んァ-ヶーA-Za-z0-9]{1,10})駅(?:には|に|は|へ|、|,)?\s*(\d{1,2})[:：時](\d{2})(?!\d)分?\s*(?:着|到着)"""
    )
    private val TIME_THEN_STATION = Regex(
        """(\d{1,2})[:：時](\d{2})(?!\d)分?\s*(?:に|、|,)?\s*([一-龥ぁ-んァ-ヶーA-Za-z0-9]{1,10})駅(?:で降り|に着|着|到着)"""
    )
    // sub 5541: 通知文頭の # は見出しとして消費され、アプリには
    // 「乗り換え …【降車:A 9:24】」のように # 無しで届くことがある。
    // # 有無どちらでも案内と判定する（文頭が乗り換え/次発であることは必須）。
    private val TAG_PREFIX = Regex("""^[#＃]?(乗り換え|次発)(?=[\s　、,！!：:【]|$)""")

    // 駅名の直前にくっつきやすい語尾を剥がす
    private val STATION_PREFIX_NOISE = listOf(
        "あと", "次は", "次に", "では", "には", "からは", "まで", "から",
        "で", "に", "は", "へ", "を", "と", "も", "の"
    )
    private val STATION_STOPWORDS = setOf(
        "次", "この", "その", "あの", "乗り換え", "降りる", "降車",
        "到着", "発車", "方面", "行き", "各", "停車", "各駅停車"
    )

    fun parse(body: String, nowMs: Long): TransitInfo? {
        val text = normalize(body.trim())
        if (text.isEmpty()) return null
        // 通常チャットの引用・相談文で発火しないよう、文頭が案内タグ
        // （#乗り換え/#次発、または # 消費後の乗り換え/次発）のものだけ。
        if (!TAG_PREFIX.containsMatchIn(text)) return null
        STRUCTURED.findAll(text).forEach { m ->
            build(m.groupValues[1], m.groupValues[2], m.groupValues[3], nowMs)
                ?.let { return it }
        }
        val candidates = mutableListOf<TransitInfo>()
        STATION_THEN_TIME.findAll(text).forEach { m ->
            build(m.groupValues[1], m.groupValues[2], m.groupValues[3], nowMs)
                ?.let { candidates += it }
        }
        TIME_THEN_STATION.findAll(text).forEach { m ->
            build(m.groupValues[3], m.groupValues[1], m.groupValues[2], nowMs)
                ?.let { candidates += it }
        }
        // 乗り換え駅→降車駅の順に並ぶ案内では最後（最も遅い到着）が降車側。
        return candidates.maxByOrNull { it.expiresAtMs }
    }

    private fun normalize(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text) {
            sb.append(
                when (c) {
                    in '０'..'９' -> '0' + (c - '０')
                    '　' -> ' '
                    else -> c
                }
            )
        }
        return sb.toString()
    }

    private fun cleanStation(raw: String): String {
        var station = raw.trim().removeSuffix("駅")
        // 「3駅でA」「次はA」のような左側の巻き込みを剥がす。
        // 助詞の後ろだけを駅名とみなす（駅名自体に助詞は入らない前提）。
        val cut = station.lastIndexOfAny(charArrayOf('で', 'は', 'に', 'へ', 'を'))
        if (cut >= 0 && cut < station.length - 1) {
            station = station.substring(cut + 1)
        }
        for (noise in STATION_PREFIX_NOISE) {
            if (station.length > noise.length && station.startsWith(noise)) {
                station = station.removePrefix(noise)
            }
        }
        return station
    }

    private fun build(
        rawStation: String, rawHour: String, rawMinute: String, nowMs: Long
    ): TransitInfo? {
        val station = cleanStation(rawStation)
        if (station.isEmpty() || station in STATION_STOPWORDS) return null
        if (station.all { it.isDigit() }) return null
        val hour = rawHour.toIntOrNull() ?: return null
        val minute = rawMinute.toIntOrNull() ?: return null
        if (hour !in 0..29 || minute !in 0..59) return null
        val arrivalMs = arrivalEpochMs(hour, minute, nowMs) ?: return null
        val expires = arrivalMs + EXPIRY_GRACE_MS
        if (expires <= nowMs) return null
        if (arrivalMs - nowMs > MAX_AHEAD_MS) return null
        return TransitInfo(station, hour % 24, minute, expires)
    }

    internal fun arrivalEpochMs(hour: Int, minute: Int, nowMs: Long): Long? {
        val candidates = listOf(-1, 0, 1).map { dayOffset ->
            val cal = Calendar.getInstance()
            cal.timeInMillis = nowMs
            cal.add(Calendar.DAY_OF_YEAR, dayOffset)
            cal.set(Calendar.HOUR_OF_DAY, hour % 24)
            cal.set(Calendar.MINUTE, minute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            if (hour >= 24) cal.add(Calendar.DAY_OF_YEAR, 1)
            cal.timeInMillis
        }
        return candidates
            .filter { it + EXPIRY_GRACE_MS > nowMs }
            .minByOrNull { kotlin.math.abs(it - nowMs) }
    }

    fun isActive(expiresAtMs: Long, nowMs: Long): Boolean =
        expiresAtMs > nowMs
}
