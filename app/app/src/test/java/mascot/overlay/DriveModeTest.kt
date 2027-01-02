package mascot.overlay

import org.junit.Assert.*
import org.junit.Test

class DriveModeTest {
    private val now = 1_800_000_000_000L

    private fun clip(
        category: String? = "chat",
        expiresAtMs: Long = now + 10 * 60_000L,
        outingId: String? = "outing-1",
        durationMs: Long = 10_000L
    ) = VoiceClip(
        id = "drive-1",
        label = "drive",
        durationMs = durationMs,
        bytes = 10,
        kind = DriveModeLogic.KIND_DRIVE_TALK,
        createdAtMs = now,
        driveCategory = category,
        driveOutingId = outingId,
        expiresAtMs = expiresAtMs
    )

    private fun input(
        clip: VoiceClip = clip(),
        hourJst: Int = 12,
        active: Boolean = true,
        preset: DriveModeLogic.Preset = DriveModeLogic.Preset.NORMAL,
        more: Boolean = false,
        earphones: Boolean = true,
        lastNavMs: Long = 0L,
        lastEndedMs: Long = 0L,
        history: List<Pair<Long, Int>> = emptyList(),
        speedKmh: Double? = null,
        quietUntilMs: Long = 0L
    ) = DriveModeLogic.GateInput(
        clip = clip,
        nowMs = now,
        hourJst = hourJst,
        outingActive = active,
        outingId = "outing-1",
        preset = preset,
        more = more,
        hasEarphones = earphones,
        lastNavUpdateMs = lastNavMs,
        lastDriveEndedMs = lastEndedMs,
        recentSpeech = history,
        speedKmh = speedKmh,
        quietUntilMs = quietUntilMs
    )

    @Test fun presetLimitsMatchDesign() {
        assertEquals(
            DriveModeLogic.Limits(600_000L, 30),
            DriveModeLogic.limits(DriveModeLogic.Preset.QUIET, false)
        )
        assertEquals(
            DriveModeLogic.Limits(300_000L, 60),
            DriveModeLogic.limits(DriveModeLogic.Preset.NORMAL, false)
        )
        assertEquals(
            DriveModeLogic.Limits(150_000L, 90),
            DriveModeLogic.limits(DriveModeLogic.Preset.TALKATIVE, false)
        )
        assertEquals(
            DriveModeLogic.Limits(10_000L, 480),
            DriveModeLogic.limits(DriveModeLogic.Preset.TALKATIVE, true)
        )
        // 「もっと」はおしゃべり以外では効かない。
        assertEquals(
            DriveModeLogic.Limits(300_000L, 60),
            DriveModeLogic.limits(DriveModeLogic.Preset.NORMAL, true)
        )
    }

    @Test fun driveClipIsNotNormalClip() {
        assertTrue(VoiceAutoplayLogic.isDriveClip(clip()))
        assertFalse(VoiceAutoplayLogic.isNormalClip(clip()))
        assertTrue(
            VoiceAutoplayLogic.pendingNormalClips(
                listOf(clip()), emptySet()
            ).isEmpty()
        )
    }

    @Test fun expiredInactiveAndOtherOutingAreDiscarded() {
        assertEquals(
            DriveModeLogic.Gate.DISCARD_EXPIRED,
            DriveModeLogic.gate(input(clip(expiresAtMs = now)))
        )
        assertEquals(
            DriveModeLogic.Gate.DISCARD_EXPIRED,
            DriveModeLogic.gate(input(clip(expiresAtMs = 0L)))
        )
        assertEquals(
            DriveModeLogic.Gate.DISCARD_INACTIVE,
            DriveModeLogic.gate(input(active = false))
        )
        assertEquals(
            DriveModeLogic.Gate.DISCARD_OTHER_OUTING,
            DriveModeLogic.gate(input(clip(outingId = "outing-old")))
        )
    }

