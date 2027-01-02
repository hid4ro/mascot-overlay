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
        quietUntilMs: Long = 0L,
        intervalOverrideMs: Long = 0L,
        talkEnabled: Boolean = true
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
        quietUntilMs = quietUntilMs,
        intervalOverrideMs = intervalOverrideMs,
        talkEnabled = talkEnabled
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

    @Test fun talkIntervalChoicesAndDefaults() {
        // 従来頻度（散歩2分・日常外出5分・日常在宅10分）は
        // おまかせ表示・生成側既定の参照値。ドライブの12秒は
        // おしゃべり＋もっと のプリセット間隔で、未選択時に
        // 選択済みとして扱ってはいけない (v4.0.66)。
        assertEquals(12, DriveModeLogic.DEFAULT_DRIVE_INTERVAL_SEC)
        assertEquals(120, DriveModeLogic.DEFAULT_WALK_INTERVAL_SEC)
        assertEquals(
            300, DriveModeLogic.DEFAULT_EVERYDAY_OUTING_INTERVAL_SEC)
        assertEquals(
            600, DriveModeLogic.DEFAULT_EVERYDAY_HOME_INTERVAL_SEC)
        // 未選択（null）は上書きなし。選択肢外の保存値も
        // 既定値へ化けず、未選択と同じく上書きなしになる。
        assertNull(
            DriveModeLogic.explicitIntervalSec(
                null, DriveModeLogic.DRIVE_INTERVAL_CHOICES_SEC))
        assertNull(
            DriveModeLogic.explicitIntervalSec(
                999, DriveModeLogic.DRIVE_INTERVAL_CHOICES_SEC))
        // 明示選択した値はそのまま維持される（preview版で
        // 選んだ人の保存値も含む）。
        assertEquals(
            12,
            DriveModeLogic.explicitIntervalSec(
                12, DriveModeLogic.DRIVE_INTERVAL_CHOICES_SEC))
        assertEquals(
            60,
            DriveModeLogic.explicitIntervalSec(
                60, DriveModeLogic.DRIVE_INTERVAL_CHOICES_SEC))
        // 未選択はゲート上書き 0、明示選択だけが上書きになる。
        assertEquals(0L, DriveModeLogic.intervalOverrideMs(null))
        assertEquals(12_000L, DriveModeLogic.intervalOverrideMs(12))
    }

    @Test fun unifiedTalkIntervalChoices() {
        // 統一間隔（2027-01-02）: 全モード共通の1設定。
        assertEquals(
            listOf(12, 30, 60, 120, 300, 600, 1800),
            DriveModeLogic.TALK_INTERVAL_CHOICES_SEC)
        assertEquals(
            DriveModeLogic.TALK_INTERVAL_CHOICES_SEC,
            DriveModeLogic.DRIVE_INTERVAL_CHOICES_SEC)
        assertEquals(
            DriveModeLogic.TALK_INTERVAL_CHOICES_SEC,
            DriveModeLogic.WALK_INTERVAL_CHOICES_SEC)
        assertEquals(
            DriveModeLogic.TALK_INTERVAL_CHOICES_SEC,
            DriveModeLogic.EVERYDAY_OUTING_INTERVAL_CHOICES_SEC)
        assertEquals(
            DriveModeLogic.TALK_INTERVAL_CHOICES_SEC,
            DriveModeLogic.EVERYDAY_HOME_INTERVAL_CHOICES_SEC)
    }

    @Test fun talkOffHoldsDriveClips() {
        // おしゃべり全体オフ（寝る時間用）は開始声かけ含め止める。
        assertEquals(
            DriveModeLogic.Gate.HOLD_TALK_OFF,
            DriveModeLogic.gate(input(talkEnabled = false)))
        assertEquals(
            DriveModeLogic.Gate.HOLD_TALK_OFF,
            DriveModeLogic.gate(
                input(clip(category = "sample"), talkEnabled = false)))
    }

    @Test fun talkLengthChoicesAndUnselected() {
        // 文量は頻度と別設定（2027-01-02）。未選択・不正値は
        // null＝おまかせ（モード既定）で、明示選択だけが勝つ。
        assertEquals(
            listOf("short", "normal", "long", "xlong"),
            DriveModeLogic.TALK_LENGTH_CHOICES.map { it.first })
        assertEquals(
            listOf("drive", "travel", "walk",
                "everyday_outing", "everyday_home"),
            DriveModeLogic.TALK_LENGTH_KINDS)
        assertNull(DriveModeLogic.explicitTalkLength(null))
        assertNull(DriveModeLogic.explicitTalkLength("huge"))
        assertNull(DriveModeLogic.explicitTalkLength(""))
        assertEquals(
            "short", DriveModeLogic.explicitTalkLength("short"))
        assertEquals(
            "xlong", DriveModeLogic.explicitTalkLength("xlong"))
    }

    @Test fun unselectedQuietUsesUnifiedDefault() {
        // 未選択では保存済み静かプリセットを移行・再利用せず、
        // おまかせ既定（10秒）で判定する。
        val override = DriveModeLogic.intervalOverrideMs(
            DriveModeLogic.explicitIntervalSec(
                null, DriveModeLogic.DRIVE_INTERVAL_CHOICES_SEC))
        assertEquals(
            DriveModeLogic.Gate.HOLD_INTERVAL,
            DriveModeLogic.gate(
                input(
                    preset = DriveModeLogic.Preset.QUIET,
                    lastEndedMs = now - 9_000L,
                    intervalOverrideMs = override
                )
            )
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    preset = DriveModeLogic.Preset.QUIET,
                    lastEndedMs = now - 13_000L,
                    intervalOverrideMs = override
                )
            )
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    preset = DriveModeLogic.Preset.QUIET,
                    lastEndedMs = now - 600_000L,
                    intervalOverrideMs = override
                )
            )
        )
    }

    @Test fun unselectedNormalUsesUnifiedDefault() {
        // 未選択＋保存済みふつうでも、おまかせ既定10秒。
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    preset = DriveModeLogic.Preset.NORMAL,
                    lastEndedMs = now - 13_000L,
                    intervalOverrideMs =
                        DriveModeLogic.intervalOverrideMs(null)
                )
            )
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    preset = DriveModeLogic.Preset.NORMAL,
                    lastEndedMs = now - 300_000L,
                    intervalOverrideMs =
                        DriveModeLogic.intervalOverrideMs(null)
                )
            )
        )
        // 未選択＋おしゃべり＋もっと: プリセット10秒。
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    preset = DriveModeLogic.Preset.TALKATIVE,
                    more = true,
                    lastEndedMs = now - 11_000L,
                    intervalOverrideMs =
                        DriveModeLogic.intervalOverrideMs(null)
                )
            )
        )
    }

    @Test fun intervalOverrideBeatsPreset() {
        // 明示選択12秒なら、ふつう（5分）でも静か（10分）でも
        // 13秒後で流れる。
        for (preset in listOf(
            DriveModeLogic.Preset.NORMAL,
            DriveModeLogic.Preset.QUIET
        )) {
            assertEquals(
                DriveModeLogic.Gate.ALLOW,
                DriveModeLogic.gate(
                    input(
                        preset = preset,
                        lastEndedMs = now - 13_000L,
                        intervalOverrideMs =
                            DriveModeLogic.intervalOverrideMs(12)
                    )
                )
            )
            assertEquals(
                DriveModeLogic.Gate.HOLD_INTERVAL,
                DriveModeLogic.gate(
                    input(
                        preset = preset,
                        lastEndedMs = now - 11_000L,
                        intervalOverrideMs =
                            DriveModeLogic.intervalOverrideMs(12)
                    )
                )
            )
        }
    }

    @Test fun explicitIntervalSurvivesPresetChange() {
        // 明示選択後に口数プリセットを変えても、明示値が優先。
        // 明示60秒は静か（10分）でもおしゃべり＋もっと（10秒）
        // でも60秒で判定される。
        for ((preset, more) in listOf(
            DriveModeLogic.Preset.QUIET to false,
            DriveModeLogic.Preset.NORMAL to false,
            DriveModeLogic.Preset.TALKATIVE to true
        )) {
            assertEquals(
                DriveModeLogic.Gate.HOLD_INTERVAL,
                DriveModeLogic.gate(
                    input(
                        preset = preset,
                        more = more,
                        lastEndedMs = now - 59_000L,
                        intervalOverrideMs =
                            DriveModeLogic.intervalOverrideMs(60)
                    )
                )
            )
            assertEquals(
                DriveModeLogic.Gate.ALLOW,
                DriveModeLogic.gate(
                    input(
                        preset = preset,
                        more = more,
                        lastEndedMs = now - 61_000L,
                        intervalOverrideMs =
                            DriveModeLogic.intervalOverrideMs(60)
                    )
                )
            )
        }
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
        // おまかせ既定は10秒間隔・10分480秒上限。保存済み
        // プリセット（既定入力はふつう）では上限を決めない。
        assertEquals(
            DriveModeLogic.Limits(10_000L, 480),
            DriveModeLogic.unifiedLimits(0L))
        assertEquals(
            DriveModeLogic.Limits(300_000L, 60),
            DriveModeLogic.unifiedLimits(300_000L))
        assertEquals(
            DriveModeLogic.Gate.HOLD_INTERVAL,
            DriveModeLogic.gate(input(lastEndedMs = now - 9_000L))
        )
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(input(lastEndedMs = now - 11_000L))
        )
        // 明示5分間隔では総量上限60秒も連動する。
        assertEquals(
            DriveModeLogic.Gate.HOLD_TOTAL_CAP,
            DriveModeLogic.gate(
                input(
                    history = listOf(now - 60_000L to 55),
                    intervalOverrideMs = 300_000L
                )
            )
        )
        // 10分窓の外の履歴は数えない。
        assertEquals(
            DriveModeLogic.Gate.ALLOW,
            DriveModeLogic.gate(
                input(
                    history = listOf(now - 11 * 60_000L to 55),
                    intervalOverrideMs = 300_000L
                )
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
