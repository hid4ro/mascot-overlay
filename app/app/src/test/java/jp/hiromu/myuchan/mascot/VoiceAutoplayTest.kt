package jp.hiromu.myuchan.mascot

import android.app.NotificationManager
import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test

class VoiceAutoplayTest {
    @Test fun earphoneTypesAreRecognized() {
        assertTrue(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertTrue(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertTrue(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertTrue(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_BLE_HEADSET))
    }

    @Test fun speakerAndOtherOutputsAreNotEarphones() {
        assertFalse(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertFalse(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertFalse(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_HDMI))
        assertFalse(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
    }

    @Test fun dt01CountsAsEarphone() {
        // v3.9.81 (sub 3358): 本人指示でDT01除外を解除。
        // DT01 だけが繋がっている状態でもイヤホンありとして再生する。
        assertTrue(
            VoiceAutoplayLogic.hasEarphones(
                listOf(
                    VoiceAutoplayLogic.DeviceSnapshot(
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "DT-01"
                    ),
                    VoiceAutoplayLogic.DeviceSnapshot(
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null
                    )
                )
            )
        )
    }

    @Test fun playedIdsMergeIsBoundedAndDeduped() {
        assertEquals(
            listOf("a", "b", "c"),
            VoiceAutoplayLogic.mergePlayedIds(listOf("a", "b"), listOf("c"), 128)
        )
        // 再追加は末尾へ寄る（古い順の破棄で消えにくくなる）。
        assertEquals(
            listOf("b", "c", "a"),
            VoiceAutoplayLogic.mergePlayedIds(listOf("a", "b", "c"), listOf("a"), 128)
        )
        assertEquals(
            listOf("c", "d"),
            VoiceAutoplayLogic.mergePlayedIds(listOf("a", "b", "c"), listOf("d"), 2)
        )
    }

    @Test fun clipsToPlaySkipsPlayedAndKeepsOrder() {
        val clips = listOf(
            VoiceClip("1", "one", 1000, 10),
            VoiceClip("2", "two", 1000, 10),
            VoiceClip("3", "three", 1000, 10)
        )
        assertEquals(
            listOf("1", "3"),
            VoiceAutoplayLogic.clipsToPlay(clips, setOf("2")).map { it.id }
        )
        assertEquals(clips, VoiceAutoplayLogic.clipsToPlay(clips, emptySet()))
        // イヤホン接続待ちの先頭だけを飛ばし、後続は塞がない。
        // イヤホンがつながれば保留分も順序どおり対象へ戻る。
        assertEquals(
            listOf("2", "3"),
            VoiceAutoplayLogic.clipsToPlay(
                clips,
                playedIds = emptySet(),
                earphoneHoldIds = setOf("1"),
                hasEarphones = false
            ).map { it.id }
        )
        assertEquals(
            listOf("1", "2", "3"),
            VoiceAutoplayLogic.clipsToPlay(
                clips,
                playedIds = emptySet(),
                earphoneHoldIds = setOf("1"),
                hasEarphones = true
            ).map { it.id }
        )
    }

    @Test fun interruptAfterEnoughProgressIsNotReplayed() {
        // sub 3377: 再生中に割り込まれても、十分に聞いていたら流し直さない。
        assertTrue(VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(3_000, 20_000))
        assertTrue(VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(10_000, 20_000))
        assertTrue(VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(2_500, 5_000))
        // 開始直後の中断だけ次回再試行する。
        assertFalse(VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(0, 20_000))
        assertFalse(VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(2_999, 20_000))
        assertFalse(VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(1_000, 0))
        // イヤホン切断だけは例外。3秒以上・半分以上でも再生済みにせず、
        // 次回イヤホン接続時に最初から流し直す。
        assertFalse(
            VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(
                3_000, 20_000, earphoneDisconnected = true))
        assertFalse(
            VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(
                10_000, 20_000, earphoneDisconnected = true))
        assertFalse(
            VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(
                19_999, 20_000, earphoneDisconnected = true))
    }

    @Test fun voiceModeCycleIsSpeakerEarphonesOnlyOff() {
        // sub 3384: スピーカー→イヤホンだけ→オフ→スピーカー
        assertEquals(
            VoiceAutoplayLogic.VoiceMode.SPEAKER,
            VoiceAutoplayLogic.voiceMode(enabled = true, earphonesOnly = false)
        )
        assertEquals(
            VoiceAutoplayLogic.VoiceMode.EARPHONES_ONLY,
            VoiceAutoplayLogic.voiceMode(enabled = true, earphonesOnly = true)
        )
        assertEquals(
            VoiceAutoplayLogic.VoiceMode.OFF,
            VoiceAutoplayLogic.voiceMode(enabled = false, earphonesOnly = true)
        )
        var mode = VoiceAutoplayLogic.VoiceMode.SPEAKER
        val seen = mutableListOf(mode)
        repeat(3) {
            mode = VoiceAutoplayLogic.nextVoiceMode(mode)
            seen += mode
        }
        assertEquals(
            listOf(
                VoiceAutoplayLogic.VoiceMode.SPEAKER,
                VoiceAutoplayLogic.VoiceMode.EARPHONES_ONLY,
                VoiceAutoplayLogic.VoiceMode.OFF,
                VoiceAutoplayLogic.VoiceMode.SPEAKER
            ),
            seen
        )
        // 循環を prefs へ戻しても同じ状態になる（オフ経由でスピーカーへ戻る）。
        for (m in VoiceAutoplayLogic.VoiceMode.values()) {
            val (enabled, earphonesOnly) = VoiceAutoplayLogic.voiceModePrefs(m)
            assertEquals(m, VoiceAutoplayLogic.voiceMode(enabled, earphonesOnly))
        }
        assertEquals("声:スピーカー", VoiceAutoplayLogic.voiceModeChipText(
            VoiceAutoplayLogic.VoiceMode.SPEAKER))
        assertEquals("声:イヤホンだけ", VoiceAutoplayLogic.voiceModeChipText(
            VoiceAutoplayLogic.VoiceMode.EARPHONES_ONLY))
        assertEquals("声:オフ", VoiceAutoplayLogic.voiceModeChipText(
            VoiceAutoplayLogic.VoiceMode.OFF))
    }

    @Test fun decideHoldsForSilentDndVolumeZeroAndCall() {
        fun decide(
            enabled: Boolean = true, earphonesOnly: Boolean = false,
            hasEarphones: Boolean = false, inCall: Boolean = false,
            dnd: Boolean = false, ringerSilent: Boolean = false,
            musicVolumeZero: Boolean = false
        ) = VoiceAutoplayLogic.decide(
            enabled, earphonesOnly, hasEarphones, inCall, dnd, ringerSilent, musicVolumeZero
        )
        // スピーカー状態はイヤホンなしでも再生する。
        assertEquals(VoiceAutoplayLogic.Decision.PLAY, decide())
        assertEquals(VoiceAutoplayLogic.Decision.PLAY, decide(hasEarphones = true))
        // イヤホンだけ状態は未接続なら保留、接続で再生（DT01含む判定は別テスト）。
        assertEquals(
            VoiceAutoplayLogic.Decision.HOLD_EARPHONES, decide(earphonesOnly = true))
        assertEquals(
            VoiceAutoplayLogic.Decision.PLAY,
            decide(earphonesOnly = true, hasEarphones = true))
        // マナー・おやすみ・音量0 はスピーカー経路だけ保留する
        // （くろこ先生レビュー指摘）。イヤホンなしのスピーカー状態では保留。
        assertEquals(VoiceAutoplayLogic.Decision.HOLD_SILENT, decide(ringerSilent = true))
        assertEquals(VoiceAutoplayLogic.Decision.HOLD_DND, decide(dnd = true))
        assertEquals(
            VoiceAutoplayLogic.Decision.HOLD_VOLUME_ZERO, decide(musicVolumeZero = true))
        // イヤホン接続中はマナー・おやすみ・音量0 でも再生する
        // （電車でマナーにしてイヤホンで聞く場面を止めない）。
        // スピーカー状態でもイヤホンだけ状態でも同じ。
        for (earphonesOnly in listOf(false, true)) {
            assertEquals(
                VoiceAutoplayLogic.Decision.PLAY,
                decide(
                    earphonesOnly = earphonesOnly, hasEarphones = true,
                    ringerSilent = true, dnd = true, musicVolumeZero = true
                )
            )
        }
        // 「イヤホンだけ」で未接続の間はスピーカーで鳴らないので、
        // マナー等ではなくイヤホン待ちとして保留する。
        assertEquals(
            VoiceAutoplayLogic.Decision.HOLD_EARPHONES,
            decide(
                earphonesOnly = true, ringerSilent = true,
                dnd = true, musicVolumeZero = true
            )
        )
        // 通話中だけは経路に関係なく一律に保留する。
        assertEquals(VoiceAutoplayLogic.Decision.HOLD_CALL, decide(inCall = true))
        assertEquals(
            VoiceAutoplayLogic.Decision.HOLD_CALL,
            decide(hasEarphones = true, inCall = true, ringerSilent = true))
        // 通知に出す保留理由。
        assertEquals(
            "マナー",
            VoiceAutoplayLogic.decisionHoldReasonLabel(
                VoiceAutoplayLogic.Decision.HOLD_SILENT))
        assertEquals(
            "おやすみ",
            VoiceAutoplayLogic.decisionHoldReasonLabel(
                VoiceAutoplayLogic.Decision.HOLD_DND))
        assertEquals(
            "音量0",
            VoiceAutoplayLogic.decisionHoldReasonLabel(
                VoiceAutoplayLogic.Decision.HOLD_VOLUME_ZERO))
        assertEquals(
            null,
            VoiceAutoplayLogic.decisionHoldReasonLabel(
                VoiceAutoplayLogic.Decision.PLAY))
        // オフが最優先。通話は他の保留より優先。
        assertEquals(
            VoiceAutoplayLogic.Decision.OFF,
            decide(enabled = false, inCall = true, dnd = true))
        assertEquals(
            VoiceAutoplayLogic.Decision.HOLD_CALL,
            decide(inCall = true, dnd = true, ringerSilent = true, musicVolumeZero = true))
    }

    @Test fun dndUsesInterruptionFilterAsPrimary() {
        // sub 3384 くろこ先生再レビュー指摘: おやすみ判定の主判定は
        // 公開APIの getCurrentInterruptionFilter()。非公開 zen_mode は
        // 読めない端末で0に倒れるため予備に回す。
        fun resolve(filter: Int?, zen: Int?) =
            VoiceAutoplayLogic.resolveDnd(filter, zen)
        // 主判定が使える時は zen_mode の値に引きずられない。
        assertFalse(resolve(NotificationManager.INTERRUPTION_FILTER_ALL, 1))
        assertTrue(resolve(NotificationManager.INTERRUPTION_FILTER_PRIORITY, 0))
        assertTrue(resolve(NotificationManager.INTERRUPTION_FILTER_NONE, 0))
        assertTrue(resolve(NotificationManager.INTERRUPTION_FILTER_ALARMS, null))
        // 主判定が無い・UNKNOWN の時だけ zen_mode を予備に使う。
        assertTrue(resolve(null, 1))
        assertTrue(resolve(NotificationManager.INTERRUPTION_FILTER_UNKNOWN, 3))
        assertFalse(resolve(null, 0))
        assertFalse(resolve(NotificationManager.INTERRUPTION_FILTER_UNKNOWN, 0))
        assertFalse(resolve(null, null))
    }

    @Test fun earphoneDisconnectedClipWaitsForEarphones() {
        // sub 3384 レビュー修正: イヤホンで聞いている途中に外れて
        // 止めたクリップは、進捗によらず再生済みにせず、スピーカーで
        // 流し直さず次にイヤホンがつながるまで待つ。
        assertTrue(
            VoiceAutoplayLogic.shouldHoldClipUntilEarphones(
                earphoneDisconnected = true))
        // イヤホン切断以外の中断は従来どおり次回再試行。
        assertFalse(
            VoiceAutoplayLogic.shouldHoldClipUntilEarphones(
                earphoneDisconnected = false))
        // 待機中のクリップはイヤホン未接続の間だけ止まる。
        // 複数保留でも対象だけが止まり、後続は対象外として進める。
        val holdIds = setOf("clip-1", "clip-3")
        assertTrue(
            VoiceAutoplayLogic.isClipHeldForEarphones("clip-1", holdIds, false))
        assertTrue(
            VoiceAutoplayLogic.isClipHeldForEarphones("clip-3", holdIds, false))
        assertFalse(
            VoiceAutoplayLogic.isClipHeldForEarphones("clip-1", holdIds, true))
        assertFalse(
            VoiceAutoplayLogic.isClipHeldForEarphones("clip-2", holdIds, false))
        assertFalse(
            VoiceAutoplayLogic.isClipHeldForEarphones("clip-1", emptySet(), false))
    }

    @Test fun endpointPathsEncodeClipId() {
        assertEquals("/voice/clips", VoiceAutoplayLogic.clipsPath())
        assertEquals("/voice/clips/abc-123", VoiceAutoplayLogic.clipPath("abc-123"))
        assertEquals("/voice/clips/a%20b%2Fc/ack", VoiceAutoplayLogic.ackPath("a b/c"))
        assertEquals(
            "/voice/clips/a%20b%2Fc/delete",
            VoiceAutoplayLogic.deletePath("a b/c"))
    }

    // ---- sub 3434: イヤホン挨拶 ----

    private fun clip(id: String, kind: String? = null, createdAtMs: Long = 0L) =
        VoiceClip(id, id, 1000L, 100L, kind, createdAtMs)

    @Test fun targetEarphoneIsXm5Only() {
        val a2dp = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        assertTrue(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "WF-1000XM5")))
        assertTrue(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "wf 1000 xm5")))
        assertTrue(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "Sony WF_1000XM5")))
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "DT01")))
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "WF-1000XM4")))
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "WF-1000XM5")))
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, null)))
    }

    @Test fun targetEarphoneMultipleSelection() {
        val a2dp = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        val selected = listOf(
            VoiceAutoplayLogic.SelectedDevice("AA:BB:CC:DD:EE:01", "WF-1000XM5"),
            VoiceAutoplayLogic.SelectedDevice("AA:BB:CC:DD:EE:02", "My Buds Pro")
        )
        // アドレス一致（名前が違っても対象）
        assertTrue(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "LE-WF-1000XM5", "aa:bb:cc:dd:ee:01"),
            selected))
        // アドレスが取れない経路は名前の表記ゆれで補う
        assertTrue(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "my_buds pro"),
            selected))
        // 選んでいない機器は対象外（DT01含む）
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "DT01", "AA:BB:CC:DD:EE:03"),
            selected))
        // 同型機でもアドレスが違えば名前一致で拾わない
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "WF-1000XM5", "AA:BB:CC:DD:EE:99"),
            selected))
        // 日本語名でも名前照合できる
        assertTrue(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "ぼくのイヤホン"),
            listOf(VoiceAutoplayLogic.SelectedDevice(null, "ぼくのイヤホン"))))
        // 空選択は対象なし。未設定（null）は従来のXM5既定
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(a2dp, "WF-1000XM5"),
            emptyList()))
        assertTrue(VoiceAutoplayLogic.hasTargetEarphone(
            listOf(VoiceAutoplayLogic.DeviceSnapshot(a2dp, "DT01"),
                VoiceAutoplayLogic.DeviceSnapshot(a2dp, "My Buds Pro")),
            selected))
    }

    @Test fun serviceDateBoundaryIs4am() {
        // 2026-12-14 03:59 JST は前日扱い、04:00 JST から当日。
        val before = java.time.Instant.parse("2026-12-13T18:59:00Z").toEpochMilli()
        val at = java.time.Instant.parse("2026-12-13T19:00:00Z").toEpochMilli()
        assertEquals("2026-12-13", VoiceAutoplayLogic.serviceDate(before))
        assertEquals("2026-12-14", VoiceAutoplayLogic.serviceDate(at))
    }

    @Test fun greetingSelectionAndStale() {
        val todayMs = java.time.Instant.parse("2026-12-13T20:00:00Z").toEpochMilli()
        val yesterdayMs = java.time.Instant.parse("2026-12-12T20:00:00Z").toEpochMilli()
        val clips = listOf(
            clip("old", "earphone_start", yesterdayMs),
            clip("today", "earphone_start", todayMs),
            clip("normal")
        )
        assertEquals("today", VoiceAutoplayLogic.greetingClipForDate(
            clips, "2026-12-14", emptySet())?.id)
        assertEquals(listOf("old"), VoiceAutoplayLogic.staleGreetingClips(
            clips, "2026-12-14", null, emptySet()).map { it.id })
        // 完了済みの日は今日分も stale として片付ける。
        assertEquals(setOf("old", "today"), VoiceAutoplayLogic.staleGreetingClips(
            clips, "2026-12-14", "2026-12-14", emptySet()).map { it.id }.toSet())
        // created_at 無しは今日分とみなす。
        assertEquals("legacy", VoiceAutoplayLogic.greetingClipForDate(
            listOf(clip("legacy", "earphone_start")), "2026-12-14", emptySet())?.id)
    }

    @Test fun greetingAttemptGatePreventsRepeats() {
        val date = "2026-12-14"
        val t0 = 1_000_000L
        // 初回は許可。別日の試行記録は数えない。
        assertEquals(VoiceAutoplayLogic.GreetingAttemptDecision.ALLOW,
            VoiceAutoplayLogic.greetingAttemptDecision(null, 0, 0L, date, t0))
        assertEquals(VoiceAutoplayLogic.GreetingAttemptDecision.ALLOW,
            VoiceAutoplayLogic.greetingAttemptDecision(
                "2026-12-13", 2, t0, date, t0))
        // 早期中断直後（再接続・15秒ポーリング）はクールダウンで弾く。
        assertEquals(VoiceAutoplayLogic.GreetingAttemptDecision.COOLDOWN,
            VoiceAutoplayLogic.greetingAttemptDecision(date, 1, t0, date, t0 + 15_000L))
        assertEquals(VoiceAutoplayLogic.GreetingAttemptDecision.COOLDOWN,
            VoiceAutoplayLogic.greetingAttemptDecision(
                date, 1, t0, date,
                t0 + VoiceAutoplayLogic.GREETING_RETRY_COOLDOWN_MS - 1))
        // 10分経てば1回だけ再試行できる。
        assertEquals(VoiceAutoplayLogic.GreetingAttemptDecision.ALLOW,
            VoiceAutoplayLogic.greetingAttemptDecision(
                date, 1, t0, date,
                t0 + VoiceAutoplayLogic.GREETING_RETRY_COOLDOWN_MS))
        // 2回試行したらその日は見送り（ack失敗・イベント未達でも繰り返さない）。
        assertEquals(VoiceAutoplayLogic.GreetingAttemptDecision.EXHAUSTED,
            VoiceAutoplayLogic.greetingAttemptDecision(
                date, 2, t0, date, t0 + 3_600_000L))
    }

    @Test fun fallbackHoldWindow() {
        val connected = 1_000_000L
        assertTrue(VoiceAutoplayLogic.shouldHoldNormalForGreeting(
            "2026-12-14", "2026-12-14", null, false, connected, connected + 60_000L))
        assertFalse(VoiceAutoplayLogic.shouldHoldNormalForGreeting(
            "2026-12-14", "2026-12-14", null, false, connected, connected + 181_000L))
        assertFalse(VoiceAutoplayLogic.shouldHoldNormalForGreeting(
            "2026-12-14", "2026-12-14", "2026-12-14", false, connected, connected))
        assertFalse(VoiceAutoplayLogic.shouldHoldNormalForGreeting(
            null, "2026-12-14", null, false, connected, connected))
    }

    @Test fun greetingLagAndSequenceBlocking() {
        val date = "2026-12-15"
        val connected = 1_000_000L
        // ラグ既定12秒: 検知直後は残り12秒、明けたら0。
        assertEquals(12_000L, VoiceAutoplayLogic.greetingDelayRemainingMs(
            connected, connected, 12))
        assertEquals(2_000L, VoiceAutoplayLogic.greetingDelayRemainingMs(
            connected, connected + 10_000L, 12))
        assertEquals(0L, VoiceAutoplayLogic.greetingDelayRemainingMs(
            connected, connected + 12_000L, 12))
        // ラグなしでもデバウンス1.5秒の下限が効く。
        assertEquals(1_500L, VoiceAutoplayLogic.greetingDelayRemainingMs(
            connected, connected, 0))
        // 壁時計の巻き戻し（connectedAtが未来）でも残りは設定以内。
        assertEquals(12_000L, VoiceAutoplayLogic.greetingDelayRemainingMs(
            connected + 3_600_000L, connected, 12))
        assertEquals(0L, VoiceAutoplayLogic.greetingDelayRemainingMs(
            0L, connected, 12))
        // 挨拶シーケンス中はキュー確認を後ろへ回す（直列化）。
        assertTrue(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            true, date, null, date, connected, connected + 5_000L, 12))
        assertTrue(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            true, date, null, date, connected, connected + 60_000L, 12))
        // 挨拶完了後・無効・別日は塞がない。
        assertFalse(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            true, date, date, date, connected, connected + 5_000L, 12))
        assertFalse(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            false, date, null, date, connected, connected + 5_000L, 12))
        assertFalse(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            true, null, null, date, connected, connected + 5_000L, 12))
        // 試行済み（クールダウン中）は塞がない。
        assertFalse(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            true, date, null, date, connected, connected + 5_000L, 12,
            attemptCount = 1))
        // 生成が来ないままラグ＋生成待ち上限を過ぎたら塞がない。
        assertFalse(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            true, date, null, date, connected,
            connected + 12_000L + 180_001L, 12))
    }

    @Test fun greetingRecoveryWhenConnectionTransitionMissed() {
        val date = "2026-12-16"
        // 挨拶待ちが無くてもXM5接続中・今日未完了なら取得まで進む。
        assertTrue(VoiceAutoplayLogic.isGreetingRelevant(
            true, null, "2026-12-15", date, hasTargetEarphone = true))
        // XM5未接続・挨拶オフでは進まない。
        assertFalse(VoiceAutoplayLogic.isGreetingRelevant(
            true, null, "2026-12-15", date, hasTargetEarphone = false))
        assertFalse(VoiceAutoplayLogic.isGreetingRelevant(
            false, null, null, date, hasTargetEarphone = true))
        // 待ち・完了が今日なら従来どおり進む（完了イベント再送のため）。
        assertTrue(VoiceAutoplayLogic.isGreetingRelevant(
            true, date, null, date, hasTargetEarphone = false))
        assertTrue(VoiceAutoplayLogic.isGreetingRelevant(
            true, null, date, date, hasTargetEarphone = false))
        // 朝（06:30 JST）にXM5接続中・未完了・待ちなしは復旧する。
        val morning = 1_797_370_200_000L // 2026-12-16 06:30 JST
        assertTrue(VoiceAutoplayLogic.isGreetingRecoveryWindow(morning))
        assertTrue(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            voiceEnabled = true, greetingEnabled = true,
            pendingDate = null, completedDate = "2026-12-15",
            serviceDate = date, hasTargetEarphone = true,
            nowMs = morning))
        // 夜間（21:00 JST）は未装着消費を避けて復旧しない。
        val night = 1_797_422_400_000L // 2026-12-16 21:00 JST
        assertFalse(VoiceAutoplayLogic.isGreetingRecoveryWindow(night))
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            true, true, null, null, date, hasTargetEarphone = true,
            nowMs = night))
        // 試行上限・クールダウン中は復旧しない。
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            true, true, null, null, date, hasTargetEarphone = true,
            attemptDate = date, attemptCount = 2,
            lastAttemptAtMs = morning - 3_600_000L, nowMs = morning))
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            true, true, null, null, date, hasTargetEarphone = true,
            attemptDate = date, attemptCount = 1,
            lastAttemptAtMs = morning - 60_000L, nowMs = morning))
        // 完了済み・待ちあり・声オフ・挨拶オフ・XM5未接続では復旧しない。
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            true, true, null, date, date, hasTargetEarphone = true,
            nowMs = morning))
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            true, true, date, null, date, hasTargetEarphone = true,
            nowMs = morning))
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            false, true, null, null, date, hasTargetEarphone = true,
            nowMs = morning))
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            true, false, null, null, date, hasTargetEarphone = true,
            nowMs = morning))
        assertFalse(VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
            true, true, null, null, date, hasTargetEarphone = false,
            nowMs = morning))
    }

    @Test fun normalSelectionExcludesHeldAndSpecialKinds() {
        val clips = listOf(
            clip("greet", "earphone_start"),
            clip("prompt", "earphone_queue_prompt"),
            clip("held"),
            clip("played"),
            clip("next")
        )
        assertEquals("next", VoiceAutoplayLogic.selectNextNormalClip(
            clips, setOf("played"), emptySet(), true, setOf("held"))?.id)
        // 先頭が取得・再生失敗した回は飛ばして後続を選ぶ (sub 3611)。
        assertEquals("next", VoiceAutoplayLogic.selectNextNormalClip(
            listOf(clip("broken"), clip("next")),
            emptySet(), emptySet(), true, emptySet(),
            excludeIds = setOf("broken"))?.id)
        assertEquals(listOf("held", "next"),
            VoiceAutoplayLogic.pendingNormalClips(clips, setOf("played")).map { it.id })
        assertEquals(listOf("held", "next"),
            VoiceAutoplayLogic.clipsToPlay(clips, setOf("played")).map { it.id })
    }

    // ---- sub 3434 v3.9.94: 遷移時の確認と中止 ----

    private fun audible(
        decision: VoiceAutoplayLogic.Decision,
        hasEarphones: Boolean,
        mode: VoiceAutoplayLogic.VoiceMode
    ) = VoiceAutoplayLogic.AudibleSnapshot(decision, hasEarphones, mode)

    @Test fun audibleTriggerCoversEarphoneSpeakerAndUnmute() {
        val play = VoiceAutoplayLogic.Decision.PLAY
        val speaker = VoiceAutoplayLogic.VoiceMode.SPEAKER
        val earphonesOnly = VoiceAutoplayLogic.VoiceMode.EARPHONES_ONLY
        val off = VoiceAutoplayLogic.VoiceMode.OFF
        val long = VoiceAutoplayLogic.QUEUE_PROMPT_MIN_INAUDIBLE_MS
        // イヤホン接続（イヤホンだけ状態で待ち→接続）。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.EARPHONE_CONNECTED,
            VoiceAutoplayLogic.audibleTrigger(
                audible(VoiceAutoplayLogic.Decision.HOLD_EARPHONES, false, earphonesOnly),
                audible(play, true, earphonesOnly), long, long))
        // スピーカーで聞こえていた場合も、しばらく外れていたイヤホンの
        // 接続は確認対象にする。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.EARPHONE_CONNECTED,
            VoiceAutoplayLogic.audibleTrigger(
                audible(play, false, speaker),
                audible(play, true, speaker), 0L, long))
        // スピーカー再生オン（オフ→スピーカー、イヤホンだけ→スピーカー）。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.SPEAKER_ON,
            VoiceAutoplayLogic.audibleTrigger(
                audible(VoiceAutoplayLogic.Decision.OFF, false, off),
                audible(play, false, speaker), 0L, 0L))
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.SPEAKER_ON,
            VoiceAutoplayLogic.audibleTrigger(
                audible(VoiceAutoplayLogic.Decision.HOLD_EARPHONES, false, earphonesOnly),
                audible(play, false, speaker), 0L, 0L))
        // ミュート解除（音量0・マナー・おやすみ・通話の終了）。
        for (hold in listOf(
            VoiceAutoplayLogic.Decision.HOLD_VOLUME_ZERO,
            VoiceAutoplayLogic.Decision.HOLD_SILENT,
            VoiceAutoplayLogic.Decision.HOLD_DND,
            VoiceAutoplayLogic.Decision.HOLD_CALL
        )) {
            assertEquals(
                VoiceAutoplayLogic.QueuePromptTrigger.AUDIBLE_RESTORED,
                VoiceAutoplayLogic.audibleTrigger(
                    audible(hold, false, speaker),
                    audible(play, false, speaker), long, 0L))
        }
        // オフ→イヤホンだけ（接続中）の明示オン。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.AUDIBLE_RESTORED,
            VoiceAutoplayLogic.audibleTrigger(
                audible(VoiceAutoplayLogic.Decision.OFF, true, off),
                audible(play, true, earphonesOnly), 0L, 0L))
    }

    @Test fun audibleTriggerIgnoresBounceAndSteadyAudible() {
        val play = VoiceAutoplayLogic.Decision.PLAY
        val speaker = VoiceAutoplayLogic.VoiceMode.SPEAKER
        val short = VoiceAutoplayLogic.QUEUE_PROMPT_MIN_INAUDIBLE_MS - 1
        // 付け外しの揺れ（短い不在）では聞き直さない。
        assertNull(VoiceAutoplayLogic.audibleTrigger(
            audible(play, false, speaker), audible(play, true, speaker), 0L, short))
        // 一瞬のミュート解除でも聞き直さない。
        assertNull(VoiceAutoplayLogic.audibleTrigger(
            audible(VoiceAutoplayLogic.Decision.HOLD_VOLUME_ZERO, false, speaker),
            audible(play, false, speaker), short, 0L))
        // 聞こえる状態のままの変化では対象にしない
        // （新着クリップは毎回聞かずそのまま流れる）。
        assertNull(VoiceAutoplayLogic.audibleTrigger(
            audible(play, true, speaker), audible(play, true, speaker), 0L, 0L))
        assertNull(VoiceAutoplayLogic.audibleTrigger(
            audible(play, false, speaker), audible(play, false, speaker), 0L, 0L))
        // 聞こえない状態への遷移では出さない。
        assertNull(VoiceAutoplayLogic.audibleTrigger(
            audible(play, false, speaker),
            audible(VoiceAutoplayLogic.Decision.HOLD_SILENT, false, speaker),
            0L, 0L))
    }

    @Test fun queuePromptDecisionSuppressesSameSetOnlyBriefly() {
        val t0 = 1_000_000L
        val cooldown = VoiceAutoplayLogic.QUEUE_PROMPT_SAME_SET_COOLDOWN_MS
        // 溜まっていなければ聞かない。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptDecision.NO_BACKLOG,
            VoiceAutoplayLogic.queuePromptDecision(
                emptyList(), emptySet(), emptySet(), 0L, t0))
        // 「流す」と答えた分だけなら聞き直さない。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptDecision.NO_BACKLOG,
            VoiceAutoplayLogic.queuePromptDecision(
                listOf("a", "b"), setOf("a", "b"), emptySet(), t0, t0))
        // 保留・中止した同じセットは直後の再遷移で聞き直さない。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptDecision.SUPPRESS_SAME_SET,
            VoiceAutoplayLogic.queuePromptDecision(
                listOf("a", "b"), emptySet(), setOf("a", "b"), t0, t0 + 30_000L))
        // クールダウンを過ぎた再遷移では改めて聞く。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptDecision.PROMPT,
            VoiceAutoplayLogic.queuePromptDecision(
                listOf("a", "b"), emptySet(), setOf("a", "b"), t0, t0 + cooldown))
        // 新しい分が増えたら直後でも聞く。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptDecision.PROMPT,
            VoiceAutoplayLogic.queuePromptDecision(
                listOf("a", "b", "c"), emptySet(), setOf("a", "b"), t0, t0 + 1_000L))
        // 明示的なスピーカーオンでは同じセットでも必ず聞く (sub 3480)。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptDecision.PROMPT,
            VoiceAutoplayLogic.queuePromptDecision(
                listOf("a", "b"), emptySet(), setOf("a", "b"),
                t0, t0 + 1_000L, explicitSpeakerOn = true))
        // 初回の溜まりは聞く。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptDecision.PROMPT,
            VoiceAutoplayLogic.queuePromptDecision(
                listOf("a"), emptySet(), emptySet(), 0L, t0))
    }

    @Test fun abortHoldsRemainingButNotCurrent() {
        // 中止したクリップは再生済みにして流し直さず、残りだけ保留する。
        assertEquals(
            listOf("b", "c"),
            VoiceAutoplayLogic.abortHeldIds(listOf("a", "b", "c"), "a"))
        assertEquals(
            listOf("a", "b"),
            VoiceAutoplayLogic.abortHeldIds(listOf("a", "b"), null))
        assertEquals(
            emptyList<String>(),
            VoiceAutoplayLogic.abortHeldIds(listOf("a"), "a"))
    }

    @Test fun timeAnnounceOnlyForBacklogOrLongWait() {
        val now = 1_800_000_000_000L
        fun clip(ageMs: Long, kind: String? = null) = VoiceClip(
            id = "a", label = "x", durationMs = 1000, bytes = 10,
            kind = kind, createdAtMs = now - ageMs)
        // 直近の通常再生では言わない（承認済みでも5分未満は省略）。
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            clip(60_000), setOf("a"), now))
        // 「流す」と答えた溜まった分は5分以上で言う。
        assertTrue(VoiceAutoplayLogic.shouldAnnounceClipTime(
            clip(6 * 60_000), setOf("a"), now))
        // 承認対象でなくても15分以上待ったら言う。
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            clip(10 * 60_000), emptySet(), now))
        assertTrue(VoiceAutoplayLogic.shouldAnnounceClipTime(
            clip(20 * 60_000), emptySet(), now))
        // 挨拶・確認プロンプト・作成時刻不明では言わない。
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            clip(60 * 60_000, VoiceAutoplayLogic.KIND_EARPHONE_START),
            setOf("a"), now))
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            clip(60 * 60_000, VoiceAutoplayLogic.KIND_EARPHONE_QUEUE_PROMPT),
            setOf("a"), now))
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            VoiceClip("a", "x", 1000, 10, null, 0L), setOf("a"), now))
    }

    // ---- sub 3652 v3.9.116: 要約ブリーフィング ----

    private fun summaryClip(
        id: String,
        kind: String = VoiceAutoplayLogic.KIND_QUEUE_SUMMARY,
        requestId: String? = "req-1",
        part: Int = 0,
        total: Int = 0
    ) = VoiceClip(
        id = id, label = "要約ブリーフィング", durationMs = 1000,
        bytes = 10, kind = kind, createdAtMs = 1_800_000_000_000L,
        summaryRequestId = requestId, summaryPart = part,
        summaryTotal = total
    )

    @Test fun summaryClipsAreNotNormalOrPromptTargets() {
        val filler = summaryClip(
            "filler", VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER)
        val part = summaryClip("part1", part = 1, total = 2)
        val normal = clip("normal")
        assertTrue(VoiceAutoplayLogic.isSummaryFillerClip(filler))
        assertTrue(VoiceAutoplayLogic.isSummaryClip(part))
        assertTrue(VoiceAutoplayLogic.isSummaryRelatedClip(filler))
        assertFalse(VoiceAutoplayLogic.isNormalClip(filler))
        assertFalse(VoiceAutoplayLogic.isNormalClip(part))
        // 通常候補・確認対象（pendingNormal）・時刻アナウンスから外れる。
        val clips = listOf(filler, part, normal)
        assertEquals(listOf("normal"),
            VoiceAutoplayLogic.pendingNormalClips(clips, emptySet())
                .map { it.id })
        assertEquals(listOf("normal"),
            VoiceAutoplayLogic.clipsToPlay(clips, emptySet()).map { it.id })
        assertEquals("normal", VoiceAutoplayLogic.selectNextNormalClip(
            clips, emptySet(), emptySet(), true, emptySet())?.id)
        val now = 1_800_000_000_000L + 60 * 60_000L
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            part, setOf("part1"), now))
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            filler, setOf("filler"), now))
    }

    @Test fun summarySelectionIsFillerThenPartOrder() {
        val clips = listOf(
            summaryClip("part2", part = 2, total = 2),
            clip("normal"),
            summaryClip("part1", part = 1, total = 2),
            summaryClip(
                "filler", VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER,
                requestId = null)
        )
        // 繋ぎ声（リクエストID無しでも進行中のものとして受ける）が先。
        assertEquals("filler", VoiceAutoplayLogic.selectNextSummaryClip(
            clips, emptySet(), "req-1", emptySet(), true)?.id)
        // 次はパート番号順。通常クリップは選ばれない。
        assertEquals("part1", VoiceAutoplayLogic.selectNextSummaryClip(
            clips, setOf("filler"), "req-1", emptySet(), true)?.id)
        assertEquals("part2", VoiceAutoplayLogic.selectNextSummaryClip(
            clips, setOf("filler", "part1"), "req-1", emptySet(), true)?.id)
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            clips, setOf("filler", "part1", "part2"), "req-1",
            emptySet(), true))
        // 前の要約の残り（別リクエスト）は選ばれない。
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            listOf(summaryClip("old", requestId = "req-0", part = 1, total = 1)),
            emptySet(), "req-1", emptySet(), true))
        // 進行中リクエストが無ければ選ばれない。
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            clips, emptySet(), null, emptySet(), true))
        // イヤホン接続待ちの分は飛ばして後続を塞がない。
        assertEquals("part1", VoiceAutoplayLogic.selectNextSummaryClip(
            clips, emptySet(), "req-1", setOf("filler"), false)?.id)
        // 失敗した分はこの回だけ飛ばす。
        assertEquals("part1", VoiceAutoplayLogic.selectNextSummaryClip(
            clips, emptySet(), "req-1", emptySet(), true,
            excludeIds = setOf("filler"))?.id)
    }

    @Test fun summaryCompletionNeedsLastPartOrDoneWithoutUnplayed() {
        // 最終パート再生完了で完了（状態取得不要）。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false, status = null))
        // 途中パートだけでは完了しない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = true, status = "pending"))
        // done でも未再生パートが残っていれば完了しない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = true, status = "done"))
        // done で未再生パートが無ければ、総数不明でも完了する。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 0,
            hasUnplayedSummaryPart = false, status = "done"))
        // 1パートも聞いていない done では原文を片付けない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done"))
        // 未再生パート判定は進行中リクエストの分だけを見る。
        val clips = listOf(
            summaryClip("part1", part = 1, total = 1),
            summaryClip("old", requestId = "req-0", part = 1, total = 1),
            summaryClip(
                "filler", VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER)
        )
        assertTrue(VoiceAutoplayLogic.hasUnplayedSummaryPart(
            clips, emptySet(), "req-1"))
        assertFalse(VoiceAutoplayLogic.hasUnplayedSummaryPart(
            clips, setOf("part1"), "req-1"))
    }

    @Test fun summaryRevertsOnFailureOrSixtyMinuteTimeout() {
        val started = 1_800_000_000_000L
        val timeout = VoiceAutoplayLogic.SUMMARY_TIMEOUT_MS
        assertEquals(60 * 60_000L, timeout)
        assertFalse(VoiceAutoplayLogic.isSummaryTimedOut(
            started, started + timeout - 1))
        assertTrue(VoiceAutoplayLogic.isSummaryTimedOut(
            started, started + timeout))
        assertFalse(VoiceAutoplayLogic.isSummaryTimedOut(
            0L, started + timeout))
        // 失敗は即座に保留へ戻す。状態不明（旧Worker）は
        // タイムアウト判定のみで進める。
        assertTrue(VoiceAutoplayLogic.shouldRevertSummary(
            "failed", started, started))
        assertFalse(VoiceAutoplayLogic.shouldRevertSummary(
            "pending", started, started + timeout - 1))
        assertFalse(VoiceAutoplayLogic.shouldRevertSummary(
            null, started, started + timeout - 1))
        assertTrue(VoiceAutoplayLogic.shouldRevertSummary(
            null, started, started + timeout))
        assertEquals("/voice/summary-requests",
            VoiceAutoplayLogic.summaryRequestsPath())
        assertEquals("/voice/summary-requests/req-1",
            VoiceAutoplayLogic.summaryRequestPath("req-1"))
    }

    @Test fun lateSummaryPartIsAdoptedNotOrphanAcked() {
        // sub 3663: タイムアウト後に届いた正規パートは採用して再生する。
        val now = 1_800_000_000_000L + 40 * 60_000L
        val part = summaryClip("part1", part = 1, total = 3)
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.ADOPT,
            VoiceAutoplayLogic.orphanSummaryAction(part, null, now))
        // 別の要約が進行中なら残し、進行中本人の分は通常経路。
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.KEEP,
            VoiceAutoplayLogic.orphanSummaryAction(part, "req-2", now))
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.KEEP,
            VoiceAutoplayLogic.orphanSummaryAction(part, "req-1", now))
        // 繋ぎ声だけでは採用せず残す。24時間超だけ片付ける。
        val filler = summaryClip(
            "filler", VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER)
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.KEEP,
            VoiceAutoplayLogic.orphanSummaryAction(filler, null, now))
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.CLEANUP,
            VoiceAutoplayLogic.orphanSummaryAction(
                part, null,
                1_800_000_000_000L +
                    VoiceAutoplayLogic.SUMMARY_ADOPT_WINDOW_MS + 1))
    }

    @Test fun startPromptTriggerCoversEarphoneAndSpeaker() {
        val play = VoiceAutoplayLogic.Decision.PLAY
        // 開始時点でイヤホン接続中＋保留キュー → 確認を出す。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.EARPHONE_CONNECTED,
            VoiceAutoplayLogic.startQueuePromptTrigger(
                play, hasEarphones = true, heldCount = 3,
                queueDecision = "hold"))
        // 開始時点でスピーカー再生可＋保留キュー → 確認を出す。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.SPEAKER_ON,
            VoiceAutoplayLogic.startQueuePromptTrigger(
                play, hasEarphones = false, heldCount = 3,
                queueDecision = "hold"))
        // 保留キューが無ければ出さない。
        assertNull(VoiceAutoplayLogic.startQueuePromptTrigger(
            play, hasEarphones = true, heldCount = 0,
            queueDecision = "hold"))
        // マナー・おやすみ・音量0・通話中・イヤホン待ち・オフでは
        // 出さない（聞こえる状態への遷移で改めて出す）。
        for (decision in listOf(
            VoiceAutoplayLogic.Decision.HOLD_SILENT,
            VoiceAutoplayLogic.Decision.HOLD_DND,
            VoiceAutoplayLogic.Decision.HOLD_VOLUME_ZERO,
            VoiceAutoplayLogic.Decision.HOLD_CALL,
            VoiceAutoplayLogic.Decision.HOLD_EARPHONES,
            VoiceAutoplayLogic.Decision.OFF
        )) {
            assertNull(VoiceAutoplayLogic.startQueuePromptTrigger(
                decision, hasEarphones = true, heldCount = 3,
                queueDecision = "hold"))
        }
        // 確認待ち・要約待ちの間は重ねて出さない。
        assertNull(VoiceAutoplayLogic.startQueuePromptTrigger(
            play, hasEarphones = true, heldCount = 3,
            queueDecision = "pending"))
        assertNull(VoiceAutoplayLogic.startQueuePromptTrigger(
            play, hasEarphones = false, heldCount = 3,
            queueDecision = "summary"))
    }

    @Test fun timeAnnounceTextAndPathUseTokyoTime() {
        // 2026-12-15T05:30:00Z = Asia/Tokyo 14:30。
        // 文そのものはその都度作られるため、ここは抑制キー表示と
        // クリップ専用アナウンスの取得口だけを固定する（sub 3572）。
        val created = VoiceAutoplayLogic.parseCreatedAtMs("2026-12-15T05:30:00Z")
        assertEquals("14時30分",
            VoiceAutoplayLogic.timeAnnounceText(created))
        assertEquals("/voice/clips/abc/announce",
            VoiceAutoplayLogic.announcePath("abc"))
        // 日付またぎ: 2026-12-15T15:05:00Z = 翌日0:05 JST。
        val midnight = VoiceAutoplayLogic.parseCreatedAtMs("2026-12-15T15:05:00Z")
        assertEquals("0時5分",
            VoiceAutoplayLogic.timeAnnounceText(midnight))
    }

    @Test fun announceOutcomePropagatesOnlyAbortDisconnectNotStarted() {
        // 中止・イヤホン切断・開始条件喪失だけ本体へ伝播する。
        assertTrue(VoiceAutoplayLogic.shouldPropagateAnnounceOutcome(
            notStarted = false, userAborted = true,
            earphoneDisconnected = false))
        assertTrue(VoiceAutoplayLogic.shouldPropagateAnnounceOutcome(
            notStarted = false, userAborted = false,
            earphoneDisconnected = true))
        assertTrue(VoiceAutoplayLogic.shouldPropagateAnnounceOutcome(
            notStarted = true, userAborted = false,
            earphoneDisconnected = false))
        // アナウンスエラー・フォーカス喪失は伝播せず本体再生へ進む。
        assertFalse(VoiceAutoplayLogic.shouldPropagateAnnounceOutcome(
            notStarted = false, userAborted = false,
            earphoneDisconnected = false))
    }

    @Test fun clipGapWaitsOnlyTheRemainderOf450ms() {
        // sub 3614: 連続再生の全ての繋ぎ目に約0.45秒の間。
        // 前の再生が無い・既に空いている場合は待たない。
        assertEquals(0L, VoiceAutoplayLogic.clipGapRemainingMs(0L, 10_000L))
        assertEquals(450L,
            VoiceAutoplayLogic.clipGapRemainingMs(10_000L, 10_000L))
        assertEquals(250L,
            VoiceAutoplayLogic.clipGapRemainingMs(10_000L, 10_200L))
        assertEquals(0L,
            VoiceAutoplayLogic.clipGapRemainingMs(10_000L, 10_450L))
        assertEquals(0L,
            VoiceAutoplayLogic.clipGapRemainingMs(10_000L, 60_000L))
    }

    @Test fun earphoneQueueDelayAndPromptPresentation() {
        // sub 3657: 挨拶が無い接続でも、接続直後はキューを流さない。
        // ラグは挨拶ラグ設定と共通（既定12秒）。
        val connected = 1_000_000L
        assertEquals(12_000L, VoiceAutoplayLogic.earphoneQueueDelayRemainingMs(
            true, connected, connected, 12))
        assertEquals(2_000L, VoiceAutoplayLogic.earphoneQueueDelayRemainingMs(
            true, connected, connected + 10_000L, 12))
        assertEquals(0L, VoiceAutoplayLogic.earphoneQueueDelayRemainingMs(
            true, connected, connected + 12_000L, 12))
        // ラグなしでもデバウンス1.5秒の下限が効く。
        assertEquals(1_500L, VoiceAutoplayLogic.earphoneQueueDelayRemainingMs(
            true, connected, connected, 0))
        // イヤホンが外れている間はスピーカー再生を遅らせない。
        assertEquals(0L, VoiceAutoplayLogic.earphoneQueueDelayRemainingMs(
            false, connected, connected, 12))
        // 接続時刻が無い（開始時点で未接続等）場合は遅らせない。
        assertEquals(0L, VoiceAutoplayLogic.earphoneQueueDelayRemainingMs(
            true, 0L, connected, 12))
        // 確認通知はスマホを開いた状態（画面オン＋ロック解除）だけ。
        assertTrue(VoiceAutoplayLogic.shouldPresentQueuePrompt(true, false))
        assertFalse(VoiceAutoplayLogic.shouldPresentQueuePrompt(false, false))
        assertFalse(VoiceAutoplayLogic.shouldPresentQueuePrompt(true, true))
        assertFalse(VoiceAutoplayLogic.shouldPresentQueuePrompt(false, true))
    }

    @Test fun queuePromptTextAndPaths() {
        assertTrue(VoiceAutoplayLogic.queuePromptText(61)
            .contains("通知61件・音声50件（上限50）"))
        assertTrue(VoiceAutoplayLogic.queuePromptText(3)
            .contains("通知3件・音声3件（上限50）"))
        assertEquals(50, VoiceAutoplayLogic.queuePromptVoiceCount(61))
        assertEquals("/earphone/events", VoiceAutoplayLogic.earphoneEventsPath())
        assertEquals("/earphone/prompt/3", VoiceAutoplayLogic.earphonePromptPath(3))
        // sub 3908: 主＋予備合算61件でも音声が50に丸められない
        assertEquals(61, VoiceAutoplayLogic.queuePromptAssetCount(61))
        assertEquals(100, VoiceAutoplayLogic.queuePromptAssetCount(100))
        assertEquals(100, VoiceAutoplayLogic.queuePromptAssetCount(101))
        assertEquals(1, VoiceAutoplayLogic.queuePromptAssetCount(0))
        assertEquals(0L, VoiceAutoplayLogic.parseCreatedAtMs(null))
        assertEquals(0L, VoiceAutoplayLogic.parseCreatedAtMs("not-a-date"))
        assertTrue(VoiceAutoplayLogic.parseCreatedAtMs("2026-12-14T00:00:00Z") > 0L)
    }

    // ---- v4.0.5: 本予備 drain の所有権（sub 3770 レビュー） ----

    @Test fun sharedIdsAreNotNarrowedBySingleListWhenStandbyExists() {
        // P1-1: drain pass の一覧（予備）でも主側一覧でも、反対側の
        // 保留・承認・イヤホン保留を不在で消さない。
        assertFalse(VoiceAutoplayLogic.shouldNarrowSharedIds(
            isDrainPass = true, standbyExists = true))
        assertFalse(VoiceAutoplayLogic.shouldNarrowSharedIds(
            isDrainPass = false, standbyExists = true))
        assertFalse(VoiceAutoplayLogic.shouldNarrowSharedIds(
            isDrainPass = true, standbyExists = false))
        // 予備が無い単一宛先の所有者だけ従来どおり掃除する。
        assertTrue(VoiceAutoplayLogic.shouldNarrowSharedIds(
            isDrainPass = false, standbyExists = false))
    }

    private fun drainDrained(
        clips: List<VoiceClip>,
        playedIds: Set<String> = emptySet(),
        heldIds: Set<String> = emptySet(),
        earphoneHoldIds: Set<String> = emptySet(),
        hasEarphones: Boolean = true,
        activeSummaryId: String? = null,
        summaryAdoptable: Boolean = false,
        failedIds: Set<String> = emptySet(),
        driveDiscardIds: Set<String> = emptySet(),
        pendingAckDelete: Int = 0
    ): Boolean = VoiceAutoplayLogic.isDrainDrained(
        clips, playedIds, heldIds, earphoneHoldIds, hasEarphones,
        activeSummaryId, summaryAdoptable, null, failedIds,
        driveDiscardIds, pendingAckDelete, 1_800_000_000_000L)

    @Test fun drainEndsWhenOnlyHeldClipsRemain() {
        // P1-3: 保留・イヤホン保留・挨拶・確認クリップが残って
        // いても drain は終わる（状態変化で再開する）。
        val held = clip("held")
        val earphoneHeld = clip("earphone-held")
        val greeting = clip(
            "greeting", VoiceAutoplayLogic.KIND_EARPHONE_START)
        val prompt = clip(
            "prompt", VoiceAutoplayLogic.KIND_EARPHONE_QUEUE_PROMPT)
        assertTrue(drainDrained(
            listOf(held, earphoneHeld, greeting, prompt),
            heldIds = setOf("held"),
            earphoneHoldIds = setOf("earphone-held"),
            hasEarphones = false))
        assertTrue(drainDrained(emptyList()))
        assertTrue(drainDrained(
            listOf(clip("played")), playedIds = setOf("played")))
    }

    @Test fun drainContinuesForPlayableNormalClip() {
        assertFalse(drainDrained(listOf(clip("normal"))))
        // イヤホン保留はイヤホン接続中なら処理対象。
        assertFalse(drainDrained(
            listOf(clip("earphone-held")),
            earphoneHoldIds = setOf("earphone-held"),
            hasEarphones = true))
        // 失敗して飛ばしたクリップ・ack/delete 残りでも終わらない。
        assertFalse(drainDrained(
            listOf(clip("failed")), failedIds = setOf("failed"),
            heldIds = setOf("failed")))
        assertFalse(drainDrained(emptyList(), pendingAckDelete = 1))
    }

    @Test fun drainContinuesForSummaryPartAndDriveTalk() {
        val part = summaryClip("part1", part = 1, total = 2)
        // 進行中要約のパートが予備側にある間は終わらない（P1-2）。
        assertFalse(drainDrained(
            listOf(part), activeSummaryId = "req-1"))
        // 採用可能な遅着パートでも終わらない。
        assertFalse(drainDrained(
            listOf(part), summaryAdoptable = true))
        // 採用できない（保留へ戻っていない）孤児パートでは終わる。
        assertTrue(drainDrained(listOf(part)))
        val drive = clip("drive", VoiceAutoplayLogic.KIND_DRIVE_TALK)
        assertFalse(drainDrained(listOf(drive)))
        assertTrue(drainDrained(
            listOf(drive), driveDiscardIds = setOf("drive")))
    }

    @Test fun pendingAckDeleteAreFilteredByDestination() {
        // P2-3: 再送は宛先が一致する分だけ。
        val pending = mapOf(
            "a" to setOf("https://primary.example/state"),
            "b" to setOf("https://standby.example/state"),
            "c" to setOf(
                "https://primary.example/state",
                "https://standby.example/state")
        )
        assertEquals(
            listOf("a", "c"),
            VoiceAutoplayLogic.pendingIdsForDestination(
                pending, "https://primary.example/state"))
        assertEquals(
            listOf("b", "c"),
            VoiceAutoplayLogic.pendingIdsForDestination(
                pending, "https://standby.example/state"))
    }

    @Test fun abortNeedsBothSidesHandled() {
        // P1-4: 片側だけ保留しても中止完了にしない。
        val expected = setOf("primary", "standby")
        assertFalse(VoiceAutoplayLogic.isAbortFullyHandled(
            expected, setOf("primary")))
        assertFalse(VoiceAutoplayLogic.isAbortFullyHandled(
            expected, setOf("standby")))
        assertTrue(VoiceAutoplayLogic.isAbortFullyHandled(
            expected, setOf("primary", "standby")))
        assertFalse(VoiceAutoplayLogic.isAbortFullyHandled(
            emptySet(), emptySet()))
    }
}
