package mascot.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * sub 5392「うたた寝マスコット」の境界テスト。
 * - 通知なし約2時間で徐々に暗転する
 * - 通知到着（経過時間 0）で即座に通常の明るさへ戻る
 * - 変えるのは alpha の倍率だけで、色相・色の意味には触れない
 *   （ロジックが色を受け取らないこと自体がその保証）
 * - 暗転するのは青（ブラウザ）と緑（作業中）だけ。承認待ち（赤）・
 *   対応待ち（黄）・未読（紫）等の exempt 種別は暗転しない（#2888）
 */
class UtataneGlowLogicTest {
    private val minute = 60_000L

    @Test
    fun `notification just arrived is full brightness`() {
        assertEquals(1f, UtataneGlowLogic.dimFactor(0L, exempt = false), 0f)
        assertEquals(255, UtataneGlowLogic.dimAlpha(255, 0L, exempt = false))
        assertEquals(100, UtataneGlowLogic.dimAlpha(100, 0L, exempt = false))
    }

    @Test
    fun `no dimming until ninety minutes without notification`() {
        assertEquals(
            1f,
            UtataneGlowLogic.dimFactor(89 * minute, exempt = false), 0f
        )
        assertEquals(
            1f,
            UtataneGlowLogic.dimFactor(
                UtataneGlowLogic.DIM_START_MS, exempt = false
            ), 0f
        )
    }

    @Test
    fun `around two hours it is about half dimmed`() {
        val factor = UtataneGlowLogic.dimFactor(120 * minute, exempt = false)
        // 90分→150分のちょうど中間。smoothstep の中点は 0.5 なので
        // 倍率は 1.0 と 0.35 の中間（0.675）になる。
        assertEquals(0.675f, factor, 0.001f)
        assertTrue(factor < 1f)
        assertTrue(factor > UtataneGlowLogic.MIN_FACTOR)
    }

    @Test
    fun `dimming is gradual and monotonic`() {
        var previous = 1f
        var elapsed = UtataneGlowLogic.DIM_START_MS
        while (elapsed <= UtataneGlowLogic.DIM_FULL_MS) {
            val factor = UtataneGlowLogic.dimFactor(elapsed, exempt = false)
            assertTrue("factor must not increase", factor <= previous)
            assertTrue(factor >= UtataneGlowLogic.MIN_FACTOR)
            previous = factor
            elapsed += 5 * minute
        }
    }

    @Test
    fun `fully dimmed floor is kept and never goes dark`() {
        assertEquals(
            UtataneGlowLogic.MIN_FACTOR,
            UtataneGlowLogic.dimFactor(
                UtataneGlowLogic.DIM_FULL_MS, exempt = false
            ), 0f
        )
        // 何時間来なくても下げ止まりのまま（完全には消えない）。
        assertEquals(
            UtataneGlowLogic.MIN_FACTOR,
            UtataneGlowLogic.dimFactor(24 * 60 * minute, exempt = false), 0f
        )
        val alpha = UtataneGlowLogic.dimAlpha(
            255, UtataneGlowLogic.DIM_FULL_MS, exempt = false
        )
        assertTrue(alpha > 0)
        assertTrue(alpha < 255)
    }

    @Test
    fun `exempt kinds never dim`() {
        // 承認待ち（赤）は確認されるまで光り続ける既存仕様を守る。
        assertEquals(
            1f,
            UtataneGlowLogic.dimFactor(24 * 60 * minute, exempt = true), 0f
        )
        assertEquals(
            255,
            UtataneGlowLogic.dimAlpha(255, 24 * 60 * minute, exempt = true)
        )
    }

    @Test
    fun `wake up is immediate when notification arrives`() {
        val dimmed = UtataneGlowLogic.dimAlpha(
            255, UtataneGlowLogic.DIM_FULL_MS, exempt = false
        )
        assertTrue(dimmed < 255)
        // 通知到着で経過時間が 0 に戻れば、次の描画から通常輝度。
        assertEquals(255, UtataneGlowLogic.dimAlpha(255, 0L, exempt = false))
    }

    @Test
    fun `off stays off and clock skew stays bright`() {
        assertEquals(
            0,
            UtataneGlowLogic.dimAlpha(
                0, UtataneGlowLogic.DIM_FULL_MS, exempt = false
            )
        )
        assertEquals(1f, UtataneGlowLogic.dimFactor(-1L, exempt = false), 0f)
        assertEquals(
            255, UtataneGlowLogic.dimAlpha(255, -60 * minute, exempt = false)
        )
    }

    @Test
    fun `alpha is only scaled down within range`() {
        for (alpha in listOf(1, 100, 160, 205, 255)) {
            val dimmed = UtataneGlowLogic.dimAlpha(
                alpha, 120 * minute, exempt = false
            )
            assertTrue(dimmed in 0..alpha)
        }
        // 範囲外の入力は丸めてから扱う。
        assertEquals(255, UtataneGlowLogic.dimAlpha(300, 0L, exempt = false))
        assertEquals(0, UtataneGlowLogic.dimAlpha(-5, 0L, exempt = false))
    }

    @Test
    fun `waiting yellow and unread purple never dim`() {
        // #2888 必須修正: 黄（対応待ち）と紫（未読）は exempt。
        for (kind in listOf(
            UtataneGlowLogic.EFFECT_WAITING,
            UtataneGlowLogic.EFFECT_UNREAD
        )) {
            assertTrue(UtataneGlowLogic.isExempt(kind))
            assertEquals(
                1f,
                UtataneGlowLogic.dimFactor(
                    24 * 60 * minute,
                    exempt = UtataneGlowLogic.isExempt(kind)
                ), 0f
            )
            assertEquals(
                255,
                UtataneGlowLogic.dimAlpha(
                    255, 24 * 60 * minute,
                    exempt = UtataneGlowLogic.isExempt(kind)
                )
            )
        }
    }

    @Test
    fun `only browser blue and working green dim`() {
        // 赤（承認待ち）と水色（ブラウザ完了）も従来どおり exempt。
        assertTrue(UtataneGlowLogic.isExempt(UtataneGlowLogic.EFFECT_APPROVAL))
        assertTrue(
            UtataneGlowLogic.isExempt(
                UtataneGlowLogic.EFFECT_BROWSER_COMPLETED
            )
        )
        for (kind in listOf(
            UtataneGlowLogic.EFFECT_BROWSER,
            UtataneGlowLogic.EFFECT_WORKING
        )) {
            assertFalse(UtataneGlowLogic.isExempt(kind))
            assertEquals(
                UtataneGlowLogic.MIN_FACTOR,
                UtataneGlowLogic.dimFactor(
                    UtataneGlowLogic.DIM_FULL_MS,
                    exempt = UtataneGlowLogic.isExempt(kind)
                ), 0f
            )
        }
    }
}
