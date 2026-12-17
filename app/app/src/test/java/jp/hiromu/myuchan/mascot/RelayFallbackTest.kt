package jp.hiromu.myuchan.mascot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class RelayFallbackTest {
    private fun standbyMachine(): RelayFallbackLogic.StateMachine {
        val sm = RelayFallbackLogic.StateMachine()
        assertFalse(sm.onPrimaryResult(500, 0L))
        assertTrue(sm.onPrimaryResult(500, 50_000L))
        assertEquals(RelayFallbackLogic.Mode.STANDBY, sm.mode)
        return sm
    }

    @Test
    fun `sustained 5xx votes switch to standby`() {
        standbyMachine()
    }

    @Test
    fun `transient two votes do not switch`() {
        // v4.0.5 P2-5: 信号10秒＋声15秒の両方が票になるため、
        // 約10秒の瞬断でも2票が集まっていた。最初の票から45秒
        // 以上失敗が続くまで切り替えない。
        val sm = RelayFallbackLogic.StateMachine()
        assertFalse(sm.onPrimaryResult(500, 0L))
        assertFalse(sm.onPrimaryResult(null, 10_000L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
        // 成功で票は消える。
        assertFalse(sm.onPrimaryResult(200, 20_000L))
        assertFalse(sm.onPrimaryResult(500, 30_000L))
        assertFalse(sm.onPrimaryResult(500, 40_000L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
        // 失敗が続けば45秒を超えた票で切り替わる。
        assertTrue(sm.onPrimaryResult(500, 80_000L))
        assertEquals(RelayFallbackLogic.Mode.STANDBY, sm.mode)
    }

    @Test
    fun `votes closer than 8s do not count`() {
        val sm = RelayFallbackLogic.StateMachine()
        assertFalse(sm.onPrimaryResult(500, 0L))
        // 既存リトライ内側の連続失敗のような近接票は数えない。
        assertFalse(sm.onPrimaryResult(500, 1_000L))
        assertFalse(sm.onPrimaryResult(null, 7_999L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
        // 8秒空けば票にはなるが、45秒の持続条件でまだ切り替わらない。
        assertFalse(sm.onPrimaryResult(null, 8_000L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
        assertTrue(sm.onPrimaryResult(null, 50_000L))
    }

    @Test
    fun `success and 401 reset votes and never switch`() {
        val sm = RelayFallbackLogic.StateMachine()
        assertFalse(sm.onPrimaryResult(500, 0L))
        assertFalse(sm.onPrimaryResult(401, 10_000L))
        assertFalse(sm.onPrimaryResult(500, 20_000L))
        assertFalse(sm.onPrimaryResult(403, 30_000L))
        assertFalse(sm.onPrimaryResult(500, 40_000L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
        assertFalse(sm.onPrimaryResult(200, 50_000L))
        assertFalse(sm.onPrimaryResult(500, 60_000L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
    }

    @Test
    fun `stale vote outside window does not combine`() {
        val sm = RelayFallbackLogic.StateMachine()
        assertFalse(sm.onPrimaryResult(500, 0L))
        assertFalse(
            sm.onPrimaryResult(
                500, RelayFallbackLogic.FAILURE_VOTE_WINDOW_MS + 1L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
    }

    @Test
    fun `two spaced probe successes return and start drain`() {
        val sm = standbyMachine()
        assertFalse(sm.onPrimaryProbe(200, 300_000L))
        // 近すぎる2回目は数えない（振動防止）。
        assertFalse(sm.onPrimaryProbe(200, 301_000L))
        assertEquals(RelayFallbackLogic.Mode.STANDBY, sm.mode)
        assertTrue(sm.onPrimaryProbe(200, 600_000L))
        assertEquals(RelayFallbackLogic.Mode.PRIMARY, sm.mode)
        assertTrue(sm.drainStandby)
        sm.onStandbyDrained()
        assertFalse(sm.drainStandby)
    }

    @Test
    fun `probe failure resets consecutive successes`() {
        val sm = standbyMachine()
        assertFalse(sm.onPrimaryProbe(200, 300_000L))
        assertFalse(sm.onPrimaryProbe(500, 600_000L))
        assertFalse(sm.onPrimaryProbe(200, 900_000L))
        assertEquals(RelayFallbackLogic.Mode.STANDBY, sm.mode)
        assertTrue(sm.onPrimaryProbe(200, 1_200_000L))
    }

    @Test
    fun `beginDrain only on primary`() {
        val sm = RelayFallbackLogic.StateMachine()
        sm.beginDrain()
        assertTrue(sm.drainStandby)
        val standby = standbyMachine()
        standby.beginDrain()
        assertFalse(standby.drainStandby)
    }

    @Test
    fun `base resolution with and without prefix`() {
        assertEquals(
            "https://relay.example/voice/clips",
            RelayFallbackLogic.resolve(
                URL("https://relay.example/state"), "/voice/clips"
            ).toExternalForm()
        )
        assertEquals(
            "https://relay.example/functions/v1/glow-standby/voice/clips",
            RelayFallbackLogic.resolve(
                URL("https://relay.example/functions/v1/glow-standby/state"),
                "/voice/clips"
            ).toExternalForm()
        )
        assertEquals(
            "https://relay.example/state",
            RelayFallbackLogic.resolve(
                URL("https://relay.example"), "/state"
            ).toExternalForm()
        )
    }

    @Test
    fun `retry destination is the other side`() {
        val primary = "https://primary.example/state"
        val standby = "https://standby.example/state"
        assertEquals(
            standby,
            RelayFallbackLogic.retryDestinationUrl(
                primary, standby, primary))
        // 予備切替中に予備が落ちたら主へ再送する（P2-2）。
        assertEquals(
            primary,
            RelayFallbackLogic.retryDestinationUrl(
                primary, standby, standby))
        assertEquals(
            null,
            RelayFallbackLogic.retryDestinationUrl(primary, null, primary))
        assertEquals(
            null,
            RelayFallbackLogic.retryDestinationUrl(
                primary, primary, primary))
    }

    @Test
    fun `active config must match saved settings`() {
        val primary = "https://primary.example/state"
        val standby = "https://standby.example/state"
        assertTrue(RelayFallbackLogic.isActiveConfigCurrent(
            primary, "key", standby, primary, "key"))
        assertTrue(RelayFallbackLogic.isActiveConfigCurrent(
            primary, "key", standby, standby, "key"))
        // 設定を消した・替えた後の古い宛先は使わない（P2-4）。
        assertFalse(RelayFallbackLogic.isActiveConfigCurrent(
            null, null, null, primary, "key"))
        assertFalse(RelayFallbackLogic.isActiveConfigCurrent(
            primary, "new-key", standby, primary, "key"))
        assertFalse(RelayFallbackLogic.isActiveConfigCurrent(
            primary, "key", standby,
            "https://old.example/state", "key"))
    }

    @Test
    fun `pairing inherits standby only for same host`() {
        val standby = "https://standby.example/state"
        assertEquals(
            standby,
            RelayFallbackLogic.inheritStandbyOnPairing(
                "primary.example", standby, "primary.example"))
        // 自前中継へペアリングし直したら旧予備を引き継がない。
        assertEquals(
            null,
            RelayFallbackLogic.inheritStandbyOnPairing(
                "primary.example", standby, "custom.example"))
        assertEquals(
            null,
            RelayFallbackLogic.inheritStandbyOnPairing(
                null, standby, "primary.example"))
    }

    @Test
    fun `normalized is glow only`() {
        // P1-5: インカム記録の設定は既知ペア補完・移行の対象外。
        val intercom = RelayCredentials.Config(
            URL(RelayFallbackLogic.KNOWN_STANDBY_STATE_URL), "key")
        val intercomNormalized =
            intercom.normalized(RelayCredentials.Purpose.INTERCOM)
        assertEquals(
            RelayFallbackLogic.KNOWN_STANDBY_STATE_URL,
            intercomNormalized.url.toExternalForm())
        assertEquals(null, intercomNormalized.standbyUrl)
        // GLOW では手動で予備へ切り替えた状態として移行する。
        val glowNormalized =
            intercom.normalized(RelayCredentials.Purpose.GLOW)
        assertEquals(
            RelayFallbackLogic.KNOWN_PRIMARY_STATE_URL,
            glowNormalized.url.toExternalForm())
        assertEquals(
            RelayFallbackLogic.KNOWN_STANDBY_STATE_URL,
            glowNormalized.standbyUrl?.toExternalForm())
    }

    @Test
    fun `known pair completion respects opt out and same url`() {
        val primary = RelayCredentials.Config(
            URL(RelayFallbackLogic.KNOWN_PRIMARY_STATE_URL), "key")
        assertEquals(
            RelayFallbackLogic.KNOWN_STANDBY_STATE_URL,
            primary.normalized(RelayCredentials.Purpose.GLOW)
                .standbyUrl?.toExternalForm())
        // 予備URL欄を空にして保存した明示オプトアウトでは補完しない。
        val optOut = RelayCredentials.Config(
            URL(RelayFallbackLogic.KNOWN_PRIMARY_STATE_URL), "key",
            standbyOptOut = true)
        assertEquals(
            null,
            optOut.normalized(RelayCredentials.Purpose.GLOW).standbyUrl)
        assertEquals(null, optOut.standbyConfig())
        // 主＝予備の同URLでは予備扱いにしない。
        val same = RelayCredentials.Config(
            URL("https://relay.example/state"), "key",
            URL("https://relay.example/state"), true)
        assertEquals(null, same.standbyConfig())
        // 手動固定では予備を使わない。
        val manual = RelayCredentials.Config(
            URL(RelayFallbackLogic.KNOWN_PRIMARY_STATE_URL), "key",
            URL(RelayFallbackLogic.KNOWN_STANDBY_STATE_URL), false)
        assertEquals(null, manual.standbyConfig())
    }
}
