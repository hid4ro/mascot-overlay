package jp.hiromu.myuchan.mascot

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 吹き出しの輪郭（角丸四角＋尾）を一筆のパスで描く Drawable
 * （v3.9.19、subtask 928）。
 *
 * 旧実装は、45°回した四角（ダイヤ）をカードの背後に半分だけ出す
 * 方式で、(1) カードの枠線が尾の付け根を横切る線と、ダイヤ自身の
 * 枠線が両方見えて「三角を貼っただけ」の継ぎ目になっていた、
 * (2) ダイヤの対角（14dp×√2≒19.8dp）が窓の拡張量（7dp）を超え、
 * 先端が約2.9dp 窓端で切れて幅約5.8dp の平らな先端になっていた。
 * 本 Drawable は吹き出し窓（frame）の背景として、カード領域の
 * 角丸四角と尾を合体させた1本の閉パスで描き、塗りと枠線をそのパス
 * に対して1回ずつ掛けるため、継ぎ目の線は構造的に出ない。尾は
 * 先端まで尖る（形は subtask 1907 で勾玉型へ変更。下記の履歴を参照）。
 *
 * 座標は窓ローカル（Drawable の bounds がそのまま窓全体）。
 * 尾の向きと中心Xは配置計算（MascotService.positionBubbleTail）
 * が表示のたびに設定する。カード領域は、尾のある側に帯
 * （tailBandPx＝尾の突出量）を見込んで bounds から差し引いた
 * 矩形で、実コンテンツ（カード）の配置と一致させる。
 *
 * v3.9.20 レビュー修正（subtask 977、P2-1）：尾の先端X
 * （tailTipXPx）を付け根中心（tailCenterXPx）から分離した。
 * 付け根は角丸の直線部分に収まる範囲へクランプされるため、
 * 最小サイズ＋画面端の組合せでは付け根中心がアンカーへ届かず、
 * 従来は先端も一緒にずれていた（先生の再計算例では 9.5dp）。
 * 先端は窓の範囲内で独立に置けるようにし、付け根が届かない
 * 場合は尾が斜めになって先端だけがアンカーに合う形にした。
 *
 * subtask 1907（2026-11-29、三者面談の統合仕様）：尾の形を
 * まっすぐな三角から「勾玉のしっぽ」型へ作り替えた。本人の
 * 実機指摘「尾がキャラのほうを向いていない。先のほうが
 * くいっと曲がるイメージ」への対応で、見た目の設計は
 * くろにゃん案が基軸（tail_integration_20261129.md）。
 * 根元は辺から垂直に生やし、先端だけがキャラ側へ曲がる。
 * 尾のパスは quadTo 2本で両輪郭を作る形（付け根の法線上の
 * 0.55L の点を支点に、先端側で曲げる）で、カードの角丸四角
 * とは Path.Op.UNION で合体させてから塗りと枠線を1回ずつ
 * 掛ける（別々に塗ると半透明時に継ぎ目が出るため）。
 * 先端の位置（tailTipXPx／tailTipYPx）は配置計算
 * （MascotService.positionBubbleTail）が狙い点と曲げ角から
 * 算出して渡す。本 Drawable は受け取った付け根中心と先端を
 * 結ぶ勾玉の輪郭を作るだけにし、寸法と角度の決定は持たない。
 */
