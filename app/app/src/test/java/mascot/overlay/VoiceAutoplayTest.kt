package mascot.overlay

import android.app.NotificationManager
import android.media.AudioAttributes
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
        // sub 5553: SCO はインカム通話経路としてイヤホン扱い
        assertTrue(VoiceAutoplayLogic.isEarphoneDevice(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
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
        // sub 4845: 手動一時停止は経路・通話・マナー等より優先し、
        // オフの次に来る。イヤホン接続中でも止まる。
        assertEquals(
            VoiceAutoplayLogic.Decision.HOLD_MANUAL_PAUSE,
            VoiceAutoplayLogic.decide(
                enabled = true, earphonesOnly = false,
                hasEarphones = true, inCall = true, dnd = true,
                ringerSilent = true, musicVolumeZero = true,
                manualPaused = true))
        assertEquals(
            VoiceAutoplayLogic.Decision.OFF,
            VoiceAutoplayLogic.decide(
                enabled = false, earphonesOnly = false,
                hasEarphones = true, inCall = false, dnd = false,
                ringerSilent = false, musicVolumeZero = false,
                manualPaused = true))
        assertEquals(
            "手動一時停止",
            VoiceAutoplayLogic.decisionHoldReasonLabel(
                VoiceAutoplayLogic.Decision.HOLD_MANUAL_PAUSE))
        assertEquals(
            "手動一時停止中",
            VoiceAutoplayLogic.decisionLabel(
                VoiceAutoplayLogic.Decision.HOLD_MANUAL_PAUSE))
    }

    @Test fun driveModeOnCountsAsPlayableLikeEarphones() {
        // sub 5553: ドライブON中はイヤホン接続時と同じ
        // playable 扱い。要約・返信・通知が生成・再生される。
        val ear = VoiceAutoplayLogic.Decision.HOLD_EARPHONES
        // 本体スピーカー以外の出口 (車Bluetooth・BLEスピーカー
        // 等) があればドライブONで PLAY (playable)。
        assertEquals(VoiceAutoplayLogic.Decision.PLAY,
            VoiceAutoplayLogic.effectiveDecision(
                ear, driveActive = true, hasEarphones = false,
                inCommunication = false, hasNonSpeakerExit = true))
        assertTrue(VoiceAutoplayLogic.isPlayable(
            VoiceAutoplayLogic.effectiveDecision(
                ear, driveActive = true, hasEarphones = false,
                inCommunication = false, hasNonSpeakerExit = true)))
        // 出口が本体スピーカーだけなら倒さない (切り忘れて
        // 電車・職場に入っても周りに聞こえない)。
        assertEquals(ear, VoiceAutoplayLogic.effectiveDecision(
            ear, driveActive = true, hasEarphones = false,
            inCommunication = false, hasNonSpeakerExit = false))
        assertTrue(VoiceAutoplayLogic.hasNonSpeakerExit(listOf(
            VoiceAutoplayLogic.DeviceSnapshot(
                AudioDeviceInfo.TYPE_BLE_SPEAKER, "car"))))
        assertFalse(VoiceAutoplayLogic.hasNonSpeakerExit(listOf(
            VoiceAutoplayLogic.DeviceSnapshot(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null),
            VoiceAutoplayLogic.DeviceSnapshot(
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, null))))
        // SCO の出入りでイヤホン挨拶対象にしない。
        assertFalse(VoiceAutoplayLogic.isTargetEarphone(
            VoiceAutoplayLogic.DeviceSnapshot(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "WF-1000XM5")))
        // ドライブ外では従来どおりイヤホン待ち。
        assertEquals(ear, VoiceAutoplayLogic.effectiveDecision(
            ear, driveActive = false, hasEarphones = false,
            inCommunication = false))
        // 明示停止・スピーカー経路の保留は倒さない。
        for (d in listOf(
            VoiceAutoplayLogic.Decision.OFF,
            VoiceAutoplayLogic.Decision.HOLD_MANUAL_PAUSE,
            VoiceAutoplayLogic.Decision.HOLD_DND,
            VoiceAutoplayLogic.Decision.HOLD_SILENT,
            VoiceAutoplayLogic.Decision.HOLD_VOLUME_ZERO)) {
            assertEquals(d, VoiceAutoplayLogic.effectiveDecision(
                d, driveActive = true, hasEarphones = false,
                inCommunication = false))
            assertFalse(VoiceAutoplayLogic.drivePlayableOverride(
                d, driveActive = true, hasEarphones = false,
                inCommunication = false))
        }
        // インカムは通話中 SCO 経路だけになることがあるので
        // SCO もイヤホンとして数える (A2DP 消滅対策)。
        assertTrue(VoiceAutoplayLogic.isEarphoneDevice(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(VoiceAutoplayLogic.hasEarphones(listOf(
            VoiceAutoplayLogic.DeviceSnapshot(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "intercom"))))
        assertFalse(VoiceAutoplayLogic.hasEarphones(listOf(
            VoiceAutoplayLogic.DeviceSnapshot(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null))))
    }

    @Test fun allKindsPlayDuringCallInDriveModeWithEarphones() {
        // sub 5549→5550: ドライブモード中＋インカム接続なら
        // LINE通話中でも全種別喋ってよい。ドライブ外・
        // イヤホン無し (スピーカー通話) は従来どおり保留。
        val hold = VoiceAutoplayLogic.Decision.HOLD_CALL
        assertTrue(VoiceAutoplayLogic.canPlayDuringCall(hold, true, true, true))
        assertFalse(VoiceAutoplayLogic.canPlayDuringCall(hold, false, true, true))
        assertFalse(VoiceAutoplayLogic.canPlayDuringCall(hold, true, false, true))
        assertFalse(VoiceAutoplayLogic.canPlayDuringCall(hold, false, false, true))
        // 他の保留理由では通話例外にしない（手動一時停止・
        // オフ等）。HOLD_EARPHONES だけは sub 5553 のドライブ
        // playable 扱いで PLAY へ倒れる (別テストで検証)。
        for (d in VoiceAutoplayLogic.Decision.values()) {
            if (d != hold) {
                assertFalse(
                    VoiceAutoplayLogic.canPlayDuringCall(d, true, true, true))
                if (d != VoiceAutoplayLogic.Decision.HOLD_EARPHONES) {
                    assertEquals(d, VoiceAutoplayLogic.effectiveDecision(
                        d, driveActive = true, hasEarphones = true,
                        inCommunication = true))
                }
            }
        }
        // 実効判定: 例外時だけ PLAY (playable 報告も true になり
        // 生成ゲートが開く)。条件が欠けたら HOLD_CALL のまま。
        assertEquals(VoiceAutoplayLogic.Decision.PLAY,
            VoiceAutoplayLogic.effectiveDecision(
                hold, driveActive = true, hasEarphones = true,
                inCommunication = true))
        assertTrue(VoiceAutoplayLogic.isPlayable(
            VoiceAutoplayLogic.effectiveDecision(
                hold, driveActive = true, hasEarphones = true,
                inCommunication = true)))
        assertEquals(hold, VoiceAutoplayLogic.effectiveDecision(
            hold, driveActive = false, hasEarphones = true,
            inCommunication = true))
        assertEquals(hold, VoiceAutoplayLogic.effectiveDecision(
            hold, driveActive = true, hasEarphones = false,
            inCommunication = true))
        // 着信中・通常電話 (MODE_IN_COMMUNICATION 以外) は
        // ドライブ中＋インカム接続でも例外にしない (#4245)。
        assertFalse(VoiceAutoplayLogic.canPlayDuringCall(
            hold, true, true, false))
        assertEquals(hold, VoiceAutoplayLogic.effectiveDecision(
            hold, driveActive = true, hasEarphones = true,
            inCommunication = false))
        // 通話中例外は種別によらず通話経路・フォーカス不取得・
        // 音量一段下げ。ドライブ外の通話中は通常経路のまま。
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION,
            VoiceAutoplayLogic.playbackUsage(
                inCommunication = true, driveActive = true))
        assertEquals(AudioAttributes.USAGE_MEDIA,
            VoiceAutoplayLogic.playbackUsage(
                inCommunication = false, driveActive = true))
        assertEquals(AudioAttributes.USAGE_MEDIA,
            VoiceAutoplayLogic.playbackUsage(
                inCommunication = true, driveActive = false))
        assertFalse(VoiceAutoplayLogic.shouldRequestAudioFocus(true, true))
        assertTrue(VoiceAutoplayLogic.shouldRequestAudioFocus(false, true))
        assertTrue(VoiceAutoplayLogic.shouldRequestAudioFocus(true, false))
        assertEquals(0.5f,
            VoiceAutoplayLogic.playbackGainScale(true, true), 0.001f)
        assertEquals(1.0f,
            VoiceAutoplayLogic.playbackGainScale(false, true), 0.001f)
        assertEquals(1.0f,
            VoiceAutoplayLogic.playbackGainScale(true, false), 0.001f)
        // ナビ案内音声が実際に鳴っている間だけ止め、止まって
        // 4秒後に再開する (sub 5553レビュー: 通知更新時刻で
        // 判定するとナビ使用中ほぼ常時案内中扱いになる。
        // sub 5556: 1.5秒だとフレーズ間の合間で再開→即停止を
        // 繰り返して途切れ途切れになるため合間より長くした)。
        assertTrue(VoiceAutoplayLogic.navGuidanceHold(
            10_000L, 0L, guidanceActiveNow = true))
        assertTrue(VoiceAutoplayLogic.navGuidanceHold(10_000L, 9_000L))
        // フレーズ間の合間 (2〜3秒) ではまだ再開しない。
        assertTrue(VoiceAutoplayLogic.navGuidanceHold(11_500L, 9_000L))
        assertTrue(VoiceAutoplayLogic.navGuidanceHold(12_999L, 9_000L))
        assertFalse(VoiceAutoplayLogic.navGuidanceHold(13_000L, 9_000L))
        assertFalse(VoiceAutoplayLogic.navGuidanceHold(17_000L, 9_000L))
        assertFalse(VoiceAutoplayLogic.navGuidanceHold(10_000L, 0L))
        assertFalse(VoiceAutoplayLogic.navGuidanceHold(10_000L, 11_000L))
        // 案内が短い間隔で繰り返す区間では再開待ちを7秒へ。
        assertEquals(4_000L,
            VoiceAutoplayLogic.navGuidanceHoldMsForGap(null))
        assertEquals(7_000L,
            VoiceAutoplayLogic.navGuidanceHoldMsForGap(3_000L))
        assertEquals(7_000L,
            VoiceAutoplayLogic.navGuidanceHoldMsForGap(9_999L))
        assertEquals(4_000L,
            VoiceAutoplayLogic.navGuidanceHoldMsForGap(10_000L))
        assertEquals(4_000L,
            VoiceAutoplayLogic.navGuidanceHoldMsForGap(30_000L))
        assertTrue(VoiceAutoplayLogic.navGuidanceHold(
            15_999L, 9_000L, holdMs = 7_000L))
        assertFalse(VoiceAutoplayLogic.navGuidanceHold(
            16_000L, 9_000L, holdMs = 7_000L))
        assertTrue(VoiceAutoplayLogic.isNavigationGuidancePlaying(
            listOf(AudioAttributes.USAGE_MEDIA,
                AudioAttributes
                    .USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)))
        assertFalse(VoiceAutoplayLogic.isNavigationGuidancePlaying(
            listOf(AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_VOICE_COMMUNICATION)))
        // 案内音声の経路拡張 (sub 5556→5559 穴①②):
        // メディア扱い発話はポッドキャスト・動画と同形なので
        // ナビ通知が直近にある時だけ案内として数え、長く
        // 切れ目なく続いたら長尺メディアとして外す。自分の
        // 再生は CONTENT_TYPE_UNKNOWN で判定対象外にし、
        // 件数の差し引きをしない。
        assertTrue(VoiceAutoplayLogic
            .isNavigationGuidancePlayback(
                AudioAttributes
                    .USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                AudioAttributes.CONTENT_TYPE_SPEECH))
        assertTrue(VoiceAutoplayLogic.isMediaSpeechPlayback(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.CONTENT_TYPE_SPEECH))
        assertFalse(VoiceAutoplayLogic.isMediaSpeechPlayback(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.CONTENT_TYPE_MUSIC))
        assertFalse(VoiceAutoplayLogic.isMediaSpeechPlayback(
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioAttributes.CONTENT_TYPE_SPEECH))
        // 自分の再生属性は案内判定に入らない (穴②)。
        assertFalse(VoiceAutoplayLogic.isMediaSpeechPlayback(
            AudioAttributes.USAGE_MEDIA,
            VoiceAutoplayLogic.ownPlaybackContentType()))
        assertFalse(VoiceAutoplayLogic
            .isNavigationGuidancePlayback(
                AudioAttributes.USAGE_MEDIA,
                VoiceAutoplayLogic.ownPlaybackContentType()))
        val mediaSpeech = AudioAttributes.USAGE_MEDIA to
            AudioAttributes.CONTENT_TYPE_SPEECH
        val ownSpeech = AudioAttributes.USAGE_MEDIA to
            VoiceAutoplayLogic.ownPlaybackContentType()
        val navSpeech =
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to
                AudioAttributes.CONTENT_TYPE_SPEECH
        // ナビ通知が無ければポッドキャストで止まらない。
        assertFalse(VoiceAutoplayLogic.guidanceLikeActive(
            listOf(mediaSpeech),
            navNotificationRecent = false,
            mediaSpeechContinuousMs = 1_000L,
            mediaSpeechLongSuppressed = false))
        // ナビ通知直近＋短い発話はメディア扱い案内として止める。
        assertTrue(VoiceAutoplayLogic.guidanceLikeActive(
            listOf(mediaSpeech),
            navNotificationRecent = true,
            mediaSpeechContinuousMs = 1_000L,
            mediaSpeechLongSuppressed = false))
        // ナビ使用中でも長く続く発話はポッドキャストとして外す。
        assertFalse(VoiceAutoplayLogic.guidanceLikeActive(
            listOf(mediaSpeech),
            navNotificationRecent = true,
            mediaSpeechContinuousMs =
                VoiceAutoplayLogic.MEDIA_SPEECH_GUIDANCE_MAX_MS,
            mediaSpeechLongSuppressed = false))
        assertFalse(VoiceAutoplayLogic.guidanceLikeActive(
            listOf(mediaSpeech),
            navNotificationRecent = true,
            mediaSpeechContinuousMs = 1_000L,
            mediaSpeechLongSuppressed = true))
        // 自分だけ鳴っている時は案内ではない。
        assertFalse(VoiceAutoplayLogic.guidanceLikeActive(
            listOf(ownSpeech),
            navNotificationRecent = true,
            mediaSpeechContinuousMs = 0L,
            mediaSpeechLongSuppressed = false))
        // 自分の再生が構成に載らなくてもナビ案内を打ち消さない。
        assertTrue(VoiceAutoplayLogic.guidanceLikeActive(
            listOf(navSpeech),
            navNotificationRecent = false,
            mediaSpeechContinuousMs = 0L,
            mediaSpeechLongSuppressed = false))
        assertTrue(VoiceAutoplayLogic.guidanceLikeActive(
            listOf(ownSpeech, navSpeech),
            navNotificationRecent = false,
            mediaSpeechContinuousMs = 0L,
            mediaSpeechLongSuppressed = false))
        assertFalse(VoiceAutoplayLogic.guidanceLikeActive(
            emptyList(),
            navNotificationRecent = true,
            mediaSpeechContinuousMs = 0L,
            mediaSpeechLongSuppressed = false))
        // ナビ通知の直近窓は30秒。
        assertTrue(VoiceAutoplayLogic.navNotificationRecent(
            40_000L, 11_000L))
        assertFalse(VoiceAutoplayLogic.navNotificationRecent(
            40_000L, 10_000L))
        assertFalse(VoiceAutoplayLogic.navNotificationRecent(
            40_000L, 0L))
        // 通知更新の予告は実音声を直近に観測した時だけ効く。
        assertTrue(VoiceAutoplayLogic.navNotificationWarnHold(
            10_000L, 9_000L, 5_000L))
        assertFalse(VoiceAutoplayLogic.navNotificationWarnHold(
            10_000L, 9_000L, 0L))
        assertFalse(VoiceAutoplayLogic.navNotificationWarnHold(
            10_000L, 7_000L, 5_000L))
        assertFalse(VoiceAutoplayLogic.navNotificationWarnHold(
            40_000L, 39_000L, 5_000L))
    }

    @Test fun playableStateIsTrueOnlyForPlay() {
        // item16 sub5394: 中継へ送る playable は PLAY の時だけ
        // true。保留理由は decision 名で区別する。
        for (decision in VoiceAutoplayLogic.Decision.values()) {
            assertEquals(
                decision == VoiceAutoplayLogic.Decision.PLAY,
                VoiceAutoplayLogic.isPlayable(decision))
        }
        assertEquals(
            "/voice/playable-state",
            VoiceAutoplayLogic.playableStatePath())
    }

    @Test fun playableStateSendsOnChangeAndEveryFiveMinutes() {
        // item16 sub5394（井戸端#2899）: decide 変化・宛先切替は
        // 即時送信、同じ状態では5分ごとの再送だけにする。
        val primary = "https://primary.example/state"
        val standby = "https://standby.example/state"
        val play = VoiceAutoplayLogic.playableStateSignature(
            primary, VoiceAutoplayLogic.Decision.PLAY)
        val hold = VoiceAutoplayLogic.playableStateSignature(
            primary, VoiceAutoplayLogic.Decision.HOLD_EARPHONES)
        val playStandby = VoiceAutoplayLogic.playableStateSignature(
            standby, VoiceAutoplayLogic.Decision.PLAY)
        val should = VoiceAutoplayLogic::shouldSendPlayableState
        // 初回（未送信）は送る。
        assertTrue(should(null, play, 0L, 1_000L))
        // 判定が変われば間隔を待たず送る。
        assertTrue(should(play, hold, 1_000L, 2_000L))
        assertTrue(should(hold, play, 1_000L, 2_000L))
        // 主⇄予備の切替でも同じ判定を送り直す。
        assertTrue(should(play, playStandby, 1_000L, 2_000L))
        // 同じ状態は5分未満では送らず、5分で再送する。
        assertFalse(should(play, play, 1_000L, 300_999L))
        assertTrue(should(play, play, 1_000L, 301_000L))
        assertEquals(
            300_000L, VoiceAutoplayLogic.PLAYABLE_STATE_RESEND_MS)
    }

    @Test fun stablePlayableResendOnlyAfterRecoveryToPlay() {
        // item16 sub5394（井戸端#2899）: false→true 復帰の
        // true は即送り、30秒安定したら再送する。要約起動は
        // 安定再送を合図にでき、生成ゲートは遅れない。
        val primary = "https://primary.example/state"
        val standby = "https://standby.example/state"
        val play = VoiceAutoplayLogic.playableStateSignature(
            primary, VoiceAutoplayLogic.Decision.PLAY)
        val hold = VoiceAutoplayLogic.playableStateSignature(
            primary, VoiceAutoplayLogic.Decision.HOLD_EARPHONES)
        val playStandby = VoiceAutoplayLogic.playableStateSignature(
            standby, VoiceAutoplayLogic.Decision.PLAY)
        val schedule =
            VoiceAutoplayLogic::shouldScheduleStablePlayableResend
        val playDecision = VoiceAutoplayLogic.Decision.PLAY
        val holdDecision =
            VoiceAutoplayLogic.Decision.HOLD_EARPHONES
        // 初回 PLAY と保留からの復帰では安定再送を予約する。
        assertTrue(schedule(null, play, playDecision))
        assertTrue(schedule(hold, play, playDecision))
        // 宛先切替直後の PLAY でも新しい宛先向けに予約する。
        assertTrue(schedule(play, playStandby, playDecision))
        // 同じ署名の再送（5分再送・安定再送自体）では予約しない。
        assertFalse(schedule(play, play, playDecision))
        // PLAY でなくなった時は予約しない。
        assertFalse(schedule(play, hold, holdDecision))
        assertFalse(schedule(null, hold, holdDecision))
        assertEquals(
            30_000L,
            VoiceAutoplayLogic.PLAYABLE_STATE_STABLE_RESEND_MS)
    }

    @Test fun playableStateResponseSummaryIdIsParsedForAdoption() {
        // sub 5394 採用漏れ修正: POST応答の summary_request_id と
        // GET応答の pending_summary_request_id の両方を拾う。
        val parse =
            VoiceAutoplayLogic::parsePlayableStateSummaryRequestId
        assertEquals(
            "req-1",
            parse(
                "{\"playable\":true," +
                    "\"summary_request_created\":true," +
                    "\"summary_request_id\":\"req-1\"}"))
        assertEquals(
            "req-2",
            parse("""{"pending_summary_request_id":"req-2"}"""))
        // フィールド無し（旧中継）・JSON null・空・壊れた本文は
        // 無視する（後方互換）。文字列"null"をIDにしない。
        assertEquals(null, parse("""{"playable":true}"""))
        assertEquals(
            null, parse("""{"summary_request_id":null}"""))
        assertEquals(
            null,
            parse("""{"pending_summary_request_id":null}"""))
        assertEquals(null, parse("""{"summary_request_id":"  "}"""))
        assertEquals(null, parse("not json"))
        assertEquals(null, parse(null))
        assertEquals(null, parse(""))
    }

    @Test fun gateSummaryAdoptionRules() {
        // sub 5394: 復帰要約は通常時だけ採用する。確認待ち中・
        // 墓標・別の要約進行中は採用しない。
        fun adopt(
            requestId: String?,
            queueDecision: String?,
            activeSummaryRequestId: String?,
            tombstoneIds: Set<String>,
            autoPlayEnabled: Boolean = true,
            alreadyDeferred: Boolean = false
        ) = VoiceAutoplayLogic.gateSummaryAdoption(
            requestId, queueDecision, activeSummaryRequestId,
            tombstoneIds, autoPlayEnabled, alreadyDeferred)
        val adoptVerdict =
            VoiceAutoplayLogic.GateSummaryAdoption.ADOPT
        // ゲート蓄積は heldIds が空でも採用する（decisionが
        // pending/summaryでなければよい）。
        assertEquals(
            adoptVerdict,
            adopt("req-1", "none", null, emptySet()))
        assertEquals(
            adoptVerdict,
            adopt("req-1", "hold", null, emptySet()))
        assertEquals(
            adoptVerdict,
            adopt("req-1", null, null, emptySet()))
        // 本人がキュー確認で選択待ち中は自動採用しない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_PENDING_PROMPT,
            adopt("req-1", "pending", null, emptySet()))
        // 墓標（中止・完了・要約を終わる、で処理済み）は
        // 再採用しない。確認待ちより墓標を優先する。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_TOMBSTONE,
            adopt("req-1", "none", null, setOf("req-1")))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_TOMBSTONE,
            adopt("req-1", "pending", null, setOf("req-1")))
        // 同じ要約が進行中なら再採用で巻き戻さない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.ALREADY_ACTIVE,
            adopt("req-1", "summary", "req-1", emptySet()))
        // 別の要約の途中では差し替えない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_ACTIVE_SUMMARY,
            adopt("req-2", "summary", "req-1", emptySet()))
        // ID無しは何もしない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.NO_REQUEST,
            adopt(null, "none", null, emptySet()))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.NO_REQUEST,
            adopt("  ", "none", null, emptySet()))
    }

    @Test fun trailingGateSummaryIsNotAdopted() {
        // sub 5452: 前の要約完了に連鎖した trailing 依頼は
        // gate summary として採用しない（通常クリップへ変換
        // される分を通常再生へ任せる）。
        val completedAt = 1_800_000_000_000L
        fun trailing(
            trigger: String? = null,
            seenDuringActive: Boolean = false,
            justCreated: Boolean = false,
            lastCompletedAt: Long = 0L,
            now: Long = completedAt
        ) = VoiceAutoplayLogic.isTrailingGateSummaryCandidate(
            trigger, seenDuringActive, justCreated,
            lastCompletedAt, now)
        // 進行中の要約の間に現れた未処理依頼は連鎖分。
        assertTrue(trailing(seenDuringActive = true))
        // 完了直後に初めて見えた未処理依頼も連鎖分として弾く
        // （進行中に見落とした分の拾い直し）。
        assertTrue(trailing(
            lastCompletedAt = completedAt,
            now = completedAt + 60_000L))
        assertTrue(trailing(
            lastCompletedAt = completedAt,
            now = completedAt +
                VoiceAutoplayLogic.TRAILING_SUSPECT_WINDOW_MS))
        // 窓を過ぎて現れた依頼は、聞こえない間に溜まった分の
        // 復帰要約として通常どおり扱う。
        assertFalse(trailing(
            lastCompletedAt = completedAt,
            now = completedAt +
                VoiceAutoplayLogic.TRAILING_SUSPECT_WINDOW_MS + 1))
        // この復帰遷移で今作られた依頼は初回要約として採用
        // 側（完了直後の再接続でも弾かない）。
        assertFalse(trailing(
            justCreated = true,
            lastCompletedAt = completedAt,
            now = completedAt + 60_000L))
        // trigger 明示があれば文脈によらず trailing。
        assertTrue(trailing(trigger = "trailing"))
        assertTrue(trailing(trigger = "summary_chained"))
        // playable_restored 単独は初回復帰要約も同じ trigger
        // なので trailing とみなさない。
        assertFalse(trailing(trigger = "playable_restored"))
        assertFalse(trailing())
        // 採用判定: trailing 疑いは設定ONでもOFFでも採用・
        // 確認提示しない。確認待ち中だけ本人の選択を優先し、
        // 進行中本人は ALREADY_ACTIVE のまま。
        val blocked =
            VoiceAutoplayLogic.GateSummaryAdoption.BLOCKED_TRAILING
        assertEquals(blocked, VoiceAutoplayLogic.gateSummaryAdoption(
            "req-t", "none", null, emptySet(),
            trailingSuspect = true))
        assertEquals(blocked, VoiceAutoplayLogic.gateSummaryAdoption(
            "req-t", "hold", null, emptySet(),
            autoPlayEnabled = false, trailingSuspect = true))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_PENDING_PROMPT,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-t", "pending", null, emptySet(),
                trailingSuspect = true))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.ALREADY_ACTIVE,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-t", "summary", "req-t", emptySet(),
                trailingSuspect = true))
        // 疑いでなければ従来どおり採用・確認へ回る。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.ADOPT,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-1", "none", null, emptySet(),
                trailingSuspect = false))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .PROMPT_FOR_CHOICE,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-1", "none", null, emptySet(),
                autoPlayEnabled = false, trailingSuspect = false))
    }

    @Test fun playableStateCandidateDistinguishesCreatedFromPending() {
        // sub 5452: POST応答で今作られた分と、未処理の最古
        // （trailing 連鎖分が混ざる）を区別する。
        val parse =
            VoiceAutoplayLogic::parsePlayableStateSummaryCandidate
        val created = parse(
            "{\"summary_request_created\":true," +
                "\"summary_request_id\":\"req-new\"," +
                "\"pending_summary_request_id\":\"req-new\"}")
        assertEquals("req-new", created?.requestId)
        assertTrue(created?.justCreated == true)
        val pending = parse(
            "{\"summary_request_created\":false," +
                "\"summary_request_id\":null," +
                "\"pending_summary_request_id\":\"req-old\"}")
        assertEquals("req-old", pending?.requestId)
        assertFalse(pending?.justCreated == true)
        val get = parse(
            """{"pending_summary_request_id":"req-get"}""")
        assertEquals("req-get", get?.requestId)
        assertFalse(get?.justCreated == true)
        // trigger が将来返る形も拾う（現行中継は返さない）。
        val withTrigger = parse(
            "{\"pending_summary_request_id\":\"req-t\"," +
                "\"pending_summary_request_trigger\":\"trailing\"}")
        assertEquals("trailing", withTrigger?.trigger)
        assertEquals(null, parse("""{"playable":true}"""))
        assertEquals(null, parse("not json"))
        assertEquals(null, parse(null))
    }

    @Test fun trailingSuspectWithRealSummaryPartsIsRescued() {
        // sub 5452: trailing 疑いで弾いた依頼に要約パートが
        // 届いたら本物の要約として救済採用する。通常の遅着
        // 採用（保留＋原文あり）も壊さない。
        val adopt = { q: String?, h: Boolean, tr: Boolean, tb: Boolean ->
            VoiceAutoplayLogic.shouldAdoptOrphanSummaryPart(q, h, tr, tb)
        }
        assertTrue(adopt("none", false, true, false))
        assertTrue(adopt("hold", false, true, false))
        assertTrue(adopt(null, false, true, false))
        // 本人の選択（確認待ち・流す・破棄）は優先する。
        assertFalse(adopt("pending", false, true, false))
        assertFalse(adopt("play", false, true, false))
        assertFalse(adopt("discard", false, true, false))
        // 墓標は救済でも復活させない。
        assertFalse(adopt("none", false, true, true))
        // 従来の遅着採用はそのまま。
        assertTrue(adopt("hold", true, false, false))
        assertFalse(adopt("hold", false, false, false))
        assertFalse(adopt("none", true, false, false))
    }

    @Test fun normalClipsPlayContinuouslyAfterSummaryCompletes() {
        // sub 5452 (c): 要約完了後は排他が解け、要約中に
        // 溜まった通常クリップ（trailing 変換分を含む）が
        // 順序どおり連続再生の対象になる。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 3, total = 3,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = 3))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.NOT_SUMMARY,
            VoiceAutoplayLogic.summaryGate("none", false))
        assertFalse(VoiceAutoplayLogic
            .shouldDeferNonSummaryForSummary("none"))
        val clips = listOf(
            VoiceClip("normal-1", "one", 1000, 10),
            VoiceClip("normal-2", "two", 1000, 10),
            VoiceClip("normal-3", "three", 1000, 10)
        )
        assertEquals(
            listOf("normal-1", "normal-2", "normal-3"),
            VoiceAutoplayLogic.clipsToPlay(clips, emptySet())
                .map { it.id })
        // 要約再生中はパート優先・生成待ちは通常へ落とさない
        // 排他も従来どおり。
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.PLAY_SUMMARY,
            VoiceAutoplayLogic.summaryGate("summary", true))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.WAIT_FOR_PART,
            VoiceAutoplayLogic.summaryGate("summary", false))
        assertTrue(VoiceAutoplayLogic
            .shouldDeferNonSummaryForSummary("summary"))
    }

    @Test fun reconnectSummaryAutoPlayDefaultsOnAndAdopts() {
        // sub 5394: 「再接続時に要約を自動で流す」は既定ONで、
        // ONの間は v4.0.31 までどおり自動採用する。
        assertTrue(
            VoiceAutoplayLogic.DEFAULT_RECONNECT_SUMMARY_AUTO_PLAY)
        fun adopt(
            requestId: String?,
            queueDecision: String?,
            activeSummaryRequestId: String?,
            tombstoneIds: Set<String>,
            autoPlayEnabled: Boolean = true,
            alreadyDeferred: Boolean = false
        ) = VoiceAutoplayLogic.gateSummaryAdoption(
            requestId, queueDecision, activeSummaryRequestId,
            tombstoneIds, autoPlayEnabled, alreadyDeferred)
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.ADOPT,
            adopt("req-1", "none", null, emptySet(),
                autoPlayEnabled = true))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.ADOPT,
            adopt("req-1", "hold", null, emptySet(),
                autoPlayEnabled = true, alreadyDeferred = true))
    }

    @Test fun reconnectSummaryAutoPlayOffPromptsInsteadOfAdopting() {
        // sub 5394 設定OFF: 自動採用せず既存のキュー確認へ回す。
        // 原文0件（decision=none/hold）でも確認を出す判定になる。
        fun adopt(
            requestId: String?,
            queueDecision: String?,
            activeSummaryRequestId: String?,
            tombstoneIds: Set<String>,
            autoPlayEnabled: Boolean = true,
            alreadyDeferred: Boolean = false
        ) = VoiceAutoplayLogic.gateSummaryAdoption(
            requestId, queueDecision, activeSummaryRequestId,
            tombstoneIds, autoPlayEnabled, alreadyDeferred)
        val prompt =
            VoiceAutoplayLogic.GateSummaryAdoption.PROMPT_FOR_CHOICE
        assertEquals(
            prompt,
            adopt("req-1", "none", null, emptySet(),
                autoPlayEnabled = false))
        assertEquals(
            prompt,
            adopt("req-1", "hold", null, emptySet(),
                autoPlayEnabled = false))
        assertEquals(
            prompt,
            adopt("req-1", null, null, emptySet(),
                autoPlayEnabled = false))
        // 既に出ている確認へは合流させ、二重に確認を出さない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_PENDING_PROMPT,
            adopt("req-1", "pending", null, emptySet(),
                autoPlayEnabled = false))
        // 別の要約の進行中は差し替えず、終了後の確認へ回す。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_ACTIVE_SUMMARY,
            adopt("req-2", "summary", "req-1", emptySet(),
                autoPlayEnabled = false))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.ALREADY_ACTIVE,
            adopt("req-1", "summary", "req-1", emptySet(),
                autoPlayEnabled = false))
        // 墓標はOFFでも再提示しない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_TOMBSTONE,
            adopt("req-1", "none", null, setOf("req-1"),
                autoPlayEnabled = false))
    }

    @Test fun reconnectSummaryOffHoldDefersWithoutReprompting() {
        // sub 5394 設定OFFで保留と答えた分は、GET定期同期の
        // たびに聞き直さない。保留以外の状態（別の要約の完了
        // 直後・再起動後）では確認を出し直して放置しない。
        fun adopt(
            requestId: String?,
            queueDecision: String?,
            activeSummaryRequestId: String?,
            tombstoneIds: Set<String>,
            autoPlayEnabled: Boolean = true,
            alreadyDeferred: Boolean = false
        ) = VoiceAutoplayLogic.gateSummaryAdoption(
            requestId, queueDecision, activeSummaryRequestId,
            tombstoneIds, autoPlayEnabled, alreadyDeferred)
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.DEFERRED_HOLD,
            adopt("req-1", "hold", null, emptySet(),
                autoPlayEnabled = false, alreadyDeferred = true))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.PROMPT_FOR_CHOICE,
            adopt("req-1", "none", null, emptySet(),
                autoPlayEnabled = false, alreadyDeferred = true))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.PROMPT_FOR_CHOICE,
            adopt("req-1", "play", null, emptySet(),
                autoPlayEnabled = false, alreadyDeferred = true))
    }

    @Test fun gateSummaryAnswerAdoptsExistingRequestOnSummary() {
        // sub 5394: OFFで確認「要約」を選んだら、中継に既にある
        // 依頼を採用する。「流す」「キュー削除」は要約辞退
        // （墓標化）、「保留」は依頼を残す。
        val action = { a: String, id: String?, tomb: Set<String> ->
            VoiceAutoplayLogic.gateSummaryAnswerAction(a, id, tomb)
        }
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAnswerAction
                .ADOPT_EXISTING,
            action("summary", "req-1", emptySet()))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAnswerAction
                .DECLINE_TOMBSTONE,
            action("play", "req-1", emptySet()))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAnswerAction
                .DECLINE_TOMBSTONE,
            action("discard", "req-1", emptySet()))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAnswerAction.KEEP_DEFERRED,
            action("hold", "req-1", emptySet()))
        // 確認に復帰要約が含まれていない通常確認は従来どおり。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAnswerAction.NONE,
            action("summary", null, emptySet()))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAnswerAction.NONE,
            action("summary", "req-1", setOf("req-1")))
    }

    @Test fun gateSummaryPromptTextAndLiveActionsWithZeroClips() {
        // 原文0件でも確認文とライブ通知ボタンが出ること
        // （16:45不具合の再発防止）。「流す」で要約が流れない
        // ことも文面で分かる。
        val zero = VoiceAutoplayLogic.gateSummaryPromptText(0)
        assertTrue(zero.contains("要約"))
        assertTrue(zero.contains("原文の声は残ってない"))
        assertTrue(zero.contains("「流す」と要約は流れない"))
        val some = VoiceAutoplayLogic.gateSummaryPromptText(3)
        assertTrue(some.contains("確認対象3件"))
        assertTrue(some.contains("「流す」は原文だけ"))
        assertTrue(
            VoiceAutoplayLogic.shouldShowQueuePromptActions(
                promptPending = true, count = 0,
                gateSummaryPending = true))
        assertFalse(
            VoiceAutoplayLogic.shouldShowQueuePromptActions(
                promptPending = true, count = 0,
                gateSummaryPending = false))
        assertTrue(
            VoiceAutoplayLogic.shouldShowQueuePromptActions(
                promptPending = true, count = 3,
                gateSummaryPending = false))
        assertFalse(
            VoiceAutoplayLogic.shouldShowQueuePromptActions(
                promptPending = false, count = 3,
                gateSummaryPending = true))
    }

    @Test fun summaryProgressUnknownTotalShowsCreatingWithoutNumbers() {
        // v4.0.64 段階表示: 本文作成中（総数未確定）は数字なしで
        // 「要約を作成中…」、チップは「要約 作成中」。
        val filler = VoiceClip(
            "filler", "filler", 1000L, 100L,
            VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER, 0L,
            summaryRequestId = "req-1")
        val progress = VoiceAutoplayLogic.summaryProgress(
            listOf(filler), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.CREATING,
            progress.phase)
        assertEquals("要約を作成中…", progress.displayText())
        assertEquals("要約 作成中", progress.chipText())
        assertEquals(0, progress.barParts)
    }

    @Test fun summaryProgressCountsFromGeneratedParts() {
        // v4.0.64: 本文分割後・音声生成中は「音声 n/m」。
        // バーは聞いた数専用なので生成が進んでも0のまま。
        fun part(n: Int, total: Int) = VoiceClip(
            "part-$n", "part-$n", 1000L, 100L,
            VoiceAutoplayLogic.KIND_QUEUE_SUMMARY, 0L,
            summaryRequestId = "req-1",
            summaryPart = n, summaryTotal = total)
        val progress = VoiceAutoplayLogic.summaryProgress(
            listOf(part(1, 27), part(2, 27), part(10, 27)),
            emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0)
        assertEquals(10, progress.generatedParts)
        assertEquals(27, progress.totalParts)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.GENERATING,
            progress.phase)
        assertEquals(
            "要約を作成中（全27パートのうち10パート分できた）",
            progress.displayText())
        assertEquals("要約 作成中", progress.chipText())
        assertEquals(0, progress.barParts)
        // 別の要約のパートは数に入れない。
        val other = VoiceAutoplayLogic.summaryProgress(
            listOf(part(10, 27)), emptySet(), "req-2",
            playedPart = 0, recordedTotal = 0)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.CREATING,
            other.phase)
        assertEquals("要約を作成中…", other.displayText())
    }

    @Test fun summaryProgressSwitchesToPlayingAndDone() {
        // 再生開始後はパート表示へ、最終パート再生後は完了へ。
        fun part(n: Int, total: Int) = VoiceClip(
            "part-$n", "part-$n", 1000L, 100L,
            VoiceAutoplayLogic.KIND_QUEUE_SUMMARY, 0L,
            summaryRequestId = "req-1",
            summaryPart = n, summaryTotal = total)
        val playing = VoiceAutoplayLogic.summaryProgress(
            listOf(part(11, 27), part(12, 27)),
            emptySet(), "req-1",
            playedPart = 10, recordedTotal = 27)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.PLAYING,
            playing.phase)
        assertEquals(12, playing.generatedParts)
        // v4.0.65: 次のパート生成待ちは数字なし、チップも
        // 数字なし。バーは聞き終えた数 (10) のまま。
        assertEquals(
            "次のパートを作成中",
            playing.displayText())
        assertEquals("要約 再生中", playing.chipText())
        assertEquals(10, playing.barParts)
        // v4.0.65: 文字は「いま流している番号」(11番目)、
        // バーは聞き終えた数 (10) で役割を分ける。
        val playingGeneratedDone = VoiceAutoplayLogic
            .summaryProgressFromRecorded(
                generatedParts = 27, totalParts = 27,
                playedPart = 10, currentPart = 11)
        assertEquals(
            "要約を再生中：全27パートのうち、いま11番目",
            playingGeneratedDone.displayText())
        assertEquals("要約 再生中", playingGeneratedDone.chipText())
        assertEquals(10, playingGeneratedDone.barParts)
        // 1本目再生中 (聞き終えた数0) から再生中表示になる。
        val firstPart = VoiceAutoplayLogic
            .summaryProgressFromRecorded(
                generatedParts = 2, totalParts = 7,
                playedPart = 0, currentPart = 1)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.PLAYING,
            firstPart.phase)
        assertEquals(
            "要約を再生中：全7パートのうち、いま1番目",
            firstPart.displayText())
        assertEquals(0, firstPart.barParts)
        // 状態GET間隔は生成中だけ3秒、生成完了後は15秒。
        assertEquals(
            3_000L,
            VoiceAutoplayLogic.summaryStatusIntervalMs(2, 7, false))
        assertEquals(
            3_000L,
            VoiceAutoplayLogic.summaryStatusIntervalMs(0, 0, false))
        assertEquals(
            15_000L,
            VoiceAutoplayLogic.summaryStatusIntervalMs(7, 7, false))
        assertEquals(
            15_000L,
            VoiceAutoplayLogic.summaryStatusIntervalMs(2, 7, true))
        val done = VoiceAutoplayLogic.summaryProgress(
            emptyList(), emptySet(), "req-1",
            playedPart = 27, recordedTotal = 27)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.DONE,
            done.phase)
        assertEquals("要約を聞き終えたよ", done.displayText())
        assertEquals("要約完了", done.chipText())
        assertEquals(27, done.barParts)
        // 記録済み値だけ（常駐通知側）でも同じ表示になる。
        val recorded = VoiceAutoplayLogic
            .summaryProgressFromRecorded(
                generatedParts = 10, totalParts = 27,
                playedPart = 0)
        assertEquals("要約 作成中", recorded.chipText())
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.GENERATING,
            recorded.phase)
    }

    @Test fun summaryProgressStyleOnlyOnApi36WithKnownTotal() {
        // sub 5404: ProgressStyle は API 36 以上かつ総数確定の
        // 時だけ。総数未確定では従来の不定バーのまま。
        val generating = VoiceAutoplayLogic
            .summaryProgressFromRecorded(
                generatedParts = 10, totalParts = 27,
                playedPart = 0)
        assertTrue(
            VoiceAutoplayLogic.shouldUseSummaryProgressStyle(
                36, generating))
        assertTrue(
            VoiceAutoplayLogic.shouldUseSummaryProgressStyle(
                37, generating))
        assertFalse(
            VoiceAutoplayLogic.shouldUseSummaryProgressStyle(
                35, generating))
        val creating = VoiceAutoplayLogic
            .summaryProgressFromRecorded(
                generatedParts = 0, totalParts = 0,
                playedPart = 0)
        assertFalse(
            VoiceAutoplayLogic.shouldUseSummaryProgressStyle(
                36, creating))
        assertFalse(
            VoiceAutoplayLogic.shouldUseSummaryProgressStyle(
                36, null))
        // v4.0.64: セグメントは聞いた数専用。生成中は0、
        // 再生中は再生済みが現在位置（生成済みでは進めない）。
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressStyleSpec(27, 0),
            VoiceAutoplayLogic.summaryProgressStyleSpec(generating))
        val playing = VoiceAutoplayLogic
            .summaryProgressFromRecorded(
                generatedParts = 12, totalParts = 27,
                playedPart = 10)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressStyleSpec(27, 10),
            VoiceAutoplayLogic.summaryProgressStyleSpec(playing))
        // 聞き終えた数が総数を超えて記録されていても総数で止まる。
        val overPlayed = VoiceAutoplayLogic
            .summaryProgressFromRecorded(
                generatedParts = 27, totalParts = 27,
                playedPart = 99)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressStyleSpec(27, 27),
            VoiceAutoplayLogic.summaryProgressStyleSpec(overPlayed))
    }

    @Test fun summaryProgressRelayCountsBeforeClipsArrive() {
        // v4.0.64: 中継の total_parts / generated_parts があれば
        // クリップが1つも届く前から「音声 n/m」になる。
        val split = VoiceAutoplayLogic.summaryProgress(
            emptyList(), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0,
            relayTotalParts = 7, relayGeneratedParts = 0)
        assertEquals(
            VoiceAutoplayLogic.SummaryProgressPhase.GENERATING,
            split.phase)
        assertEquals(
            "要約を作成中（全7パートのうち0パート分できた）",
            split.displayText())
        assertEquals("要約 作成中", split.chipText())
        val generating = VoiceAutoplayLogic.summaryProgress(
            emptyList(), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0,
            relayTotalParts = 7, relayGeneratedParts = 2)
        assertEquals("要約 作成中", generating.chipText())
        assertEquals(
            "要約を作成中（全7パートのうち2パート分できた）",
            generating.displayText())
        assertEquals(2, generating.generatedParts)
        assertEquals(7, generating.totalParts)
    }

    @Test fun summaryProgressRelayMissingFallsBackToClips() {
        // 予備・旧中継で total/generated が欠落・null の時は
        // クリップの summary_part / summary_total で数える。
        fun part(n: Int, total: Int) = VoiceClip(
            "part-$n", "part-$n", 1000L, 100L,
            VoiceAutoplayLogic.KIND_QUEUE_SUMMARY, 0L,
            summaryRequestId = "req-1",
            summaryPart = n, summaryTotal = total)
        val fallback = VoiceAutoplayLogic.summaryProgress(
            listOf(part(1, 7), part(2, 7)), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0,
            relayTotalParts = null, relayGeneratedParts = null)
        assertEquals("要約 作成中", fallback.chipText())
        // 片方だけ来た場合も、もう片方はクリップ側で補う。
        val totalOnly = VoiceAutoplayLogic.summaryProgress(
            listOf(part(2, 7)), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0,
            relayTotalParts = 7, relayGeneratedParts = null)
        assertEquals("要約 作成中", totalOnly.chipText())
        val generatedOnly = VoiceAutoplayLogic.summaryProgress(
            listOf(part(1, 7)), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0,
            relayTotalParts = null, relayGeneratedParts = 3)
        assertEquals("要約 作成中", generatedOnly.chipText())
        assertEquals(
            "要約を作成中（全7パートのうち3パート分できた）",
            generatedOnly.displayText())
    }

    @Test fun summaryProgressCountsNeverGoBackwards() {
        // 中継・クリップ・記録のどれが小さくても大きい方を残す。
        fun part(n: Int, total: Int) = VoiceClip(
            "part-$n", "part-$n", 1000L, 100L,
            VoiceAutoplayLogic.KIND_QUEUE_SUMMARY, 0L,
            summaryRequestId = "req-1",
            summaryPart = n, summaryTotal = total)
        val staleRelay = VoiceAutoplayLogic.summaryProgress(
            listOf(part(3, 7)), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 7,
            recordedGenerated = 5,
            relayTotalParts = 7, relayGeneratedParts = 2)
        assertEquals(5, staleRelay.generatedParts)
        assertEquals("要約 作成中", staleRelay.chipText())
        val smallerRelayTotal = VoiceAutoplayLogic.summaryProgress(
            listOf(part(3, 7)), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0,
            relayTotalParts = 5, relayGeneratedParts = 3)
        assertEquals(7, smallerRelayTotal.totalParts)
        // 生成済みが総数を超えて来ても総数で止まる。
        val overGenerated = VoiceAutoplayLogic.summaryProgress(
            emptyList(), emptySet(), "req-1",
            playedPart = 0, recordedTotal = 0,
            relayTotalParts = 7, relayGeneratedParts = 99)
        assertEquals(7, overGenerated.generatedParts)
        assertEquals("要約 作成中", overGenerated.chipText())
    }

    @Test fun summaryProgressBarOnlyCountsHeardParts() {
        // バー・セグメントは聞いた数専用。生成で進まず、
        // 再生開始で後ろへ戻らない（単調に増えるだけ）。
        val sequence = listOf(
            // 生成中: 音声が増えてもバーは0。
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 2, totalParts = 7, playedPart = 0),
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 5, totalParts = 7, playedPart = 0),
            // 再生開始後: 聞いた数だけ増える。
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 5, totalParts = 7, playedPart = 1),
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 7, totalParts = 7, playedPart = 3),
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 7, totalParts = 7, playedPart = 7))
        assertEquals(
            listOf(0, 0, 1, 3, 7),
            sequence.map { it.barParts })
        assertEquals(
            listOf(0, 0, 1, 3, 7),
            sequence.map {
                VoiceAutoplayLogic
                    .summaryProgressStyleSpec(it).currentPart
            })
        assertEquals(
            listOf(
                "要約 作成中", "要約 作成中", "要約 再生中",
                "要約 再生中", "要約完了"),
            sequence.map { it.chipText() })
    }

    @Test fun summaryProgressTextsNeverContainPercent() {
        // 全段階で割合表示を出さない（本文・チップとも）。
        val all = listOf(
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 0, totalParts = 0, playedPart = 0),
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 2, totalParts = 7, playedPart = 0),
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 5, totalParts = 7, playedPart = 3),
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 7, totalParts = 7, playedPart = 3),
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                generatedParts = 7, totalParts = 7, playedPart = 7))
        for (progress in all) {
            assertFalse(progress.displayText().contains("%"))
            assertFalse(progress.chipText().contains("%"))
        }
        assertEquals(
            "次のパートを作成中",
            all[2].displayText())
    }

    @Test fun endSummaryButtonOnlyWhileSummaryActive() {
        // sub 5394 追加要望: 「要約を終わる」は要約進行中だけ。
        val show = VoiceAutoplayLogic::shouldShowEndSummaryButton
        assertTrue(show("summary", "req-1"))
        assertFalse(show("summary", null))
        assertFalse(show("summary", "  "))
        assertFalse(show("pending", "req-1"))
        assertFalse(show("hold", "req-1"))
        assertFalse(show("none", null))
        assertFalse(show(null, null))
    }

    @Test fun endingSummaryStopsRemainingPartsButNotNormalClips() {
        // sub 5394 追加要望: 要約を終わらせた後の状態
        // （decision=none・進行中IDなし・墓標あり）では残り
        // パートも遅着パートも開始されず、孤児片付けへ回る。
        // 通常クリップは止まらない。
        val now = 1_700_000_000_000L
        val part = VoiceClip(
            "part-9", "part-9", 1000L, 100L,
            VoiceAutoplayLogic.KIND_QUEUE_SUMMARY, now,
            summaryRequestId = "req-1",
            summaryPart = 9, summaryTotal = 27)
        val filler = VoiceClip(
            "filler", "filler", 1000L, 100L,
            VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER, now,
            summaryRequestId = "req-1")
        val normal = VoiceClip("normal-1", "normal-1", 1000L, 100L)
        val tombstones = setOf("req-1")
        for (clip in listOf(part, filler)) {
            assertFalse(
                VoiceAutoplayLogic.shouldStartClip(
                    clip, "none", null, tombstones,
                    abortPending = false, abortStartedAtMs = 0L,
                    nowMs = now))
            assertEquals(
                VoiceAutoplayLogic.OrphanSummaryAction.CLEANUP,
                VoiceAutoplayLogic.orphanSummaryAction(
                    clip, null, now, tombstones))
        }
        // GET定期同期で同じIDが再び来ても墓標で採用しない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption
                .BLOCKED_TOMBSTONE,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-1", "none", null, tombstones))
        // 通常クリップは要約終了の影響を受けない。
        assertTrue(
            VoiceAutoplayLogic.shouldStartClip(
                normal, "none", null, tombstones,
                abortPending = false, abortStartedAtMs = 0L,
                nowMs = now))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.NOT_SUMMARY,
            VoiceAutoplayLogic.summaryGate("none", false))
    }

    @Test fun manualPauseResumeAfterEightSecondsPromptsForBacklog() {
        // sub 4845: 8秒以上止めて再開したら溜まった分の確認へ。
        // 短い一時停止は確認を挟まず続きを流す。
        val speaker = VoiceAutoplayLogic.VoiceMode.SPEAKER
        val paused = VoiceAutoplayLogic.AudibleSnapshot(
            VoiceAutoplayLogic.Decision.HOLD_MANUAL_PAUSE, true, speaker)
        val playing = VoiceAutoplayLogic.AudibleSnapshot(
            VoiceAutoplayLogic.Decision.PLAY, true, speaker)
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.AUDIBLE_RESTORED,
            VoiceAutoplayLogic.audibleTrigger(
                paused, playing, inaudibleMs = 60_000L,
                earphoneAbsentMs = 0L))
        assertEquals(
            null,
            VoiceAutoplayLogic.audibleTrigger(
                paused, playing, inaudibleMs = 3_000L,
                earphoneAbsentMs = 0L))
    }

    @Test fun playbackKindAndRemainingText() {
        // sub 5400: 再生中通知は本文を出さず種別と残り件数だけ。
        fun clip(kind: String?) = VoiceClip(
            id = "x", label = "本文は出さない", durationMs = 1_000L,
            bytes = 1L, kind = kind)
        assertEquals("要約",
            VoiceAutoplayLogic.playbackKindLabel(
                clip(VoiceAutoplayLogic.KIND_QUEUE_SUMMARY)))
        assertEquals("通常の声",
            VoiceAutoplayLogic.playbackKindLabel(clip(null)))
        assertEquals("声",
            VoiceAutoplayLogic.playbackKindLabel(null))
        assertEquals("通常の声・残り約3件",
            VoiceAutoplayLogic.playbackRemainingText(clip(null), 3))
        assertEquals("通常の声",
            VoiceAutoplayLogic.playbackRemainingText(clip(null), 0))
        assertEquals("通常の声",
            VoiceAutoplayLogic.playbackRemainingText(clip(null), -1))
    }

    @Test fun foregroundButtonEnsuresForegroundWhenNotStarted() {
        // sub 5401 罠1: 前景化失敗状態で通知ボタンを押すと落ちる
        // ため、前景ボタン操作の入口で前景化を呼び直す。
        val f = VoiceAutoplayLogic::shouldEnsureForegroundBeforeButtonAction
        assertEquals(true, f(true, false))
        assertEquals(false, f(true, true))
        assertEquals(false, f(false, false))
        assertEquals(false, f(false, true))
    }

    @Test fun pauseButtonCarriesTargetStateAndSeparateRequestCode() {
        // sub 5401 罠2: 反転でなく目標状態。古い表示を押しても
        // 表示どおりに動くよう、一時停止と再開で requestCode を分ける。
        assertEquals(true, VoiceAutoplayLogic.pauseButtonTargetPaused(false))
        assertEquals(false, VoiceAutoplayLogic.pauseButtonTargetPaused(true))
        val code = VoiceAutoplayLogic::pauseButtonRequestCode
        assertEquals(18, code(true, 18, 19))
        assertEquals(19, code(false, 18, 19))
    }

    @Test fun handsFreeSessionOnlyWhileActuallyPlaying() {
        // sub 5559 レビュー修正: 手動一時停止中もセッションが
        // 有効なままだとインカム／イヤホンのボタンが吸われ続け
        // 他アプリに戻らない。鳴っている間だけ有効で、一時停止・
        // 通話中・停止中は無効（ボタンを手放す）。
        val active = VoiceAutoplayLogic::handsFreeSessionActive
        assertTrue(active(true, false, false))
        assertFalse(active(true, true, false))
        assertFalse(active(true, false, true))
        assertFalse(active(true, true, true))
        assertFalse(active(false, false, false))
        assertFalse(active(false, true, false))
    }

    @Test fun manualResumeWithFocusPauseStillResumes() {
        // sub 5400: フォーカス停止（他メディア）が重なった手動
        // 一時停止からの再開。フォーカス要求は手放し済みで
        // GAIN が来ないため、待たずに取り直して再開する。
        val action = VoiceAutoplayLogic::manualResumeAction
        val resume = VoiceAutoplayLogic.ManualResumeAction.RESUME_NOW
        assertEquals(resume, action(true, true, true))
        assertEquals(resume, action(true, true, false))
        assertEquals(resume, action(true, false, true))
        // マナー・音量0等の保留条件だけなら止めたまま待つ。
        assertEquals(
            VoiceAutoplayLogic.ManualResumeAction.WAIT_FOR_CONDITION,
            action(true, false, false))
        // 止めたクリップが無ければ通知を畳むだけ。
        assertEquals(
            VoiceAutoplayLogic.ManualResumeAction.NO_CLIP,
            action(false, true, true))
        assertEquals(
            VoiceAutoplayLogic.ManualResumeAction.NO_CLIP,
            action(false, false, false))
    }

    @Test fun manualPauseResumeNeedsPromptUsesPersistedDuration() {
        // sub 5136: 再起動・画面スリープをまたいでも、止めて
        // いた長さで再開時の確認が決まる。開始時刻不明は
        // 長かった扱い（fail-closed）、短い停止は確認なし。
        val needs = VoiceAutoplayLogic::manualPauseResumeNeedsPrompt
        assertTrue(needs(1_000L, 61_000L, 0L))
        assertTrue(needs(1_000L, 9_000L, 0L))
        assertFalse(needs(1_000L, 4_000L, 0L))
        // 設定画面が先に保存した経路（開始時刻は消え、直近の
        // 長さだけ残る）でも同じ判定になる。
        assertTrue(needs(0L, 61_000L, 60_000L))
        assertFalse(needs(0L, 4_000L, 3_000L))
        // 旧版からの一時停止（開始時刻も長さも不明）は確認へ。
        assertTrue(needs(0L, 61_000L, -1L))
        assertTrue(needs(0L, 61_000L, 0L))
        // 件数が多い時は要約へ誘導する文になる。
        assertEquals(
            "数が多いから要約がおすすめだよ",
            VoiceAutoplayLogic.queuePromptGuidanceText(15))
        assertEquals(
            "要約もできるよ",
            VoiceAutoplayLogic.queuePromptGuidanceText(3))
    }

    @Test fun screenOffWakeLockOnlyWhileAudibleAndScreenOff() {
        // sub 5142: 画面スリープ中も普通に流す保持は、画面OFF
        // かつ聞こえる状態の時だけ。手動一時停止・マナー等・
        // 声オフ・画面ONでは保持せず電池を食わない。
        val hold = VoiceAutoplayLogic::shouldHoldScreenOffWakeLock
        val play = VoiceAutoplayLogic.Decision.PLAY
        assertTrue(hold(true, play, false))
        assertFalse(hold(true, play, true))
        assertFalse(hold(false, play, false))
        for (decision in VoiceAutoplayLogic.Decision.values()) {
            if (decision != play) {
                assertFalse(hold(true, decision, false))
            }
        }
        assertTrue(
            VoiceAutoplayLogic.SCREEN_OFF_WAKE_LOCK_TIMEOUT_MS > 15_000L)
    }

    @Test fun periodicPollDedupesHandlerAndAlarm() {
        // sub 5142: Handler周期と起床アラームが重なっても
        // 中継読み取りを増やさない。初回と間隔が空いた回は通す。
        val skip = { last: Long, now: Long ->
            VoiceAutoplayLogic.shouldSkipPeriodicPoll(last, now)
        }
        assertFalse(skip(0L, 100_000L))
        assertTrue(skip(100_000L, 105_000L))
        assertTrue(skip(100_000L, 109_999L))
        assertFalse(skip(100_000L, 110_000L))
        assertFalse(skip(100_000L, 115_000L))
        assertFalse(skip(100_000L, 90_000L))
        assertEquals(
            "除外済み",
            VoiceAutoplayLogic.batteryOptimizationLabel(true))
        assertEquals(
            "未除外",
            VoiceAutoplayLogic.batteryOptimizationLabel(false))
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
        // sub 4045: 未承認分には長く待っても付けない。
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            clip(10 * 60_000), emptySet(), now))
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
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

    // ---- sub 5406: 朝ブリーフィング優先再生 ----

    @Test fun morningClipKindAndLabel() {
        val morning = clip(
            "morning", VoiceAutoplayLogic.KIND_MORNING_BRIEFING)
        assertEquals(
            "morning_briefing",
            VoiceAutoplayLogic.KIND_MORNING_BRIEFING)
        assertTrue(VoiceAutoplayLogic.isMorningClip(morning))
        assertFalse(VoiceAutoplayLogic.isNormalClip(morning))
        assertFalse(VoiceAutoplayLogic.isSummaryRelatedClip(morning))
        assertEquals(
            "朝ブリーフィング",
            VoiceAutoplayLogic.playbackKindLabel(morning))
        assertFalse(VoiceAutoplayLogic.isMorningClip(clip("normal")))
    }

    @Test fun morningClipIsSelectedBeforeSummaryAndNormal() {
        // 要約進行中（繋ぎ声・パートが届いている）でも、再生
        // 選択では朝ブリーフィングが先に選ばれる。呼び出し側は
        // 要約ブロックより前に selectNextMorningClip を試す。
        val clips = listOf(
            summaryClip(
                "filler", VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER,
                requestId = null),
            summaryClip("part1", part = 1, total = 2),
            clip("normal"),
            clip("morning", VoiceAutoplayLogic.KIND_MORNING_BRIEFING)
        )
        assertEquals("morning",
            VoiceAutoplayLogic.selectNextMorningClip(
                clips, emptySet(), emptySet(), true)?.id)
        // 朝ブリーフィングを流し終えたら要約の続きが選ばれる。
        assertNull(VoiceAutoplayLogic.selectNextMorningClip(
            clips, setOf("morning"), emptySet(), true))
        assertEquals("filler",
            VoiceAutoplayLogic.selectNextSummaryClip(
                clips, setOf("morning"), "req-1", emptySet(), true)?.id)
        // 要約が無い通常時も通常クリップより先に選ばれ、通常
        // 選択の側では朝ブリーフィングは選ばれない。
        assertEquals("normal",
            VoiceAutoplayLogic.selectNextNormalClip(
                clips, emptySet(), emptySet(), true, emptySet())?.id)
        // 失敗除外中・イヤホン切断保留中は選ばれず後続を塞がない。
        assertNull(VoiceAutoplayLogic.selectNextMorningClip(
            clips, emptySet(), emptySet(), true,
            excludeIds = setOf("morning")))
        assertNull(VoiceAutoplayLogic.selectNextMorningClip(
            clips, emptySet(), setOf("morning"), false))
        assertEquals("morning",
            VoiceAutoplayLogic.selectNextMorningClip(
                clips, emptySet(), setOf("morning"), true)?.id)
    }

    @Test fun morningClipIsNotPromptOrHoldTarget() {
        // キュー確認（流す／要約／削除）の対象・保留合流・要約後
        // 放出計画・時刻アナウンスに入らない。確認待ちで朝
        // ブリーフィングが止まらないための前提。
        val morning = clip(
            "morning", VoiceAutoplayLogic.KIND_MORNING_BRIEFING,
            createdAtMs = 1_000L)
        val backlog = clip("backlog", createdAtMs = 1_000L)
        val clips = listOf(morning, backlog)
        assertEquals(listOf("backlog"),
            VoiceAutoplayLogic.pendingNormalClips(clips, emptySet())
                .map { it.id })
        assertEquals(listOf("backlog"),
            VoiceAutoplayLogic.queuePromptCandidateIds(
                clips, emptyMap(), emptySet(), emptySet(),
                audiblePeriodStartedAtMs = 5_000L))
        // 期間開始不明（fail-closed）でも朝ブリーフィングは入らない。
        assertEquals(listOf("backlog"),
            VoiceAutoplayLogic.queuePromptCandidateIds(
                clips, emptyMap(), emptySet(), emptySet(), 0L))
        assertEquals(listOf("backlog"),
            VoiceAutoplayLogic.pendingPromptMergeIds(
                clips, playedIds = emptySet(),
                heldIds = emptySet(), approvedIds = emptySet()))
        assertEquals(emptySet<String>(),
            VoiceAutoplayLogic.pendingPromptBlockedIds(
                listOf(morning), approvedIds = emptySet(),
                promptStartedAtMs = 2_000L,
                audiblePeriodStartedAtMs = 5_000L))
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            clips, heldOriginalIds = emptySet(),
            approvedIds = emptySet(),
            summaryStartedAtMs = 500L, nowMs = 600_000L)
        assertFalse("morning" in plan.autoIds)
        assertFalse("morning" in plan.promptIds)
        assertFalse("morning" in plan.foldedIds)
        assertFalse(VoiceAutoplayLogic.shouldAnnounceClipTime(
            morning, setOf("morning"), 1_000L + 60 * 60_000L))
    }

    @Test fun drainContinuesForMorningClip() {
        // 予備側に朝ブリーフィングが残っている間は drain を
        // 終えない。イヤホン保留中だけは再接続で再開するので
        // 終了してよい。保留集合に入っていても流れる側なので
        // 終了を妨げる。
        val morning = clip(
            "morning", VoiceAutoplayLogic.KIND_MORNING_BRIEFING)
        assertFalse(drainDrained(listOf(morning)))
        assertFalse(drainDrained(
            listOf(morning), heldIds = setOf("morning")))
        assertTrue(drainDrained(
            listOf(morning), earphoneHoldIds = setOf("morning"),
            hasEarphones = false))
        assertTrue(drainDrained(
            listOf(morning), playedIds = setOf("morning")))
    }

    @Test fun summaryMissingPartBlocksLaterParts() {
        // sub 4030: part2 が欠けて part3 だけ届いたら、黙って
        // 飛ばさず part3 を流さない。繋ぎ声は流してよい。
        val clips = listOf(
            summaryClip(
                "filler", VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER),
            summaryClip("part3", part = 3, total = 3)
        )
        assertEquals(2, VoiceAutoplayLogic.summaryMissingPart(
            clips, emptySet(), "req-1", playedPart = 1))
        assertEquals("filler",
            VoiceAutoplayLogic.selectNextSummaryClip(
                clips, emptySet(), "req-1", emptySet(), true,
                playedPart = 1)?.id)
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            clips, setOf("filler"), "req-1", emptySet(), true,
            playedPart = 1))
        // 期待パートが届けば通常どおり流れる。
        val arrived = clips + summaryClip("part2", part = 2, total = 3)
        assertNull(VoiceAutoplayLogic.summaryMissingPart(
            arrived, setOf("filler"), "req-1", playedPart = 1))
        assertEquals("part2",
            VoiceAutoplayLogic.selectNextSummaryClip(
                arrived, setOf("filler"), "req-1", emptySet(), true,
                playedPart = 1)?.id)
        // 期待パートの取得失敗（除外中）でも後続へ進まない。
        assertEquals(2, VoiceAutoplayLogic.summaryMissingPart(
            arrived, setOf("filler"), "req-1", playedPart = 1,
            excludeIds = setOf("part2")))
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            arrived, setOf("filler"), "req-1", emptySet(), true,
            excludeIds = setOf("part2"), playedPart = 1))
        // まだ何も届いていない生成待ちは欠落ではない。
        assertNull(VoiceAutoplayLogic.summaryMissingPart(
            emptyList(), emptySet(), "req-1", playedPart = 1))
        // playedPart 不明（旧呼び出し）では判定しない。
        assertNull(VoiceAutoplayLogic.summaryMissingPart(
            clips, emptySet(), "req-1", playedPart = -1))
    }

    @Test fun summaryMetricsFormatCoversAllItems() {
        val m = VoiceAutoplayLogic.SummaryMetrics("req-1", 1_000L)
        m.onDeferred(3)
        m.onDeferred(7)
        m.onMissing(2)
        m.onMissing(2)
        m.onWaitStart(2_000L)
        m.onWaitStart(3_000L)
        // 合図開始で生成待ちが閉じる。
        m.onClipStart(isFiller = true, nowMs = 6_000L)
        m.onClipEnd(isFiller = true, nowMs = 10_000L)
        m.onClipStart(isFiller = false, nowMs = 25_000L)
        m.onClipEnd(isFiller = false, nowMs = 40_000L)
        m.onComplete(41_000L)
        assertEquals(1, m.waitCount)
        assertEquals(4_000L, m.waitTotalMs)
        assertEquals(1, m.gapCount)
        assertEquals(15_000L, m.gapMaxMs)
        assertEquals(7, m.deferredMax)
        assertEquals(1, m.missingCount)
        val text = m.format(41_000L)
        assertTrue(text.contains("合図まで5秒"))
        assertTrue(text.contains("本文1文目まで24秒"))
        assertTrue(text.contains("文間無音 合計15秒 最大15秒 1回"))
        assertTrue(text.contains("生成待ち 合計4秒 1回"))
        assertTrue(text.contains("保留中7件（最大7件）"))
        assertTrue(text.contains("欠落1件"))
        assertTrue(text.contains("総40秒（完了）"))
    }

    @Test fun summaryCompletionNeedsFinalPartCount() {
        // v4.0.41: 確定パート数が来ればそれを正とし、来ない
        // 旧中継では total / 60秒猶予を保険として残す両立形。
        // 確定した全番号を再生し終え、未再生パートが無ければ
        // 完了する。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = 2))
        // 途中パートだけでは完了しない（playedPart>0 でも確定数
        // 未満なら、done で未再生が一覧に無くても完了にしない。
        // 後続パートの遅着を墓標で弾かないため）。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = 2))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = true, status = "pending",
            finalPartCount = 2))
        // done でも未再生パートが残っていれば完了しない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = true, status = "done",
            finalPartCount = 2))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = true, status = "done",
            finalPartCount = 2))
        // 確定数が total より多ければ確定数が正（total 到達でも
        // 完了にしない）。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = 3))
        // 確定0件で done なら、1パートも聞いていなくても即完了
        // する（trailing 連鎖分。sub 5452 の排他停滞を解く）。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = 0))
        // 確定0件でも done でなければ完了にしない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "pending",
            finalPartCount = 0))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = null,
            finalPartCount = 0))
        // 確定0件でも未再生パートが実在すれば先に聞く。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = true, status = "done",
            finalPartCount = 0))
        // 確定数が正で未再生が一覧に無くても、聞いていない
        // 番号が残る間は完了にしない（猶予経過でも同じ）。
        val doneAt = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        assertEquals(60_000L, grace)
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = 3,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace))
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

    @Test fun summaryCompletionFallbackWhenFinalCountUnknown() {
        // v4.0.41 確認点②: 確定数不明（旧中継）では、total
        // 既知なら playedPart >= total の時だけ完了し、total
        // 未知なら60秒猶予で完了する。
        val doneAt = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        // playedPart>0・total既知・total未満は、done で未再生が
        // 一覧に無く猶予が満了していても完了にしない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace))
        // playedPart=0 でも total 既知なら同じ（実在する番号を
        // 猶予で墓標化しない）。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 3,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace))
        // total 到達で完了する（状態取得不要だった従来経路）。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false, status = null,
            finalPartCount = null))
        // total 未知は60秒猶予: 起点なし・満了前は完了せず、
        // 満了で完了する。playedPart>0 でも同じ。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace - 1))
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace))
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace))
        // done でなければ猶予は進まない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "pending",
            finalPartCount = null,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = null,
            finalPartCount = null,
            doneFirstSeenAtMs = doneAt, nowMs = doneAt + grace))
    }

    @Test fun parseSummaryRequestStatusReadsFinalPartCount() {
        // v4.0.41: final_part_count の有無で確定／未確定を分ける。
        val doneZero = VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"id":"req-1","status":"done","final_part_count":0}""")
        assertEquals("done", doneZero.status)
        assertEquals(0, doneZero.finalPartCount)
        val doneTwo = VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":2}""")
        assertEquals(2, doneTwo.finalPartCount)
        // JSON null・欠落は未確定（null）。保険判定へ倒す。
        val nullFinal = VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":null}""")
        assertEquals("done", nullFinal.status)
        assertNull(nullFinal.finalPartCount)
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done"}""").finalPartCount)
        // 壊れた応答・負数・文字列は不明へ倒す（fail-closed）。
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            "not json").status)
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            null).finalPartCount)
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":-1}""")
            .finalPartCount)
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":"2"}""")
            .finalPartCount)
    }

    @Test fun parseSummaryRequestStatusReadsTotalAndGenerated() {
        // v4.0.64: 進捗表示用の total_parts / generated_parts。
        // 完了判定の final_part_count とは別に読む。
        val generating = VoiceAutoplayLogic
            .parseSummaryRequestStatus(
                "{\"status\":\"generating\",\"total_parts\":7," +
                    "\"generated_parts\":2,\"final_part_count\":null}")
        assertEquals(7, generating.totalParts)
        assertEquals(2, generating.generatedParts)
        assertNull(generating.finalPartCount)
        // 本文分割直後は生成済み0が有効な値。
        val split = VoiceAutoplayLogic.parseSummaryRequestStatus(
            "{\"status\":\"generating\",\"total_parts\":7," +
                "\"generated_parts\":0}")
        assertEquals(7, split.totalParts)
        assertEquals(0, split.generatedParts)
        // 欠落・JSON null（旧中継・予備中継）は不明（null）で、
        // 表示はクリップ側の数え方へ戻る。
        val missing = VoiceAutoplayLogic
            .parseSummaryRequestStatus("{\"status\":\"generating\"}")
        assertNull(missing.totalParts)
        assertNull(missing.generatedParts)
        val explicitNull = VoiceAutoplayLogic
            .parseSummaryRequestStatus(
                "{\"total_parts\":null,\"generated_parts\":null}")
        assertNull(explicitNull.totalParts)
        assertNull(explicitNull.generatedParts)
        // 総数0は未確定、負数・文字列・小数は不明へ倒す。
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            "{\"total_parts\":0}").totalParts)
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            "{\"total_parts\":-1}").totalParts)
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            "{\"generated_parts\":\"2\"}").generatedParts)
        assertNull(VoiceAutoplayLogic.parseSummaryRequestStatus(
            "{\"generated_parts\":1.5}").generatedParts)
        // 取得失敗・壊れた応答でも両方null。
        val broken = VoiceAutoplayLogic
            .parseSummaryRequestStatus("not json")
        assertNull(broken.totalParts)
        assertNull(broken.generatedParts)
    }

    @Test fun summaryFetchFailureOverSixtySecondsDoesNotCompleteEarly() {
        // v4.0.41 ケース: 状態取得が60秒を超えて失敗し続けた後
        // 復旧しても、失敗中の経過時間を根拠に早期完了しない。
        // 取得失敗中は status / 確定数とも不明で猶予起点も
        // 消え、復旧後の観測から数え直す。
        val t0 = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        var firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                0L, "done", false, t0)
        assertEquals(t0, firstSeen)
        // 取得失敗（status=null）を挟むと起点は消える。
        firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                firstSeen, null, false, t0 + 30_000L)
        assertEquals(0L, firstSeen)
        // 60秒超の失敗を経て復旧: done だが確定数未確定。
        // 起点は復旧観測からで、その時点では完了しない。
        val recoveredUnknown = VoiceAutoplayLogic
            .parseSummaryRequestStatus(
                """{"status":"done","final_part_count":null}""")
        firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                firstSeen, recoveredUnknown.status, false,
                t0 + grace + 30_000L)
        assertEquals(t0 + grace + 30_000L, firstSeen)
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false,
            status = recoveredUnknown.status,
            finalPartCount = recoveredUnknown.finalPartCount,
            doneFirstSeenAtMs = firstSeen,
            nowMs = t0 + grace + 30_000L))
        // 復旧後に確定2件と分かれば確定数が正になり、猶予が
        // 満了してもパート未着・未再生の間は完了にしない。
        val recovered = VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":2}""")
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false,
            status = recovered.status,
            finalPartCount = recovered.finalPartCount,
            doneFirstSeenAtMs = firstSeen,
            nowMs = firstSeen + grace))
        val late = listOf(
            summaryClip("part1", part = 1, total = 2),
            summaryClip("part2", part = 2, total = 2))
        assertTrue(VoiceAutoplayLogic.hasUnplayedSummaryPart(
            late, emptySet(), "req-1"))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 2,
            hasUnplayedSummaryPart = true,
            status = recovered.status,
            finalPartCount = recovered.finalPartCount,
            doneFirstSeenAtMs = firstSeen,
            nowMs = firstSeen + grace))
        val first = VoiceAutoplayLogic.selectNextSummaryClip(
            late, emptySet(), "req-1", emptySet(), true,
            playedPart = 0)
        assertEquals("part1", first?.id)
        val second = VoiceAutoplayLogic.selectNextSummaryClip(
            late, setOf("part1"), "req-1", emptySet(), true,
            playedPart = 1)
        assertEquals("part2", second?.id)
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            late, setOf("part1", "part2"), "req-1", emptySet(),
            true, playedPart = 2))
        // 確定した全番号を聞き終えて初めて完了する。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false,
            status = recovered.status,
            finalPartCount = recovered.finalPartCount))
    }

    @Test fun summaryClipsFetchFailureResetsDoneGrace() {
        // v4.0.41 確認点①: status 取得だけ成功しパート一覧
        // （clips）取得が失敗した観測では、未再生有無が不明
        // なので猶予起点を消して数え直す。一覧取得失敗を
        // hasUnplayed=false と誤認して猶予を進めない。
        val t0 = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        var firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                0L, "done", false, t0)
        assertEquals(t0, firstSeen)
        // 一覧取得失敗: status=done が見えていても起点は消える。
        firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                firstSeen, "done", false, t0 + 30_000L,
                clipsFetchFailed = true)
        assertEquals(0L, firstSeen)
        // 失敗前の起点から60秒過ぎても完了しない。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        // 復旧後の観測から数え直し、満了で初めて完了する。
        firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                firstSeen, "done", false, t0 + grace)
        assertEquals(t0 + grace, firstSeen)
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = firstSeen,
            nowMs = t0 + grace + grace - 1))
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = firstSeen,
            nowMs = t0 + grace + grace))
        // 未再生パート出現でも起点は消える（従来どおり）。
        assertEquals(0L, VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                firstSeen, "done", true, t0 + grace))
    }

    @Test fun summaryFinalCountNeverShrinksForSameRequest() {
        // v4.0.42（くろこ先生レビュー）: 主で確定2件を観測
        // した後に予備が確定0件+doneを返しても、同一依頼の
        // 確定数はmax保持で減らさず、2件再生で初めて完了する。
        var storedRequestId: String? = null
        var storedCount: Int? = null
        fun observe(id: String, observed: Int?): Int? {
            val effective = VoiceAutoplayLogic
                .summaryFinalPartCountAfterObservation(
                    storedRequestId, storedCount, id, observed)
            if (effective != null) {
                storedRequestId = id
                storedCount = effective
            }
            return effective
        }
        assertEquals(2, observe("req-1", 2))
        // 予備の確定0件+doneでも2のまま・完了しない。
        val standby = VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":0}""")
        val effective = observe("req-1", standby.finalPartCount)
        assertEquals(2, effective)
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false,
            status = standby.status, finalPartCount = effective))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = false,
            status = standby.status, finalPartCount = effective))
        // 2件再生し終えて初めて完了する。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false,
            status = standby.status, finalPartCount = effective))
        // 大きい観測では増える。別依頼には流用しない。
        assertEquals(3, observe("req-1", 3))
        assertEquals(0, observe("req-2", 0))
        assertNull(observe("req-3", null))
    }

    @Test fun provisionalCompletionLatePartOnePlaysOnce() {
        // v4.0.42: 確定数不明・空一覧・60秒猶予だけで完了し
        // 仮墓標化した後、同じ依頼の1番パートが遅着したら
        // 一度だけ救済採用して再生できる。確定完了・通常墓標
        // の遅着は従来どおり片付ける。
        val t0 = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        val firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                0L, "done", false, t0)
        // 60秒空一覧で仮完了する（確定完了ではない）。
        assertTrue(VoiceAutoplayLogic
            .isProvisionalSummaryCompletion(
                playedPart = 0, total = 0,
                hasUnplayedSummaryPart = false, status = "done",
                finalPartCount = null,
                doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        // 確定0件・total到達・再生済みありは仮完了にしない。
        assertFalse(VoiceAutoplayLogic
            .isProvisionalSummaryCompletion(
                playedPart = 0, total = 0,
                hasUnplayedSummaryPart = false, status = "done",
                finalPartCount = 0,
                doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        assertFalse(VoiceAutoplayLogic
            .isProvisionalSummaryCompletion(
                playedPart = 1, total = 0,
                hasUnplayedSummaryPart = false, status = "done",
                finalPartCount = null,
                doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        val tombstones = setOf("req-1")
        val provisional = setOf("req-1")
        val latePart1 = summaryClip("late1", part = 1, total = 1)
        // 仮墓標の1番遅着は片付けず採用対象になる。
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.ADOPT,
            VoiceAutoplayLogic.orphanSummaryAction(
                latePart1, null, t0 + grace + 1_000L,
                tombstones, provisional))
        // 採用判定も通る（完了直後の none）。本人の選択は優先。
        assertTrue(VoiceAutoplayLogic.shouldAdoptOrphanSummaryPart(
            "none", false, false, tombstoned = true,
            isProvisionalTombstone = true))
        assertFalse(VoiceAutoplayLogic.shouldAdoptOrphanSummaryPart(
            "discard", false, false, tombstoned = true,
            isProvisionalTombstone = true))
        // 設定OFFの確認経路でも、パート実在時だけ救済する。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.PROMPT_FOR_CHOICE,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-1", "none", null, tombstones,
                autoPlayEnabled = false,
                provisionalPartPresent = true))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.BLOCKED_TOMBSTONE,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-1", "none", null, tombstones,
                autoPlayEnabled = false,
                provisionalPartPresent = false))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAnswerAction.ADOPT_EXISTING,
            VoiceAutoplayLogic.gateSummaryAnswerAction(
                "summary", "req-1", tombstones, provisional))
        // 救済採用で墓標ごと外れる想定: 開始ガードを通り、
        // 1番が選ばれて一度だけ再生できる。
        assertTrue(VoiceAutoplayLogic.shouldStartClip(
            latePart1, "summary", "req-1",
            tombstoneIds = emptySet(),
            abortPending = false, abortStartedAtMs = 0L,
            nowMs = t0 + grace + 2_000L))
        assertEquals("late1", VoiceAutoplayLogic
            .selectNextSummaryClip(
                listOf(latePart1), emptySet(), "req-1",
                emptySet(), true, playedPart = 0)?.id)
        // 再生後は通常完了（total到達）で通常墓標に戻り、
        // 同じ遅着が再び来ても片付ける（一度だけ）。
        assertFalse(VoiceAutoplayLogic
            .isProvisionalSummaryCompletion(
                playedPart = 1, total = 1,
                hasUnplayedSummaryPart = false, status = "done",
                finalPartCount = null,
                doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.CLEANUP,
            VoiceAutoplayLogic.orphanSummaryAction(
                latePart1, null, t0 + grace + 3_000L,
                tombstones, emptySet()))
        // 2番だけ・繋ぎ声だけでは救済しない。
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.CLEANUP,
            VoiceAutoplayLogic.orphanSummaryAction(
                summaryClip("late2", part = 2, total = 2), null,
                t0 + grace + 1_000L, tombstones, provisional))
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.CLEANUP,
            VoiceAutoplayLogic.orphanSummaryAction(
                summaryClip(
                    "filler",
                    VoiceAutoplayLogic.KIND_QUEUE_SUMMARY_FILLER),
                null, t0 + grace + 1_000L, tombstones, provisional))
    }

    @Test fun summaryFinalCountSurvivesRestartStandbyNull() {
        // v4.0.42（くろこ先生 v4.0.41 レビュー）: 主で確定2件
        // を観測して Prefs 保持した後に再起動し、予備が
        // final_part_count=null＋空一覧を返しても、保持した
        // 確定2件が正のままで60秒猶予では完了しない。
        val t0 = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        // 主観測: 確定2件を保持する。
        var storedRequestId: String? = null
        var storedCount: Int? = null
        val primary = VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":2}""")
        var effective = VoiceAutoplayLogic
            .summaryFinalPartCountAfterObservation(
                storedRequestId, storedCount, "req-1",
                primary.finalPartCount)
        assertEquals(2, effective)
        storedRequestId = "req-1"
        storedCount = effective
        // 再起動後、予備は null＋空一覧。nullでは消えない。
        val standby = VoiceAutoplayLogic.parseSummaryRequestStatus(
            """{"status":"done","final_part_count":null}""")
        effective = VoiceAutoplayLogic
            .summaryFinalPartCountAfterObservation(
                storedRequestId, storedCount, "req-1",
                standby.finalPartCount)
        assertEquals(2, effective)
        // 空一覧のまま60秒猶予が満了しても、確定2件未再生
        // なら完了しない（playedPart 0 でも1でも）。
        val firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                0L, standby.status, false, t0)
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false,
            status = standby.status, finalPartCount = effective,
            doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 0,
            hasUnplayedSummaryPart = false,
            status = standby.status, finalPartCount = effective,
            doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        // 全件再生して初めて完了する。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 0,
            hasUnplayedSummaryPart = false,
            status = standby.status, finalPartCount = effective,
            doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        // 別の依頼IDには保持値を流用しない（次の要約で消える
        // 前でもID不一致なら不明へ倒す）。
        assertNull(VoiceAutoplayLogic
            .summaryFinalPartCountAfterObservation(
                storedRequestId, storedCount, "req-2", null))
        // 同一依頼では小さい確定数で上書きしない（max保持）。
        assertEquals(2, VoiceAutoplayLogic
            .summaryFinalPartCountAfterObservation(
                storedRequestId, storedCount, "req-1", 0))
    }

    @Test fun summaryLateSecondPartCompletesOnlyAfterItPlays() {
        // v4.0.41 ケース: 確定2件で1番だけ再生済み。2番が未着の
        // 間も、遅着して未再生として残る間も完了にせず、遅着分
        // を再生し終えた後に完了する。
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = false,
            status = "done", finalPartCount = 2))
        val late = listOf(summaryClip("part2", part = 2, total = 2))
        assertTrue(VoiceAutoplayLogic.hasUnplayedSummaryPart(
            late, setOf("part1"), "req-1"))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 2,
            hasUnplayedSummaryPart = true,
            status = "done", finalPartCount = 2))
        assertEquals("part2", VoiceAutoplayLogic
            .selectNextSummaryClip(
                late, setOf("part1"), "req-1", emptySet(), true,
                playedPart = 1)?.id)
        assertFalse(VoiceAutoplayLogic.hasUnplayedSummaryPart(
            late, setOf("part1", "part2"), "req-1"))
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false,
            status = "done", finalPartCount = 2))
    }

    @Test fun summaryOnlySecondPartFirstDoesNotComplete() {
        // item16 sub5472 ケース①: playedPart=0 で2番だけ先に
        // 届き、確定2件でも完了にしない。1番が欠けている間は
        // 2番も先に流さず、1番の遅着後に順に拾う。
        val t0 = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        val onlySecond = listOf(
            summaryClip("part2", part = 2, total = 2))
        assertTrue(VoiceAutoplayLogic.hasUnplayedSummaryPart(
            onlySecond, emptySet(), "req-1"))
        assertEquals(1, VoiceAutoplayLogic.summaryMissingPart(
            onlySecond, emptySet(), "req-1", playedPart = 0))
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            onlySecond, emptySet(), "req-1", emptySet(), true,
            playedPart = 0))
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 2,
            hasUnplayedSummaryPart = true,
            status = "done", finalPartCount = 2,
            doneFirstSeenAtMs = t0, nowMs = t0 + grace))
        // 1番が遅着したら1番→2番の順に再生対象になる。
        val both = onlySecond +
            summaryClip("part1", part = 1, total = 2)
        assertNull(VoiceAutoplayLogic.summaryMissingPart(
            both, emptySet(), "req-1", playedPart = 0))
        assertEquals("part1", VoiceAutoplayLogic
            .selectNextSummaryClip(
                both, emptySet(), "req-1", emptySet(), true,
                playedPart = 0)?.id)
        assertEquals("part2", VoiceAutoplayLogic
            .selectNextSummaryClip(
                both, setOf("part1"), "req-1", emptySet(), true,
                playedPart = 1)?.id)
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false,
            status = "done", finalPartCount = 2))
    }

    @Test fun summaryPartAfterUnknownGraceExpiryIsPickedUp() {
        // item16 sub5472 ケース②: 確定数不明・空一覧で done
        // 猶予60秒が満了した後の観測でパートが届いたら、
        // 未再生の出現で猶予起点を消し、完了・墓標化せず
        // そのパートを拾う（checkSummaryComplete と同じく
        // 起点更新→完了判定の順で観測する）。
        val t0 = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        var firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                0L, "done", false, t0)
        assertEquals(t0, firstSeen)
        // 満了時刻の観測に遅着パートが入っている。
        val late = listOf(
            summaryClip("part1", part = 1, total = 1))
        val hasUnplayed = VoiceAutoplayLogic
            .hasUnplayedSummaryPart(late, emptySet(), "req-1")
        assertTrue(hasUnplayed)
        firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                firstSeen, "done", hasUnplayed, t0 + grace)
        assertEquals(0L, firstSeen)
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = hasUnplayed,
            status = "done", finalPartCount = null,
            doneFirstSeenAtMs = firstSeen, nowMs = t0 + grace))
        assertEquals("part1", VoiceAutoplayLogic
            .selectNextSummaryClip(
                late, emptySet(), "req-1", emptySet(), true,
                playedPart = 0)?.id)
        // 拾った分を聞き終えたら完了できる。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 1, total = 1,
            hasUnplayedSummaryPart = false,
            status = "done", finalPartCount = null))
    }

    @Test fun trailingSuspectRealPartsAdoptedInOrderOnce() {
        // v4.0.40 ケース2: 本物の要約が trailing 疑いになっても、
        // パート到着で救済採用され、順に1回ずつ再生対象になる。
        // 採用前は要約排他が立たず通常クリップも止まらない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.BLOCKED_TRAILING,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-real", "none", null, emptySet(),
                trailingSuspect = true))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.NOT_SUMMARY,
            VoiceAutoplayLogic.summaryGate("none", false))
        assertTrue(VoiceAutoplayLogic.shouldAdoptOrphanSummaryPart(
            "none", false, isTrailingSuspect = true,
            tombstoned = false))
        val parts = listOf(
            summaryClip("p2", requestId = "req-real", part = 2,
                total = 2),
            summaryClip("p1", requestId = "req-real", part = 1,
                total = 2))
        assertEquals("p1", VoiceAutoplayLogic
            .selectNextSummaryClip(
                parts, emptySet(), "req-real", emptySet(), true,
                playedPart = 0)?.id)
        assertEquals("p2", VoiceAutoplayLogic
            .selectNextSummaryClip(
                parts, setOf("p1"), "req-real", emptySet(), true,
                playedPart = 1)?.id)
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            parts, setOf("p1", "p2"), "req-real", emptySet(),
            true, playedPart = 2))
        // 最終パートまで聞けば完了し、通常へ戻る。
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 2, total = 2,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = 2))
    }

    @Test fun twoTrailingSuspectsDoNotStopNormalClips() {
        // v4.0.40 ケース3: trailing 疑いが2連続しても、どちらも
        // 採用されず要約排他は立たず、通常クリップは止まらない。
        // 疑い記録は複数件保持され、先の疑いが上書きされない
        // （Prefs は mergeSummaryTombstones で集合化する）。
        var suspects = emptyList<String>()
        suspects = VoiceAutoplayLogic.mergeSummaryTombstones(
            suspects, "req-t1")
        suspects = VoiceAutoplayLogic.mergeSummaryTombstones(
            suspects, "req-t2")
        assertEquals(listOf("req-t1", "req-t2"), suspects)
        for (id in suspects) {
            assertEquals(
                VoiceAutoplayLogic.GateSummaryAdoption
                    .BLOCKED_TRAILING,
                VoiceAutoplayLogic.gateSummaryAdoption(
                    id, "none", null, emptySet(),
                    trailingSuspect = id in suspects))
        }
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.NOT_SUMMARY,
            VoiceAutoplayLogic.summaryGate("none", false))
        assertFalse(VoiceAutoplayLogic
            .shouldDeferNonSummaryForSummary("none"))
        val clips = listOf(
            VoiceClip("normal-1", "one", 1000, 10),
            VoiceClip("normal-2", "two", 1000, 10))
        assertEquals(
            listOf("normal-1", "normal-2"),
            VoiceAutoplayLogic.clipsToPlay(clips, emptySet())
                .map { it.id })
    }

    @Test fun trailingSuspectAndTombstoneSurviveRestartWithoutReadopt() {
        // v4.0.41: 確定0件 done は猶予なしで即完了し、確定数
        // 不明では永続化された猶予起点が再起動をまたいでも
        // 巻き戻らない。trailing 疑い記録・完了時刻も Prefs
        // 永続化が正で、再採用判定が巻き戻らないことを固定する。
        val completedAt = 1_800_000_000_000L
        val grace =
            VoiceAutoplayLogic.SUMMARY_DONE_ZERO_PART_GRACE_MS
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false,
            status = "done", finalPartCount = 0))
        // 再起動後も起点は同じで、猶予満了で完了する（数え直し
        // で要約排他が延びない）。
        val firstSeen = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                completedAt, "done", false, completedAt + 30_000L)
        assertEquals(completedAt, firstSeen)
        assertFalse(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = firstSeen,
            nowMs = completedAt + grace - 1))
        assertTrue(VoiceAutoplayLogic.isSummaryComplete(
            playedPart = 0, total = 0,
            hasUnplayedSummaryPart = false, status = "done",
            finalPartCount = null,
            doneFirstSeenAtMs = firstSeen,
            nowMs = completedAt + grace))
        // 完了時刻が残っている間、再起動直後に現れた未処理
        // 依頼は trailing 疑いのまま再採用されない。
        assertTrue(VoiceAutoplayLogic
            .isTrailingGateSummaryCandidate(
                trigger = null, seenDuringActiveSummary = false,
                justCreated = false,
                lastSummaryCompletedAtMs = completedAt,
                nowMs = completedAt + 5 * 60_000L))
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.BLOCKED_TRAILING,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-t", "none", null, emptySet(),
                trailingSuspect = true))
        // 墓標化済み（完了済み）は再起動後も再採用しない。
        assertEquals(
            VoiceAutoplayLogic.GateSummaryAdoption.BLOCKED_TOMBSTONE,
            VoiceAutoplayLogic.gateSummaryAdoption(
                "req-done", "none", null, setOf("req-done"),
                trailingSuspect = false))
        assertFalse(VoiceAutoplayLogic.shouldAdoptOrphanSummaryPart(
            "none", false, isTrailingSuspect = true,
            tombstoned = true))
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

    @Test fun summaryModeDefersNonSummaryUntilPartArrives() {
        // sub 4020: 要約モード中は次のパートが無くても通常へ
        // 落とさず待つ（パート生成の隙に混じらせない）。
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.WAIT_FOR_PART,
            VoiceAutoplayLogic.summaryGate("summary", false))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.PLAY_SUMMARY,
            VoiceAutoplayLogic.summaryGate("summary", true))
        // 要約モードでなければ通常どおり（完了後は溜まった分が流れる）。
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.NOT_SUMMARY,
            VoiceAutoplayLogic.summaryGate("none", false))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.NOT_SUMMARY,
            VoiceAutoplayLogic.summaryGate("hold", false))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.NOT_SUMMARY,
            VoiceAutoplayLogic.summaryGate(null, true))
        assertTrue(VoiceAutoplayLogic
            .shouldDeferNonSummaryForSummary("summary"))
        assertFalse(VoiceAutoplayLogic
            .shouldDeferNonSummaryForSummary("pending"))
        assertFalse(VoiceAutoplayLogic
            .shouldDeferNonSummaryForSummary(null))
    }

    @Test fun greetingDeferredBySummaryDoesNotPromptAfterSummary() {
        // sub 4020 レビュー P1 回帰: 要約中に挨拶が後回しに
        // なり、要約完了後に挨拶が完了しても、挨拶後確認で
        // 溜まった通常音声を止めない。
        val date = "2026-12-18"
        // 要約中・挨拶未完了: 完了時に抑制印を付ける対象。
        assertTrue(VoiceAutoplayLogic
            .shouldSuppressGreetingPromptAfterSummary(
                pendingDate = date, completedDate = null,
                serviceDate = date))
        // 挨拶がまだ始まっていない／完了済みなら印は付けない
        // （要約の後に初めてつないだ挨拶の確認は消さない）。
        assertFalse(VoiceAutoplayLogic
            .shouldSuppressGreetingPromptAfterSummary(
                pendingDate = null, completedDate = null,
                serviceDate = date))
        assertFalse(VoiceAutoplayLogic
            .shouldSuppressGreetingPromptAfterSummary(
                pendingDate = date, completedDate = date,
                serviceDate = date))
        // 要約完了（decision=none）→挨拶完了後: 抑制印があれば
        // 確認を始めない。印が無ければ従来どおり始める。
        assertFalse(VoiceAutoplayLogic.shouldStartGreetingQueuePrompt(
            greetingEnabled = true, completedDate = date,
            promptDate = null, suppressDate = date,
            serviceDate = date, queueDecision = "none"))
        assertTrue(VoiceAutoplayLogic.shouldStartGreetingQueuePrompt(
            greetingEnabled = true, completedDate = date,
            promptDate = null, suppressDate = null,
            serviceDate = date, queueDecision = "none"))
        // 要約中は挨拶完了済みでも確認を重ねない。
        assertFalse(VoiceAutoplayLogic.shouldStartGreetingQueuePrompt(
            greetingEnabled = true, completedDate = date,
            promptDate = null, suppressDate = null,
            serviceDate = date, queueDecision = "summary"))
        // 挨拶生成待ちも抑制印があれば通常音声を止めない。
        val connected = 1_000_000L
        assertFalse(VoiceAutoplayLogic.shouldHoldNormalForGreeting(
            date, date, null, false, connected, connected + 60_000L,
            suppressDate = date))
        assertFalse(VoiceAutoplayLogic.isGreetingSequenceBlocking(
            true, date, null, date, connected, connected + 60_000L,
            12, suppressDate = date))
        // 別日の抑制印は効かない。
        assertTrue(VoiceAutoplayLogic.shouldHoldNormalForGreeting(
            date, date, null, false, connected, connected + 60_000L,
            suppressDate = "2026-12-17"))
    }

    @Test fun summaryStallAndBrokenStartRevertEarly() {
        // レビュー P2-2: startedAt<=0 は即 revert、進捗停滞は
        // 聞こえる状態で20分で revert、聞こえない間はしない。
        val started = 1_800_000_000_000L
        assertTrue(VoiceAutoplayLogic.shouldRevertSummary(
            "pending", 0L, started))
        assertTrue(VoiceAutoplayLogic.shouldRevertSummary(
            null, -1L, started))
        val stall = VoiceAutoplayLogic.SUMMARY_STALL_TIMEOUT_MS
        assertEquals(20 * 60_000L, stall)
        assertFalse(VoiceAutoplayLogic.shouldRevertSummary(
            "pending", started, started + stall - 1,
            lastProgressAtMs = started, audible = true))
        assertTrue(VoiceAutoplayLogic.shouldRevertSummary(
            "pending", started, started + stall,
            lastProgressAtMs = started, audible = true))
        assertFalse(VoiceAutoplayLogic.shouldRevertSummary(
            "pending", started, started + stall,
            lastProgressAtMs = started, audible = false))
        // 進捗が新しければ開始から長くても停滞にしない
        // （60分の上限は別に効く）。
        assertFalse(VoiceAutoplayLogic.shouldRevertSummary(
            "pending", started, started + 50 * 60_000L,
            lastProgressAtMs = started + 45 * 60_000L,
            audible = true))
    }

    @Test fun summaryFocusBlockResumesOrRevertsAfterTimeout() {
        // sub 4101: 他メディアがフォーカスを取ったら要約は
        // 一時停止して終了後に再開し、上限まで戻らなければ
        // 保留へ戻して通常音声を解放する。
        val started = 1_800_000_000_000L
        val timeout = VoiceAutoplayLogic
            .SUMMARY_FOCUS_BLOCK_TIMEOUT_MS
        assertEquals(5 * 60_000L, timeout)
        assertFalse(VoiceAutoplayLogic
            .isSummaryFocusBlockTimedOut(started, started + timeout - 1))
        assertTrue(VoiceAutoplayLogic
            .isSummaryFocusBlockTimedOut(started, started + timeout))
        assertFalse(VoiceAutoplayLogic
            .isSummaryFocusBlockTimedOut(0L, started + timeout))
        // 一時停止上限は要約だけ長く、通常は従来どおり90秒。
        assertEquals(timeout, VoiceAutoplayLogic.maxPauseTotalMs(true))
        assertEquals(90_000L, VoiceAutoplayLogic.maxPauseTotalMs(false))
        // 他メディアが鳴っている間はフォーカスを取り直さない
        // （ダッキングで重ねない）。止まったら3秒間隔で試す。
        assertFalse(VoiceAutoplayLogic
            .shouldRetryAudioFocus(true, 10_000L, 0L))
        assertFalse(VoiceAutoplayLogic
            .shouldRetryAudioFocus(false, 2_000L, 0L))
        assertTrue(VoiceAutoplayLogic
            .shouldRetryAudioFocus(false, 3_000L, 0L))
        assertFalse(VoiceAutoplayLogic
            .shouldRetryAudioFocus(false, 5_000L, 3_000L))
        assertTrue(VoiceAutoplayLogic
            .shouldRetryAudioFocus(false, 6_000L, 3_000L))
        // 一時割り込み・通話中は取り直さない (レビュー P1-1)。
        assertFalse(VoiceAutoplayLogic.shouldRetryAudioFocus(
            false, 6_000L, 0L, permanentLoss = false))
        assertFalse(VoiceAutoplayLogic.shouldRetryAudioFocus(
            false, 6_000L, 0L, inCall = true))
    }

    @Test fun earphoneHeldSummaryPartYieldsToNormalOnSpeaker() {
        // レビュー P2-3: 先頭パートがイヤホン保留なら後続を
        // 飛ばさず、通常音声へ譲る。生成待ちとは区別する。
        val clips = listOf(
            summaryClip("part1", part = 1, total = 2),
            summaryClip("part2", part = 2, total = 2),
            clip("normal")
        )
        // part1 保留・イヤホン無し: part2 を先に流さない。
        assertNull(VoiceAutoplayLogic.selectNextSummaryClip(
            clips, emptySet(), "req-1", setOf("part1"), false))
        assertTrue(VoiceAutoplayLogic
            .summaryBlockedOnlyByEarphoneHold(
                clips, emptySet(), "req-1", setOf("part1"), false))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate
                .YIELD_TO_NORMAL_EARPHONE_HOLD,
            VoiceAutoplayLogic.summaryGate(
                "summary", summaryNextPresent = false,
                blockedOnlyByEarphoneHold = true))
        // イヤホンがあれば通常どおり part1 から。
        assertEquals("part1", VoiceAutoplayLogic.selectNextSummaryClip(
            clips, emptySet(), "req-1", setOf("part1"), true)?.id)
        assertFalse(VoiceAutoplayLogic
            .summaryBlockedOnlyByEarphoneHold(
                clips, emptySet(), "req-1", setOf("part1"), true))
        // 未再生パートが無い（生成待ち）は譲らない。
        assertFalse(VoiceAutoplayLogic
            .summaryBlockedOnlyByEarphoneHold(
                listOf(clip("normal")), emptySet(), "req-1",
                emptySet(), false))
        assertEquals(
            VoiceAutoplayLogic.SummaryGate.WAIT_FOR_PART,
            VoiceAutoplayLogic.summaryGate(
                "summary", summaryNextPresent = false,
                blockedOnlyByEarphoneHold = false))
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
        // 明示切替ではないため同じセット抑制を迂回しない。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.AUDIBLE_RESTORED,
            VoiceAutoplayLogic.startQueuePromptTrigger(
                play, hasEarphones = false, heldCount = 3,
                queueDecision = "hold"))
        // sub 4045: 保留集合が空でも開始時は必ず立てる
        // （保留に入っていないバックログを拾う。溜まっていな
        // ければ NO_BACKLOG で消える）。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.EARPHONE_CONNECTED,
            VoiceAutoplayLogic.startQueuePromptTrigger(
                play, hasEarphones = true, heldCount = 0,
                queueDecision = "none"))
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.AUDIBLE_RESTORED,
            VoiceAutoplayLogic.startQueuePromptTrigger(
                play, hasEarphones = false, heldCount = 0,
                queueDecision = "none"))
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
        // sub 4008: 確認対象・音声とも実件数。50は中継ごとの上限で
        // あって丸めではない（85件なら両方85）。
        assertTrue(VoiceAutoplayLogic.queuePromptText(85)
            .contains("確認対象85件・音声85件（中継ごとの上限50）"))
        assertTrue(VoiceAutoplayLogic.queuePromptText(61)
            .contains("確認対象61件・音声61件（中継ごとの上限50）"))
        assertTrue(VoiceAutoplayLogic.queuePromptText(3)
            .contains("確認対象3件・音声3件（中継ごとの上限50）"))
        // 旧文言資産は50件以下だけ数字が一致する。51件以上は生成依頼。
        assertTrue(VoiceAutoplayLogic.shouldUseQueuePromptAsset(1))
        assertTrue(VoiceAutoplayLogic.shouldUseQueuePromptAsset(50))
        assertFalse(VoiceAutoplayLogic.shouldUseQueuePromptAsset(51))
        assertFalse(VoiceAutoplayLogic.shouldUseQueuePromptAsset(85))
        assertFalse(VoiceAutoplayLogic.shouldUseQueuePromptAsset(101))
        assertFalse(VoiceAutoplayLogic.shouldUseQueuePromptAsset(0))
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
        activeSummaryId, summaryAdoptable, emptySet(), failedIds,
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

    // ---------- sub 4031: 要約後の保留放出 ----------

    private fun deferredClip(
        id: String,
        label: String = id,
        durationMs: Long = 10_000L,
        bytes: Long = 100L,
        createdAtMs: Long
    ) = VoiceClip(
        id = id, label = label, durationMs = durationMs,
        bytes = bytes, kind = null, createdAtMs = createdAtMs)

    @Test fun deferredReleaseFoldsPreWatermarkAndPlaysFresh() {
        // 要約開始以前の未再生分は要約に含まれていたとみなして
        // 畳み、開始後の新着だけ流す。原文・承認済み・作成時刻
        // 不明は畳まない。
        val start = 1_800_000_000_000L
        val now = start + 600_000L
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            listOf(
                deferredClip("orig", createdAtMs = start - 60_000L),
                deferredClip("before", createdAtMs = start - 1_000L),
                deferredClip("at", createdAtMs = start),
                deferredClip("fresh", createdAtMs = start + 1_000L),
                deferredClip("approved", createdAtMs = start - 1_000L),
                deferredClip("unknown", createdAtMs = 0L)
            ),
            heldOriginalIds = setOf("orig"),
            approvedIds = setOf("approved"),
            summaryStartedAtMs = start,
            nowMs = now
        )
        assertEquals(listOf("before", "at"), plan.foldedIds)
        assertEquals(listOf("fresh", "unknown"), plan.autoIds)
        assertTrue(plan.promptIds.isEmpty())
        assertTrue(plan.duplicateIds.isEmpty())
    }

    @Test fun deferredReleaseWithoutWatermarkDoesNotFold() {
        // 保留復帰（要約を聞いていない）は畳み込みをしない。
        val now = 1_800_000_000_000L
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            listOf(deferredClip("a", createdAtMs = now - 60_000L)),
            heldOriginalIds = emptySet(),
            approvedIds = emptySet(),
            summaryStartedAtMs = 0L,
            nowMs = now
        )
        assertEquals(listOf("a"), plan.autoIds)
        assertTrue(plan.foldedIds.isEmpty())
    }

    @Test fun deferredReleaseExpiresOldToPromptNotDiscard() {
        // TTL超は破棄せず確認へ回す。
        val now = 1_800_000_000_000L
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            listOf(
                deferredClip(
                    "old",
                    createdAtMs = now -
                        VoiceAutoplayLogic.DEFERRED_TTL_MS - 1L),
                deferredClip("fresh", createdAtMs = now - 60_000L)
            ),
            heldOriginalIds = emptySet(),
            approvedIds = emptySet(),
            summaryStartedAtMs = 0L,
            nowMs = now
        )
        assertEquals(listOf("old"), plan.expiredIds)
        assertEquals(listOf("old"), plan.promptIds)
        assertEquals(listOf("fresh"), plan.autoIds)
    }

    @Test fun deferredReleaseCapsCountAndDurationToPrompt() {
        // 件数・総時間の予算を超えた分は確認へ回し、一斉放出
        // しない。最初の1件は長くても流す。
        val now = 1_800_000_000_000L
        val clips = (1..5).map {
            deferredClip(
                "c$it", label = "文$it", durationMs = 100_000L,
                createdAtMs = now - 60_000L + it)
        }
        val byCount = VoiceAutoplayLogic.planDeferredRelease(
            clips, emptySet(), emptySet(), 0L, now,
            autoBudgetClips = 2, autoBudgetMs = 10_000_000L)
        assertEquals(listOf("c1", "c2"), byCount.autoIds)
        assertEquals(listOf("c3", "c4", "c5"), byCount.promptIds)
        val byDuration = VoiceAutoplayLogic.planDeferredRelease(
            clips, emptySet(), emptySet(), 0L, now,
            autoBudgetClips = 20, autoBudgetMs = 250_000L)
        assertEquals(listOf("c1", "c2"), byDuration.autoIds)
        assertEquals(200_000L, byDuration.autoDurationMs)
        val longFirst = VoiceAutoplayLogic.planDeferredRelease(
            clips.take(1), emptySet(), emptySet(), 0L, now,
            autoBudgetClips = 20, autoBudgetMs = 1_000L)
        assertEquals(listOf("c1"), longFirst.autoIds)
        val noBudget = VoiceAutoplayLogic.planDeferredRelease(
            clips, emptySet(), emptySet(), 0L, now,
            autoBudgetClips = 0, autoBudgetMs = 0L)
        assertTrue(noBudget.autoIds.isEmpty())
        assertEquals(5, noBudget.promptIds.size)
    }

    @Test fun deferredReleaseDedupesIdAndContent() {
        // 同一IDと、同一内容（文・長さ・容量一致で作成が近い）
        // の重複を落とす。時間を空けた同じ文は残す。
        val now = 1_800_000_000_000L
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            listOf(
                deferredClip(
                    "a", label = "同じ文", createdAtMs = now - 60_000L),
                deferredClip(
                    "a", label = "同じ文", createdAtMs = now - 59_000L),
                deferredClip(
                    "b", label = "同じ文", createdAtMs = now - 58_000L),
                deferredClip(
                    "c", label = "同じ文",
                    createdAtMs = now - 60_000L -
                        VoiceAutoplayLogic.DEFERRED_DEDUPE_WINDOW_MS -
                        1L)
            ),
            heldOriginalIds = emptySet(),
            approvedIds = emptySet(),
            summaryStartedAtMs = 0L,
            nowMs = now
        )
        assertEquals(listOf("a", "c"), plan.autoIds)
        assertEquals(listOf("a", "b"), plan.duplicateIds)
    }

    @Test fun tombstoneMergeKeepsRecentSet() {
        var list = emptyList<String>()
        for (i in 1..10) {
            list = VoiceAutoplayLogic.mergeSummaryTombstones(
                list, "req-$i")
        }
        assertEquals(
            VoiceAutoplayLogic.SUMMARY_TOMBSTONE_MAX, list.size)
        assertEquals("req-10", list.last())
        assertFalse("req-1" in list)
        // 再追加は末尾へ寄る。空は無視する。
        list = VoiceAutoplayLogic.mergeSummaryTombstones(list, "req-5")
        assertEquals("req-5", list.last())
        assertEquals(
            list,
            VoiceAutoplayLogic.mergeSummaryTombstones(list, null))
    }

    @Test fun orphanTombstonedPartIsCleanedUpImmediately() {
        // 中止・完了済みリクエストの遅着パートは24時間を
        // 待たず片付ける。墓標に無い遅着分は従来どおり採用。
        val part = summaryClip("part1", part = 1, total = 2)
        val now = 1_800_000_000_000L
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.CLEANUP,
            VoiceAutoplayLogic.orphanSummaryAction(
                part, null, now, tombstoneIds = setOf("req-1")))
        assertEquals(
            VoiceAutoplayLogic.OrphanSummaryAction.ADOPT,
            VoiceAutoplayLogic.orphanSummaryAction(
                part, null, now, tombstoneIds = setOf("req-2")))
    }

    @Test fun shouldStartClipGuardsCancelAndSummaryEnd() {
        val now = 1_800_000_000_000L
        val part = summaryClip("part1", part = 1, total = 2)
        // 進行中要約のパートは開始できる。
        assertTrue(VoiceAutoplayLogic.shouldStartClip(
            part, "summary", "req-1", emptySet(),
            abortPending = false, abortStartedAtMs = 0L, nowMs = now))
        // 要約終了後・別リクエスト・墓標ありは開始しない。
        assertFalse(VoiceAutoplayLogic.shouldStartClip(
            part, "none", null, emptySet(),
            abortPending = false, abortStartedAtMs = 0L, nowMs = now))
        assertFalse(VoiceAutoplayLogic.shouldStartClip(
            part, "summary", "req-2", emptySet(),
            abortPending = false, abortStartedAtMs = 0L, nowMs = now))
        assertFalse(VoiceAutoplayLogic.shouldStartClip(
            part, "summary", "req-1", setOf("req-1"),
            abortPending = false, abortStartedAtMs = 0L, nowMs = now))
        // 中止直後は中止時点で存在した通常分を開始しないが、
        // 中止後の新着は止めない。ガード期限後は止めない。
        val before = deferredClip("before", createdAtMs = now - 1_000L)
        val after = deferredClip("after", createdAtMs = now + 1_000L)
        assertFalse(VoiceAutoplayLogic.shouldStartClip(
            before, "hold", null, emptySet(),
            abortPending = true, abortStartedAtMs = now, nowMs = now))
        assertTrue(VoiceAutoplayLogic.shouldStartClip(
            after, "hold", null, emptySet(),
            abortPending = true, abortStartedAtMs = now, nowMs = now))
        assertTrue(VoiceAutoplayLogic.shouldStartClip(
            before, "hold", null, emptySet(),
            abortPending = true, abortStartedAtMs = now,
            nowMs = now +
                VoiceAutoplayLogic.ABORT_START_GUARD_MS + 1L))
        // 中止が無ければ通常分は開始できる（一時停止は別経路）。
        assertTrue(VoiceAutoplayLogic.shouldStartClip(
            before, "none", null, emptySet(),
            abortPending = false, abortStartedAtMs = 0L, nowMs = now))
    }

    @Test fun summaryMetricsShowsDeferredNowAndReleaseCounts() {
        val m = VoiceAutoplayLogic.SummaryMetrics("req-1", 1_000L)
        m.onDeferred(7)
        m.onDeferred(3)
        assertEquals(3, m.deferredNow)
        assertEquals(7, m.deferredMax)
        m.onReleasePlan(
            VoiceAutoplayLogic.DeferredReleasePlan(
                autoIds = listOf("a"),
                promptIds = listOf("b", "c"),
                foldedIds = listOf("d"),
                duplicateIds = listOf("e"),
                expiredIds = listOf("b"),
                autoDurationMs = 10_000L))
        val text = m.format(2_000L)
        assertTrue(text.contains("保留中3件（最大7件）"))
        assertTrue(text.contains("畳み込み1件"))
        assertTrue(text.contains("重複1件"))
        assertTrue(text.contains("確認回し2件"))
    }

    // ---- sub 4045: fail-closed 化の回帰 ----

    @Test fun unapprovedNormalBlockedUntilPromptSettles() {
        // drain 先行: トリガー未消費の間は未承認を流さない。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = true, greetingPromptDue = false,
            queueDecision = "none", summaryYieldToNormal = false,
            clipApproved = false))
        // 挨拶後確認が未実施の間も流さない。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = false, greetingPromptDue = true,
            queueDecision = "none", summaryYieldToNormal = false,
            clipApproved = false))
        // 確認待ち・要約中も流さない（要約の譲り時を除く）。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "pending", false, false))
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "summary", false, false))
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "summary", true, false))
        // 承認済みは止めない。何も無ければ新着はそのまま流れる。
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            true, true, "pending", false, true))
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "none", false, false))
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "hold", false, false))
    }

    @Test fun startAndInaudibleConnectExemptions() {
        val play = VoiceAutoplayLogic.Decision.PLAY
        val speaker = VoiceAutoplayLogic.VoiceMode.SPEAKER
        // 開始8秒以内の接続は不在が短くても確認対象。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.EARPHONE_CONNECTED,
            VoiceAutoplayLogic.audibleTriggerWithExemptions(
                audible(play, false, speaker),
                audible(play, true, speaker),
                inaudibleMs = 0L, earphoneAbsentMs = 3_000L,
                serviceElapsedMs = 3_000L,
                connectedWhileInaudible = false))
        // 開始直後でなければ従来どおり揺れは対象外。
        assertNull(VoiceAutoplayLogic.audibleTriggerWithExemptions(
            audible(play, false, speaker),
            audible(play, true, speaker),
            inaudibleMs = 0L, earphoneAbsentMs = 3_000L,
            serviceElapsedMs = 60_000L,
            connectedWhileInaudible = false))
        // 聞こえない間に接続して戻った場合は期間によらず対象。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTrigger.EARPHONE_CONNECTED,
            VoiceAutoplayLogic.audibleTriggerWithExemptions(
                audible(
                    VoiceAutoplayLogic.Decision.HOLD_VOLUME_ZERO,
                    true, speaker),
                audible(play, true, speaker),
                inaudibleMs = 3_000L, earphoneAbsentMs = 0L,
                serviceElapsedMs = 60_000L,
                connectedWhileInaudible = true))
    }

    @Test fun pendingPromptMergesNewArrivals() {
        val clips = listOf(clip("held"), clip("fresh"), clip("ok"))
        assertEquals(
            listOf("fresh"),
            VoiceAutoplayLogic.pendingPromptMergeIds(
                clips, playedIds = emptySet(),
                heldIds = setOf("held"),
                approvedIds = setOf("ok")))
        // 予備側の候補も合流し、再生済みは入れない。
        assertEquals(
            listOf("standby"),
            VoiceAutoplayLogic.pendingPromptMergeIds(
                emptyList(), playedIds = setOf("done"),
                heldIds = emptySet(), approvedIds = emptySet(),
                extraIds = listOf("standby", "done")))
    }

    @Test fun pendingPromptDoesNotBlockFreshArrivals() {
        // sub 4106: 確認開始前の溜まりだけ止め、開始後の新着は流す。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "pending", false, false,
            clipCreatedAtMs = 1_000L,
            audiblePeriodStartedAtMs = 500L,
            promptStartedAtMs = 2_000L))
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "pending", false, false,
            clipCreatedAtMs = 3_000L,
            audiblePeriodStartedAtMs = 500L,
            promptStartedAtMs = 2_000L))
        // 開始時刻不明・作成時刻不明・期間開始以前は fail-closed。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "pending", false, false,
            clipCreatedAtMs = 3_000L,
            audiblePeriodStartedAtMs = 500L,
            promptStartedAtMs = 0L))
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "pending", false, false,
            clipCreatedAtMs = 0L,
            audiblePeriodStartedAtMs = 500L,
            promptStartedAtMs = 2_000L))
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "pending", false, false,
            clipCreatedAtMs = 400L,
            audiblePeriodStartedAtMs = 500L,
            promptStartedAtMs = 2_000L))
        // 合流も確認開始後の新着を保留へ入れない。
        val clips = listOf(
            clip("old", createdAtMs = 1_000L),
            clip("fresh", createdAtMs = 3_000L))
        assertEquals(
            listOf("old", "standby-old"),
            VoiceAutoplayLogic.pendingPromptMergeIds(
                clips, playedIds = emptySet(),
                heldIds = emptySet(), approvedIds = emptySet(),
                extraIds = listOf(
                    "standby-old", "standby-fresh", "standby-unknown"),
                promptStartedAtMs = 2_000L,
                extraCreatedAtMs = mapOf(
                    "standby-old" to 1_500L,
                    "standby-fresh" to 3_500L)))
        // 古い溜まりが先頭にあっても新着を選べる。
        val blocked = VoiceAutoplayLogic.pendingPromptBlockedIds(
            clips, approvedIds = emptySet(),
            promptStartedAtMs = 2_000L,
            audiblePeriodStartedAtMs = 500L)
        assertEquals(setOf("old"), blocked)
        assertEquals(
            "fresh",
            VoiceAutoplayLogic.selectNextNormalClip(
                clips, playedIds = emptySet(),
                earphoneHoldIds = emptySet(), hasEarphones = false,
                queueHeldIds = emptySet(), excludeIds = blocked)?.id)
    }

    @Test fun summaryReconnectRoutesDeferredToPrompt() {
        // sub 5260: 再接続では古い保留枠だけ0にし、要約中に
        // 届いた新着枠は維持する（再接続のたびに新着が確認
        // 対象になるループを断つ）。
        val reconnect = VoiceAutoplayLogic.summaryReleaseBudgets(
            reconnectDuringSummary = true)
        assertEquals(0, reconnect.backlogClips)
        assertEquals(0L, reconnect.backlogMs)
        assertTrue(reconnect.freshClips > 0 && reconnect.freshMs > 0L)
        val budgets = VoiceAutoplayLogic.summaryReleaseBudgets(false)
        assertTrue(budgets.backlogClips > 0 && budgets.backlogMs > 0L)
        // 長い一時停止・再起動をまたいだ場合だけ新着枠も0。
        val suppressed = VoiceAutoplayLogic.summaryReleaseBudgets(
            reconnectDuringSummary = true, suppressFresh = true)
        assertEquals(0, suppressed.freshClips)
        assertEquals(0L, suppressed.freshMs)
        // 予算0では後回し分は自動放出されず確認へ回る。
        val now = 1_800_000_000_000L
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            listOf(deferredClip("a", createdAtMs = now - 1_000L)),
            heldOriginalIds = emptySet(),
            approvedIds = emptySet(),
            summaryStartedAtMs = 0L, nowMs = now,
            autoBudgetClips = 0, autoBudgetMs = 0L)
        assertEquals(emptyList<String>(), plan.autoIds)
        assertEquals(listOf("a"), plan.promptIds)
    }

    // ---- sub 5260: 再生中の新着が確認ループにならない ----

    @Test fun freshArrivalsAreNotPromptCandidates() {
        // 期間開始以前の溜まりと保留分だけが確認対象。再生中・
        // トリガー未消費の間に届いた新着は合流しない。
        val clips = listOf(
            clip("backlog", createdAtMs = 1_000L),
            clip("held-fresh", createdAtMs = 9_000L),
            clip("fresh", createdAtMs = 9_500L),
            clip("unknown", createdAtMs = 0L),
            clip("approved", createdAtMs = 1_000L))
        assertEquals(
            listOf("backlog", "held-fresh", "unknown", "drain-old"),
            VoiceAutoplayLogic.queuePromptCandidateIds(
                clips,
                drainCreatedAtMs = mapOf(
                    "drain-old" to 1_500L, "drain-fresh" to 9_900L),
                approvedIds = setOf("approved"),
                heldIds = setOf("held-fresh"),
                audiblePeriodStartedAtMs = 5_000L))
        // 期間開始不明なら fail-closed で全部候補。
        assertTrue(
            "fresh" in VoiceAutoplayLogic.queuePromptCandidateIds(
                clips, emptyMap(), emptySet(), emptySet(), 0L))
    }

    @Test fun backlogWindowExcludesLiveQueuedArrivals() {
        // 再生中に届いて待ち行列にいた新着は、イヤホンを外して
        // 戻しても確認対象にならない。聞こえなかった期間に
        // 届いた分だけが確認対象。
        val clips = listOf(
            clip("live-queued", createdAtMs = 4_000L),
            clip("during-inaudible", createdAtMs = 6_000L),
            clip("after-resume", createdAtMs = 9_000L))
        assertEquals(
            listOf("during-inaudible"),
            VoiceAutoplayLogic.queuePromptCandidateIds(
                clips, emptyMap(), emptySet(), emptySet(),
                audiblePeriodStartedAtMs = 8_000L,
                backlogAfterMs = 5_000L))
        // 窓の下限計算: 聞こえない期間の開始／ずっと聞こえて
        // いたら今／開始直後と不明は0（fail-closed）。
        assertEquals(5_000L, VoiceAutoplayLogic.backlogWindowStartMs(
            prevWasPlay = false, inaudibleSinceMs = 5_000L,
            serviceElapsedMs = 60_000L, nowMs = 8_000L))
        assertEquals(8_000L, VoiceAutoplayLogic.backlogWindowStartMs(
            prevWasPlay = true, inaudibleSinceMs = 0L,
            serviceElapsedMs = 60_000L, nowMs = 8_000L))
        assertEquals(0L, VoiceAutoplayLogic.backlogWindowStartMs(
            prevWasPlay = true, inaudibleSinceMs = 0L,
            serviceElapsedMs = 3_000L, nowMs = 8_000L))
        assertEquals(0L, VoiceAutoplayLogic.backlogWindowStartMs(
            prevWasPlay = false, inaudibleSinceMs = 0L,
            serviceElapsedMs = 60_000L, nowMs = 8_000L))
        // 再生待ち新着は確認待ちの間も止めない。
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = true, greetingPromptDue = false,
            queueDecision = "pending", summaryYieldToNormal = false,
            clipApproved = false,
            clipCreatedAtMs = 4_000L,
            audiblePeriodStartedAtMs = 8_000L,
            promptStartedAtMs = 8_500L,
            backlogAfterMs = 5_000L))
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = true, greetingPromptDue = false,
            queueDecision = "pending", summaryYieldToNormal = false,
            clipApproved = false,
            clipCreatedAtMs = 6_000L,
            audiblePeriodStartedAtMs = 8_000L,
            promptStartedAtMs = 8_500L,
            backlogAfterMs = 5_000L))
    }

    @Test fun freshArrivalsPlayWhilePromptTriggerPending() {
        // トリガー未消費・挨拶後確認待ちでも新着は止めない。
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = true, greetingPromptDue = true,
            queueDecision = "none", summaryYieldToNormal = false,
            clipApproved = false,
            clipCreatedAtMs = 9_000L,
            audiblePeriodStartedAtMs = 5_000L))
        // 溜まり分は従来どおり止める。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = true, greetingPromptDue = false,
            queueDecision = "none", summaryYieldToNormal = false,
            clipApproved = false,
            clipCreatedAtMs = 1_000L,
            audiblePeriodStartedAtMs = 5_000L))
        // 期間開始不明は新着と証明できないので止める。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = true, greetingPromptDue = false,
            queueDecision = "none", summaryYieldToNormal = false,
            clipApproved = false,
            clipCreatedAtMs = 9_000L,
            audiblePeriodStartedAtMs = 0L))
    }

    @Test fun freshClipPlaysBeforeApprovedBacklog() {
        // 優先度: 新着 > 承認済み古い保留。新着同士は古い順。
        val clips = listOf(
            clip("old-approved", createdAtMs = 1_000L),
            clip("fresh-1", createdAtMs = 9_000L),
            clip("fresh-2", createdAtMs = 9_500L))
        assertEquals(
            "fresh-1",
            VoiceAutoplayLogic.selectNextNormalClip(
                clips, playedIds = emptySet(),
                earphoneHoldIds = emptySet(), hasEarphones = true,
                queueHeldIds = emptySet(), freshAfterMs = 5_000L)?.id)
        // 優先なし（0）では従来どおり一覧順。
        assertEquals(
            "old-approved",
            VoiceAutoplayLogic.selectNextNormalClip(
                clips, playedIds = emptySet(),
                earphoneHoldIds = emptySet(), hasEarphones = true,
                queueHeldIds = emptySet())?.id)
    }

    @Test fun deferredFreshExcessPromptsOldestNotNewest() {
        // 新着枠を超えたら古い側が確認へ回り、新しい側は流れる。
        // ゲート作成後の到着は計画対象外（通常経路で流れる）。
        val start = 1_800_000_000_000L
        val clips = (1..5).map {
            deferredClip(
                "f$it", label = "文$it",
                createdAtMs = start + it * 1_000L)
        } + deferredClip(
            "after-gate", label = "後着",
            createdAtMs = start + 100_000L)
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            clips, emptySet(), emptySet(),
            summaryStartedAtMs = start, nowMs = start + 60_000L,
            freshBudgetClips = 2, freshBudgetMs = 10_000_000L,
            deferredUntilMs = start + 60_000L)
        assertEquals(listOf("f4", "f5"), plan.autoIds)
        assertEquals(setOf("f1", "f2", "f3"), plan.promptIds.toSet())
        assertEquals(2, plan.autoFreshClips)
    }

    @Test fun summaryCyclesAlwaysReleaseNewestAndShrinkQueue() {
        // 状態遷移の担保: 要約→新着放出→超過分を再び要約→
        // その間の新着放出、を繰り返しても、毎回いちばん新しい
        // 音声は確認なしで流れ、確認へ回るのは古い超過分だけ。
        // 到着が止まれば確認対象は単調に減って必ず空になる。
        var now = 1_800_000_000_000L
        var queue = (1..30).map {
            deferredClip(
                "old$it", label = "旧$it",
                createdAtMs = now - 3_600_000L + it)
        }
        var cycle = 0
        while (queue.isNotEmpty() && cycle < 10) {
            cycle++
            val summaryStart = now
            // 要約中に新着が枠（100件）を超えて届く。
            val arrivals = (1..120).map {
                deferredClip(
                    "new$cycle-$it", label = "新$cycle-$it",
                    createdAtMs = summaryStart + it * 1_000L)
            }
            now += 600_000L
            val plan = VoiceAutoplayLogic.planDeferredRelease(
                queue + arrivals,
                heldOriginalIds = queue.map { it.id }.toSet(),
                approvedIds = emptySet(),
                summaryStartedAtMs = summaryStart, nowMs = now,
                freshAfterMs = summaryStart,
                deferredUntilMs = now)
            // いちばん新しい音声は毎回確認なしで流れる。確認へ
            // 回るのは新着のうち古い超過分（20件）だけ。
            assertTrue("new$cycle-120" in plan.autoIds)
            assertEquals(100, plan.autoIds.size)
            assertEquals(20, plan.promptIds.size)
            assertTrue(plan.promptIds.all {
                it.removePrefix("new$cycle-").toInt() <= 20
            })
            // 次の周期では超過分が要約対象（原文）になり、
            // 到着が止まれば確認対象は空へ向かう。ここでは
            // 毎周期120件届く想定でも残りは20件で増えない。
            queue = (queue + arrivals).filter {
                it.id in plan.promptIds
            }
            assertEquals(20, queue.size)
            if (cycle == 3) break
        }
        // 残りは古い超過分20件で頭打ち（増え続けない）。
        assertEquals(20, queue.size)
    }

    @Test fun queuePromptTimeoutAndButtonsWithoutNotification() {
        val t0 = 1_000_000L
        // 提示試行済み（通知無効含む）は10分で保留へ。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTimeoutAction.TIMEOUT_HOLD,
            VoiceAutoplayLogic.queuePromptTimeoutAction(
                "pending", shown = true, startedAtMs = t0,
                nowMs = t0 +
                    VoiceAutoplayLogic.QUEUE_PROMPT_TIMEOUT_MS + 1L,
                greetingBlocking = false))
        // 未提示の固着は上限で保留へ倒して再発火。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTimeoutAction
                .UNPRESENTED_HOLD_REFIRE,
            VoiceAutoplayLogic.queuePromptTimeoutAction(
                "pending", shown = false, startedAtMs = t0,
                nowMs = t0 + VoiceAutoplayLogic
                    .QUEUE_PROMPT_UNPRESENTED_HOLD_MS + 1L,
                greetingBlocking = false))
        // 挨拶中・期限内は進めない。
        assertEquals(
            VoiceAutoplayLogic.QueuePromptTimeoutAction.NONE,
            VoiceAutoplayLogic.queuePromptTimeoutAction(
                "pending", shown = false, startedAtMs = t0,
                nowMs = t0 + VoiceAutoplayLogic
                    .QUEUE_PROMPT_UNPRESENTED_HOLD_MS + 1L,
                greetingBlocking = true))
        // ライブ通知ボタンは提示済みを条件にしない。
        assertTrue(VoiceAutoplayLogic.shouldShowQueuePromptButtons(
            "pending", sessionPresent = true, screenOpen = true,
            greetingBlocking = false))
        assertFalse(VoiceAutoplayLogic.shouldShowQueuePromptButtons(
            "pending", sessionPresent = true, screenOpen = false,
            greetingBlocking = false))
        assertFalse(VoiceAutoplayLogic.shouldShowQueuePromptButtons(
            "pending", sessionPresent = true, screenOpen = true,
            greetingBlocking = true))
    }

    // ---- sub 4051: くろこ先生 #2164 P0×3＋P1 ----

    @Test fun shortDisconnectKeepsApprovalAndDebt() {
        // sub 5260: 承認は聞こえない期間の長さによらず保持する
        // （取り消しは残りの承認済み保留を再確認対象にする
        // だけだった）。新着判定は期間開始との前後だけで決まる。
        assertTrue(VoiceAutoplayLogic.isFreshLiveClip(5_001L, 5_000L))
        assertFalse(VoiceAutoplayLogic.isFreshLiveClip(5_000L, 5_000L))
        assertFalse(VoiceAutoplayLogic.isFreshLiveClip(0L, 5_000L))
        assertFalse(VoiceAutoplayLogic.isFreshLiveClip(9_000L, 0L))
    }

    @Test fun backlogInvariantBlocksUnapprovedOldClip() {
        // P0-2: 期間開始以前の未承認は、予約が無くても鳴らない。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            pendingTrigger = false, greetingPromptDue = false,
            queueDecision = "none", summaryYieldToNormal = false,
            clipApproved = false,
            clipCreatedAtMs = 1_000L,
            audiblePeriodStartedAtMs = 2_000L))
        // 作成時刻不明も溜まり扱い。
        assertTrue(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "none", false, false,
            clipCreatedAtMs = 0L, audiblePeriodStartedAtMs = 2_000L))
        // 期間開始後の新着はそのまま流れる。
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "none", false, false,
            clipCreatedAtMs = 3_000L,
            audiblePeriodStartedAtMs = 2_000L))
        // 承認済みの溜まりは流れる。
        assertFalse(VoiceAutoplayLogic.shouldBlockUnapprovedNormal(
            false, false, "none", false, true,
            clipCreatedAtMs = 1_000L,
            audiblePeriodStartedAtMs = 2_000L))
        assertTrue(VoiceAutoplayLogic.isBacklogClip(2_000L, 2_000L))
        assertFalse(VoiceAutoplayLogic.isBacklogClip(2_001L, 2_000L))
    }

    @Test fun foregroundFallbackNeverIncludesLocation() {
        // P0-3: 予備は常に specialUse|mediaPlayback だけ。
        assertEquals(
            setOf("specialUse", "mediaPlayback"),
            VoiceAutoplayLogic.foregroundServiceTypeNames(
                driveActive = true, driveAutoStart = true,
                hasLocationPermission = true,
                fallback = true))
        // ドライブ中でも自動開始オンでもなければ location を足さない。
        assertEquals(
            setOf("specialUse", "mediaPlayback"),
            VoiceAutoplayLogic.foregroundServiceTypeNames(
                driveActive = false, driveAutoStart = false,
                hasLocationPermission = true,
                fallback = false))
        // ドライブ中＋許可ありなら location。
        assertEquals(
            setOf("specialUse", "mediaPlayback", "location"),
            VoiceAutoplayLogic.foregroundServiceTypeNames(
                driveActive = true, driveAutoStart = false,
                hasLocationPermission = true,
                fallback = false))
        // sub 4060: 自動開始オンなら、ドライブ開始前でも
        // 走行確定の位置が要るので location。
        assertEquals(
            setOf("specialUse", "mediaPlayback", "location"),
            VoiceAutoplayLogic.foregroundServiceTypeNames(
                driveActive = false, driveAutoStart = true,
                hasLocationPermission = true,
                fallback = false))
        // 位置許可が無ければ、どちらでも location を足さない。
        assertEquals(
            setOf("specialUse", "mediaPlayback"),
            VoiceAutoplayLogic.foregroundServiceTypeNames(
                driveActive = true, driveAutoStart = true,
                hasLocationPermission = false,
                fallback = false))
    }

    @Test fun foregroundLocationWarningOnlyWhenNeededButMissing() {
        val fallback = setOf("specialUse", "mediaPlayback")
        val withLocation = fallback + "location"
        // 位置が要るのに予備へ落ちたら、診断・画面へ出す。
        assertEquals(
            "位置なしで常駐中",
            VoiceAutoplayLogic.foregroundLocationWarning(
                driveActive = false, driveAutoStart = true,
                hasLocationPermission = true,
                appliedTypeNames = fallback))
        assertEquals(
            "位置なしで常駐中",
            VoiceAutoplayLogic.foregroundLocationWarning(
                driveActive = true, driveAutoStart = false,
                hasLocationPermission = true,
                appliedTypeNames = emptySet()))
        // 位置つきで常駐できたら警告なし。
        assertEquals(
            null,
            VoiceAutoplayLogic.foregroundLocationWarning(
                driveActive = true, driveAutoStart = true,
                hasLocationPermission = true,
                appliedTypeNames = withLocation))
        // 位置が要らない時と、許可が無い時はこの警告を出さない。
        assertEquals(
            null,
            VoiceAutoplayLogic.foregroundLocationWarning(
                driveActive = false, driveAutoStart = false,
                hasLocationPermission = true,
                appliedTypeNames = fallback))
        assertEquals(
            null,
            VoiceAutoplayLogic.foregroundLocationWarning(
                driveActive = true, driveAutoStart = true,
                hasLocationPermission = false,
                appliedTypeNames = fallback))
    }

    @Test fun foregroundLocationNotificationTextOnlyWhenNoLocation() {
        // sub 4078: 位置なし診断がある間だけ常駐通知へ出す。
        assertEquals(
            "ドライブの位置が取れてないよ。タップしてアプリを開いてね",
            VoiceAutoplayLogic.foregroundLocationNotificationText(
                "位置なしで常駐中（12/19 17:30:00・onCreate・" +
                    "specialUse|mediaPlayback）"))
        // 位置つき・診断なし・停止後（診断は消える）は出さない。
        assertEquals(
            null,
            VoiceAutoplayLogic.foregroundLocationNotificationText(
                "位置つきで常駐中（12/19 17:30:00・onCreate・" +
                    "specialUse|mediaPlayback|location）"))
        assertEquals(
            null,
            VoiceAutoplayLogic.foregroundLocationNotificationText(null))
        assertEquals(
            null,
            VoiceAutoplayLogic.foregroundLocationNotificationText(""))
    }

    @Test fun foregroundLocationNotificationTitleShowsNoLocation() {
        // sub 4163: 畳んだ通知でも見えるよう題にも位置なしを出す。
        val noLocation = "位置なしで常駐中（12/19 17:30:00）"
        val withLocation = "位置つきで常駐中（12/19 17:30:00）"
        assertEquals(
            "みゅーちゃん常駐中（位置なし）",
            VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                hidden = false, suppressed = false, noLocation))
        assertEquals(
            "みゅーちゃん常駐中",
            VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                hidden = false, suppressed = false, withLocation))
        assertEquals(
            "みゅーちゃん常駐中",
            VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                hidden = false, suppressed = false, null))
        assertEquals(
            "みゅーちゃん退避中（位置なし）",
            VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                hidden = true, suppressed = false, noLocation))
        assertEquals(
            "みゅーちゃん退避中",
            VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                hidden = true, suppressed = false, withLocation))
        assertEquals(
            "みゅーちゃん常駐中（位置なし・一時的に非表示）",
            VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                hidden = false, suppressed = true, noLocation))
        assertEquals(
            "みゅーちゃん常駐中（一時的に非表示）",
            VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                hidden = false, suppressed = true, withLocation))
    }

    @Test fun foregroundLocationDiagnosticHiddenAfterResidentStop() {
        // sub 4078: 常駐停止後は古い診断を表示しない。
        val diagnostic = "位置なしで常駐中（12/19 17:30:00）"
        assertTrue(
            VoiceAutoplayLogic
                .shouldShowForegroundLocationDiagnostic(
                    residentEnabled = true, diagnostic))
        assertFalse(
            VoiceAutoplayLogic
                .shouldShowForegroundLocationDiagnostic(
                    residentEnabled = false, diagnostic))
        assertFalse(
            VoiceAutoplayLogic
                .shouldShowForegroundLocationDiagnostic(
                    residentEnabled = true, null))
        assertFalse(
            VoiceAutoplayLogic
                .shouldShowForegroundLocationDiagnostic(
                    residentEnabled = true, ""))
    }

    @Test fun diagnosticTimeTextIncludesDate() {
        // sub 4078: 診断時刻は M/d H:mm:ss。
        val calendar = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 19, 17, 30, 5)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        assertEquals(
            "12/19 17:30:05",
            Prefs.diagnosticTimeText(calendar.timeInMillis))
    }

    @Test fun uncaughtDiagnosticKeepsOverlayFrameAndCause() {
        // P1: mascot.overlay の最初のフレームと原因クラスを残す。
        val cause = IllegalStateException("secret-body")
        cause.stackTrace = arrayOf(
            StackTraceElement(
                "mascot.overlay.VoiceAutoplay", "poll", "VoiceAutoplay.kt", 42))
        val error = RuntimeException("secret-body", cause)
        error.stackTrace = arrayOf(
            StackTraceElement(
                "android.os.Handler", "dispatch", "Handler.java", 1),
            StackTraceElement(
                "mascot.overlay.MascotService", "onCreate",
                "MascotService.kt", 7))
        val text = Prefs.uncaughtDiagnosticText(error)
        assertTrue(text.contains("RuntimeException"))
        assertTrue(text.contains(
            "overlay=mascot.overlay.MascotService.onCreate:7"))
        assertTrue(text.contains("cause=IllegalStateException"))
        assertFalse(text.contains("secret-body"))
    }
}
