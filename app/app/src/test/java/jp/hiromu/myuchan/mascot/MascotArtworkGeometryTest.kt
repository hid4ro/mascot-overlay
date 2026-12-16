package jp.hiromu.myuchan.mascot

import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class MascotArtworkGeometryTest {
    @Test fun edgePeekKeepsInnerContourAndHidesOuterFaceAtBothEdges() {
        val screenWidth = 1080
        val faceArt = IDLE_FACE_RIGHT - IDLE_FACE_LEFT
        for (density in listOf(1f, 2.222f, 2.625f, 3f)) {
            for (sizeDp in listOf(64, 96, 103, 128, 180)) {
                val width = (sizeDp * density).roundToInt()
                val height = (width * ARTWORK_CANVAS_HEIGHT / ARTWORK_CANVAS_WIDTH).toInt()
                val scale = minOf(width / ARTWORK_CANVAS_WIDTH, height / ARTWORK_CANVAS_HEIGHT)
                val fitX = (width - ARTWORK_CANVAS_WIDTH * scale) / 2f
                for (left in listOf(true, false)) {
                    val peek = edgePeekGeometry(width, height, left)
                    // v3.9.107 (sub 3496): 帯は本体幅比45.5%（41%と50%の中間）。
                    // 本人希望「ちょっと隠しすぎ、今と前の真ん中くらい」への調整。
                    assertTrue(peek.visibleWidth > width * 0.45f)
                    assertTrue(peek.visibleWidth < width * 0.46f)
                    val x = peek.bodyX(0, screenWidth, width, left) + peek.artworkOffsetX + fitX
                    fun drawn(artX: Float) = x + (if (left) reflectArtworkX(artX) else artX) * scale
                    val stripLeft = if (left) 0f else (screenWidth - peek.visibleWidth).toFloat()
                    val stripRight = if (left) peek.visibleWidth.toFloat() else screenWidth.toFloat()
                    val innerFaceEdge = drawn(IDLE_FACE_LEFT)
                    // 顔の内側の端は帯の中に入る（顔の中央は画面外で隠れる）
                    assertTrue(innerFaceEdge > stripLeft && innerFaceEdge < stripRight)
                    // v3.9.103 (sub 3483): 内側の輪郭（アルファ左端130）は
                    // 余白を持って帯内に入り、内側境界で切れないこと。
                    // 顔100%地点と耳・頬毛の外端(643)は画面外で、
                    // 顔の外側は画面端で見切れて隠れること。
                    val innerContour = drawn(IDLE_ALPHA_LEFT)
                    assertTrue(innerContour > stripLeft && innerContour < stripRight)
                    val innerMarginPx = if (left) stripRight - innerContour else innerContour - stripLeft
                    assertTrue(innerMarginPx > width * 0.02f)
                    // v3.9.106: 耳が張り出す素材のアルファ左端（約1）も
                    // 余白を持って帯内に入り、耳の内側が切れないこと
                    val earContour = drawn(MOTION_ALPHA_LEFT)
                    assertTrue(earContour > stripLeft && earContour < stripRight)
                    val earMarginPx = if (left) stripRight - earContour else earContour - stripLeft
                    assertTrue(earMarginPx > width * 0.02f)
                    val face100 = drawn(IDLE_FACE_RIGHT)
                    assertTrue(if (left) face100 < stripLeft else face100 > stripRight)
                    val headOuter = drawn(IDLE_HEAD_OUTER)
                    assertTrue(if (left) headOuter < stripLeft else headOuter > stripRight)
                                    }
            }
        }
    }

    @Test fun edgePeekStripStaysInsideSafeAreaInLandscape() {
        // v3.9.78 (sub 3328): 横画面ではナビバー／カットアウトで左右
        // どちらかにインセットが付く。見える帯は安全領域の端に合い、
        // インセットの下へ潜らないこと（縦画面と同じ割合で覗く）。
        val width = 252
        val height = 251
        val safeLeft = 96
        val safeRight = 2048 - 96
        for (left in listOf(true, false)) {
            val peek = edgePeekGeometry(width, height, left)
            val bodyX = peek.bodyX(safeLeft, safeRight, width, left)
            val stripLeft = if (left) bodyX + width - peek.visibleWidth else bodyX
            val stripRight = stripLeft + peek.visibleWidth
            assertEquals(if (left) safeLeft else safeRight - peek.visibleWidth, stripLeft)
            assertTrue(stripLeft >= safeLeft && stripRight <= safeRight)
        }
        // インセット 0（縦画面の典型）では従来どおり物理端に合う
        val peek = edgePeekGeometry(width, height, true)
        assertEquals(peek.visibleWidth - width, peek.bodyX(0, 1080, width, true))
    }

    @Test fun safeAreaIncludesBoundsOriginOnCutoutSide() {
        // v3.9.89 (sub 3425): 横画面で bounds 左端がカットアウト分ずれ、
        // インセット左が 0 でも安全領域左端は bounds 原点になること。
        val e = safeAreaEdges(2400, 1080, 96, 0, 2400, 1080, 0, 0, 0, 0, 0)
        assertEquals(96, e.left)
        assertEquals(2400, e.right)
        // 反対向き（右側カットアウト）でも同様
        val r = safeAreaEdges(2400, 1080, 0, 0, 2304, 1080, 0, 0, 0, 0, 0)
        assertEquals(0, r.left)
        assertEquals(2304, r.right)
        // bounds が物理画面全体なら従来どおりインセットだけ効く
        val n = safeAreaEdges(2400, 1080, 0, 0, 2400, 1080, 96, 0, 48, 0, 0)
        assertEquals(96, n.left)
        assertEquals(2352, n.right)
    }

    @Test fun fastFlickCanEndThirtyDpFromTheEdge() {
        val downDistanceDp = 37f
        val upDistanceDp = 30f
        assertNull(shortOutwardPeekFlickFailure(
            true, true, downDistanceDp - upDistanceDp, 1f, 520f, 30f, 220L
        ))
    }

    @Test fun shortPeekRejectsTapSlowDragDiagonalAndInwardMotion() {
        assertEquals(EdgePeekFlickFailure.OUTWARD_DISTANCE,
            shortOutwardPeekFlickFailure(true, true, 0f, 0f, 0f, 0f, 40L))
        assertEquals(EdgePeekFlickFailure.OUTWARD_SPEED,
            shortOutwardPeekFlickFailure(true, true, 23f, 3f, 410f, 0f, 140L))
        assertEquals(EdgePeekFlickFailure.DISPLACEMENT_AXIS,
            shortOutwardPeekFlickFailure(true, true, 8f, 9f, 600f, 50f, 40L))
        assertEquals(EdgePeekFlickFailure.OUTWARD_DISTANCE,
            shortOutwardPeekFlickFailure(true, true, -8f, 1f, -600f, 0f, 40L))
        assertEquals(EdgePeekFlickFailure.OUTWARD_SPEED,
            shortOutwardPeekFlickFailure(true, true, 8f, 1f, -600f, 0f, 40L))
        assertEquals(EdgePeekFlickFailure.VELOCITY_AXIS,
            shortOutwardPeekFlickFailure(true, true, 8f, 1f, 600f, -650f, 40L))
    }

    @Test fun longSlowDragToEdgeDoesNotHide() {
        assertEquals(EdgePeekFlickFailure.OUTWARD_SPEED,
            shortOutwardPeekFlickFailure(true, true, 70f, 0f, 110f, 0f, 650L))
        assertEquals(EdgePeekFlickFailure.TOUCH_DURATION,
            shortOutwardPeekFlickFailure(true, true, 70f, 0f, 500f, 0f, 501L))
    }

    @Test fun shortPeekRequiresASettledStartAndTheSameNearestCorner() {
        assertEquals(EdgePeekFlickFailure.START_NOT_SETTLED,
            shortOutwardPeekFlickFailure(false, false, 0f, 0f, 0f, 0f, 0L))
        assertEquals(EdgePeekFlickFailure.CORNER_CHANGED,
            shortOutwardPeekFlickFailure(true, false, 8f, 0f, 500f, 0f, 50L))
        assertNull(shortOutwardPeekFlickFailure(true, true, 4f, -2f, 450f, -225f, 400L))
        // v3.9.72: 斜め45度までの払い（豆粒で親指が弧を描く）も隠す
        assertNull(shortOutwardPeekFlickFailure(true, true, 20f, 18f, 700f, -650f, 480L))
    }

    @Test fun expandedCanvasKeepsNormalArtworkAtBothBottomCorners() {
        val scale = 0.37f
        val fitX = 0.38f
        val fitY = 0.16f
        val bottom = 1813
        for (frameLeft in listOf(12, 780)) {
            for (mirrored in listOf(false, true)) {
                val left = if (mirrored) reflectArtworkX(820.3f) else -2.5f
                val right = if (mirrored) reflectArtworkX(-2.5f) else 820.3f
                val dx = if (frameLeft == 12) -16.3f else 16.3f
                val horizontal = releaseAxis(frameLeft, fitX, dx, scale, left, right, 20, 0, 1080)
                val vertical = releaseAxis(1520, fitY, 28.7f, scale, -397.7f, 785f, 20, 0, bottom)
                assertTrue(horizontal.origin >= 0 && horizontal.origin + horizontal.size <= 1080)
                assertEquals(bottom, vertical.origin + vertical.size)

                // The outgoing normal artwork and its auxiliary bounds map identically.
                for (x in listOf(240f, 400f, 620f)) {
                    val drawnX = if (mirrored) reflectArtworkX(x) else x
                    assertEquals(
                        frameLeft + fitX + dx + drawnX * scale,
                        horizontal.origin + horizontal.canvas + dx + drawnX * scale,
                        0.001f
                    )
                }
                assertEquals(
                    1520 + fitY + 28.7f + 699f * scale,
                    vertical.origin + vertical.canvas + 28.7f + 699f * scale,
                    0.001f
                )
            }
        }
    }
}