class BubbleOutlineDrawable(
    private val fillColor: Int,
    private val strokeColor: Int,
    private val strokeWidthPx: Float,
    private val cornerRadiusPx: Float,
    initialTailBandPx: Float,
    private val tailBaseHalfPx: Float
) : Drawable() {

    /** 尾の帯幅px。subtask 1909 からは配置ごとに変わる
     *  （尾の長さは実際の隙間から決まるため、配置計算
     *  （MascotService.positionBubbleTail）が表示のたびに
     *  採用した長さへ更新する）。初期値は標準の長さ。 */
    var tailBandPx: Float = initialTailBandPx
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    /** 尾の出る辺。BOTTOM＝吹き出しが本体の上（尾は▼）、
     *  TOP＝吹き出しが本体の下（尾は▲）、NONE＝尾なし（角丸四角のみ）。 */
    enum class TailSide { NONE, BOTTOM, TOP }

    var tailSide: TailSide = TailSide.NONE
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    /** 尾の付け根中心X（窓ローカル座標px）。描画時に角丸の
     *  直線部分へ収まる範囲へクランプされる。 */
    var tailCenterXPx: Float = 0f
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    /** 尾の先端X（窓ローカル座標px、subtask 977）。null のときは
     *  付け根中心と同じ位置（左右対称の尾）。付け根中心と違い
     *  角丸の制約を受けず、窓の描画範囲内でのみクランプされる
     *  ため、付け根がアンカーへ届かない配置でも先端だけを
     *  アンカーへ合わせられる。
     *  subtask 1907 からは、配置計算が算出した勾玉の先端その
     *  もののXが渡される（アンカーそのものではなく、先端は
     *  狙い点の手前で止まる）。 */
    var tailTipXPx: Float? = null
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    /** 尾の先端Y（窓ローカル座標px、subtask 1907）。null の
     *  ときは帯の端（窓端）まで伸ばす。勾玉型では先端の深さが
     *  曲げ角で変わる（先端は根元から長さ L を曲げ角の方向へ
     *  進んだ点）ため、Yも配置計算から渡す。 */
    var tailTipYPx: Float? = null
        set(value) {
            if (field != value) {
                field = value
                invalidateSelf()
            }
        }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = strokeColor
        strokeWidth = strokeWidthPx
        // 尾の先端を尖らせる（90°の頂点のマイター比は約1.41で
        // 既定の上限4に収まる）
        strokeJoin = Paint.Join.MITER
    }
    private val path = Path()
    private val cardPath = Path()
    private val tailPath = Path()
    private val cardRect = RectF()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        buildPath(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)
    }

    private fun buildPath(l: Float, t: Float, r: Float, b: Float) {
        // 枠線はパスの中央に乗るため、半分だけ内側へ寄せて枠線の
        // 全幅が窓内に収まるようにする（先端のマイターの突き出しは
        // 最大で約0.2dp、サブピクセル級のため許容する）
        val inset = strokeWidthPx / 2f
        val left = l + inset
        val right = r - inset
        val topEdge = t + inset
        val bottomEdge = b - inset
        val band = if (tailSide == TailSide.NONE) 0f else tailBandPx
        val cardTop = if (tailSide == TailSide.TOP) topEdge + band else topEdge
        val cardBottom = if (tailSide == TailSide.BOTTOM) bottomEdge - band else bottomEdge
        val rad = cornerRadiusPx
            .coerceAtMost(minOf(right - left, cardBottom - cardTop) / 2f)
            .coerceAtLeast(0f)
        // 尾の付け根が角丸の直線部分に収まる範囲へ寄せる（窓が
        // 極端に狭く範囲が作れない場合は中央に置く）
        val lo = left + rad + tailBaseHalfPx
        val hi = right - rad - tailBaseHalfPx
        val cx = if (lo <= hi) tailCenterXPx.coerceIn(lo, hi) else (left + right) / 2f
        // 先端は付け根中心から独立（subtask 977）。窓の描画範囲
        // 内でのみ寄せるため、付け根がアンカーへ届かない場合も
        // 先端はアンカーに合う（尾は斜めになる）
        val tipX = (tailTipXPx ?: cx).coerceIn(left, right)
        // subtask 1907: 先端Yは配置計算が曲げ角から算出して渡す。
        // 帯の範囲内でのみ寄せる（null のときは帯の端＝窓端）
        val tipY = when (tailSide) {
            TailSide.BOTTOM -> (tailTipYPx ?: bottomEdge).coerceIn(cardBottom, bottomEdge)
            TailSide.TOP -> (tailTipYPx ?: topEdge).coerceIn(topEdge, cardTop)
            TailSide.NONE -> cardBottom
        }

        // カード本体（角丸四角）。尾は別パスで作って UNION する
        // （subtask 1907。旧来の一筆書きの輪郭から、カード＋尾の
        // 合体へ変更。塗りと枠線は合体後のパスへ1回ずつ掛ける
        // ため、継ぎ目が出ない点は従来どおり）
        cardPath.reset()
        cardRect.set(left, cardTop, right, cardBottom)
        cardPath.addRoundRect(cardRect, rad, rad, Path.Direction.CW)
        if (tailSide == TailSide.NONE) {
            path.reset()
            path.addPath(cardPath)
            return
        }
        buildTailPath(cx, if (tailSide == TailSide.BOTTOM) cardBottom else cardTop,
            tipX, tipY)
        path.reset()
        path.addPath(cardPath)
        path.op(tailPath, Path.Op.UNION)
    }

    /**
     * 勾玉型の尾のパスを作る（subtask 1907、くろにゃんの
     * tailPath が土台）。付け根中心 (bx, by) はカードの辺の上、
     * 先端は (tipX, tipY)。辺の外向き法線 n に対して、付け根
     * から法線上の 0.55L（L＝付け根から先端までの距離）の点 k
     * を支点に、両輪郭を quadTo で結ぶ。輪郭は付け根側では
     * 幅 w のままふっくらと進み、先端側で k の寄せ量（w×0.18）
     * だけ絞れて、先端だけが「くいっ」と曲がって見える。
     * 付け根の両端は継ぎ目防止に本体側へ w×0.1 だけ食い込ま
     * せ、UNION で確実に一体化させる。
     */
    private fun buildTailPath(bx: Float, by: Float, tipX: Float, tipY: Float) {
        // 辺の外向き法線 n（BOTTOM は下向き、TOP は上向き）と、
        // 辺に沿う方向 e
        val nx = 0f
        val ny = if (tailSide == TailSide.BOTTOM) 1f else -1f
        val ex = ny
        val ey = -nx
        val len = kotlin.math.hypot(tipX - bx, tipY - by)
        val kx = bx + nx * len * 0.55f
        val ky = by + ny * len * 0.55f
        val w = tailBaseHalfPx * 2f
        val h = tailBaseHalfPx
        val inset = w * 0.1f
        val c = w * 0.18f
        tailPath.reset()
        tailPath.moveTo(bx - ex * h - nx * inset, by - ey * h - ny * inset)
        tailPath.lineTo(bx - ex * h, by - ey * h)
        tailPath.quadTo(kx - ex * c, ky - ey * c, tipX, tipY)
        tailPath.quadTo(kx + ex * c, ky + ey * c, bx + ex * h, by + ey * h)
        tailPath.lineTo(bx + ex * h - nx * inset, by + ey * h - ny * inset)
        tailPath.close()
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
