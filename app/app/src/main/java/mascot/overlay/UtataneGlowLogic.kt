package mascot.overlay

/**
 * sub 5392（かってに改蔵6日目「うたた寝マスコット」、井戸端#2843）:
 * 通知がしばらく来なければエッジグローをゆっくり暗くしてうとうと
 * させ、次の通知で即座に通常の明るさへ戻す（飛び起きる）ための
 * 純粋ロジック。Android 非依存にして JVM 単体テストで境界を固定する。
 *
 * 守る決めごと:
 * - 声は足さない。光（alpha）だけを変える。
 * - 色相・色の意味は変えない。青＝ブラウザ／緑＝作業中／赤＝承認待ち／
 *   黄＝対応待ち／紫＝未読の対応はそのままで、暗さだけを落とす。
 *   そのためこのロジックは色を受け取らず、alpha の倍率だけを返す。
 * - 暗転するのは青（ブラウザ）と緑（作業中）だけ（井戸端#2888
 *   レビュー必須修正）。承認待ち（赤）は2026-11-21 本人希望
 *   「承認待ちのグローは、承認が確認されるまで光り続ける
 *   （時間経過で消えない）」を明るさについても守るため対象外。
 *   対応待ち（黄）と未読（紫）も、本人の対応・未読が残っている
 *   合図なので暗くしない。ブラウザ完了（水色）の短い演出も対象外。
 * - 状態が何も無い時（EFFECT_NONE）は従来どおり無点灯。この機能は
 *   新しい色や新しい点灯状態を作らない（色の意味を増やさない）。
 *
 * 時間の目安（定数はレビューで調整可）:
 * - 最後の通知から [DIM_START_MS]（90分）までは通常の明るさ。
 * - [DIM_START_MS] から [DIM_FULL_MS]（150分）にかけて、倍率が
 *   1.0 から [MIN_FACTOR]（0.35）へ滑らかに（smoothstep）落ちる。
 *   約2時間の時点でちょうど半分くらい暗くなり、うとうと感が出る。
 * - [DIM_FULL_MS] 以降は [MIN_FACTOR] で下げ止まる。完全には消さない
 *   （状態の色が判別できる濃さを残す）。
 * - 通知が来たら経過時間は 0 に戻り、倍率は即座に 1.0 へ戻る。
 */
object UtataneGlowLogic {
    // MascotService の EFFECT_* と同じ値。定数の正をここに置き、
    // MascotService 側はこれを参照する（値のずれを防ぐ）。
    const val EFFECT_NONE = 0
    const val EFFECT_WORKING = 1
    const val EFFECT_BROWSER = 2
    const val EFFECT_APPROVAL = 3
    const val EFFECT_BROWSER_COMPLETED = 4
    const val EFFECT_WAITING = 5
    const val EFFECT_UNREAD = 6

    /**
     * この種別をうたた寝で暗くしてよいか（#2888）。
     * 暗くするのは青（ブラウザ）と緑（作業中）だけ。
     * 赤（承認待ち）・黄（対応待ち）・紫（未読）・水色（ブラウザ
     * 完了の短い演出）は exempt。無点灯（EFFECT_NONE）は alpha 0
     * のままなので exempt 扱いにしない。
     */
    fun isExempt(effectKind: Int): Boolean = when (effectKind) {
        EFFECT_APPROVAL,
        EFFECT_WAITING,
        EFFECT_UNREAD,
        EFFECT_BROWSER_COMPLETED -> true
        else -> false
    }

    /** 暗転が始まるまでの無通知時間（90分）。 */
    const val DIM_START_MS: Long = 90L * 60L * 1000L

    /** 最も暗くなるまでの無通知時間（150分）。 */
    const val DIM_FULL_MS: Long = 150L * 60L * 1000L

    /** 最も暗い時の alpha 倍率。0 にはしない（色の判別を残す）。 */
    const val MIN_FACTOR: Float = 0.35f

    /**
     * 無通知の経過時間から alpha 倍率（[MIN_FACTOR]〜1.0）を返す。
     *
     * @param elapsedSinceNotificationMs 最後の通知からの経過ミリ秒。
     *   負の値（時計の巻き戻し等）は 0 として扱い、通常の明るさにする。
     * @param exempt [isExempt] が true の種別（赤・黄・紫・水色）なら true。
     *   経過時間によらず常に 1.0 を返す。
     */
    fun dimFactor(elapsedSinceNotificationMs: Long, exempt: Boolean): Float {
        if (exempt) return 1f
        val elapsed = elapsedSinceNotificationMs.coerceAtLeast(0L)
        if (elapsed <= DIM_START_MS) return 1f
        if (elapsed >= DIM_FULL_MS) return MIN_FACTOR
        val t = (elapsed - DIM_START_MS).toFloat() /
            (DIM_FULL_MS - DIM_START_MS).toFloat()
        // smoothstep: 両端で変化が緩やかになり、暗転の始まりと
        // 下げ止まりで明るさが跳ねない。
        val eased = t * t * (3f - 2f * t)
        return 1f - (1f - MIN_FACTOR) * eased
    }

    /**
     * 目標 alpha にうたた寝の暗転を適用する。色には触れないため、
     * 色相と色の意味は不変。alpha 0（消灯）は 0 のまま。
     */
    fun dimAlpha(
        targetAlpha: Int,
        elapsedSinceNotificationMs: Long,
        exempt: Boolean
    ): Int {
        val alpha = targetAlpha.coerceIn(0, 255)
        if (alpha == 0) return 0
        val factor = dimFactor(elapsedSinceNotificationMs, exempt)
        if (factor >= 1f) return alpha
        return (alpha * factor).toInt().coerceIn(0, 255)
    }
}
