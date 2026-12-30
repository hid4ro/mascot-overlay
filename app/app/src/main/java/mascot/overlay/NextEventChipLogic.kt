package mascot.overlay

/**
 * sub 5439: 次の予定まで残り◯分を、開始30分前から分単位で
 * ライブ表示（チップ＋常駐通知本文）へ出すための純粋ロジック。
 * 採用案（井戸端 #3286・#3291 一致）:
 * - 降車駅表示（sub 5437）が最優先で、表示は1個だけ。
 *   降車駅がある間は予定カウントダウンを出さない。
 * - ロック画面では予定名を出さず、残り分だけ出す。
 *   チップはロック画面でも見えるため予定名を入れない。
 *
 * 予定の取得経路は端末内カレンダー（CalendarContract.Instances、
 * READ_CALENDAR 許可が要る任意機能）。中継や外部送信は使わず、
 * 予定名は端末の外へ出ない。許可が無ければ何も出さない。
 */
object NextEventChipLogic {

    /** 開始の何分前から出すか。 */
    const val WINDOW_MINUTES = 30
    const val WINDOW_MS = WINDOW_MINUTES * 60_000L

    /** 予定が無い・許可が無い時の再確認間隔（許可付与や予定追加を拾う）。 */
    const val IDLE_RECHECK_MS = 60_000L

    /** 候補1件。allDay（終日）と declined（辞退）は対象外。 */
    data class Candidate(
        val title: String?,
        val startMs: Long,
        val allDay: Boolean = false,
        val declined: Boolean = false
    )

    data class NextEvent(val title: String?, val startMs: Long)

    data class Display(
        /** チップ用。ロック画面でも見えるので予定名なし。 */
        val chipText: String,
        /** 常駐通知本文用（ロック解除後）。予定名あり。 */
        val bodyText: String,
        /** ロック画面向け別版用。残り分のみで予定名なし。 */
        val lockText: String,
        val remainingMinutes: Int
    )

    /** これから始まる最も近い予定。開始済み・終日・辞退は除く。 */
    fun pickNext(candidates: List<Candidate>, nowMs: Long): NextEvent? =
        candidates
            .filter { it.startMs > nowMs && !it.allDay && !it.declined }
            .minByOrNull { it.startMs }
            ?.let { NextEvent(it.title, it.startMs) }

    /** 残り分（切り上げ）。30分前ちょうどで30、開始直前で1。 */
    fun remainingMinutes(startMs: Long, nowMs: Long): Int? {
        val remainingMs = startMs - nowMs
        if (remainingMs <= 0L || remainingMs > WINDOW_MS) return null
        return ((remainingMs + 59_999L) / 60_000L).toInt()
    }

    /**
     * 出す表示。降車駅表示が有効な間（transitActive）は常に出さない。
     * 開始30分前より前・開始後は出さない。
     */
    fun display(
        event: NextEvent?,
        nowMs: Long,
        transitActive: Boolean
    ): Display? {
        if (transitActive || event == null) return null
        val minutes = remainingMinutes(event.startMs, nowMs) ?: return null
        val title = cleanTitle(event.title)
        return Display(
            chipText = "予定まで${minutes}分",
            bodyText = if (title == null) {
                "📅 次の予定まで残り${minutes}分"
            } else {
                "📅 ${title}まで残り${minutes}分"
            },
            lockText = "📅 次の予定まで残り${minutes}分",
            remainingMinutes = minutes
        )
    }

    /** 本文へ入れる予定名。改行・連続空白を潰し、長すぎたら切る。 */
    fun cleanTitle(raw: String?): String? {
        val cleaned = raw
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return if (cleaned.length > 24) {
            cleaned.take(24) + "…"
        } else {
            cleaned
        }
    }

    /**
     * 次に表示を組み立て直すまでの待ち。
     * 表示中は残り分が変わる境界、表示前は30分前になる時刻。
     * 予定の追加・変更を拾うため上限は IDLE_RECHECK_MS。
     */
    fun nextTickDelayMs(event: NextEvent?, nowMs: Long): Long {
        if (event == null) return IDLE_RECHECK_MS
        val remainingMs = event.startMs - nowMs
        if (remainingMs <= 0L) return 250L
        val delay = if (remainingMs > WINDOW_MS) {
            remainingMs - WINDOW_MS
        } else {
            // 切り上げの残り分が1減る境界まで（＋少しだけ過ぎてから）。
            ((remainingMs - 1L) % 60_000L) + 1L + 200L
        }
        return delay.coerceIn(250L, IDLE_RECHECK_MS)
    }
}
