package jp.hiromu.myuchan.mascot

import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val ARTWORK_CANVAS_WIDTH = 780f
internal const val ARTWORK_CANVAS_HEIGHT = 779f

internal fun reflectArtworkX(x: Float): Float = ARTWORK_CANVAS_WIDTH - x

// Horizontal face envelope of anim_idle_main on the 780 x 779 canvas.
internal const val IDLE_FACE_LEFT = 185f
internal const val IDLE_FACE_RIGHT = 575f
// v3.9.71: 端に隠れたときは顔の内側（画面の中央寄り）だけを見せる。
// 顔の幅に対する割合で、顔の内側の端より少し外から、顔の 82% までを見せる。
// v3.9.91 (sub 3431): 55% では縦画面右端で顔が半分切れて見えたため85%へ広げた。
// v3.9.98 (sub 3474): 85%では帯が広すぎて隠れ感が無いと本人指摘。68%へ戻し、
// 帯は本体幅比46.5%→38.0%（既定180dpで83.7dp→68.4dp）に狭めた。
// v3.9.99 (sub 3477): 68%では103dp・左下・吹き出し表示中の実機で顔と体が
// 左端に欠けた。見せる顔を82%へ戻す一方、内側余白を8%→3%へ詰めて
// 絵全体を画面内側へ寄せ、帯は本体幅比42.5%（103dpで約44dp）に抑える。
// 85%版の46.5%より狭く隠れ感を保ちつつ、両目と頬が欠けない。
// v3.9.103 (sub 3483): 本人訂正「ちゃんと隠れてて顔は見切れていいけど
// 画面端の反対側（画面内側）が切れないように」。従来は見せる範囲の
// 内側端が顔の内側（173）で、絵の輪郭（anim_idle_main アルファ左端
// 130）が帯の内側境界で直線に切れていた。見せる範囲を絵の内側輪郭
// より内側（100）から始め、帯幅390（本体幅比50.0%、103dpで約52dp）
// とする。内側の輪郭は余白を持って帯内に収まり、顔の外側は画面端で
// 見切れて隠れ感を保つ。
// v3.9.104 (sub 3485): 本人希望「もっと隠していいかな！」。内側端100は
// 維持して内側輪郭（130）を切らず、帯幅390→320（本体幅比50.0%→41.0%、
// 103dpで約52dp→約42dp）へ狭め隠れ感を強める。2回タップの的は約42dp残る。
// v3.9.100 (sub 3479): 82%では設計上そもそも顔の外側18%が画面外に
// 出るため、右下実機でも顔の右側が切れた（103dpで約24px画面外）。
// 顔100%＋外側余白を最優先にし、耳・頬毛まで含めて見せる。
// anim_idle_main の頭部（y<350）アルファ実測は x=133..643 で、
// 顔envelope（185..575）の外側へ耳・頬毛が68px張り出す。
// 見せる右端を 185+390*1.21=657 とし、耳の外端643より14px
// （103dp・密度2.625で約4.8px≒1.8dp）内側に画面端を置く。
// 帯は本体幅比42.5%→62.0%（103dpで約44dp→約64dp）に広がるが、
// 胴体・尻尾（アルファ右端716）以降は画面外に残る。顔が切れる
// より帯の広さを取る（本人指摘の再発防止を優先）。
// v3.9.106: 耳は素材によってキャンバス左端近く（anim_work_main の
// アルファ左端は約1）まで張り出す。見せる範囲の内側端を100に置くと
// 耳の内側が帯境界で直線に切れたため、内側端を-40へ移し、帯幅320は
// 維持したまま内側輪郭（耳含む）が余白を持って帯内に収まるようにする。
// 狭めた分は画面端側から削れ、顔はより隠れる。
// v3.9.107 (sub 3496): 本人希望「ちょっと隠しすぎ。今と前の真ん中くらい」。
// 帯幅320→355（本体幅比41.0%→45.5%、50%との中間）。内側端-40は維持し、
// 内側輪郭（耳含む）は切れない。
internal const val EDGE_PEEK_SHOWN_LEFT = -40f
internal const val MOTION_ALPHA_LEFT = 1f
internal const val EDGE_PEEK_SHOWN_WIDTH = 355f
internal const val IDLE_ALPHA_LEFT = 130f
// anim_idle_main 頭部アルファの外端（耳・頬毛込み、実測）
internal const val IDLE_HEAD_OUTER = 643f

internal data class EdgePeekGeometry(val visibleWidth: Int, val artworkOffsetX: Float) {
    // v3.9.78 (sub 3328): 見える帯は画面の物理端ではなく安全領域
    // （ナビゲーションバー／ディスプレイカットアウトを除いた範囲）の
    // 端に合わせる。横画面では左右どちらかにインセットが付くことが
    // 多く、物理端基準だと帯の一部がその下に潜って意図以上に切れて
    // 見えた。縦画面でインセットが 0 の場合は従来と同じ位置になる。
    fun bodyX(safeLeft: Int, safeRight: Int, bodyWidth: Int, leftEdge: Boolean): Int =
        if (leftEdge) safeLeft + visibleWidth - bodyWidth else safeRight - visibleWidth
}

