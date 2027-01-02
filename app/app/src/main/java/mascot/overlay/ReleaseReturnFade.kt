package mascot.overlay

/**
 * リリースモーション終了後、状態プール（デフォルトモーション）へ戻る時の
 * クロスフェード時間。
 *
 * jump4 は終わりに毛が膨らんだ姿勢から待機の姿勢へ戻るため、通常の
 * 状態切替フェード（250ms）だとゼロフレームで戻ったように見えて
 * 「バッ」となる（2026-12-29 実機指摘、sub 5548）。jump4 の時だけ
 * 長めに重ねて、毛並みと姿勢の差をゆっくり溶かす。
 */
internal object ReleaseReturnFade {
    const val STATE_FADE_MS = 250L
    const val JUMP4_RETURN_FADE_MS = 650L

    fun fadeMs(isJump4: Boolean): Long =
        if (isJump4) JUMP4_RETURN_FADE_MS else STATE_FADE_MS
}