    @Test fun intervalAndTotalCapHold() {
        assertEquals(
            DriveModeLogic.Gate.HOLD_INTERVAL,
            DriveModeLogic.gate(input(lastEndedMs = now - 60_000L))
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(input(lastEndedMs = now - 300_000L))
        )
        // ふつう: 直近10分で55秒使っていたら10秒の話は上限超え。
        assertEquals(
            DriveModeLogic.Gate.HOLD_TOTAL_CAP,
            DriveModeLogic.gate(
                input(history = listOf(now - 60_000L to 55))
            )
        )
        // 10分窓の外の履歴は数えない。
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(history = listOf(now - 11 * 60_000L to 55))
            )
        )
    }

    @Test fun nightNavEarphonesAndHighSpeedHold() {
        // 深夜ゲート撤廃: 23時・5時でも通常どおり許可。
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(input(hourJst = 23))
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(input(hourJst = 5))
        )
        assertEquals(
            DriveModeLogic.Gate.HOLD_NAV,
            DriveModeLogic.gate(input(lastNavMs = now - 1_000L))
        )
        // フレーズ間の合間 (2秒) ではまだ始めない (sub 5556)。
        assertEquals(
            DriveModeLogic.Gate.HOLD_NAV,
            DriveModeLogic.gate(input(lastNavMs = now - 2_000L))
        )
        // 案内音声が止まって4秒過ぎたら再開 (sub 5556)。
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(input(lastNavMs = now - 4_000L))
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(input(lastNavMs = now - 9_000L))
        )
        assertEquals(
            DriveModeLogic.Gate.HOLD_NO_EARPHONES,
            DriveModeLogic.gate(input(earphones = false))
        )
        assertEquals(
            DriveModeLogic.Gate.HOLD_HIGH_SPEED_LONG,
            DriveModeLogic.gate(
                input(
                    clip(durationMs = 20_000L),
                    speedKmh = 100.0
                )
            )
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    clip(durationMs = 10_000L),
                    speedKmh = 100.0
                )
            )
        )
    }

    @Test fun sampleBypassesIntervalTotalAndNightButNotNav() {
        val sample = clip(category = "sample")
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    sample,
                    hourJst = 23,
                    lastEndedMs = now - 1_000L,
                    history = listOf(now - 1_000L to 120),
                    quietUntilMs = now + 60_000L
                )
            )
        )
        assertEquals(
            DriveModeLogic.Gate.HOLD_NAV,
            DriveModeLogic.gate(
                input(sample, lastNavMs = now - 1_000L)
            )
        )
    }

    @Test fun quietUntilHoldsNormalDriveTalk() {
        assertEquals(
            DriveModeLogic.Gate.HOLD_INTERVAL,
            DriveModeLogic.gate(input(quietUntilMs = now + 60_000L))
        )
    }

    @Test fun outingEndsOnLongDisconnectOrCap() {
        assertFalse(
            DriveModeLogic.shouldEndOuting(
                true, now - 60_000L, false, now - 29 * 60_000L, now
            )
        )
        assertTrue(
            DriveModeLogic.shouldEndOuting(
                true, now - 60_000L, false, now - 30 * 60_000L, now
            )
        )
        assertFalse(
            DriveModeLogic.shouldEndOuting(
                true, now - 60_000L, null, now - 60 * 60_000L, now
            )
        )
        assertTrue(
            DriveModeLogic.shouldEndOuting(
                true,
                now - DriveModeLogic.OUTING_MAX_MS,
                true,
                0L,
                now
            )
        )
        assertFalse(
            DriveModeLogic.shouldEndOuting(
                false, now - DriveModeLogic.OUTING_MAX_MS, false, 1L, now
            )
        )
    }

    @Test fun autoStartOnlyOnIntercomAndNotAfterManualOff() {
        assertTrue(
            DriveModeLogic.shouldAutoStart(true, true, false, false)
        )
        assertFalse(
            DriveModeLogic.shouldAutoStart(true, false, false, false)
        )
        assertFalse(
            DriveModeLogic.shouldAutoStart(true, null, false, false)
        )
        assertFalse(
            DriveModeLogic.shouldAutoStart(true, true, true, false)
        )
        assertFalse(
            DriveModeLogic.shouldAutoStart(false, true, false, false)
        )
        assertFalse(
            DriveModeLogic.shouldAutoStart(true, true, false, true)
        )
    }

    @Test fun confirmBySpeedHoldOrDistance() {
        val (c1, since) = DriveModeLogic.advanceConfirm(
            0L, 25.0, 0.0, now
        )
        assertFalse(c1)
        assertEquals(now, since)
        val (c2, _) = DriveModeLogic.advanceConfirm(
            since, 25.0, 0.0, now + 20_000L
        )
        assertTrue(c2)
        // 速度が落ちたら数え直し。
        val (c3, since3) = DriveModeLogic.advanceConfirm(
            since, 5.0, 0.0, now + 10_000L
        )
        assertFalse(c3)
        assertEquals(0L, since3)
        // 300m移動でも確定。
        assertTrue(
            DriveModeLogic.advanceConfirm(0L, null, 300.0, now).first
        )
        // 位置が無ければ確定しない。
        assertFalse(
            DriveModeLogic.advanceConfirm(0L, null, null, now).first
        )
    }

    @Test fun speechHistoryRoundTripAndWindow() {
        val history = DriveModeLogic.appendSpeechHistory(
            listOf(now - 11 * 60_000L to 30, now - 60_000L to 20),
            now,
            10_500L
        )
        assertEquals(
            listOf(now - 60_000L to 20, now to 11),
            history
        )
        assertEquals(
            history,
            DriveModeLogic.decodeSpeechHistory(
                DriveModeLogic.encodeSpeechHistory(history)
            )
        )
        assertTrue(DriveModeLogic.decodeSpeechHistory("junk").isEmpty())
        assertTrue(DriveModeLogic.decodeSpeechHistory(null).isEmpty())
    }

    @Test fun startClipIsSelectedBeforeOtherDriveTalk() {
        val chat = clip(category = "chat").copy(id = "drive-chat")
        val start = clip(category = "sample").copy(id = "drive-start")
        assertTrue(DriveModeLogic.isStartClip(start))
        assertFalse(DriveModeLogic.isStartClip(chat))
        // キュー順で chat が先でも開始声かけを先に選ぶ。
        assertEquals(
            start,
            DriveModeLogic.selectNextDriveClip(
                listOf(chat, start), emptySet(), emptySet(),
                setOf(chat.id, start.id)
            )
        )
        // gate を通っていない開始声かけは選ばない。
        assertEquals(
            chat,
            DriveModeLogic.selectNextDriveClip(
                listOf(chat, start), emptySet(), emptySet(),
                setOf(chat.id)
            )
        )
        // 再生済み・失敗済みは選ばない。
        assertNull(
            DriveModeLogic.selectNextDriveClip(
                listOf(start), setOf(start.id), emptySet(),
                setOf(start.id)
            )
        )
    }

    @Test fun restSuggestionTiming() {
        assertFalse(
            DriveModeLogic.shouldSuggestRest(now - 60 * 60_000L, 0L, now)
        )
        assertTrue(
            DriveModeLogic.shouldSuggestRest(now - 75 * 60_000L, 0L, now)
        )
        assertFalse(
            DriveModeLogic.shouldSuggestRest(
                now - 200 * 60_000L, now - 30 * 60_000L, now
            )
        )
    }

    @Test fun confirmMethodAndEndReasonMatchAdvanceAndShouldEnd() {
        // 距離が先（advanceConfirm と同じ優先順位）。
        assertEquals(
            DriveModeLogic.CONFIRM_DISTANCE,
            DriveModeLogic.confirmMethod(300.0)
        )
        assertEquals(
            DriveModeLogic.CONFIRM_SPEED,
            DriveModeLogic.confirmMethod(299.0)
        )
        assertEquals(
            DriveModeLogic.CONFIRM_SPEED,
            DriveModeLogic.confirmMethod(null)
        )
        // 上限が先。切断30分で disconnect_timeout、それ以外は null。
        assertEquals(
            DriveModeLogic.END_CAP,
            DriveModeLogic.endReason(
                now - DriveModeLogic.OUTING_MAX_MS, false,
                now - 60 * 60_000L, now
            )
        )
        assertEquals(
            DriveModeLogic.END_DISCONNECT_TIMEOUT,
            DriveModeLogic.endReason(
                now - 60_000L, false, now - 30 * 60_000L, now
            )
        )
        assertNull(
            DriveModeLogic.endReason(
                now - 60_000L, false, now - 29 * 60_000L, now
            )
        )
        assertNull(
            DriveModeLogic.endReason(now - 60_000L, true, 0L, now)
        )
        assertNull(
            DriveModeLogic.endReason(now - 60_000L, null, 1L, now)
        )
    }
}