// v3.9.89 (sub 3425): maximumWindowMetrics の bounds はカットアウト側で
// 物理画面原点からずれることがあり、windowInsets はその bounds 基準で
// 返る。bounds 原点を足さないと安全領域の左端が 0 になり、横画面の
// インカメラ側で帯がカットアウト／画面端に切れて見えた。
internal data class SafeAreaEdges(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal fun safeAreaEdges(
    screenWidth: Int, screenHeight: Int,
    boundsLeft: Int, boundsTop: Int, boundsRight: Int, boundsBottom: Int,
    insetLeft: Int, insetTop: Int, insetRight: Int, insetBottom: Int,
    margin: Int
): SafeAreaEdges {
    val left = (boundsLeft + insetLeft + margin).coerceIn(0, screenWidth)
    val top = (boundsTop + insetTop + margin).coerceIn(0, screenHeight)
    val right = (boundsRight - insetRight - margin).coerceIn(left, screenWidth)
    val bottom = (boundsBottom - insetBottom - margin).coerceIn(top, screenHeight)
    return SafeAreaEdges(left, top, right, bottom)
}

internal fun edgePeekGeometry(bodyWidth: Int, bodyHeight: Int, leftEdge: Boolean): EdgePeekGeometry {
    val scale = minOf(bodyWidth / ARTWORK_CANVAS_WIDTH, bodyHeight / ARTWORK_CANVAS_HEIGHT)
    val fitX = (bodyWidth - ARTWORK_CANVAS_WIDTH * scale) / 2f
    // 元の向きの素材での見せる範囲（左端では反転して描くので、同じ範囲が内側に来る）
    // 内側端は絵の輪郭より内側に置き、内側の輪郭が帯境界で切れないようにする
    val shownLeft = EDGE_PEEK_SHOWN_LEFT
    val shownRight = EDGE_PEEK_SHOWN_LEFT + EDGE_PEEK_SHOWN_WIDTH
    val visibleWidth = ceil((shownRight - shownLeft) * scale).toInt().coerceAtLeast(1)
    val shownCenter = (shownLeft + shownRight) / 2f
    val drawnCenter = fitX + (if (leftEdge) reflectArtworkX(shownCenter) else shownCenter) * scale
    val stripCenter = if (leftEdge) bodyWidth - visibleWidth / 2f else visibleWidth / 2f
    return EdgePeekGeometry(visibleWidth, stripCenter - drawnCenter)
}

internal const val EDGE_PEEK_FLICK_MIN_DP_PER_SEC = 450f

internal enum class EdgePeekFlickFailure(val label: String) {
    START_NOT_SETTLED("開始時に隅に静止していない"),
    CORNER_CHANGED("開始した隅から離れた"),
    OUTWARD_DISTANCE("外向きの移動が4dp未満"),
    DISPLACEMENT_AXIS("縦に動きすぎた"),
    OUTWARD_SPEED("外向きの速さが450dp/s未満"),
    VELOCITY_AXIS("離すときの縦方向の速さが大きい"),
    TOUCH_DURATION("指を置いた時間が500msを超えた")
}

internal fun shortOutwardPeekFlickFailure(
    startedAtSettledCorner: Boolean,
    nearestCornerUnchanged: Boolean,
    outwardDp: Float,
    verticalDp: Float,
    outwardDpPerSec: Float,
    verticalDpPerSec: Float,
    elapsedMs: Long
): EdgePeekFlickFailure? = when {
    !startedAtSettledCorner -> EdgePeekFlickFailure.START_NOT_SETTLED
    !nearestCornerUnchanged -> EdgePeekFlickFailure.CORNER_CHANGED
    outwardDp < 4f -> EdgePeekFlickFailure.OUTWARD_DISTANCE
    outwardDp < kotlin.math.abs(verticalDp) -> EdgePeekFlickFailure.DISPLACEMENT_AXIS
    outwardDpPerSec < EDGE_PEEK_FLICK_MIN_DP_PER_SEC -> EdgePeekFlickFailure.OUTWARD_SPEED
    outwardDpPerSec < kotlin.math.abs(verticalDpPerSec) -> EdgePeekFlickFailure.VELOCITY_AXIS
    elapsedMs > 500L -> EdgePeekFlickFailure.TOUCH_DURATION
    else -> null
}

internal data class ReleaseAxis(val origin: Int, val size: Int, val canvas: Float)

internal fun releaseAxis(
    frameOrigin: Int,
    fitOffset: Float,
    artworkOffset: Float,
    scale: Float,
    virtualStart: Float,
    virtualEnd: Float,
    margin: Int,
    displayStart: Int,
    displayEnd: Int
): ReleaseAxis {
    val size = ceil((virtualEnd - virtualStart) * scale + 2 * margin).toInt()
        .coerceIn(1, (displayEnd - displayStart).coerceAtLeast(1))
    val origin = (frameOrigin + fitOffset + artworkOffset + virtualStart * scale - margin)
        .roundToInt().coerceIn(displayStart, maxOf(displayStart, displayEnd - size))
    return ReleaseAxis(origin, size, (frameOrigin - origin) + fitOffset)
}
