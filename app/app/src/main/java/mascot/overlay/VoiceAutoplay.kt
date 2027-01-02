package mascot.overlay

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.provider.Settings
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * v3.9.80 (sub 3352): 音声クリップを自動再生する。
 * v3.9.85 (sub 3384): スピーカー対応と声の3状態
 * （スピーカー／イヤホンだけ／オフ）を入れた。既定はスピーカー
 * （voice_earphones_only 既定オフ、本人の回答済み）。
 * v3.9.92 (sub 3434): WF-1000XM5をその日初めてつけた時だけ、
 * 日付・天気・気温の挨拶クリップを優先再生する。挨拶後に未再生
 * キューがあれば件数を固定声で聞き、通知ボタンで流す／要約／
 * キュー削除を選ぶ。無回答は保留にする（v3.9.116、sub 3652）。
 * 要約を選ぶと原文は保留したまま中継へ要約リクエストを送り、
 * 繋ぎ声→要約パートを排他で再生する（sub 4020: パート生成の
 * 隙に通常・ドライブ・挨拶を割り込ませず、要約が終わるまで
 * 後回しにする）。要約を全部聞き終えたら原文を片付け、溜まった
 * 通常クリップをそのまま流す。失敗・タイムアウトでは原文を
 * 消さず保留へ戻して次回遷移で改めて聞く。
 * v3.9.94 (sub 3434): 溜まった音声の確認を、イヤホン接続・
 * スピーカー再生オン・ミュート解除（音量0／マナー／おやすみ／通話の
 * 終了）でも出す。聞こえる状態のまま届いた新着は確認せずそのまま
 * 流す。再生中は通知の「中止」で止められ、中止したクリップは
 * 再生済みにして残りを保留し、次の遷移で改めて聞く。
 *
 * 中継サーバーの /voice/clips に溜まったクリップを15秒間隔で確認し、
 * decide() が PLAY の時だけ古い順に1本ずつ再生する。保留の間は
 * サーバー側のキューに保持されたままになり、条件が解けたら再生が始まる。
 *
 * 安全側の決めごと:
 * - バイクインカム DT01 もイヤホン扱いする（v3.9.81 sub 3358、
 *   本人指示「DT01でも鳴らしていいよ」）。
 * - マナー／おやすみ（DND）／メディア音量0 の保留はスピーカー経路
 *   だけに適用する（くろこ先生レビュー指摘、sub 3384）。イヤホン
 *   接続中はマナー等でも鳴らす。通話中だけは経路に関係なく保留する。
 * - 再生開始・再開の直前にも decide() を再確認する。
 * - 再生中にイヤホンが外れたら即停止し、スピーカーへ勝手に
 *   切り替えない（スピーカー状態でイヤホン経由再生中でも同じ）。
 *   イヤホン切断で止めた分は、どこまで再生が進んでいても再生済みに
 *   せず、次にイヤホンがつながった時に最初から流し直す。切断までは
 *   イヤホンで聞いていた内容を、スピーカーで勝手に続けないためである
 *   （sub 3384 レビュー修正）。対象クリップIDは Prefs に残し、
 *   再起動をまたいでも守る。保留中のクリップは後続を塞がず、
 *   後続は現在の声の状態どおりスピーカー等で再生する。
 * - 音声フォーカスの一時喪失では止めず一時停止し、戻ったら続きから
 *   再生する。恒常的な喪失だけ中断として扱う。
 * - 通話中（AudioManager.mode が通常以外）は再生しない。
 * - ack は再生完了後にだけ送る。ack が失敗しても、再生済みIDを
 *   Prefs に残して二重再生を防ぎ、次のポーリングで ack を再送する。
 *
 * ポーリングは画面ON/OFFに依らず回す（グロー中継のポーリングとは別）。
 * v4.0.24 (sub 5142): 画面スリープ中も普通に流れるよう、画面OFF
 * かつ聞こえる状態（decide=PLAY）の間だけ部分WakeLockを
 * タイムアウト付きで保持して15秒ポーリングを止めない。手動一時
 * 停止・マナー／おやすみ／音量0・イヤホン待ち・声オフでは保持
 * せず、従来どおり溜めて復帰時に確認する。深いDozeでは
 * WakeLockとネットワークが無視されるため、allowWhileIdle
 * アラームを保険にし、電池最適化の除外は設定画面から本人が
 * 選べるようにした。再生中は MediaPlayer.setWakeMode でも
 * CPUを起こしておく。
 */
internal data class VoiceClip(
    val id: String,
    val label: String,
    val durationMs: Long,
    val bytes: Long,
    val kind: String? = null,
    val createdAtMs: Long = 0L,
    // v3.9.111 (sub 3572): 中継にこのクリップ専用の時刻アナウンス
    // （その都度文を作って生成したもの）が用意されているか。
    val hasAnnounce: Boolean = false,
    // v3.9.116 (sub 3652): 要約ブリーフィングの所属リクエストと
    // パート番号（1始まり）／総パート数。要約以外は null / 0。
    val summaryRequestId: String? = null,
    val summaryPart: Int = 0,
    val summaryTotal: Int = 0,
    // v4.0.0 (sub 3679): ドライブ用クリップの種類・期限・おでかけID。
    // ドライブ以外は null / 0。
    val driveCategory: String? = null,
    val driveOutingId: String? = null,
    val expiresAtMs: Long = 0L
)

/** Android 非依存の判定ロジック（ユニットテスト対象）。 */
internal object VoiceAutoplayLogic {
    data class DeviceSnapshot(
        val type: Int,
        val productName: String?,
        val address: String? = null
    )

    /** 挨拶対象として選ばれたペアリング済み機器 (sub 3616)。 */
    data class SelectedDevice(val address: String?, val name: String)

    // AudioDeviceInfo の定数はコンパイル時にインライン化されるため、
    // このオブジェクトは JVM テストでもそのまま使える。
    // TYPE_BLE_HEADSET は API 31 追加だが値の参照だけなので旧APIでも安全。
    private val EARPHONE_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        // sub 5553: インカムは通話中 A2DP が消えて SCO/HFP
        // 経路だけになることがある。SCO もイヤホン経路として
        // 数えないと、ドライブ中の通話例外・playable 判定が
        // 「イヤホン無し」に倒れて要約も生成も止まる。
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLE_HEADSET
    )

    // v3.9.81 (sub 3358): DT01除外を解除し、機器名では判定しない
    fun isEarphoneDevice(type: Int): Boolean = type in EARPHONE_TYPES

    fun hasEarphones(devices: List<DeviceSnapshot>): Boolean =
        devices.any { isEarphoneDevice(it.type) }

    // sub 5553 レビュー: ドライブONでも本体スピーカーからは
    // 流さない。車Bluetooth (A2DP/SCO)・インカム・イヤホン・
    // BLEスピーカー・補聴器など、本体スピーカー以外の出口が
    // ある時だけ playable 扱いにする (切り忘れて電車・職場に
    // 入っても周りに聞こえない)。
    private val NON_SPEAKER_EXIT_TYPES = EARPHONE_TYPES + setOf(
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID
    )

    fun isNonSpeakerExit(type: Int): Boolean =
        type in NON_SPEAKER_EXIT_TYPES

    fun hasNonSpeakerExit(devices: List<DeviceSnapshot>): Boolean =
        devices.any { isNonSpeakerExit(it.type) }

    // v3.9.109 (sub 3522): 声の再生音量。従来は MediaPlayer 既定の
    // 100%で一段下げてほしいという希望を受け、既定80%・30〜100%。
    // 経路（イヤホン／スピーカー）共通の1つの値にする。
    const val VOICE_VOLUME_MIN_PERCENT = 30
    const val VOICE_VOLUME_MAX_PERCENT = 100
    const val VOICE_VOLUME_DEFAULT_PERCENT = 80

    /** 音量%を MediaPlayer.setVolume 用のゲイン（0.0〜1.0）へ。 */
    fun voiceVolumeGain(percent: Int): Float =
        percent.coerceIn(VOICE_VOLUME_MIN_PERCENT, VOICE_VOLUME_MAX_PERCENT) / 100f

    const val KIND_EARPHONE_START = "earphone_start"
    const val KIND_EARPHONE_QUEUE_PROMPT = "earphone_queue_prompt"
    // v3.9.116 (sub 3652): 要約ブリーフィング本体と、その生成待ちの
    // 繋ぎ声。通常候補・確認対象・時刻アナウンス対象には入れない。
    const val KIND_QUEUE_SUMMARY = "queue_summary"
    const val KIND_QUEUE_SUMMARY_FILLER = "queue_summary_filler"
    // v4.0.0 (sub 3679): ドライブモードの話。確認・要約対象に入れない。
    const val KIND_DRIVE_TALK = DriveModeLogic.KIND_DRIVE_TALK
    // v4.0.36 (sub 5406): 朝ブリーフィング（#起床）。要約作成中・
    // 要約再生待ち・キュー確認待ちでも先に流す。通常候補・確認
    // 対象・保留集合・時刻アナウンス対象には入れない（挨拶と同じ
    // 扱い）。優先は再生順序だけで、一時停止中・聞こえない状態
    // では従来どおり再生しない。
    const val KIND_MORNING_BRIEFING = "morning_briefing"

    /** 機器名の表記ゆれ（空白・ハイフン等・大文字小文字）を吸収する。 */
    fun normalizeDeviceName(name: String?): String = name.orEmpty()
        .uppercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]"), "")

    /**
     * 挨拶の対象判定 (sub 3434, 3616)。
     * selected が null（未設定）の間は従来どおり WF-1000XM5 だけを
     * 対象にする既定を引き継ぐ。設定で選んだ後は選択した機器だけが
     * 対象で、空選択なら対象なし。照合はアドレス一致を正とし、
     * アドレスが取れない経路では正規化した名前の一致・包含で補う
     * （LE- 接頭辞などの表記ゆれ対策。短すぎる名前では包含を使わない）。
     */
    fun isTargetEarphone(
        device: DeviceSnapshot,
        selected: List<SelectedDevice>? = null
    ): Boolean {
        if (!isEarphoneDevice(device.type)) return false
        // sub 5553: 通話で SCO が出入りしてもイヤホン挨拶を
        // 誤作動させない。挨拶対象は A2DP 等の通常経路だけ。
        if (device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            return false
        }
        val normalized = normalizeDeviceName(device.productName)
        if (selected == null) return normalized.contains("WF1000XM5")
        return selected.any { target ->
            val bothAddresses = !target.address.isNullOrBlank() &&
                !device.address.isNullOrBlank()
            if (bothAddresses) {
                // 両方のアドレスが取れている時はアドレスだけで判定する
                // （同型機の未選択側を名前で拾わない、レビュー指摘）。
                return@any target.address.equals(
                    device.address, ignoreCase = true
                )
            }
            val targetName = normalizeDeviceName(target.name)
            targetName.isNotEmpty() && normalized.isNotEmpty() &&
                (normalized == targetName ||
                    (targetName.length >= 4 && normalized.contains(targetName)) ||
                    (normalized.length >= 4 && targetName.contains(normalized)))
        }
    }

    fun hasTargetEarphone(
        devices: List<DeviceSnapshot>,
        selected: List<SelectedDevice>? = null
    ): Boolean = devices.any { isTargetEarphone(it, selected) }

    fun targetEarphoneName(
        devices: List<DeviceSnapshot>,
        selected: List<SelectedDevice>? = null
    ): String? = devices.firstOrNull { isTargetEarphone(it, selected) }?.productName

    /** 朝4時区切りの日付（sub 3434）。深夜0時過ぎの接続で2回鳴らさない。 */
    fun serviceDate(epochMs: Long, zoneId: String = "Asia/Tokyo"): String =
        Instant.ofEpochMilli(epochMs)
            .atZone(ZoneId.of(zoneId))
            .minusHours(4)
            .toLocalDate()
            .toString()

    fun parseCreatedAtMs(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        return try {
            Instant.parse(value).toEpochMilli()
        } catch (_: Exception) {
            0L
        }
    }

    fun isGreetingClip(clip: VoiceClip): Boolean = clip.kind == KIND_EARPHONE_START

    fun isQueuePromptClip(clip: VoiceClip): Boolean =
        clip.kind == KIND_EARPHONE_QUEUE_PROMPT

    fun isSummaryClip(clip: VoiceClip): Boolean =
        clip.kind == KIND_QUEUE_SUMMARY

    fun isSummaryFillerClip(clip: VoiceClip): Boolean =
        clip.kind == KIND_QUEUE_SUMMARY_FILLER

    fun isSummaryRelatedClip(clip: VoiceClip): Boolean =
        isSummaryClip(clip) || isSummaryFillerClip(clip)

    fun isDriveClip(clip: VoiceClip): Boolean =
        clip.kind == KIND_DRIVE_TALK

    fun isMorningClip(clip: VoiceClip): Boolean =
        clip.kind == KIND_MORNING_BRIEFING

    fun isNormalClip(clip: VoiceClip): Boolean =
        !isGreetingClip(clip) && !isQueuePromptClip(clip) &&
            !isSummaryRelatedClip(clip) && !isDriveClip(clip) &&
            !isMorningClip(clip)

    /**
     * 次に再生する朝ブリーフィングクリップ (sub 5406)。
     * 要約パート・繋ぎ声・通常クリップより先に選ぶための選択で、
     * 呼び出し側は要約ブロックより前にこれを試す。確認対象・
     * 保留集合（queueHeldIds）では止めない。イヤホン切断で保留に
     * なった分だけは、通常・要約と同じくイヤホン再接続まで待つ。
     * 複数あれば一覧順（古い順）。
     */
    fun selectNextMorningClip(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        earphoneHoldIds: Set<String>,
        hasEarphones: Boolean,
        excludeIds: Set<String> = emptySet()
    ): VoiceClip? = clips.firstOrNull { clip ->
        isMorningClip(clip) && clip.id !in playedIds &&
            clip.id !in excludeIds &&
            !isClipHeldForEarphones(clip.id, earphoneHoldIds, hasEarphones)
    }

    // sub 5400: 再生中通知の種別表示。本文・ラベルは出さず
    // 種別だけ（ぴーたん検品提案 #2947 の小さい改善）。
    fun playbackKindLabel(clip: VoiceClip?): String = when {
        clip == null -> "声"
        isSummaryRelatedClip(clip) -> "要約"
        isMorningClip(clip) -> "朝ブリーフィング"
        isGreetingClip(clip) -> "挨拶"
        isQueuePromptClip(clip) -> "確認"
        isDriveClip(clip) -> "ドライブ"
        else -> "通常の声"
    }

    fun playbackRemainingText(
        clip: VoiceClip?,
        pendingNormalCount: Int
    ): String {
        val kind = playbackKindLabel(clip)
        val remaining = pendingNormalCount.coerceAtLeast(0)
        return if (remaining > 0) {
            "$kind・残り約${remaining}件"
        } else {
            kind
        }
    }

    /**
     * この要約クリップが進行中の要約リクエストのものか (sub 3652)。
     * 繋ぎ声はリクエストIDが付かないことがあるため、ID無しは
     * 進行中のリクエストのものとして受ける。IDが付いていて
     * 一致しないものは、前の要約の残りとして受けない。
     */
    fun isSummaryClipForRequest(clip: VoiceClip, requestId: String?): Boolean =
        isSummaryRelatedClip(clip) && requestId != null &&
            (clip.summaryRequestId == null ||
                clip.summaryRequestId == requestId)

    // 遅れて届いた要約を採用する上限 (sub 3663)。これより古い
    // 未再生要約だけ片付ける。作成時刻不明は採用側に倒す。
    const val SUMMARY_ADOPT_WINDOW_MS = 24 * 60 * 60 * 1000L

    /**
     * 進行中セッションが無い／一致しない要約クリップの扱い (sub 3663)。
     * 従来は孤児として再生せずackしていたため、15分タイムアウト後に
     * 届いた正規の要約が無音で消えた。パートは採用して再生し、
     * 繋ぎ声だけ・24時間超の古い分だけ片付ける。
     */
    enum class OrphanSummaryAction { ADOPT, KEEP, CLEANUP }

    fun orphanSummaryAction(
        clip: VoiceClip,
        activeRequestId: String?,
        nowMs: Long,
        tombstoneIds: Set<String> = emptySet(),
        provisionalTombstoneIds: Set<String> = emptySet()
    ): OrphanSummaryAction {
        if (!isSummaryRelatedClip(clip)) return OrphanSummaryAction.KEEP
        // 中止・完了済みリクエストの遅着パートは即片付ける
        // (sub 4031)。従来は墓標が採用だけを止め、パート自体は
        // 24時間残って毎周期再評価され、墓標が次の要約で
        // 上書きされると採用され得た。墓標は直近複数件を持つ。
        // 例外 (v4.0.42): 確定数不明・空一覧・60秒猶予だけで
        // 完了した仮墓標は、実在する1番パートの遅着を一度だけ
        // 救済する（完了判定が早すぎた証拠のため）。救済で
        // 仮墓標と墓標を外すので、二度目の遅着は通常の墓標で
        // 片付く。繋ぎ声・2番以降だけでは救済しない。
        val provisionalRescue = clip.summaryRequestId != null &&
            clip.summaryRequestId in provisionalTombstoneIds &&
            isSummaryClip(clip) && clip.summaryPart == 1
        if (clip.summaryRequestId != null &&
            clip.summaryRequestId in tombstoneIds &&
            !provisionalRescue
        ) {
            return OrphanSummaryAction.CLEANUP
        }
        if (isSummaryClipForRequest(clip, activeRequestId)) {
            return OrphanSummaryAction.KEEP
        }
        val tooOld = clip.createdAtMs > 0L &&
            nowMs - clip.createdAtMs > SUMMARY_ADOPT_WINDOW_MS
        if (tooOld) return OrphanSummaryAction.CLEANUP
        // 別の要約が進行中なら、その完了後に採用できるよう残す。
        if (activeRequestId != null) return OrphanSummaryAction.KEEP
        // 繋ぎ声だけでは要約にならない。パートが来れば採用される。
        if (isSummaryFillerClip(clip)) return OrphanSummaryAction.KEEP
        return if (clip.summaryRequestId != null) {
            OrphanSummaryAction.ADOPT
        } else {
            OrphanSummaryAction.KEEP
        }
    }

    /**
     * 孤児要約パートを自動採用してよいか（設定ON時）。
     * 従来は保留へ戻った要約（hold＋原文あり）だけ採用し、
     * 確認待ち・再生承認済み・墓標は復活させない
     * (sub 3663 レビュー指摘)。
     * sub 5452: trailing 疑いで採用しなかった依頼に要約
     * パートが届いた場合は、本物の要約だった証拠なので
     * 救済として採用する（前の要約完了直後の none／中止後の
     * hold の形。確認待ち pending・再生承認 play・破棄
     * discard では本人の選択を優先して採用しない）。
     */
    fun shouldAdoptOrphanSummaryPart(
        queueDecision: String?,
        heldIdsNonEmpty: Boolean,
        isTrailingSuspect: Boolean,
        tombstoned: Boolean,
        isProvisionalTombstone: Boolean = false
    ): Boolean {
        if (tombstoned && !isProvisionalTombstone) return false
        // 仮墓標の救済は本人の選択（確認待ち・流す・破棄）を
        // 上書きしない。完了直後の none / hold / 未設定だけ。
        if (isProvisionalTombstone) {
            return queueDecision == "none" ||
                queueDecision == "hold" || queueDecision == null
        }
        if (queueDecision == "hold" && heldIdsNonEmpty) return true
        return isTrailingSuspect &&
            (queueDecision == "none" || queueDecision == "hold" ||
                queueDecision == null)
    }

    /**
     * 次に再生する要約クリップ (sub 3652)。繋ぎ声を先にし、
     * 要約パートはパート番号順に流す（番号不明は後ろ）。
     * イヤホン接続待ちの分は飛ばして後続を塞がない。
     */
    fun selectNextSummaryClip(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        requestId: String?,
        earphoneHoldIds: Set<String>,
        hasEarphones: Boolean,
        excludeIds: Set<String> = emptySet(),
        playedPart: Int = -1
    ): VoiceClip? {
        // 欠けたパートがある間は後続パートを流さない
        // (sub 4030)。繋ぎ声だけは先に流してよい。
        val missingPart = summaryMissingPart(
            clips, playedIds, requestId, playedPart, excludeIds)
        // イヤホン切断で保留になった最古パートを飛ばして後続
        // パートを先に流さない（順序が崩れる）。繋ぎ声だけは
        // 保留でもパートへ進んでよい。保留パートが先頭なら
        // パートは全部待ち、呼び出し側が通常再生へ譲るか決める
        // (sub 4020 レビュー P2-3)。
        val earliestPart = clips
            .filter { clip ->
                isSummaryClip(clip) &&
                    isSummaryClipForRequest(clip, requestId) &&
                    clip.id !in playedIds && clip.id !in excludeIds
            }
            .minWithOrNull(compareBy(
                { if (it.summaryPart > 0) it.summaryPart
                  else Int.MAX_VALUE },
                { clips.indexOf(it) }
            ))
        val partBlockedByHold = earliestPart != null &&
            isClipHeldForEarphones(
                earliestPart.id, earphoneHoldIds, hasEarphones)
        return clips.withIndex()
        .filter { (_, clip) ->
            isSummaryClipForRequest(clip, requestId) &&
                clip.id !in playedIds && clip.id !in excludeIds &&
                !isClipHeldForEarphones(clip.id, earphoneHoldIds, hasEarphones) &&
                !(partBlockedByHold && isSummaryClip(clip)) &&
                !(missingPart != null && isSummaryClip(clip))
        }
        .minWithOrNull(
            compareBy(
                { if (isSummaryFillerClip(it.value)) 0 else 1 },
                {
                    if (it.value.summaryPart > 0) it.value.summaryPart
                    else Int.MAX_VALUE
                },
                { it.index }
            )
        )?.value
    }

    /**
     * 要約の先頭がイヤホン保留で鳴らせない状態か (P2-3)。
     * 未再生の要約クリップはあるのに選べるものが無く、その
     * 理由がイヤホン保留だけなら、スピーカーで流せる通常
     * 音声まで後回しにしない（要約は再接続後に続きから）。
     * 生成待ち（未再生なし）とは区別する。
     */
    fun summaryBlockedOnlyByEarphoneHold(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        requestId: String?,
        earphoneHoldIds: Set<String>,
        hasEarphones: Boolean,
        excludeIds: Set<String> = emptySet()
    ): Boolean {
        if (hasEarphones) return false
        val unplayed = clips.filter { clip ->
            isSummaryClipForRequest(clip, requestId) &&
                clip.id !in playedIds && clip.id !in excludeIds
        }
        if (unplayed.isEmpty()) return false
        if (selectNextSummaryClip(
                clips, playedIds, requestId, earphoneHoldIds,
                hasEarphones, excludeIds) != null) {
            return false
        }
        // 選べない理由が保留だけか: 保留を外せば選べること。
        return selectNextSummaryClip(
            clips, playedIds, requestId, emptySet(),
            hasEarphones = true, excludeIds) != null
    }

    /**
     * 次に聞くべきパートが欠けているか (sub 4030)。
     * playedPart は Prefs の再生済み最大パート。後続パートだけ
     * 届いていて playedPart+1 が一覧に無い場合、その番号を返す。
     * 欠けた文を黙って飛ばして後続を流さないための判定で、
     * 生成側が同じ番号で作り直す間、再生はここで待つ。
     * playedPart < 0（不明・旧呼び出し）では判定しない。
     * 期待パートが一覧にあるが失敗除外中（excludeIds）の場合も
     * 欠落として返し、後続へ進ませない（次周期で再試行）。
     */
    fun summaryMissingPart(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        requestId: String?,
        playedPart: Int,
        excludeIds: Set<String> = emptySet()
    ): Int? {
        if (playedPart < 0 || requestId == null) return null
        val expected = playedPart + 1
        val parts = clips.filter { clip ->
            isSummaryClip(clip) &&
                isSummaryClipForRequest(clip, requestId) &&
                clip.id !in playedIds && clip.summaryPart > 0
        }
        if (parts.isEmpty()) return null
        val expectedClip = parts.firstOrNull {
            it.summaryPart == expected
        }
        if (expectedClip != null) {
            return if (expectedClip.id in excludeIds) expected
            else null
        }
        // 後続だけ届いている時だけ欠落。期待パート以降が
        // まだ何も届いていないのは通常の生成待ち。
        return if (parts.any { it.summaryPart > expected }) {
            expected
        } else {
            null
        }
    }

    /**
     * 要約1回分の計測 (sub 4030)。初音待ち（合図まで／本文
     * 1文目まで）・文間無音・総完了・生成待ち・保留件数・
     * 欠落件数を診断行で読める形にする。本文・鍵は含めない。
     * 時刻は再生試行の開始時点（取得開始）で近似する。
     */
    class SummaryMetrics(
        val requestId: String?,
        val startedAtMs: Long
    ) {
        var firstFillerStartMs: Long = 0L
            private set
        var firstPartStartMs: Long = 0L
            private set
        var completedAtMs: Long = 0L
            private set
        var gapCount: Int = 0
            private set
        var gapTotalMs: Long = 0L
            private set
        var gapMaxMs: Long = 0L
            private set
        var waitCount: Int = 0
            private set
        var waitTotalMs: Long = 0L
            private set
        var deferredMax: Int = 0
            private set
        // 要約中に今保留している件数 (sub 4031)。最大件数だけ
        // では「今何件溜まっているか」が読めなかった。
        var deferredNow: Int = 0
            private set
        var foldedCount: Int = 0
            private set
        var duplicateCount: Int = 0
            private set
        var promptRoutedCount: Int = 0
            private set
        var playedParts: Int = 0
            private set
        private var lastEndMs: Long = 0L
        private var waitSinceMs: Long = 0L
        private val missingParts = mutableSetOf<Int>()
        val missingCount: Int get() = missingParts.size

        fun onDeferred(count: Int) {
            deferredNow = count
            if (count > deferredMax) deferredMax = count
        }

        /** 要約後の放出計画で畳んだ・確認へ回した件数 (sub 4031)。 */
        fun onReleasePlan(plan: DeferredReleasePlan) {
            foldedCount += plan.foldedIds.size
            duplicateCount += plan.duplicateIds.size
            promptRoutedCount += plan.promptIds.size
        }

        fun onMissing(part: Int?) {
            if (part != null && part > 0) missingParts.add(part)
        }

        fun onWaitStart(nowMs: Long) {
            if (waitSinceMs == 0L) {
                waitSinceMs = nowMs
                waitCount++
            }
        }

        fun onWaitEnd(nowMs: Long) {
            if (waitSinceMs > 0L) {
                waitTotalMs += maxOf(0L, nowMs - waitSinceMs)
                waitSinceMs = 0L
            }
        }

        fun onClipStart(isFiller: Boolean, nowMs: Long) {
            onWaitEnd(nowMs)
            if (isFiller && firstFillerStartMs == 0L) {
                firstFillerStartMs = nowMs
            }
            if (!isFiller && firstPartStartMs == 0L) {
                firstPartStartMs = nowMs
            }
            if (lastEndMs > 0L && nowMs > lastEndMs) {
                val gap = nowMs - lastEndMs
                gapCount++
                gapTotalMs += gap
                if (gap > gapMaxMs) gapMaxMs = gap
            }
        }

        fun onClipEnd(isFiller: Boolean, nowMs: Long) {
            lastEndMs = nowMs
            if (!isFiller) playedParts++
        }

        fun onComplete(nowMs: Long) {
            onWaitEnd(nowMs)
            if (completedAtMs == 0L) completedAtMs = nowMs
        }

        private fun sec(ms: Long): String =
            if (ms <= 0L) "-" else "${ms / 1000}秒"

        fun format(nowMs: Long): String {
            val waitMs = waitTotalMs +
                if (waitSinceMs > 0L) {
                    maxOf(0L, nowMs - waitSinceMs)
                } else {
                    0L
                }
            val totalMs = when {
                completedAtMs > 0L && startedAtMs > 0L ->
                    completedAtMs - startedAtMs
                startedAtMs > 0L -> nowMs - startedAtMs
                else -> 0L
            }
            return "要約計測: 合図まで" +
                sec(
                    if (firstFillerStartMs > 0L &&
                        startedAtMs > 0L
                    ) {
                        firstFillerStartMs - startedAtMs
                    } else {
                        0L
                    }
                ) +
                "・本文1文目まで" +
                sec(
                    if (firstPartStartMs > 0L &&
                        startedAtMs > 0L
                    ) {
                        firstPartStartMs - startedAtMs
                    } else {
                        0L
                    }
                ) +
                "・文間無音 合計${sec(gapTotalMs)}" +
                " 最大${sec(gapMaxMs)} ${gapCount}回" +
                "・生成待ち 合計${sec(waitMs)} ${waitCount}回" +
                "・保留中${deferredNow}件（最大${deferredMax}件）" +
                "・欠落${missingCount}件" +
                (if (missingParts.isNotEmpty()) {
                    "（パート" + missingParts.sorted()
                        .joinToString("・") + "）"
                } else {
                    ""
                }) +
                (if (foldedCount > 0 || duplicateCount > 0 ||
                    promptRoutedCount > 0
                ) {
                    "・畳み込み${foldedCount}件" +
                        "・重複${duplicateCount}件" +
                        "・確認回し${promptRoutedCount}件"
                } else {
                    ""
                }) +
                "・再生${playedParts}パート" +
                "・総${sec(totalMs)}" +
                if (completedAtMs > 0L) "（完了）" else "（進行中）"
        }
    }

    // ---------- sub 4031: 要約後の保留放出（TTL・畳み込み・
    // 重複排除・一斉放出防止） ----------

    // 要約完了後に確認なしで流してよい上限。キュー上限は
    // 中継ごとに50件・主予備で最大100件あり、要約中に溜まった
    // 分を全部そのまま流すと数十分の一斉放出になり得る。
    // 件数と総再生時間の両方で切り、残りは既存の確認
    // プロンプトへ回す（勝手に破棄しない）。
    const val DEFERRED_AUTO_RELEASE_MAX_CLIPS = 20
    const val DEFERRED_AUTO_RELEASE_MAX_MS = 300_000L
    // sub 5260: 要約・再生中に届いた新着（聞こえる状態で届いた
    // 分）は、古い保留とは別枠で確認なしに流す。文ごとの
    // クリップでは通常の返信でも20件・5分をすぐ超え、超過分が
    // 再び確認へ回って新着が永遠に後回しになる無限ループに
    // なっていたため。新着枠は中継上限（主予備で最大100件）と
    // 30分までとし、超過した場合は古い側から確認へ回す
    // （新しい側は必ず流れるので後回しが解消する）。
    const val FRESH_AUTO_RELEASE_MAX_CLIPS = 100
    const val FRESH_AUTO_RELEASE_MAX_MS = 30 * 60_000L
    // これより古い保留は自動放出の期限切れとして確認へ回す。
    // 要約の上限60分・遅着採用24時間を考えると、2時間超は
    // 「さっきの新着」ではなく溜まった分として扱うのが安全。
    const val DEFERRED_TTL_MS = 2 * 60 * 60 * 1000L
    // 同一内容（label=文そのもの・長さ・容量が一致）の重複と
    // みなす作成時刻の近さ。主予備へ同じ生成物が二重投入
    // された分を拾い、時間を空けて同じ文が再び来た分は残す。
    const val DEFERRED_DEDUPE_WINDOW_MS = 15 * 60 * 1000L
    // 要約完了後に放出ゲートを効かせる時間。予備側の遅着分を
    // 拾うには十分で、それ以降の通常新着は従来どおり流す。
    const val SUMMARY_RELEASE_GATE_MS = 10 * 60 * 1000L
    const val SUMMARY_TOMBSTONE_MAX = 8
    // 中止直後の開始ガードを効かせる時間。後始末は通常数秒で
    // 終わり、保留集合への反映後は選択側で塞げる。予備が
    // 落ちて中止後始末が片側だけ残っても、声を止め続けない。
    const val ABORT_START_GUARD_MS = 60_000L

    /**
     * 要約後の放出計画。auto=確認なしで流す、prompt=確認へ
     * 回す（期限切れ expiredIds を含む）、folded=要約に含まれ
     * ていたとみなして畳む、duplicate=同一ID・同一内容の重複。
     */
    data class DeferredReleasePlan(
        val autoIds: List<String>,
        val promptIds: List<String>,
        val foldedIds: List<String>,
        val duplicateIds: List<String>,
        val expiredIds: List<String>,
        val autoDurationMs: Long,
        // sub 5260: 予算消費の内訳（新着枠／古い保留枠）。
        val autoFreshClips: Int = 0,
        val autoFreshMs: Long = 0L,
        val autoBacklogClips: Int = 0,
        val autoBacklogMs: Long = 0L
    ) {
        val isEmpty: Boolean
            get() = autoIds.isEmpty() && promptIds.isEmpty() &&
                foldedIds.isEmpty() && duplicateIds.isEmpty()
    }

    /**
     * 要約中に保留した通常クリップの放出計画 (sub 4031)。
     *
     * 要約に含まれた通知の二重再生防止は、生成側の実測
     * （briefing-worker eligible_entries: text-log のうち
     * 要約リクエスト作成時刻以前の未再生分だけを要約する）に
     * 基づくウォーターマーク方式にする。アプリ側に通知番号は
     * 無いが、要約開始時刻（summaryStartedAtMs）以前に作られた
     * 未再生クリップは要約対象に入っていたとみなせるため畳む。
     * 開始時刻より後の新着は要約に入っていないので流す側へ。
     * 作成時刻不明・承認済み（本人が「流す」と答えた分）は
     * 畳まない。summaryStartedAtMs<=0（要約を聞いていない
     * 保留復帰）では畳み込み自体を行わない。
     *
     * 期限切れ（TTL超）と予算超過分は破棄せず確認へ回す。
     * 同一内容の重複は label（文そのもの）・duration・bytes の
     * 一致と作成時刻の近さで判定し、最初の1件だけ残す。
     */
    fun planDeferredRelease(
        clips: List<VoiceClip>,
        heldOriginalIds: Set<String>,
        approvedIds: Set<String>,
        summaryStartedAtMs: Long,
        nowMs: Long,
        autoBudgetClips: Int = DEFERRED_AUTO_RELEASE_MAX_CLIPS,
        autoBudgetMs: Long = DEFERRED_AUTO_RELEASE_MAX_MS,
        // sub 5260: これより後に作られた分は「再生中に届いた
        // 新着」として新着枠で流す。既定は要約開始時刻。
        // 保留復帰では畳み込み用 watermark=0 と分けて渡す。
        freshAfterMs: Long = summaryStartedAtMs,
        freshBudgetClips: Int = FRESH_AUTO_RELEASE_MAX_CLIPS,
        freshBudgetMs: Long = FRESH_AUTO_RELEASE_MAX_MS,
        // sub 5260: ゲート作成時刻。これより後の到着はゲートの
        // 対象にせず通常の新着としてそのまま流す（ゲート有効
        // 期間中の新着まで確認へ回すループを断つ）。0=対象制限
        // なし（旧ゲート互換）。
        deferredUntilMs: Long = 0L
    ): DeferredReleasePlan {
        val prompt = mutableListOf<String>()
        val folded = mutableListOf<String>()
        val duplicate = mutableListOf<String>()
        val expired = mutableListOf<String>()
        val seenIds = mutableSetOf<String>()
        val seenContent = mutableMapOf<String, Long>()
        val fresh = mutableListOf<VoiceClip>()
        val backlog = mutableListOf<VoiceClip>()
        for (clip in clips) {
            if (!isNormalClip(clip)) continue
            if (clip.id in heldOriginalIds) continue
            if (clip.id in approvedIds) continue
            // ゲート作成後の到着は対象外（通常経路で流れる）。
            if (deferredUntilMs > 0L && clip.createdAtMs > deferredUntilMs) {
                continue
            }
            if (!seenIds.add(clip.id)) {
                duplicate.add(clip.id)
                continue
            }
            val label = clip.label.trim()
            val fingerprint = if (label.isNotEmpty() &&
                clip.durationMs > 0L && clip.createdAtMs > 0L
            ) {
                "$label\u001F${clip.durationMs}\u001F${clip.bytes}"
            } else {
                null
            }
            if (fingerprint != null) {
                val firstAt = seenContent[fingerprint]
                if (firstAt != null &&
                    kotlin.math.abs(clip.createdAtMs - firstAt) <=
                    DEFERRED_DEDUPE_WINDOW_MS
                ) {
                    duplicate.add(clip.id)
                    continue
                }
                if (firstAt == null) {
                    seenContent[fingerprint] = clip.createdAtMs
                }
            }
            if (summaryStartedAtMs > 0L && clip.createdAtMs > 0L &&
                clip.createdAtMs <= summaryStartedAtMs
            ) {
                folded.add(clip.id)
                continue
            }
            if (clip.createdAtMs > 0L &&
                nowMs - clip.createdAtMs > DEFERRED_TTL_MS
            ) {
                expired.add(clip.id)
                prompt.add(clip.id)
                continue
            }
            if (freshAfterMs > 0L && clip.createdAtMs > freshAfterMs) {
                fresh.add(clip)
            } else {
                backlog.add(clip)
            }
        }
        // 新着枠は新しい側から割り当てる。超過したら古い側が
        // 確認へ回り、新しい音声は必ず流れる（後回し解消）。
        val autoIds = linkedSetOf<String>()
        var freshMs = 0L
        var freshCount = 0
        for (clip in fresh.sortedByDescending { it.createdAtMs }) {
            val durationMs = clip.durationMs.coerceAtLeast(0L)
            if (freshCount < freshBudgetClips &&
                (freshCount == 0 || freshMs + durationMs <= freshBudgetMs)
            ) {
                autoIds.add(clip.id)
                freshCount++
                freshMs += durationMs
            } else {
                prompt.add(clip.id)
            }
        }
        // 古い保留枠は従来どおり古い順。超過・期限切れは破棄
        // せず確認へ回し、件数が多ければ要約が案内される。
        var backlogMs = 0L
        var backlogCount = 0
        for (clip in backlog) {
            val durationMs = clip.durationMs.coerceAtLeast(0L)
            if (backlogCount < autoBudgetClips &&
                (backlogCount == 0 ||
                    backlogMs + durationMs <= autoBudgetMs)
            ) {
                autoIds.add(clip.id)
                backlogCount++
                backlogMs += durationMs
            } else {
                prompt.add(clip.id)
            }
        }
        // auto は入力順（再生順）へ戻す。
        val autoOrdered = clips.map { it.id }.filter { it in autoIds }
            .distinct()
        return DeferredReleasePlan(
            autoOrdered, prompt, folded, duplicate, expired,
            freshMs + backlogMs,
            autoFreshClips = freshCount, autoFreshMs = freshMs,
            autoBacklogClips = backlogCount,
            autoBacklogMs = backlogMs)
    }

    /**
     * 要約終了直後の放出ゲート状態 (sub 4031)。完了時は
     * watermark=要約開始時刻で畳み込みを効かせ、確認回し分は
     * その場で確認セッションを出す。保留復帰（失敗・停滞）時は
     * 要約を聞いていないので watermark=0（畳まない）で、
     * 確認回し分は原文の保留集合へ合流させる（joinHeld）。
     * 予算は主・予備の両 pass で共有し、消費のたびに減らす。
     */
    data class SummaryReleaseGate(
        val watermarkMs: Long,
        val budgetClips: Int,
        val budgetMs: Long,
        val untilMs: Long,
        val joinHeld: Boolean,
        // sub 5260: 新着判定の起点（要約開始時刻）と、ゲート
        // 対象の到着上限（ゲート作成時刻）、新着枠の残予算。
        val freshAfterMs: Long = 0L,
        val cutoffMs: Long = 0L,
        val freshBudgetClips: Int = FRESH_AUTO_RELEASE_MAX_CLIPS,
        val freshBudgetMs: Long = FRESH_AUTO_RELEASE_MAX_MS
    ) {
        fun isActive(nowMs: Long): Boolean =
            untilMs > 0L && nowMs < untilMs
    }

    /** 墓標集合へ追加する（重複は末尾へ寄せ、上限で古い順に落とす）。 */
    fun mergeSummaryTombstones(
        existing: List<String>,
        add: String?,
        max: Int = SUMMARY_TOMBSTONE_MAX
    ): List<String> {
        if (add.isNullOrBlank()) return existing
        val list = existing.filter { it != add }.toMutableList()
        list.add(add)
        while (list.size > max) list.removeAt(0)
        return list
    }

    /**
     * このクリップを今開始してよいか (sub 4031、停止後誤再生
     * 防止)。選択後にダウンロードしている間に中止・要約終了が
     * 起きても、開始直前で塞ぐ。要約系は進行中リクエストの
     * ものだけ。中止直後は、中止時点で存在した分（作成時刻が
     * 中止以前・不明）の開始を止め、中止後の新着は止めない。
     * 一時停止（フォーカス一時喪失）はここでは扱わない:
     * 止めるのは手動キャンセルと要約終了だけで、自動一時停止
     * からは続き再生できる（分離の要点）。
     */
    fun shouldStartClip(
        clip: VoiceClip,
        queueDecision: String?,
        activeSummaryRequestId: String?,
        tombstoneIds: Set<String>,
        abortPending: Boolean,
        abortStartedAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (isSummaryRelatedClip(clip)) {
            if (queueDecision != "summary") return false
            if (!isSummaryClipForRequest(clip, activeSummaryRequestId)) {
                return false
            }
            if (clip.summaryRequestId != null &&
                clip.summaryRequestId in tombstoneIds
            ) {
                return false
            }
        }
        if (abortPending && abortStartedAtMs > 0L &&
            nowMs - abortStartedAtMs <= ABORT_START_GUARD_MS &&
            (clip.createdAtMs <= 0L ||
                clip.createdAtMs <= abortStartedAtMs)
        ) {
            return false
        }
        return true
    }

    /** 進行中リクエストの未再生要約パートが残っているか。 */
    fun hasUnplayedSummaryPart(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        requestId: String?
    ): Boolean = clips.any { clip ->
        isSummaryClip(clip) && isSummaryClipForRequest(clip, requestId) &&
            clip.id !in playedIds
    }

    // 要約を選んでから完了しない場合に保留へ戻すまでの上限。
    // 生成が長引く実績（2026-12-16、選択から約37分でパート到着）
    // を受け15分から60分へ延長 (sub 3663)。
    const val SUMMARY_TIMEOUT_MS = 60 * 60 * 1000L

    fun isSummaryTimedOut(startedAtMs: Long, nowMs: Long): Boolean =
        startedAtMs > 0L && nowMs - startedAtMs >= SUMMARY_TIMEOUT_MS

    // 生成が静かに死んだ場合の早期解除 (sub 4020 レビュー
    // P2-2)。パート再生・未再生パートの観測を進捗として記録し、
    // 聞こえる状態でこの時間進捗が無ければ保留へ戻す。保留へ
    // 戻しても原文は消えず、遅れて届いたパートは孤児採用で
    // 再開できるため、60分の上限より早く諦めても失わない。
    const val SUMMARY_STALL_TIMEOUT_MS = 20 * 60 * 1000L

    fun isSummaryStalled(
        lastProgressAtMs: Long,
        nowMs: Long
    ): Boolean =
        lastProgressAtMs > 0L &&
            nowMs - lastProgressAtMs >= SUMMARY_STALL_TIMEOUT_MS

    // sub 4101: 要約再生中に他メディアが音声フォーカスを取ったら、
    // 要約を一時停止して他メディア終了後に続きから再開する。
    // ただし無期限に排他を握ると通常音声まで止まるため、フォーカス
    // 喪失がこの時間続いたら要約を保留へ戻して通常音声を解放する。
    const val SUMMARY_FOCUS_BLOCK_TIMEOUT_MS = 5 * 60_000L

    fun isSummaryFocusBlockTimedOut(
        firstBlockedAtMs: Long,
        nowMs: Long
    ): Boolean =
        firstBlockedAtMs > 0L &&
            nowMs - firstBlockedAtMs >=
                SUMMARY_FOCUS_BLOCK_TIMEOUT_MS

    /** 一時停止を許す上限。要約は他メディア終了待ちを長めに取る。 */
    fun maxPauseTotalMs(isSummaryRelated: Boolean): Long =
        if (isSummaryRelated) {
            SUMMARY_FOCUS_BLOCK_TIMEOUT_MS
        } else {
            90_000L
        }

    /**
     * 一時停止中にフォーカス再取得を試してよいか。他メディアが
     * 鳴っている間に MAY_DUCK で取り直すと相手をダッキングして
     * 要約が重なるため、鳴っていない時だけ試す (sub 4101)。
     */
    fun shouldRetryAudioFocus(
        musicActive: Boolean,
        pausedTotalMs: Long,
        lastRetryPausedTotalMs: Long,
        permanentLoss: Boolean = true,
        inCall: Boolean = false
    ): Boolean =
        // 一時割り込み (LOSS_TRANSIENT) は GAIN 待ちが正しく、
        // 取り直すと通話・ナビを潰す。要約の恒常的喪失だけ。
        permanentLoss && !inCall && !musicActive &&
            pausedTotalMs >= 3_000L &&
            pausedTotalMs - lastRetryPausedTotalMs >= 3_000L

    /**
     * 要約リクエスト状態の取得結果 (v4.0.41)。finalPartCount は
     * 中継が確定した要約パート総数（final_part_count）で、未確定・
     * 欠落・JSON null・取得失敗では null。確定数が来ればそれを
     * 正とし、来ない旧中継では60秒猶予を保険として残す
     * （isSummaryComplete の両立形）。
     * totalParts / generatedParts は進捗表示用（v4.0.64）。
     * 本文を分割した時点で total_parts が、音声パートが出来る
     * たびに generated_parts が中継から返る前提で、欠落・
     * JSON null・旧中継・予備中継では null になり、表示は
     * クリップの summary_part / summary_total で数える従来の
     * 数え方へ戻る。完了判定には使わない。
     */
    data class SummaryRequestStatus(
        val status: String?,
        val finalPartCount: Int?,
        val totalParts: Int? = null,
        val generatedParts: Int? = null
    )

    /**
     * 要約状態応答を解釈する (v4.0.41)。壊れた応答・想定外の型・
     * 負の確定数は「不明」（null）へ倒し、完了判定を fail-closed
     * にする。status の欠落・空文字も null。
     */
    fun parseSummaryRequestStatus(
        body: String?
    ): SummaryRequestStatus {
        if (body.isNullOrBlank()) {
            return SummaryRequestStatus(null, null)
        }
        return try {
            val json = JSONObject(body)
            val status = if (json.isNull("status")) {
                null
            } else {
                json.optString("status").trim().ifEmpty { null }
            }
            fun nonNegativeInt(key: String): Int? {
                val raw = if (json.isNull(key)) {
                    null
                } else {
                    json.opt(key)
                }
                return (raw as? Number)
                    ?.takeIf {
                        it.toDouble() >= 0.0 &&
                            it.toDouble() == it.toInt().toDouble()
                    }
                    ?.toInt()
            }
            SummaryRequestStatus(
                status,
                nonNegativeInt("final_part_count"),
                // 総数0は「まだ分割できていない」と同じ扱いで
                // 未確定（null）へ倒す。生成済み0は有効な値。
                totalParts = nonNegativeInt("total_parts")
                    ?.takeIf { it > 0 },
                generatedParts = nonNegativeInt("generated_parts"))
        } catch (_: Exception) {
            SummaryRequestStatus(null, null)
        }
    }

    /**
     * 確定数不明（旧中継）での done 完了猶予 (v4.0.40)。
     * done を初めて確認してからこの時間、未再生パート0の観測が
     * 続いた時だけ完了にする保険。確定パート数が来る中継では
     * 使わない（確定数が正）。
     */
    const val SUMMARY_DONE_ZERO_PART_GRACE_MS = 60_000L

    /**
     * 要約を全部聞き終えたか (sub 3652、v4.0.41 で確定パート数
     * 方式と60秒猶予の両立形へ)。未再生パートが残っている間は
     * どの経路でも完了にしない（実在するパートは先に聞く）。
     *
     * 確定パート数（finalPartCount）が来ている場合、それを正と
     * する:
     * - 確定0件: status=done の時だけ即完了（要約パートが1つも
     *   作られないまま終わった trailing 連鎖分。sub 5452 の
     *   「要約排他が解けない」問題はこの形で解く）
     * - 確定>0: playedPart >= 確定数 の全件再生で完了。
     *   playedPart>0 でも確定数未満なら完了にしない（後続
     *   パートの遅着を墓標で弾かない）
     *
     * 確定数不明（null、旧中継・未確定・取得失敗）の場合は
     * 従来の保険へ倒す:
     * - クリップ側 total が既知なら playedPart >= total の時
     *   だけ完了する。playedPart>0 でも total 未満なら、done で
     *   未再生が一覧に無くても完了にしない（確認点②）
     * - total も未知なら、done 初回確認から
     *   SUMMARY_DONE_ZERO_PART_GRACE_MS 以上・未再生0継続で
     *   完了する（v4.0.40 の60秒待ち。起点の遷移は
     *   summaryDoneFirstSeenAfterObservation が決める）
     */
    fun isSummaryComplete(
        playedPart: Int,
        total: Int,
        hasUnplayedSummaryPart: Boolean,
        status: String?,
        finalPartCount: Int?,
        doneFirstSeenAtMs: Long = 0L,
        nowMs: Long = 0L
    ): Boolean {
        if (hasUnplayedSummaryPart) return false
        if (finalPartCount != null) {
            if (finalPartCount < 0) return false
            return if (finalPartCount == 0) {
                status == "done"
            } else {
                playedPart >= finalPartCount
            }
        }
        if (total > 0) return playedPart >= total
        if (status != "done") return false
        return doneFirstSeenAtMs > 0L &&
            nowMs - doneFirstSeenAtMs >=
                SUMMARY_DONE_ZERO_PART_GRACE_MS
    }

    /**
     * 完了が「確定数不明・total不明・未再生0・60秒猶予」だけに
     * よる仮完了か (v4.0.42)。この形だけ墓標を仮墓標にし、
     * 同じ依頼の1番パートが遅着したら一度だけ救済採用する。
     * 確定0件・全件再生・total到達の完了は確定完了で、
     * 遅着パートは従来どおり墓標で片付ける。
     */
    fun isProvisionalSummaryCompletion(
        playedPart: Int,
        total: Int,
        hasUnplayedSummaryPart: Boolean,
        status: String?,
        finalPartCount: Int?,
        doneFirstSeenAtMs: Long = 0L,
        nowMs: Long = 0L
    ): Boolean =
        playedPart == 0 && total <= 0 &&
            finalPartCount == null &&
            isSummaryComplete(
                playedPart, total, hasUnplayedSummaryPart, status,
                finalPartCount, doneFirstSeenAtMs, nowMs)

    /**
     * 確定パート数の保持（v4.0.42、くろこ先生 v4.0.41
     * レビュー対応）。一度観測した確定数は依頼IDごとに
     * Prefs へ永続化し、後から null（予備中継・旧中継・
     * 取得失敗）が来ても消さない。主で確定2件を見た後に
     * 再起動し、予備が null＋空一覧を返しても、60秒猶予の
     * 保険へ落ちて未再生パートを墓標化しないため。新しい
     * 確定数が来ても同一依頼では大きい方を保持し（減らさない）、
     * 別の依頼IDの保持値は
     * 流用しない。保持値の消去は次の要約開始時だけ
     * （Prefs.setSummaryRequest）。
     */
    fun summaryFinalPartCountAfterObservation(
        storedRequestId: String?,
        storedFinalPartCount: Int?,
        requestId: String,
        observedFinalPartCount: Int?
    ): Int? {
        val stored = if (storedRequestId == requestId) {
            storedFinalPartCount?.takeIf { it >= 0 }
        } else {
            null
        }
        val observed = observedFinalPartCount?.takeIf { it >= 0 }
        // 同一依頼では確定数を減らさない (v4.0.42 くろこ先生
        // レビュー)。主で確定2件を見た後に予備が確定0件+done
        // を返しても、2件再生し終えるまで完了にしない。
        return when {
            stored != null && observed != null ->
                maxOf(stored, observed)
            else -> observed ?: stored
        }
    }

    /**
     * done 猶予（確定数不明の保険）の起点を、観測1回分で更新
     * する (v4.0.40、v4.0.41 で確認点①を追加)。done かつ
     * 未再生0の観測が続く間だけ起点を保持し、次の観測では
     * 起点を消して数え直す:
     * - 未再生パートの出現
     * - 状態取得失敗（status=null）
     * - done 以外の状態
     * - パート一覧（clips）取得失敗（clipsFetchFailed）。
     *   status 取得だけ成功しても、未再生有無が不明な観測では
     *   猶予を進めない。一覧取得失敗を hasUnplayed=false と
     *   誤認して起点を保持・完了させる経路を塞ぐ
     * 呼び出し側は戻り値を Prefs へ永続化する。
     */
    fun summaryDoneFirstSeenAfterObservation(
        previousDoneFirstSeenAtMs: Long,
        status: String?,
        hasUnplayedSummaryPart: Boolean,
        nowMs: Long,
        clipsFetchFailed: Boolean = false
    ): Long =
        if (status == "done" && !hasUnplayedSummaryPart &&
            !clipsFetchFailed
        ) {
            if (previousDoneFirstSeenAtMs > 0L) {
                previousDoneFirstSeenAtMs
            } else {
                nowMs
            }
        } else {
            0L
        }

    /**
     * 要約を諦めて原文を保留へ戻すべきか（失敗・タイムアウト）。
     * startedAtMs <= 0 は記録が壊れた状態で、従来は
     * isSummaryTimedOut が常に false になり永久に解除されな
     * かった。即 revert の保険にする (P2-2)。進捗ハート
     * ビートの停滞判定は audible の時だけ効かせる（聞こえない
     * 間に進捗が無いのは生成の死ではないため）。
     */
    fun shouldRevertSummary(
        status: String?,
        startedAtMs: Long,
        nowMs: Long,
        lastProgressAtMs: Long = 0L,
        audible: Boolean = false
    ): Boolean =
        status == "failed" || startedAtMs <= 0L ||
            isSummaryTimedOut(startedAtMs, nowMs) ||
            (audible && isSummaryStalled(lastProgressAtMs, nowMs))

    /**
     * 要約モードの排他再生 (sub 4020、2026-12-18 本人相談)。
     * 要約は一文ごとのストリーミング生成で、パートとパートの
     * 間に生成待ちの隙ができる。従来はその隙に通常クリップ・
     * ドライブ開始声かけが割り込んで混じっていた（「要約がまだ
     * 届いていない間は通常クリップを塞がない」設計）。要約を
     * 選んだ間は繋ぎ声と要約パートだけを再生し、通常・ドライブ・
     * 挨拶は要約完了（または失敗・タイムアウトで保留へ戻る、
     * 本人の中止）まで後回しにする。承認待ち・深刻な通知も
     * 割り込ませない: 急ぎの区別に使える kind が中継に無く
     * （通常クリップは全部同じ扱い）、ラベル推測で割り込ませると
     * 誤判定で混線が戻るため。承認・深刻通知はスマホ通知と
     * グローで即時に見えており、声は要約の終了合図の直後に
     * 溜まった分としてそのまま流れる（確認プロンプトで止めない。
     * 聞こえる状態で届いた新着を確認せず流す既存原則どおり）。
     */
    enum class SummaryGate {
        NOT_SUMMARY, PLAY_SUMMARY, WAIT_FOR_PART,
        // 先頭パートがイヤホン保留で鳴らせない間だけ、通常・
        // ドライブをスピーカーで先に流してよい (P2-3)。
        YIELD_TO_NORMAL_EARPHONE_HOLD
    }

    fun summaryGate(
        queueDecision: String?,
        summaryNextPresent: Boolean,
        blockedOnlyByEarphoneHold: Boolean = false
    ): SummaryGate = when {
        queueDecision != "summary" -> SummaryGate.NOT_SUMMARY
        summaryNextPresent -> SummaryGate.PLAY_SUMMARY
        blockedOnlyByEarphoneHold ->
            SummaryGate.YIELD_TO_NORMAL_EARPHONE_HOLD
        else -> SummaryGate.WAIT_FOR_PART
    }

    /**
     * 要約中に後回しにした挨拶の後始末 (sub 4020 レビュー
     * P1)。挨拶未完了のまま要約が完了したら、その日の挨拶後
     * 確認を抑制する印を付ける。印が無いと要約完了→挨拶再生
     * →挨拶後確認が発火し、「要約後は確認なしで溜まった通常
     * 音声をそのまま流す」が破れて無回答の間ずっと保留になる。
     * 挨拶がまだ始まっていない（待ちなし）場合は印を付けない:
     * 要約の後に初めてつないだ挨拶の確認まで消さないため。
     */
    fun shouldSuppressGreetingPromptAfterSummary(
        pendingDate: String?,
        completedDate: String?,
        serviceDate: String
    ): Boolean =
        pendingDate == serviceDate && completedDate != serviceDate

    /** 挨拶後確認を今始めてよいか（抑制印・要約中を除く）。 */
    fun shouldStartGreetingQueuePrompt(
        greetingEnabled: Boolean,
        completedDate: String?,
        promptDate: String?,
        suppressDate: String?,
        serviceDate: String,
        queueDecision: String?
    ): Boolean =
        greetingEnabled && completedDate == serviceDate &&
            promptDate != serviceDate &&
            suppressDate != serviceDate &&
            queueDecision != "summary"

    /** 要約モード中は要約以外の再生（挨拶含む）を後回しにする。 */
    fun shouldDeferNonSummaryForSummary(queueDecision: String?): Boolean =
        queueDecision == "summary"

    fun pendingNormalClips(
        clips: List<VoiceClip>,
        playedIds: Set<String>
    ): List<VoiceClip> = clips.filter { isNormalClip(it) && it.id !in playedIds }

    /**
     * 今日の挨拶クリップ。created_at が無いものは中継の旧応答として
     * 今日分とみなす。前日以前のものは stale として別に片付ける。
     */
    fun greetingClipForDate(
        clips: List<VoiceClip>,
        serviceDate: String,
        playedIds: Set<String>
    ): VoiceClip? = clips.firstOrNull { clip ->
        isGreetingClip(clip) && clip.id !in playedIds &&
            (clip.createdAtMs <= 0L || serviceDate(clip.createdAtMs) == serviceDate)
    }

    fun staleGreetingClips(
        clips: List<VoiceClip>,
        serviceDate: String,
        completedDate: String?,
        playedIds: Set<String>
    ): List<VoiceClip> = clips.filter { clip ->
        if (!isGreetingClip(clip) || clip.id in playedIds) {
            false
        } else if (completedDate == serviceDate) {
            true
        } else {
            clip.createdAtMs > 0L && serviceDate(clip.createdAtMs) < serviceDate
        }
    }

    /**
     * 事前生成分が無く fallback 生成待ちの間、通常クリップを少しだけ
     * 待たせて挨拶の優先を守る。生成が来なければ通常再生へ戻す。
     */
    fun shouldHoldNormalForGreeting(
        pendingDate: String?,
        serviceDate: String,
        completedDate: String?,
        greetingPresent: Boolean,
        connectedAtMs: Long,
        nowMs: Long,
        holdMs: Long = 180_000L,
        suppressDate: String? = null
    ): Boolean =
        // 要約で後回しにした挨拶の生成待ちで、要約後の通常
        // 音声を再び止めない (P1)。挨拶自体は届いたら流れる。
        suppressDate != serviceDate &&
            pendingDate == serviceDate && completedDate != serviceDate &&
            !greetingPresent && connectedAtMs > 0L &&
            nowMs - connectedAtMs in 0..holdMs

    // v3.9.108 (sub 3518): 接続検知から挨拶再生までの意図的なラグ。
    // Bluetooth接続後、実際にイヤホンをつけるまで少し時間がかかるため、
    // 既定12秒待ってから挨拶を流す。設定で0〜30秒に変えられる。
    const val GREETING_DELAY_DEFAULT_SEC = 12
    const val GREETING_DELAY_MAX_SEC = 30
    const val GREETING_DEBOUNCE_MS = 1_500L

    /** 挨拶再生開始までの残りラグ（ms）。接続時刻が無い場合は0。 */
    fun greetingDelayRemainingMs(
        connectedAtMs: Long,
        nowMs: Long,
        delaySec: Int
    ): Long {
        if (connectedAtMs <= 0L) return 0L
        // 揺れ判定（デバウンス1.5秒）より前に挨拶・生成依頼を始めない。
        // ラグ設定「なし」でもこの下限は効く。壁時計の巻き戻しで
        // connectedAt が未来になっても、残りは設定ラグ以内に収める。
        val effectiveMs = maxOf(
            delaySec.coerceIn(0, GREETING_DELAY_MAX_SEC) * 1000L,
            GREETING_DEBOUNCE_MS
        )
        return (connectedAtMs + effectiveMs - nowMs)
            .coerceIn(0L, effectiveMs)
    }

    /**
     * イヤホン接続後のキュー流しディレイ残り（sub 3657）。
     * 挨拶が無い接続（その日2回目以降・挨拶対象外のイヤホン等）でも、
     * 接続直後に溜まったキューや確認プロンプトを流し始めない。
     * ラグ秒数は挨拶ラグ設定と共通（設定を増やさず、つけるまでの
     * 時間という同じ意味で揃える）。イヤホンが外れている間は
     * スピーカー再生を遅らせないため0。接続時刻が無い場合も0。
     */
    fun earphoneQueueDelayRemainingMs(
        hasEarphones: Boolean,
        connectedAtMs: Long,
        nowMs: Long,
        delaySec: Int
    ): Long = if (!hasEarphones) {
        0L
    } else {
        greetingDelayRemainingMs(connectedAtMs, nowMs, delaySec)
    }

    /**
     * キュー確認通知を今提示してよいか（sub 3657）。
     * イヤホン使用中はスマホがスリープ状態で選べないため、画面オン
     * かつロック解除（スマホを開いた状態）で初めて提示する。
     * 画面オンでもロック中は提示せず、ロック解除を待つ。
     */
    fun shouldPresentQueuePrompt(
        screenInteractive: Boolean,
        keyguardLocked: Boolean
    ): Boolean = screenInteractive && !keyguardLocked

    // v4.0.24 (sub 5142): 画面スリープ中も聞こえる状態の新着を
    // 通常再生するための保持条件。画面ONではCPUが起きているので
    // 保持しない。手動一時停止・マナー／おやすみ／音量0・通話・
    // イヤホン待ち・声オフ（decide != PLAY）でも保持しない
    // （その間は意図して溜める仕様で、復帰時に確認する）。
    // 保持はポーリング周期ごとにタイムアウト付きで更新し、
    // 条件が外れたら即解放する。常時保持にはしない。
    const val SCREEN_OFF_WAKE_LOCK_TIMEOUT_MS = 45_000L

    fun shouldHoldScreenOffWakeLock(
        started: Boolean,
        decision: Decision,
        screenInteractive: Boolean
    ): Boolean = started && decision == Decision.PLAY &&
        !screenInteractive

    /**
     * 定期ポーリングの二重実行を避けるか (sub 5142)。Handler の
     * 15秒周期と allowWhileIdle アラームの保険が両方生きている
     * 間、どちらか一方だけが取得し、中継読み取りを増やさない。
     * 直近の定期取得から下限未満なら後発を捨てる。状態変化の
     * pollNow（periodic=false）はこの判定を通さない。
     */
    fun shouldSkipPeriodicPoll(
        lastPeriodicPollElapsedMs: Long,
        nowElapsedMs: Long,
        minIntervalMs: Long = 10_000L
    ): Boolean = lastPeriodicPollElapsedMs > 0L &&
        nowElapsedMs - lastPeriodicPollElapsedMs in 0 until minIntervalMs

    /** 電池最適化の除外状態の表示文 (sub 5142)。 */
    fun batteryOptimizationLabel(exempt: Boolean): String =
        if (exempt) "除外済み" else "未除外"

    /**
     * 挨拶シーケンス（接続検知→ラグ→挨拶再生）が進行中か（sub 3518）。
     * 進行中はキュー確認・通常再生を後ろへ回し、挨拶を先に最後まで
     * 流してから確認を出す直列化を保証する。生成が来ないまま
     * ラグ＋生成待ち上限を過ぎたら塞がない（通常再生へ戻す）。
     */
    fun isGreetingSequenceBlocking(
        enabled: Boolean,
        pendingDate: String?,
        completedDate: String?,
        serviceDate: String,
        connectedAtMs: Long,
        nowMs: Long,
        delaySec: Int,
        generationHoldMs: Long = 180_000L,
        attemptCount: Int = 0,
        suppressDate: String? = null
    ): Boolean {
        // 試行済み（早期中断でクールダウン中）は塞がない。再試行は
        // 10分後で、その間キュー確認・通常再生を止める理由が無い。
        // 要約で後回しにした挨拶（抑制印あり）も塞がない (P1)。
        if (!enabled || pendingDate != serviceDate ||
            completedDate == serviceDate || connectedAtMs <= 0L ||
            attemptCount > 0 || suppressDate == serviceDate
        ) {
            return false
        }
        val windowMs = delaySec.coerceIn(0, GREETING_DELAY_MAX_SEC) * 1000L +
            generationHoldMs
        return nowMs - connectedAtMs in 0..windowMs
    }

    /**
     * 挨拶のために一覧取得まで進むべきか (sub 3611)。
     * 接続遷移を取りこぼして挨拶待ちが記録されていない朝でも、
     * XM5がつながっていて今日の挨拶が未完了なら取得して挨拶を
     * 試みる。マナー・おやすみ等のスピーカー保留判定で早期return
     * すると、事前生成済みの挨拶クリップにも届かなかった。
     */
    fun isGreetingRelevant(
        enabled: Boolean,
        pendingDate: String?,
        completedDate: String?,
        serviceDate: String,
        hasTargetEarphone: Boolean
    ): Boolean = enabled && (
        pendingDate == serviceDate ||
            completedDate == serviceDate ||
            (completedDate != serviceDate && hasTargetEarphone)
        )

    /**
     * 接続遷移を取りこぼした場合の挨拶復旧を許す時間帯 (sub 3611)。
     * 夜間・未装着のままケース内で接続中のXM5へ挨拶を流して
     * 消費しないよう、朝（04:00〜12:00 JST）に限る。
     */
    fun isGreetingRecoveryWindow(nowMs: Long): Boolean {
        val hour = Instant.ofEpochMilli(nowMs)
            .atZone(ZoneId.of("Asia/Tokyo")).hour
        return hour in 4..11
    }

    /**
     * 接続遷移を取りこぼした場合の挨拶待ち復旧 (sub 3611)。
     * 夜間にプロセスが落とされ、イヤホンをつけた後にサービスが
     * 再開すると接続遷移が起きず挨拶待ちが記録されなかった。
     * 朝の時間帯に、今日の挨拶が未完了で待ちも無く、試行ゲートが
     * 許可する時だけ、現在時刻を接続検知とみなして挨拶シーケンス
     * （ラグ→挨拶→キュー確認）へ入れる。
     */
    fun shouldRecoverGreetingOnStart(
        voiceEnabled: Boolean,
        greetingEnabled: Boolean,
        pendingDate: String?,
        completedDate: String?,
        serviceDate: String,
        hasTargetEarphone: Boolean,
        attemptDate: String? = null,
        attemptCount: Int = 0,
        lastAttemptAtMs: Long = 0L,
        nowMs: Long = 0L
    ): Boolean = voiceEnabled && greetingEnabled && hasTargetEarphone &&
        pendingDate != serviceDate && completedDate != serviceDate &&
        isGreetingRecoveryWindow(nowMs) &&
        greetingAttemptDecision(
            attemptDate, attemptCount, lastAttemptAtMs, serviceDate, nowMs
        ) == GreetingAttemptDecision.ALLOW

    enum class GreetingAttemptDecision { ALLOW, COOLDOWN, EXHAUSTED }

    const val GREETING_MAX_ATTEMPTS = 2
    const val GREETING_RETRY_COOLDOWN_MS = 10 * 60 * 1000L

    /**
     * 挨拶再生の試行ゲート（v3.9.93、sub 3434 繰り返し修正）。
     * 完了ゲートは再生成功後にしか立たないため、早期中断が続くと
     * 15秒ポーリング・再接続のたびに最初から繰り返していた。
     * 試行は再生前に記録し、1日最大2回・再試行は10分空ける。
     * 上限到達後はその日は見送って完了扱いに寄せる。
     */
    fun greetingAttemptDecision(
        attemptDate: String?,
        attemptCount: Int,
        lastAttemptAtMs: Long,
        serviceDate: String,
        nowMs: Long
    ): GreetingAttemptDecision {
        if (attemptDate != serviceDate || attemptCount <= 0) {
            return GreetingAttemptDecision.ALLOW
        }
        if (attemptCount >= GREETING_MAX_ATTEMPTS) {
            return GreetingAttemptDecision.EXHAUSTED
        }
        return if (nowMs - lastAttemptAtMs >= GREETING_RETRY_COOLDOWN_MS) {
            GreetingAttemptDecision.ALLOW
        } else {
            GreetingAttemptDecision.COOLDOWN
        }
    }

    fun selectNextNormalClip(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        earphoneHoldIds: Set<String>,
        hasEarphones: Boolean,
        queueHeldIds: Set<String>,
        excludeIds: Set<String> = emptySet(),
        // sub 5260: 新着を古い承認済み保留より先に流す
        // （優先度: 要約/挨拶 > 新着 > 承認済み保留 >
        // 確認待ち保留）。新着同士・保留同士は従来どおり
        // 一覧順（古い順）。0=優先なし（従来動作）。
        freshAfterMs: Long = 0L,
        backlogAfterMs: Long = 0L,
        approvedIds: Set<String> = emptySet()
    ): VoiceClip? {
        fun selectable(clip: VoiceClip): Boolean =
            isNormalClip(clip) && clip.id !in playedIds &&
                clip.id !in queueHeldIds && clip.id !in excludeIds &&
                !isClipHeldForEarphones(
                    clip.id, earphoneHoldIds, hasEarphones)
        if (freshAfterMs > 0L) {
            clips.firstOrNull { clip ->
                selectable(clip) && clip.id !in approvedIds &&
                    clip.createdAtMs > 0L &&
                    (clip.createdAtMs > freshAfterMs ||
                        (backlogAfterMs > 0L &&
                            clip.createdAtMs <= backlogAfterMs))
            }?.let { return it }
        }
        return clips.firstOrNull { selectable(it) }
    }

    /**
     * 確認対象にする溜まりの窓の下限 (sub 5260)。聞こえない
     * 期間があった場合はその開始時刻で、それ以前に届いて再生
     * 待ちだった新着を巻き込まない。ずっと聞こえていた場合
     * （スピーカー再生中のイヤホン接続等）は今を下限にし、
     * 保留分と作成時刻不明だけを確認対象にする。開始直後の
     * 接続免除では開始前の溜まりを逃がさないため0にする。
     * 聞こえない期間の開始が不明な場合も0（fail-closed）。
     */
    fun backlogWindowStartMs(
        prevWasPlay: Boolean,
        inaudibleSinceMs: Long,
        serviceElapsedMs: Long,
        nowMs: Long
    ): Long = when {
        serviceElapsedMs in 0 until QUEUE_PROMPT_MIN_INAUDIBLE_MS -> 0L
        !prevWasPlay && inaudibleSinceMs > 0L -> inaudibleSinceMs
        !prevWasPlay -> 0L
        else -> nowMs
    }

    /**
     * 聞こえる期間の開始後に届いた新着か (sub 5260)。作成時刻
     * 不明・期間開始不明は新着とみなさない（fail-closed）。
     */
    fun isFreshLiveClip(
        clipCreatedAtMs: Long,
        audiblePeriodStartedAtMs: Long
    ): Boolean =
        clipCreatedAtMs > 0L && audiblePeriodStartedAtMs > 0L &&
            clipCreatedAtMs > audiblePeriodStartedAtMs

    /**
     * 確認対象の候補ID (sub 5260)。確認へ回してよいのは
     * 保留集合の分と、聞こえる期間の開始以前に溜まっていた
     * 分（作成時刻不明含む）だけ。期間開始後に届いた新着は、
     * 再生中・確認トリガー未消費の間に届いた分も含めて確認
     * 対象へ合流させず、そのまま流す。これが無いと、流す/
     * 要約の再生中に届いた新着が次の確認対象になって
     * 「確認→再生→新着がまた確認」の無限ループになる。
     * drain 側候補は作成時刻マップで同じ判定をする。
     */
    fun queuePromptCandidateIds(
        clips: List<VoiceClip>,
        drainCreatedAtMs: Map<String, Long>,
        approvedIds: Set<String>,
        heldIds: Set<String>,
        audiblePeriodStartedAtMs: Long,
        // sub 5260: 聞こえなかった期間の開始。これ以前に届いて
        // 再生待ちだった分は「聞こえる状態で届いた新着」なので
        // 確認対象にしない。0=下限なし（全部が溜まり候補）。
        backlogAfterMs: Long = 0L
    ): List<String> {
        fun inScope(id: String, createdAtMs: Long?): Boolean =
            id in heldIds ||
                audiblePeriodStartedAtMs <= 0L ||
                createdAtMs == null || createdAtMs <= 0L ||
                (createdAtMs <= audiblePeriodStartedAtMs &&
                    createdAtMs > backlogAfterMs)
        val fromClips = clips.filter { clip ->
            isNormalClip(clip) && inScope(clip.id, clip.createdAtMs)
        }.map { it.id }
        val fromDrain = drainCreatedAtMs.entries
            .filter { (id, createdAtMs) -> inScope(id, createdAtMs) }
            .map { it.key }
        return (fromClips + fromDrain).distinct()
            .filter { it !in approvedIds }
    }

    // v4.0.7 (sub 3908): 確認の件数は主＋予備の和集合（各側上限50件）
    // なので最大100件。通知表示・専用通知・音声プロンプトで同じ
    // 実件数を使う（旧: 音声だけ50で丸めて61件表示と食い違った）。
    // 要約対象は text-log 側で追い出し分も含み得るため、この件数は
    // 「流せる音声の件数」を指す。
    const val QUEUE_PROMPT_MAX_COUNT = 100
    // 表示統一（sub 4008）: 確認対象○件＝主＋予備合算の確認対象
    // クリップ和集合、音声○件＝実際に流せる音声で、どちらも同じ
    // 実件数。50は中継ごとの上限であって件数の丸めではないので、
    // 「（中継ごとの上限50）」と添える。表示・音声・生成依頼で同じ
    // 定義を使う。要約対象は確認対象を基準に text-log の追い出し分
    // も含み得る。
    // 既存の音声プロンプト資産は旧文言（通知○件・音声50件）で
    // 焼かれている。50件以下は数字が一致するので当面使えるが、
    // 51件以上は音声件数が嘘になるため資産を使わず、実件数の
    // 新文言で生成を依頼する（100件超の既存経路と同じ扱い）。
    const val QUEUE_PROMPT_ASSET_MAX_COUNT = 50
    fun queuePromptAssetCount(count: Int): Int =
        count.coerceIn(1, QUEUE_PROMPT_MAX_COUNT)
    fun shouldUseQueuePromptAsset(count: Int): Boolean =
        count in 1..QUEUE_PROMPT_ASSET_MAX_COUNT
    fun queuePromptDisplayText(count: Int): String =
        "確認対象${count}件・音声${count}件（中継ごとの上限50）"

    fun queuePromptText(count: Int): String =
        "${queuePromptDisplayText(count)}溜まってるけど流す？" +
            queuePromptGuidanceText(count) +
            "。答えは通知のボタンで選んでね"

    /**
     * sub 5394: 復帰要約が確認に含まれる時の表示文。ゲート蓄積分は
     * 本文のみ／原文クリップは畳み込みack済みで、アプリから原文を
     * 再生する手段が無い。「流す」は残っている原文クリップだけを
     * 流し、要約は流さない（＝要約を辞退する）ことを、選ぶ前に
     * 分かる文にする。件数は原文クリップの実件数だけで、要約対象の
     * 本文件数は中継応答に無いため数に入れない（嘘の件数を出さない）。
     */
    fun gateSummaryPromptText(count: Int): String =
        if (count > 0) {
            "${queuePromptDisplayText(count)}溜まってて、" +
                "聞こえなかった間の要約も用意できてるよ。" +
                "「流す」は原文だけ流して要約は流さないよ。" +
                "要約を聞くなら「要約」を選んでね"
        } else {
            "聞こえなかった間の声が溜まってて、要約が用意できてるよ。" +
                "原文の声は残ってないから、聞くなら「要約」を選んでね。" +
                "「流す」と要約は流れないよ"
        }

    /** ライブ通知本文用（選択肢の案内付き）。 */
    fun gateSummaryPromptLiveText(count: Int): String =
        gateSummaryPromptText(count) +
            "（「流す」「要約」「キュー削除」から選んでね。" +
            "答えない間は保留のままだよ）"

    // sub 5136: 一時停止が長かった再開では、溜まった分を雪崩れ
    // させず必ず確認（流す／要約／キュー削除）へ回す。開始時刻
    // 不明（旧版からの一時停止・再起動で記録が無い）は長かった
    // 扱いにする fail-closed。短い一時停止だけ確認を挟まない。
    fun manualPauseResumeNeedsPrompt(
        pausedAtMs: Long, resumedAtMs: Long, lastDurationMs: Long
    ): Boolean {
        val durationMs = when {
            pausedAtMs > 0L ->
                (resumedAtMs - pausedAtMs).coerceAtLeast(0L)
            lastDurationMs != 0L -> lastDurationMs
            else -> -1L
        }
        return durationMs < 0L ||
            durationMs >= QUEUE_PROMPT_MIN_INAUDIBLE_MS
    }

    // sub 5400: 手動再開の行き先。フォーカス停止（他メディア）が
    // 重なっていても、本人の明示再開ではフォーカスを取り直して
    // 続きから鳴らす。手動一時停止でフォーカス要求自体を手放して
    // いるため、「フォーカスが戻るまで待つ」形にすると GAIN が
    // 二度と来ず再開できない（2026-12-23 実機報告）。
    enum class ManualResumeAction {
        RESUME_NOW, WAIT_FOR_CONDITION, NO_CLIP
    }

    fun manualResumeAction(
        hasClip: Boolean,
        focusPaused: Boolean,
        canPlayNow: Boolean
    ): ManualResumeAction = when {
        !hasClip -> ManualResumeAction.NO_CLIP
        canPlayNow -> ManualResumeAction.RESUME_NOW
        // フォーカス停止だけなら明示再開で取り直せる。マナー・
        // 音量0等の保留条件が重なる時だけ止めたまま待つ。
        focusPaused -> ManualResumeAction.RESUME_NOW
        else -> ManualResumeAction.WAIT_FOR_CONDITION
    }

    // sub 5401（くろこ先生 #2956 罠1）: 前景化に2回とも失敗した
    // 状態で getForegroundService の通知ボタンを押すと、約10秒後に
    // 「前景にならなかった」で落ちる。ボタン操作の入口で、前景に
    // なれていなければ先に startForegroundWithNotification を
    // 呼び直してから操作を処理する。
    fun shouldEnsureForegroundBeforeButtonAction(
        isForegroundButtonAction: Boolean,
        foregroundStarted: Boolean
    ): Boolean = isForegroundButtonAction && !foregroundStarted

    // sub 5401（くろこ先生 #2956 罠2）: 一時停止ボタンは「反転」
    // ではなく、通知を作る時点で「押したらこうなる」目標状態を
    // Intent に入れる。常駐通知と再生中通知のどちらかの表示が
    // 古くても、表示どおりに動く。PendingIntent は extras だけで
    // 区別されないため、一時停止と再開で requestCode も分ける。
    fun pauseButtonTargetPaused(manualPaused: Boolean): Boolean =
        !manualPaused

    fun pauseButtonRequestCode(
        targetPaused: Boolean,
        pauseRequestCode: Int,
        resumeRequestCode: Int
    ): Int = if (targetPaused) pauseRequestCode else resumeRequestCode

    // sub 5559 レビュー修正: ハンズフリー用メディアセッションは
    // 声が実際に鳴っている間だけ有効にする。手動一時停止中も
    // 有効なままだと、インカム／イヤホンの再生・一時停止ボタンが
    // マスコットに吸われ続け、他アプリの操作に戻らない。
    // 通話中も従来どおり有効にしない。
    fun handsFreeSessionActive(
        playing: Boolean,
        manualPaused: Boolean,
        inCommunication: Boolean
    ): Boolean = playing && !manualPaused && !inCommunication

    // sub 5136: 件数が多い時は全部流すより要約へ誘導する。
    // 要約対象の文章は中継に残るため、古い声を全部流さなくても
    // 内容は落とさない。誘導だけで選択肢は消さない。
    const val QUEUE_SUMMARY_RECOMMEND_COUNT = 15

    fun queuePromptGuidanceText(count: Int): String =
        if (count >= QUEUE_SUMMARY_RECOMMEND_COUNT) {
            "数が多いから要約がおすすめだよ"
        } else {
            "要約もできるよ"
        }

    // v3.9.110 (sub 3535): 溜まった音声を流す時は、各クリップの
    // 前に作成時刻をアナウンスする。対象は「流す」と答えた
    // 溜まった分（approvedIds）のうち作成から5分以上経ったものと、
    // 確認を経ずに15分以上待ったもの。直近の通常再生・挨拶・確認
    // プロンプトでは言わない（うるさくしないため）。
    // v3.9.111 (sub 3572): アナウンスは固定声部品（時・分・語尾）の
    // 連結ではなく、クリップごとにその都度文を作って生成した
    // 専用クリップを中継から取って流す（言い回しは毎回変わる）。
    // 生成が間に合っていない・失敗した時はアナウンスだけ飛ばして
    // 本体を流す。吹き出しは二重表示対策で出さず、診断に残す。
    const val TIME_ANNOUNCE_MIN_AGE_MS = 5 * 60 * 1000L
    const val TIME_ANNOUNCE_LONG_WAIT_MS = 15 * 60 * 1000L

    // 連続再生の全ての繋ぎ目（時刻アナウンス→本体、クリップ→
    // クリップ、挨拶→確認など）に句点くらいの間を入れる
    // （sub 3614、2026-12-16 本人希望）。分割生成の繋ぎ目は
    // 生成側で無音を足してあるので、ここは再生側の繋ぎ目だけ。
    const val CLIP_GAP_MS = 450L

    /** 前の再生終了から [CLIP_GAP_MS] 空けるための残り待ち時間。 */
    fun clipGapRemainingMs(lastEndedElapsedMs: Long, nowElapsedMs: Long): Long {
        if (lastEndedElapsedMs <= 0L) return 0L
        return (lastEndedElapsedMs + CLIP_GAP_MS - nowElapsedMs)
            .coerceAtLeast(0L)
    }

    fun shouldAnnounceClipTime(
        clip: VoiceClip,
        approvedIds: Set<String>,
        nowMs: Long
    ): Boolean {
        if (!isNormalClip(clip) || clip.createdAtMs <= 0L) return false
        val ageMs = nowMs - clip.createdAtMs
        if (ageMs < TIME_ANNOUNCE_MIN_AGE_MS) return false
        // sub 4045: 未承認の溜まった分に時刻アナウンスを付けて
        // そのまま流す経路を塞ぐ。アナウンスは「流す」と答えた
        // 承認済みの溜まった分だけに付ける。
        return clip.id in approvedIds
    }

    /**
     * 作成時刻（Asia/Tokyo）の表示。実際のアナウンス文はその都度
     * 作られるため、これは同じ分の連続アナウンス抑制キーと診断用。
     */
    fun timeAnnounceText(createdAtMs: Long): String {
        val time = Instant.ofEpochMilli(createdAtMs)
            .atZone(ZoneId.of("Asia/Tokyo"))
        return "${time.hour}時${time.minute}分"
    }

    /** クリップ専用アナウンスの取得口（中継、sub 3572）。 */
    fun announcePath(id: String): String =
        "/voice/clips/${encodeSegment(id)}/announce"

    /**
     * アナウンス再生の結果を本体へ伝播してよいか（sub 3535
     * レビュー修正）。伝播するのは中止・イヤホン切断・開始条件
     * 喪失だけ。アナウンスの再生エラーやフォーカス喪失で本体を
     * 再生済みにしたりキューを詰まらせたりしないよう、それらは
     * アナウンス省略として本体再生へ進む。
     */
    fun shouldPropagateAnnounceOutcome(
        notStarted: Boolean,
        userAborted: Boolean,
        earphoneDisconnected: Boolean
    ): Boolean =
        userAborted || earphoneDisconnected || notStarted

    /** 溜まった音声の確認を出すきっかけ（v3.9.94、sub 3434）。 */
    enum class QueuePromptTrigger {
        GREETING, EARPHONE_CONNECTED, SPEAKER_ON, AUDIBLE_RESTORED
    }

    /** 聞こえる状態のスナップショット（遷移判定用）。 */
    data class AudibleSnapshot(
        val decision: Decision,
        val hasEarphones: Boolean,
        val mode: VoiceMode
    )

    // 付け外しの揺れ・一瞬のミュートでは聞き直さないための下限。
    const val QUEUE_PROMPT_MIN_INAUDIBLE_MS = 8_000L
    // 同じ保留セットへの再確認を抑える間隔（保留・中止の直後の再遷移）。
    const val QUEUE_PROMPT_SAME_SET_COOLDOWN_MS = 90_000L

    /**
     * 聞こえる状態への遷移で確認を出すか（v3.9.94）。
     * - スピーカーへ切り替えた時は明示操作として常に対象。
     * - イヤホン接続は、しばらく外れていた時だけ対象
     *   （スピーカーで聞こえていた場合も含む）。
     * - 音量0・マナー・おやすみ・通話・オフからの復帰は、
     *   聞こえない期間が下限以上あった時だけ対象。
     * 聞こえる状態のままの変化では対象にしないため、新着クリップは
     * 毎回聞かずそのまま流れる。
     */
    fun audibleTrigger(
        prev: AudibleSnapshot,
        current: AudibleSnapshot,
        inaudibleMs: Long,
        earphoneAbsentMs: Long
    ): QueuePromptTrigger? {
        if (current.decision != Decision.PLAY) return null
        if (prev.mode != VoiceMode.SPEAKER && current.mode == VoiceMode.SPEAKER) {
            return QueuePromptTrigger.SPEAKER_ON
        }
        if (!prev.hasEarphones && current.hasEarphones &&
            earphoneAbsentMs >= QUEUE_PROMPT_MIN_INAUDIBLE_MS
        ) {
            return QueuePromptTrigger.EARPHONE_CONNECTED
        }
        if (prev.decision != Decision.PLAY &&
            inaudibleMs >= QUEUE_PROMPT_MIN_INAUDIBLE_MS
        ) {
            return QueuePromptTrigger.AUDIBLE_RESTORED
        }
        // オフ→イヤホンだけ（接続中）への明示オンも復帰として扱う。
        if (prev.mode == VoiceMode.OFF &&
            current.mode == VoiceMode.EARPHONES_ONLY && current.hasEarphones
        ) {
            return QueuePromptTrigger.AUDIBLE_RESTORED
        }
        return null
    }

    enum class QueuePromptDecision { PROMPT, NO_BACKLOG, SUPPRESS_SAME_SET }

    /**
     * 遷移時点で溜まっている分を確認対象にするか（v3.9.94）。
     * 「流す」と答えた分（approvedIds）は聞き直さない。保留・中止した
     * 同じセットだけが残っている場合は、直後の再遷移では聞き直さず
     * 保留のままにする（新しい分が増えたら聞く）。無回答の既定は
     * 呼び出し側で保留にする。
     */
    fun queuePromptDecision(
        pendingNormalIds: Collection<String>,
        approvedIds: Set<String>,
        existingHeldIds: Set<String>,
        lastAnswerAtMs: Long,
        nowMs: Long,
        explicitSpeakerOn: Boolean = false
    ): QueuePromptDecision {
        val candidates = pendingNormalIds.filter { it !in approvedIds }
        if (candidates.isEmpty()) return QueuePromptDecision.NO_BACKLOG
        // v3.9.101 (sub 3480): 本人が明示的にスピーカーへ切り替えた
        // 時は、保留した同じセットでも抑制せず必ず選択を出す。
        // 抑制すると選択UIが出ないままキューが流れず止まって見える。
        if (explicitSpeakerOn) return QueuePromptDecision.PROMPT
        if (candidates.all { it in existingHeldIds } &&
            lastAnswerAtMs > 0L &&
            nowMs - lastAnswerAtMs < QUEUE_PROMPT_SAME_SET_COOLDOWN_MS
        ) {
            return QueuePromptDecision.SUPPRESS_SAME_SET
        }
        return QueuePromptDecision.PROMPT
    }

    /**
     * サービス開始時点で既に流せる状態なら、保留キューの確認を
     * 初回に出すためのトリガー（sub 3480、イヤホン側は sub 3652）。
     * 開始時点は遷移が起きないため、イヤホン接続中でもスピーカー
     * 再生可でも、保留キューがあれば確認通知を出す。
     * マナー・おやすみ・音量0・通話中などで decision が PLAY で
     * なければ出さない（聞こえる状態への遷移で改めて出す）。
     * 確認待ち・要約待ちの間も重ねて出さない。
     */
    fun startQueuePromptTrigger(
        decision: Decision,
        hasEarphones: Boolean,
        heldCount: Int,
        queueDecision: String?
    ): QueuePromptTrigger? {
        // sub 4045: 開始時点で既に聞こえる状態なら保留の有無に
        // 依らず必ずトリガーを立てる。保留集合に入っていない
        // バックログ（開始前に溜まった新着）が確認なしに流れる
        // fail-open を塞ぐためで、溜まっていなければ所有者 pass の
        // queuePromptDecision が NO_BACKLOG で消す。heldCount は
        // 呼び出し側の記録用に残すが判定には使わない。
        if (decision != Decision.PLAY) return null
        if (queueDecision == "pending" || queueDecision == "summary") {
            return null
        }
        return if (hasEarphones) {
            QueuePromptTrigger.EARPHONE_CONNECTED
        } else {
            // 開始時点のスピーカー再生可は本人の明示切替では
            // ないため、同じセット抑制を迂回する SPEAKER_ON に
            // しない（再起動のたびに聞き直さない）。
            QueuePromptTrigger.AUDIBLE_RESTORED
        }
    }

    /**
     * 聞こえる状態への遷移トリガー＋開始直後・非PLAY接続の免除
     * (sub 4045)。開始8秒以内の接続は不在期間が下限未満でも
     * 対象にし、聞こえない間に接続してから聞こえる状態へ戻った
     * 場合も、不在・無音期間の長さに依らず対象にする。
     */
    fun audibleTriggerWithExemptions(
        prev: AudibleSnapshot,
        current: AudibleSnapshot,
        inaudibleMs: Long,
        earphoneAbsentMs: Long,
        serviceElapsedMs: Long,
        connectedWhileInaudible: Boolean
    ): QueuePromptTrigger? {
        audibleTrigger(prev, current, inaudibleMs, earphoneAbsentMs)
            ?.let { return it }
        if (current.decision != Decision.PLAY) return null
        if (!prev.hasEarphones && current.hasEarphones &&
            serviceElapsedMs in 0 until QUEUE_PROMPT_MIN_INAUDIBLE_MS
        ) {
            return QueuePromptTrigger.EARPHONE_CONNECTED
        }
        if (connectedWhileInaudible && current.hasEarphones &&
            prev.decision != Decision.PLAY
        ) {
            return QueuePromptTrigger.EARPHONE_CONNECTED
        }
        return null
    }

    /**
     * 未承認の通常クリップの再生を止めるか (sub 4045、fail-closed)。
     * 確認トリガーが未消費・挨拶後確認が未実施・確認待ち・要約中
     * （イヤホン保留で通常へ譲る場合を除く）の間は、保留集合に
     * 入っていないバックログも流さない。承認済みは止めない。
     * drain pass が所有者 pass より先に流す経路もこれで塞ぐ。
     */
    fun shouldBlockUnapprovedNormal(
        pendingTrigger: Boolean,
        greetingPromptDue: Boolean,
        queueDecision: String?,
        summaryYieldToNormal: Boolean,
        clipApproved: Boolean,
        clipCreatedAtMs: Long = Long.MAX_VALUE,
        audiblePeriodStartedAtMs: Long = 0L,
        promptStartedAtMs: Long = 0L,
        backlogAfterMs: Long = 0L
    ): Boolean {
        if (clipApproved) return false
        // sub 5260: 聞こえなかった期間より前に届いて再生待ち
        // だった分は新着として扱い、溜まり不変条件でも止めない。
        val liveQueued = backlogAfterMs > 0L &&
            clipCreatedAtMs in 1..backlogAfterMs
        // sub 4051 P0-2 不変条件: 鳴らしていいのは承認済みか、
        // いまの聞こえる期間が始まった後に作られた物だけ。
        // 期間開始以前の溜まり・作成時刻不明は、予約をどこで
        // 落としても鳴らさず確認へ回す (fail-closed)。
        if (!liveQueued &&
            isBacklogClip(clipCreatedAtMs, audiblePeriodStartedAtMs)
        ) {
            return true
        }
        // sub 5260: 確認トリガー未消費・挨拶後確認待ちが止める
        // のは溜まり分だけ。聞こえる期間の開始後に届いた新着は
        // 確認対象ではないので止めない（再生中に届いた新着が
        // 確認待ちに巻き込まれて後回しになるループを断つ）。
        // 期間開始が不明な時は新着と証明できないため従来どおり
        // 止める (fail-closed)。
        if ((pendingTrigger || greetingPromptDue) && !liveQueued &&
            !isFreshLiveClip(
                clipCreatedAtMs, audiblePeriodStartedAtMs)
        ) {
            return true
        }
        // sub 4106: 確認待ちが止めるのは確認開始時点までに
        // 溜まっていた分だけ。確認開始後に届いた新着まで止めると、
        // スピーカーで聞こえる状態でも未回答の間ずっとキューが
        // 膨らみ続ける（2026-12-19 実機報告）。開始時刻が不明な
        // 時だけ従来どおり全部止める (fail-closed)。
        if (queueDecision == "pending") {
            // sub 5260: 再生待ちだった新着は確認対象ではない
            // ので、確認待ちの間も先に流す。
            if (liveQueued) return false
            return promptStartedAtMs <= 0L ||
                clipCreatedAtMs <= promptStartedAtMs
        }
        if (queueDecision == "summary" && !summaryYieldToNormal) {
            return true
        }
        return false
    }

    /**
     * 聞こえる期間の開始以前に作られた溜まりか (sub 4051)。
     * 作成時刻不明 (0以下) は溜まり扱い。期間開始が未記録
     * (0以下) の場合は、作成時刻が分かる物は新着として扱う。
     */
    fun isBacklogClip(
        clipCreatedAtMs: Long,
        audiblePeriodStartedAtMs: Long
    ): Boolean {
        if (clipCreatedAtMs <= 0L) return true
        return audiblePeriodStartedAtMs > 0L &&
            clipCreatedAtMs <= audiblePeriodStartedAtMs
    }

    // sub 5260: 「流す」と答えた承認は、聞こえない期間が
    // 続いても取り消さない。承認は回答したクリップIDだけに
    // 付いており、聞こえない間に届いた新着は承認集合に入ら
    // ないため、取り消しは残りの承認済み保留を再び確認対象
    // にするだけだった（イヤホンを外して戻すたびに同じ保留を
    // 聞き直すループの原因）。明示的な長い手動一時停止からの
    // 再開だけは従来どおり承認を取り消して確認へ回す。

    /**
     * 前面サービスの種別 (sub 4051 P0-3、sub 4060)。通常は
     * specialUse|mediaPlayback で、location は位置許可があり、
     * ドライブ中または自動開始オンの時だけ足す。自動開始は
     * ドライブ中になる前から走行確定の位置が要るため、開始前
     * でも location が要る。予備 (fallback) は常に
     * specialUse|mediaPlayback だけにし、種別なし呼び出し
     * （マニフェスト全種別＝location入り）で再失敗させない。
     */
    fun foregroundServiceTypeNames(
        driveActive: Boolean,
        driveAutoStart: Boolean,
        hasLocationPermission: Boolean,
        fallback: Boolean
    ): Set<String> {
        val types = linkedSetOf("specialUse", "mediaPlayback")
        if (!fallback && hasLocationPermission &&
            (driveActive || driveAutoStart)
        ) {
            types.add("location")
        }
        return types
    }

    /**
     * 位置種別が要るのに付かなかった状態の表示文 (sub 4060)。
     * 失敗を黙って隠さず、診断とドライブ画面で同じ文言を出す。
     * 位置が要らない時と、位置つきで常駐できた時は null。
     */
    fun foregroundLocationWarning(
        driveActive: Boolean,
        driveAutoStart: Boolean,
        hasLocationPermission: Boolean,
        appliedTypeNames: Set<String>
    ): String? =
        if (hasLocationPermission &&
            (driveActive || driveAutoStart) &&
            "location" !in appliedTypeNames
        ) {
            "位置なしで常駐中"
        } else {
            null
        }

    /**
     * 常駐通知へ出す「位置なし」文 (sub 4078)。診断に
     * 「位置なしで常駐中」が残っている間だけ出し、位置つき・
     * 診断なし・停止後（診断は消える）の時は出さない。
     * 状態説明だけでなく、通知タップで設定画面が開き付け直しが
     * 走ることが分かる案内にする（sub 4163 レビュー注文）。
     * ロック画面向け別版には入れない（声の状態だけの方針）。
     */
    fun foregroundLocationNotificationText(
        diagnostic: String?
    ): String? =
        if (diagnostic?.contains("位置なしで常駐中") == true) {
            "ドライブの位置が取れてないよ。タップしてアプリを開いてね"
        } else {
            null
        }

    /**
     * 常駐通知の題 (sub 4163 レビュー注文)。「位置なし」は本文
     * 2行目だけだと畳んだ通知で見えないため、位置なしの間は
     * 題にも出す。位置つき・診断なし・停止後は従来の題のまま。
     * ロック画面向け別版には入れない（声の状態だけの方針）。
     */
    fun foregroundLocationNotificationTitle(
        hidden: Boolean,
        suppressed: Boolean,
        diagnostic: String?
    ): String {
        val noLocation = foregroundLocationNotificationText(diagnostic) != null
        return when {
            hidden && noLocation -> "みゅーちゃん退避中（位置なし）"
            hidden -> "みゅーちゃん退避中"
            suppressed && noLocation ->
                "みゅーちゃん常駐中（位置なし・一時的に非表示）"
            suppressed -> "みゅーちゃん常駐中（一時的に非表示）"
            noLocation -> "みゅーちゃん常駐中（位置なし）"
            else -> "みゅーちゃん常駐中"
        }
    }

    /**
     * 位置診断を設定画面・ドライブ画面へ出してよいか
     * (sub 4078)。常駐を止めた後は、更新前の版が残した
     * 古い診断も含めて出さない。
     */
    fun shouldShowForegroundLocationDiagnostic(
        residentEnabled: Boolean,
        diagnostic: String?
    ): Boolean = residentEnabled && !diagnostic.isNullOrBlank()

    /**
     * 確認待ちセッションへ合流させる新着ID (sub 4045)。確認中に
     * 届いた未承認の通常クリップは保留集合へ入れて、回答の対象に
     * 含める（合流せず漏れてそのまま流れる経路を塞ぐ）。
     */
    fun pendingPromptMergeIds(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        heldIds: Set<String>,
        approvedIds: Set<String>,
        extraIds: Collection<String> = emptyList(),
        promptStartedAtMs: Long = 0L,
        extraCreatedAtMs: Map<String, Long> = emptyMap()
    ): List<String> {
        // sub 4106: 確認開始後に届いた新着は確認対象へ合流させず、
        // 聞こえる状態ならそのまま流す。開始時刻不明の時だけ
        // 従来どおり全部合流させる (fail-closed)。extraIds は
        // 作成時刻が分かる物だけ合流させ、不明な物は drain pass
        // 自身が時刻付き一覧で合流させる。
        fun inPromptScope(createdAtMs: Long?): Boolean =
            promptStartedAtMs <= 0L ||
                (createdAtMs != null && createdAtMs <= promptStartedAtMs)
        val fromClips = pendingNormalClips(clips, playedIds)
            .filter { inPromptScope(it.createdAtMs) }
            .map { it.id }
        val fromExtra = extraIds.filter {
            inPromptScope(extraCreatedAtMs[it])
        }
        return (fromClips + fromExtra).distinct().filter { id ->
            id !in heldIds && id !in approvedIds && id !in playedIds
        }
    }

    /**
     * 確認待ち中に先頭を塞ぐ未承認クリップ (sub 4106)。確認開始
     * 時点までの溜まりと、聞こえる期間開始以前の溜まりだけを
     * 除外し、確認開始後の新着を選べるようにする。開始時刻が
     * 不明なら除外せず、shouldBlockUnapprovedNormal が全部止める。
     */
    fun pendingPromptBlockedIds(
        clips: List<VoiceClip>,
        approvedIds: Set<String>,
        promptStartedAtMs: Long,
        audiblePeriodStartedAtMs: Long,
        backlogAfterMs: Long = 0L
    ): Set<String> {
        if (promptStartedAtMs <= 0L) return emptySet()
        return clips.filter { clip ->
            // sub 5260: 聞こえなかった期間より前に届いた再生
            // 待ちの新着は、確認待ちの間も先に流す。
            val liveQueued = backlogAfterMs > 0L &&
                clip.createdAtMs in 1..backlogAfterMs
            isNormalClip(clip) && clip.id !in approvedIds &&
                !liveQueued &&
                (clip.createdAtMs <= promptStartedAtMs ||
                    isBacklogClip(
                        clip.createdAtMs, audiblePeriodStartedAtMs))
        }.map { it.id }.toSet()
    }

    /** 要約終了後の自動放出予算（新着枠／古い保留枠）。 */
    data class ReleaseBudgets(
        val freshClips: Int,
        val freshMs: Long,
        val backlogClips: Int,
        val backlogMs: Long
    )

    /**
     * 要約終了後の自動放出予算 (sub 4045、sub 5260 で見直し)。
     * 要約中に再接続等の確認トリガーが起きていたら、古い保留
     * 分は自動で流さず確認へ回す（保留枠0）。ただし要約中に
     * 届いた新着まで確認へ回すと、再接続のたびに新着が確認
     * 対象になって無限ループになるため、新着枠は維持する。
     * 長い手動一時停止・再起動をまたいだ場合だけ
     * suppressFresh=true で新着枠も0にし、止めている間に
     * 届いた分を明示確認へ回す（sub 5136 の意図を維持）。
     */
    fun summaryReleaseBudgets(
        reconnectDuringSummary: Boolean,
        suppressFresh: Boolean = false
    ): ReleaseBudgets = ReleaseBudgets(
        freshClips = if (suppressFresh) {
            0
        } else {
            FRESH_AUTO_RELEASE_MAX_CLIPS
        },
        freshMs = if (suppressFresh) 0L else FRESH_AUTO_RELEASE_MAX_MS,
        backlogClips = if (reconnectDuringSummary) {
            0
        } else {
            DEFERRED_AUTO_RELEASE_MAX_CLIPS
        },
        backlogMs = if (reconnectDuringSummary) {
            0L
        } else {
            DEFERRED_AUTO_RELEASE_MAX_MS
        }
    )

    // 確認の無回答タイムアウト（提示試行時点から）と、未提示の
    // まま固着した場合に保留へ倒して再発火させる上限 (sub 4045)。
    const val QUEUE_PROMPT_TIMEOUT_MS = 10 * 60 * 1000L
    const val QUEUE_PROMPT_UNPRESENTED_HOLD_MS = 60 * 60 * 1000L

    enum class QueuePromptTimeoutAction {
        NONE, TIMEOUT_HOLD, UNPRESENTED_HOLD_REFIRE
    }

    /**
     * 確認待ちのタイムアウト判定 (sub 4045)。提示済み（提示試行
     * 済み。通知無効でも試行時点で提示済みにする）は提示時点から
     * 数え、未提示のまま上限を超えたら保留へ倒して再発火させる。
     * 挨拶シーケンス中はどちらも進めない。
     */
    fun queuePromptTimeoutAction(
        queueDecision: String?,
        shown: Boolean,
        startedAtMs: Long,
        nowMs: Long,
        greetingBlocking: Boolean
    ): QueuePromptTimeoutAction {
        if (queueDecision != "pending" || greetingBlocking) {
            return QueuePromptTimeoutAction.NONE
        }
        if (startedAtMs <= 0L) {
            return QueuePromptTimeoutAction.UNPRESENTED_HOLD_REFIRE
        }
        return when {
            shown && nowMs - startedAtMs > QUEUE_PROMPT_TIMEOUT_MS ->
                QueuePromptTimeoutAction.TIMEOUT_HOLD
            !shown &&
                nowMs - startedAtMs > QUEUE_PROMPT_UNPRESENTED_HOLD_MS ->
                QueuePromptTimeoutAction.UNPRESENTED_HOLD_REFIRE
            else -> QueuePromptTimeoutAction.NONE
        }
    }

    /**
     * ライブ通知の選択ボタンを出してよいか (sub 4045)。専用通知の
     * 提示済みを条件にしない（通知無効でもライブ通知側で選べる
     * ようにする）。確認待ち・画面開・挨拶非ブロックだけを見る。
     */
    fun shouldShowQueuePromptButtons(
        queueDecision: String?,
        sessionPresent: Boolean,
        screenOpen: Boolean,
        greetingBlocking: Boolean
    ): Boolean = queueDecision == "pending" && sessionPresent &&
        screenOpen && !greetingBlocking

    /**
     * ライブ通知に確認ボタンを出すか。原文クリップが0件でも、
     * 復帰要約の確認待ちならボタンを出す（sub 5394。件数0で
     * ボタンが消えると、要約が通知にも再生にも回らない
     * 16:45不具合の形に戻るため）。
     */
    fun shouldShowQueuePromptActions(
        promptPending: Boolean,
        count: Int,
        gateSummaryPending: Boolean
    ): Boolean = promptPending && (count > 0 || gateSummaryPending)

    /**
     * 中止後に保留へ回す残り（v3.9.94）。中止したクリップ自体は
     * 再生済みにして流し直さないため、残りだけを保留する。
     * 「流す」と答えていた分も中止で保留へ戻す。
     */
    fun abortHeldIds(
        pendingNormalIds: Collection<String>,
        currentClipId: String?
    ): List<String> = pendingNormalIds.filter { it != currentClipId }

    // ---------- v4.0.5: 本予備 drain の所有権（sub 3770 レビュー） ----------

    /**
     * 保留・承認・イヤホン保留IDを「この一覧に無いもの」として
     * 掃除してよいか（P1-1）。drain pass の一覧（予備）にも主側
     * pass の一覧にも、反対側のクリップは載らない。予備が存在する
     * 間はどちらの一覧でも不在掃除をせず、共有状態は明示操作
     * （回答・中止・再生・破棄）だけで畳む。予備が無い単一宛先の
     * 時だけ、従来どおり所有者 pass が掃除する。
     */
    fun shouldNarrowSharedIds(
        isDrainPass: Boolean,
        standbyExists: Boolean
    ): Boolean = !isDrainPass && !standbyExists

    /**
     * drain 終了判定（P1-3）。予備一覧に「今処理すべき未処理
     * クリップ」が無ければ drain を終える。保留（確認待ち・保留・
     * 要約原文）・イヤホン無しで待つイヤホン保留・挨拶・確認
     * プロンプトのクリップが残っていても終了してよい。それらは
     * 回答・中止・イヤホン接続などの状態変化で drain を再開して
     * 捌く。要約パート（進行中／採用可能）・期限内のドライブの
     * 話・失敗して飛ばしたクリップ・宛先付き ack/delete の残りが
     * ある間は終了しない。
     */
    fun isDrainDrained(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        queueHeldIds: Set<String>,
        earphoneHoldIds: Set<String>,
        hasEarphones: Boolean,
        activeSummaryRequestId: String?,
        summaryAdoptable: Boolean,
        summaryTombstoneIds: Set<String> = emptySet(),
        failedClipIds: Set<String>,
        driveDiscardIds: Set<String>,
        pendingAckDeleteForDrain: Int,
        nowMs: Long,
        summaryProvisionalTombstoneIds: Set<String> = emptySet()
    ): Boolean {
        if (pendingAckDeleteForDrain > 0) return false
        return clips.none { clip ->
            if (clip.id in playedIds) return@none false
            when {
                clip.id in failedClipIds -> true
                isNormalClip(clip) ->
                    clip.id !in queueHeldIds &&
                        !isClipHeldForEarphones(
                            clip.id, earphoneHoldIds, hasEarphones)
                isSummaryRelatedClip(clip) ->
                    isSummaryClipForRequest(
                        clip, activeSummaryRequestId) ||
                        (summaryAdoptable &&
                            (clip.summaryRequestId !in
                                summaryTombstoneIds ||
                                clip.summaryRequestId in
                                summaryProvisionalTombstoneIds) &&
                            orphanSummaryAction(
                                clip, activeSummaryRequestId, nowMs,
                                summaryTombstoneIds,
                                summaryProvisionalTombstoneIds
                            ) == OrphanSummaryAction.ADOPT)
                isDriveClip(clip) -> clip.id !in driveDiscardIds
                // 朝ブリーフィングは確認・保留で止まらずそのまま
                // 流れるので、未再生なら drain を終えない
                // (sub 5406)。イヤホン保留中だけは再接続の状態
                // 変化で drain が再開するので終了してよい。
                isMorningClip(clip) ->
                    !isClipHeldForEarphones(
                        clip.id, earphoneHoldIds, hasEarphones)
                // 挨拶・確認プロンプトは状態変化（接続・提示）で
                // drain を再開して捌くため、終了を妨げない。
                else -> false
            }
        }
    }

    /**
     * ack/delete 再送の宛先照合（P2-3）。再送待ちは ID→宛先URL で
     * 持ち、その宛先の pass でだけ試す。反対側の中継へ送らない。
     */
    fun pendingIdsForDestination(
        pending: Map<String, Set<String>>,
        destinationUrl: String
    ): List<String> =
        pending.entries.filter { destinationUrl in it.value }
            .map { it.key }

    /**
     * 中止の後始末が両側で済んだか（P1-4）。中止時点の宛先集合
     * （現在の宛先＋予備）の全てで保留へ回し終えたら完了。
     */
    fun isAbortFullyHandled(
        expectedDestinations: Set<String>,
        handledDestinations: Set<String>
    ): Boolean =
        expectedDestinations.isNotEmpty() &&
            handledDestinations.containsAll(expectedDestinations)

    /** 声の3状態（sub 3384）。通知ボタンの循環はこの順。 */
    enum class VoiceMode { SPEAKER, EARPHONES_ONLY, OFF }

    fun voiceMode(enabled: Boolean, earphonesOnly: Boolean): VoiceMode = when {
        !enabled -> VoiceMode.OFF
        earphonesOnly -> VoiceMode.EARPHONES_ONLY
        else -> VoiceMode.SPEAKER
    }

    /** スピーカー→イヤホンだけ→オフ→スピーカー の循環。 */
    fun nextVoiceMode(mode: VoiceMode): VoiceMode = when (mode) {
        VoiceMode.SPEAKER -> VoiceMode.EARPHONES_ONLY
        VoiceMode.EARPHONES_ONLY -> VoiceMode.OFF
        VoiceMode.OFF -> VoiceMode.SPEAKER
    }

    /** 状態を (voice_autoplay_enabled, voice_earphones_only) へ戻す。 */
    fun voiceModePrefs(mode: VoiceMode): Pair<Boolean, Boolean> = when (mode) {
        VoiceMode.SPEAKER -> true to false
        VoiceMode.EARPHONES_ONLY -> true to true
        // オフの間は earphonesOnly を落としておき、次にオンへ戻した時に
        // 循環どおりスピーカーから始まるようにする。
        VoiceMode.OFF -> false to false
    }

    fun voiceModeLabel(mode: VoiceMode): String = when (mode) {
        VoiceMode.SPEAKER -> "スピーカー"
        VoiceMode.EARPHONES_ONLY -> "イヤホンだけ"
        VoiceMode.OFF -> "オフ"
    }

    /** ライブ通知チップ（setShortCriticalText）用の短い表示。 */
    fun voiceModeChipText(mode: VoiceMode): String = "声:${voiceModeLabel(mode)}"

    enum class Decision {
        PLAY, OFF, HOLD_MANUAL_PAUSE, HOLD_CALL, HOLD_DND, HOLD_SILENT,
        HOLD_VOLUME_ZERO, HOLD_EARPHONES
    }

    /**
     * 再生してよいかの判定（sub 3384）。保留はすべて「鳴らさずキューに残す」。
     * 優先順: オフ＞手動一時停止（sub 4845）＞通話＞（スピーカー
     * 経路だけ）おやすみ＞マナー＞音量0＞イヤホン待ち。
     * マナー・おやすみ・音量0 の保留はスピーカーで鳴る時だけに適用する
     * （くろこ先生レビュー指摘）。イヤホン接続中は、電車でマナーにして
     * イヤホンで聞く場面を止めないため、そのまま再生する。
     * 「イヤホンだけ」で未接続の間もスピーカーでは鳴らないので、
     * マナー等の保留理由ではなくイヤホン待ちとして扱う。
     * 通話中は原則保留。例外はドライブモード中＋イヤホン/インカム
     * 接続時の全種別 (sub 5549→5550、canPlayDuringCall)。
     * ringerSilent はマナー（バイブ）・サイレントの両方を含む。
     */
    fun decide(
        enabled: Boolean,
        earphonesOnly: Boolean,
        hasEarphones: Boolean,
        inCall: Boolean,
        dnd: Boolean,
        ringerSilent: Boolean,
        musicVolumeZero: Boolean,
        manualPaused: Boolean = false
    ): Decision {
        // 実際にスピーカーから鳴る経路かどうか。イヤホン接続中は
        // スピーカー状態でもイヤホン経路になる。
        val speakerRoute = !hasEarphones && !earphonesOnly
        return when {
            !enabled -> Decision.OFF
            manualPaused -> Decision.HOLD_MANUAL_PAUSE
            inCall -> Decision.HOLD_CALL
            speakerRoute && dnd -> Decision.HOLD_DND
            speakerRoute && ringerSilent -> Decision.HOLD_SILENT
            speakerRoute && musicVolumeZero -> Decision.HOLD_VOLUME_ZERO
            earphonesOnly && !hasEarphones -> Decision.HOLD_EARPHONES
            else -> Decision.PLAY
        }
    }

    /**
     * 通話中でも鳴らしてよいか (sub 5549→5550)。
     * 本人希望「インカムでLINE通話中も、ドライブモード中は
     * おしゃべり以外も喋っていい。ナビ音声案内中以外」。
     * 例外はドライブモード中 (driveActive) かつイヤホン/
     * インカム接続時だけで、種別は問わない (通常・通知・
     * 承認・要約・挨拶・朝ブリーフィング含む)。ドライブ外・
     * スピーカー通話 (イヤホン無し) は従来どおり通話中保留。
     * あわせて例外は MODE_IN_COMMUNICATION (LINE等のVoIP
     * 通話) の時だけに絞る。HOLD_CALL は MODE_NORMAL 以外
     * 全部なので、着信中 (MODE_RINGTONE) や通常電話
     * (MODE_IN_CALL) まで例外に入れない (井戸端#4245指摘)。
     * ナビ案内中は navGuidanceHold / driveGate HOLD_NAV と
     * 再生中の一時停止で止める。
     */
    fun canPlayDuringCall(
        decision: Decision,
        driveActive: Boolean,
        hasEarphones: Boolean,
        inCommunication: Boolean
    ): Boolean = decision == Decision.HOLD_CALL && driveActive &&
        hasEarphones && inCommunication

    /**
     * ドライブモードON中はイヤホン接続時と同じ playable 扱い
     * (sub 5553、本人希望「ドライブモードオン中でもイヤホン
     * とかで流せるようになったのと同じ扱いで要約とか流せる
     * 感じにしたい」)。ドライブON自体が「今は聞ける状態」の
     * 明示なので、経路待ちの保留は PLAY へ倒す:
     * - HOLD_EARPHONES (イヤホンだけ設定で未検知): 本体
     *   スピーカー以外の出口 (車Bluetooth・インカム・
     *   BLEスピーカー等) がある時だけ要約/返信/通知を
     *   生成・再生する。出口が本体スピーカーだけなら
     *   倒さない (切り忘れ時の漏れ防止、レビュー指摘)。
     * - HOLD_CALL は canPlayDuringCall の条件どおり
     *   (インカム接続＋MODE_IN_COMMUNICATION のみ)。
     * 倒さないもの: OFF・手動一時停止 (本人の明示停止)、
     * 着信中・通常電話 (inCommunication=false の HOLD_CALL)、
     * スピーカー経路の DND・マナー・音量0 (鳴っても聞こえず
     * 要約原文だけ消費してしまうため playable とは言えない)。
     * ナビ案内中は navGuidanceHold / driveGate で別途止める。
     */
    fun drivePlayableOverride(
        decision: Decision,
        driveActive: Boolean,
        hasEarphones: Boolean,
        inCommunication: Boolean,
        hasNonSpeakerExit: Boolean = hasEarphones
    ): Boolean = driveActive && (
        (decision == Decision.HOLD_EARPHONES &&
            hasNonSpeakerExit) ||
            canPlayDuringCall(decision, driveActive,
                hasEarphones, inCommunication))

    /**
     * 通話中例外・ドライブ playable 扱いを反映した実効判定
     * (sub 5550→5553)。再生・聞こえる状態遷移・中継への
     * playable 報告はすべてこの判定で揃える。ドライブONで
     * PLAY へ倒れれば playable=false→true 遷移として中継が
     * 復帰要約を作り、生成ゲートも開く (イヤホン接続時と
     * 同じ経路)。
     */
    fun effectiveDecision(
        decision: Decision,
        driveActive: Boolean,
        hasEarphones: Boolean,
        inCommunication: Boolean,
        hasNonSpeakerExit: Boolean = hasEarphones
    ): Decision = if (drivePlayableOverride(decision, driveActive,
            hasEarphones, inCommunication, hasNonSpeakerExit)) {
        Decision.PLAY
    } else {
        decision
    }

    /** 通話中例外の再生で使う AudioAttributes usage。 */
    fun playbackUsage(
        inCommunication: Boolean,
        driveActive: Boolean
    ): Int =
        if (inCommunication && driveActive) {
            // MODE_IN_COMMUNICATION 中は USAGE_MEDIA (A2DP) が
            // SCO/HFP の通話経路に乗らず聞こえないことがある。
            // VOICE_COMMUNICATION は通話と同じ経路へ混ざる。
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

    /**
     * 通話中例外の再生で audio focus を取るか。
     * 取ると LINE 等の通話側がダッキング/一時停止し得るため
     * 取らない。ナビ優先は navGuidanceHold と再生中の案内
     * 通知検知で担保する (フォーカス喪失に頼らない)。
     */
    fun shouldRequestAudioFocus(
        inCommunication: Boolean,
        driveActive: Boolean
    ): Boolean = !(inCommunication && driveActive)

    /**
     * 通話中は通話を邪魔しすぎないよう声を下げる。ゲインは
     * 自分の MediaPlayer だけに掛かり、通話ストリームの音量
     * 自体は変えない (sub 5556: 相手の声が小さくなった実機
     * 報告を受け 0.7→0.5。自分の声のマスキングと、通話経路へ
     * 混ざる際のエコーキャンセル側の利得変化の影響を減らす)。
     */
    fun playbackGainScale(
        inCommunication: Boolean,
        driveActive: Boolean
    ): Float =
        if (inCommunication && driveActive) 0.5f else 1.0f

    /**
     * ナビ音声案内中か (sub 5550→5553レビュー)。ナビ通知の
     * 更新時刻で判定すると、ナビ使用中は通知が頻繁に更新
     * されてほぼ常時案内中扱いになり、おしゃべり・要約が
     * ほとんど流れず一時停止/再開を繰り返す。そこで実際に
     * USAGE_ASSISTANCE_NAVIGATION_GUIDANCE の再生構成が
     * 鳴っている間だけ止め、止まってから再開待ち
     * (通常 NAV_GUIDANCE_HOLD_MS=4秒、案内が短い間隔で
     * 繰り返す区間では7秒) の後に再開する (sub 5556:
     * 1.5秒だとフレーズ間の合間で再開→即停止を繰り返し
     * 途切れ途切れになるため合間より長くした)。
     * lastNavGuidanceActiveMs は案内音声を最後に観測した時刻。
     */
    fun navGuidanceHold(
        nowMs: Long,
        lastNavGuidanceActiveMs: Long,
        guidanceActiveNow: Boolean = false,
        holdMs: Long = DriveModeLogic.NAV_GUIDANCE_HOLD_MS
    ): Boolean = guidanceActiveNow ||
        (lastNavGuidanceActiveMs > 0L &&
            nowMs - lastNavGuidanceActiveMs in 0 until holdMs)

    /**
     * 前の案内終了から今回の案内開始までの間隔で再開待ちを
     * 決める。間隔不明 (初回) や十分空いていれば通常の4秒、
     * 短い間隔で繰り返していれば7秒に伸ばして断片化を防ぐ。
     */
    fun navGuidanceHoldMsForGap(gapMs: Long?): Long =
        if (gapMs != null && gapMs in 0 until
            DriveModeLogic.NAV_GUIDANCE_FREQUENT_GAP_MS
        ) {
            DriveModeLogic.NAV_GUIDANCE_HOLD_FREQUENT_MS
        } else {
            DriveModeLogic.NAV_GUIDANCE_HOLD_MS
        }

    /** 再生中構成の usage 一覧にナビ案内音声が含まれるか。 */
    fun isNavigationGuidancePlaying(usages: List<Int>): Boolean =
        usages.any {
            it == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        }

    /**
     * 自分の再生に付ける content type (sub 5559 穴②)。
     * 自分を USAGE_MEDIA + CONTENT_TYPE_SPEECH で鳴らすと
     * 再生構成の中で他アプリの発話と区別できず、件数で
     * 1つ差し引く方式では端末によって自分の構成が載らない
     * 時にナビ案内を打ち消して被って再開した。自分の再生は
     * CONTENT_TYPE_UNKNOWN にして案内判定の対象から確実に
     * 外し、差し引き自体を無くす。usage (経路・音量系統)
     * は従来どおりで、フォーカス取得も従来どおり。
     */
    fun ownPlaybackContentType(): Int =
        AudioAttributes.CONTENT_TYPE_UNKNOWN

    /** ナビ専用 usage の再生か。自分の再生では使わない。 */
    fun isNavigationGuidancePlayback(
        usage: Int,
        contentType: Int
    ): Boolean = usage ==
        AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE

    /**
     * メディア扱いの発話再生か (sub 5556→5559)。ナビアプリ
     * によっては案内を USAGE_MEDIA + CONTENT_TYPE_SPEECH で
     * 流すが、ポッドキャスト・動画の声も同じ形なので、これ
     * だけでは案内と決めない (穴①)。案内として数える条件は
     * guidanceLikeActive 側で絞る。音楽・通話・自分の再生
     * (CONTENT_TYPE_UNKNOWN) は含めない。
     */
    fun isMediaSpeechPlayback(
        usage: Int,
        contentType: Int
    ): Boolean =
        contentType == AudioAttributes.CONTENT_TYPE_SPEECH &&
            (usage == AudioAttributes.USAGE_MEDIA ||
                usage ==
                AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)

    // sub 5559 穴①: メディア扱い発話を案内として数えるのは
    // ナビ通知が直近に更新されている時だけ。窓は通知更新
    // 間隔 (数秒) より十分長く、案内終了後に長く残らない
    // 30秒。
    const val NAV_NOTIFICATION_RECENT_MS = 30_000L

    // sub 5559 穴①: メディア扱い発話がこの長さを超えて
    // 切れ目なく続いたらポッドキャスト・動画とみなして
    // 案内扱いをやめる。案内フレーズは通常この長さ未満で
    // 切れ目が入る。超えた後は発話が途切れるまで再武装
    // しない (呼び出し側のラッチ)。
    const val MEDIA_SPEECH_GUIDANCE_MAX_MS = 20_000L

    fun navNotificationRecent(
        nowMs: Long,
        lastNavNotificationMs: Long
    ): Boolean = lastNavNotificationMs > 0L &&
        nowMs - lastNavNotificationMs in
        0 until NAV_NOTIFICATION_RECENT_MS

    /**
     * 案内音声が鳴っているか (sub 5559)。
     * - ナビ専用 usage は無条件で案内 (自分の再生は使わない
     *   ので打ち消しは起きない)。
     * - メディア扱い発話は、ナビ通知が直近に更新されていて、
     *   かつ切れ目なく続いた長さが上限未満で、かつ長尺
     *   発話として抑制ラッチが掛かっていない時だけ案内。
     *   ポッドキャスト・動画はナビ通知が無ければ止まらず、
     *   ナビ使用中でも上限を超えれば止まらなくなる。
     * 自分の再生は CONTENT_TYPE_UNKNOWN なので数に入らず、
     * 件数の差し引きはしない。
     */
    fun guidanceLikeActive(
        playbacks: List<Pair<Int, Int>>,
        navNotificationRecent: Boolean,
        mediaSpeechContinuousMs: Long,
        mediaSpeechLongSuppressed: Boolean
    ): Boolean {
        if (playbacks.any {
                isNavigationGuidancePlayback(it.first, it.second)
            }) {
            return true
        }
        if (!navNotificationRecent ||
            mediaSpeechLongSuppressed ||
            mediaSpeechContinuousMs >=
            MEDIA_SPEECH_GUIDANCE_MAX_MS) {
            return false
        }
        return playbacks.any {
            isMediaSpeechPlayback(it.first, it.second)
        }
    }

    /**
     * ナビ通知更新を案内開始の予告として使うか (sub 5556)。
     * 通知は案内中ずっと頻繁に更新されるため単独では使わず、
     * 実音声を直近20秒以内に観測している時だけ、更新から
     * 2秒間を保留に足す (フレーズ間の再開・開始を抑える)。
     */
    fun navNotificationWarnHold(
        nowMs: Long,
        lastNavNotificationMs: Long,
        lastGuidanceActiveMs: Long
    ): Boolean =
        lastNavNotificationMs > 0L &&
            nowMs - lastNavNotificationMs in 0 until 2_000L &&
            lastGuidanceActiveMs > 0L &&
            nowMs - lastGuidanceActiveMs in 0 until 20_000L

    /** 通知本文に出す保留理由の短い表示。保留でなければ null。 */
    fun decisionHoldReasonLabel(decision: Decision): String? = when (decision) {
        Decision.HOLD_MANUAL_PAUSE -> "手動一時停止"
        Decision.HOLD_CALL -> "通話中"
        Decision.HOLD_DND -> "おやすみ"
        Decision.HOLD_SILENT -> "マナー"
        Decision.HOLD_VOLUME_ZERO -> "音量0"
        Decision.HOLD_EARPHONES -> "イヤホン待ち"
        Decision.PLAY, Decision.OFF -> null
    }

    /**
     * おやすみ（DND）かどうか（sub 3384、くろこ先生再レビュー指摘）。
     * 主判定は公開APIの NotificationManager.getCurrentInterruptionFilter()。
     * 非公開の Settings.Global "zen_mode" は、端末によっては読めず
     * 既定値0（オフ）に倒れてスピーカーで鳴ってしまうため、主判定に
     * 使わない。zen_mode は interruption filter が取得できない・
     * UNKNOWN の時だけの予備として使う。
     * INTERRUPTION_FILTER_ALL 以外（PRIORITY／NONE／ALARMS）は
     * おやすみ中として保留する。
     */
    fun resolveDnd(interruptionFilter: Int?, zenMode: Int?): Boolean {
        if (interruptionFilter != null &&
            interruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        ) {
            return interruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        }
        return zenMode != null && zenMode != 0
    }

    fun decisionLabel(decision: Decision): String = when (decision) {
        Decision.PLAY -> "再生可"
        Decision.OFF -> "声オフのため停止中"
        Decision.HOLD_MANUAL_PAUSE -> "手動一時停止中"
        Decision.HOLD_CALL -> "通話中のため保留中"
        Decision.HOLD_DND -> "おやすみ（DND）のため保留中"
        Decision.HOLD_SILENT -> "マナーのため保留中"
        Decision.HOLD_VOLUME_ZERO -> "メディア音量0のため保留中"
        Decision.HOLD_EARPHONES -> "イヤホン未検知のため保留中"
    }

    /**
     * 再生可否状態の中継同期（item16 sub5394）。生成側が「今
     * 鳴らせるか」を知るための通知で、PLAY の時だけ playable。
     * 保留理由の区別は decision 名でそのまま渡す。
     */
    fun isPlayable(decision: Decision): Boolean =
        decision == Decision.PLAY

    /** 状態が変わらなくても送り直す間隔（井戸端#2899）。
     *  decide 変化時は即送信し、同じ状態では5分ごとの再送
     *  だけにする。既存15秒ポーリングに相乗りする。 */
    const val PLAYABLE_STATE_RESEND_MS = 5 * 60_000L

    /**
     * false→true 復帰後に true を再送するまでの安定待ち
     * （井戸端#2899）。復帰直後はイヤホン接続の揺れ等で
     * true/false がばたつきやすく、そのたびに要約が起きると
     * 無駄になる。一方で true 報告自体を30秒遅らせると通常
     * 生成のゲートまで不必要に遅れる。そこで true は即送り
     * （生成ゲートはすぐ開く）、30秒後も PLAY のままなら
     * 同じ true を再送して「30秒安定した」ことを示す。
     * 要約の起動はこの安定再送を合図にできる。途中で
     * false に戻れば false の即送信が先に届き、安定再送は
     * 行われない。
     */
    const val PLAYABLE_STATE_STABLE_RESEND_MS = 30_000L

    /**
     * 送信済み状態の署名。宛先URLを含めることで、主⇄予備の
     * 切替直後に同じ判定でも新しい宛先へ送り直す（ドライブ
     * 状態同期と同じ考え方）。
     */
    fun playableStateSignature(
        destinationUrl: String,
        decision: Decision
    ): String = "$destinationUrl|${decision.name}"

    /**
     * 再生可否状態を今送るか。未送信（lastSignature=null）・
     * 署名変化（判定変化か宛先切替）は即時、同じ署名では
     * 5分ごとの再送間隔が空いた時だけ送る。lastSentAtMs は
     * 送信成功時刻で、失敗時は署名が更新されないため
     * 次のポーリングで再送される。
     */
    fun shouldSendPlayableState(
        lastSignature: String?,
        signature: String,
        lastSentAtMs: Long,
        nowMs: Long
    ): Boolean =
        lastSignature != signature ||
            nowMs - lastSentAtMs >= PLAYABLE_STATE_RESEND_MS

    /**
     * PLAY 報告の30秒後安定再送を予約するか（井戸端#2899）。
     * 署名が変わって PLAY になった時だけ予約する。未送信から
     * の初回 PLAY・保留からの復帰・宛先切替直後の PLAY が
     * 該当し、同じ署名の5分再送や安定再送自体では予約
     * しない（署名が変わらないため）。理由は
     * PLAYABLE_STATE_STABLE_RESEND_MS のコメント参照。
     */
    fun shouldScheduleStablePlayableResend(
        lastSignature: String?,
        signature: String,
        decision: Decision
    ): Boolean =
        decision == Decision.PLAY && lastSignature != signature

    /**
     * playable-state 応答から、復帰で自動作成された要約の
     * リクエストIDを取り出す（sub 5394 採用漏れ修正）。
     * POST 応答は summary_request_id、GET 応答は
     * pending_summary_request_id で来る。どちらも無い旧中継・
     * JSON null・空・壊れた本文は null（後方互換で無視する）。
     * 明示的JSON nullはoptStringが文字列"null"を返すため
     * isNullで先に弾く (sub 3663 と同じ作法)。
     */
    fun parsePlayableStateSummaryRequestId(body: String?): String? =
        parsePlayableStateSummaryCandidate(body)?.requestId

    /**
     * playable-state 応答で知らされた復帰要約の候補 (sub 5452)。
     * justCreated は POST 応答で「この復帰遷移で今作られた」分
     * （summary_request_id）だけ true。GET 同期と POST 応答の
     * pending_summary_request_id は「最古の未処理依頼」で、
     * 前の要約完了に連鎖した trailing 依頼もここに混ざる。
     * trigger は中継が将来返した場合だけ入る（現行中継は
     * playable-state 応答に trigger/reason を含めず、trigger を
     * 持つ要約一覧 GET は write key 専用でアプリからは読めない。
     * そのため現行では文脈判定が本命で、これは将来の明示
     * フィールドへの備え）。
     */
    data class GateSummaryCandidate(
        val requestId: String,
        val trigger: String? = null,
        val justCreated: Boolean = false
    )

    fun parsePlayableStateSummaryCandidate(
        body: String?
    ): GateSummaryCandidate? {
        if (body.isNullOrBlank()) return null
        return try {
            val json = JSONObject(body)
            fun text(key: String): String? =
                if (json.isNull(key)) {
                    null
                } else {
                    json.optString(key).trim().ifEmpty { null }
                }
            val trigger = listOf(
                "summary_request_trigger",
                "pending_summary_request_trigger",
                "summary_trigger", "trigger", "reason",
                "summary_request_reason",
                "pending_summary_request_reason"
            ).firstNotNullOfOrNull { text(it) }
            val createdId = text("summary_request_id")
            if (createdId != null) {
                return GateSummaryCandidate(
                    createdId, trigger, justCreated = true)
            }
            val pendingId = text("pending_summary_request_id")
                ?: return null
            GateSummaryCandidate(pendingId, trigger)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 前の要約の後続（trailing）らしい依頼か (sub 5452)。
     * 要約完了時に中継が連鎖発行する playable_restored 依頼は、
     * 生成側で「要約中に来た分は通常クリップで連続再生」へ
     * 変換される (sub 5423)。これを gate summary として採用
     * すると、要約パートが来ないまま要約排他が立ち、通常
     * クリップまで止まる。採用せず通常再生へ任せるのが正しい。
     *
     * 判別根拠はアプリ側で取れる文脈だけ:
     * - trigger/reason が trailing 系を明示している（将来用。
     *   "playable_restored" 単独は初回復帰要約も同じ trigger
     *   なので trailing とはみなさない）
     * - 別の要約が進行中に初めて見えた（連鎖発行は前の要約の
     *   サーバー側完了と同時で、アプリがまだ再生中の間に
     *   pending として現れる）
     * - 前の要約の完了直後（この窓内）に初めて見えた未処理
     *   依頼（進行中に見落とした連鎖分の拾い直し。GET 同期
     *   60秒・POST 再送5分より長く取る）
     * 逆に、この復帰遷移で今作られた依頼（justCreated）は
     * 聞こえない間に溜まった分の初回要約なので採用する。
     *
     * 誤判定で本物の要約（巨大滞留などで生成側が要約にする
     * 連鎖分、完了直後の再接続要約）を弾いても、要約パートが
     * 届いた時点で孤児パート採用／確認へ回る救済がある
     * （呼び出し側）。弾いている間も通常クリップは止まらない。
     */
    const val TRAILING_SUSPECT_WINDOW_MS = 10 * 60_000L

    fun isTrailingGateSummaryCandidate(
        trigger: String?,
        seenDuringActiveSummary: Boolean,
        justCreated: Boolean,
        lastSummaryCompletedAtMs: Long,
        nowMs: Long
    ): Boolean {
        val normalized = trigger?.trim()?.lowercase(Locale.ROOT)
        if (normalized != null &&
            (normalized.contains("trailing") ||
                normalized.contains("chained") ||
                normalized.contains("follow_up") ||
                normalized.contains("followup") ||
                normalized.contains("follow-up"))
        ) {
            return true
        }
        if (seenDuringActiveSummary) return true
        if (justCreated) return false
        return lastSummaryCompletedAtMs > 0L &&
            nowMs - lastSummaryCompletedAtMs in
            0..TRAILING_SUSPECT_WINDOW_MS
    }

    /** 「再接続時に要約を自動で流す」の既定（sub 5394）。
     *  既定ONで v4.0.31 までの自動採用の挙動を変えない。 */
    const val DEFAULT_RECONNECT_SUMMARY_AUTO_PLAY = true

    /** 復帰要約の自動採用判定（sub 5394）。 */
    enum class GateSummaryAdoption {
        ADOPT,
        // 設定OFF。自動採用せず、既存のキュー確認へ回す。
        PROMPT_FOR_CHOICE,
        // 設定OFFで既に確認へ回して保留と答えた（無回答含む）分。
        // GET定期同期のたびに聞き直さず、次の聞こえる状態への
        // 遷移・サービス開始で改めて確認する。
        DEFERRED_HOLD,
        // 既に同じ要約が進行中。再採用で開始時刻等を巻き戻さない。
        ALREADY_ACTIVE,
        // 本人がキュー確認で選択待ち中。勝手に要約再生へ倒さない。
        // 設定OFFではこの確認へ復帰要約を合流させる。
        BLOCKED_PENDING_PROMPT,
        // 別の要約が進行中。途中で差し替えない。
        BLOCKED_ACTIVE_SUMMARY,
        // 中止・完了済み（墓標）。「要約を終わる」で終わらせた
        // 分も含め、再採用で復活させない。
        BLOCKED_TOMBSTONE,
        // 前の要約の後続（trailing）らしい依頼 (sub 5452)。
        // 生成側で通常クリップへ変換される分なので、gate
        // summary として採用せず通常再生へ任せる。墓標には
        // しない（本物の要約だった場合はパート到着で救済する）。
        BLOCKED_TRAILING,
        NO_REQUEST
    }

    fun gateSummaryAdoption(
        requestId: String?,
        queueDecision: String?,
        activeSummaryRequestId: String?,
        tombstoneIds: Set<String>,
        autoPlayEnabled: Boolean =
            DEFAULT_RECONNECT_SUMMARY_AUTO_PLAY,
        alreadyDeferred: Boolean = false,
        trailingSuspect: Boolean = false,
        provisionalPartPresent: Boolean = false
    ): GateSummaryAdoption {
        if (requestId.isNullOrBlank()) {
            return GateSummaryAdoption.NO_REQUEST
        }
        // 仮墓標は実在する1番パートが来た時だけ救済する。
        // パート無しの pending 再提示では救済しない（空要約の
        // 再採用→再完了の連鎖を防ぐ）。
        if (requestId in tombstoneIds && !provisionalPartPresent) {
            return GateSummaryAdoption.BLOCKED_TOMBSTONE
        }
        // 確認待ち中は本人の選択を優先する（trailing 疑いでも
        // 出ている確認へ合流させ、「要約」を選んだら採用する）。
        if (queueDecision == "pending") {
            return GateSummaryAdoption.BLOCKED_PENDING_PROMPT
        }
        if (queueDecision == "summary") {
            return if (activeSummaryRequestId == requestId) {
                GateSummaryAdoption.ALREADY_ACTIVE
            } else {
                GateSummaryAdoption.BLOCKED_ACTIVE_SUMMARY
            }
        }
        if (trailingSuspect) {
            return GateSummaryAdoption.BLOCKED_TRAILING
        }
        if (!autoPlayEnabled) {
            // 保留と答えた分は聞き直さない。保留以外の状態
            // （none/play/discard等。別の要約の完了直後や
            // 再起動後を含む）では確認を出し直して放置しない。
            return if (alreadyDeferred && queueDecision == "hold") {
                GateSummaryAdoption.DEFERRED_HOLD
            } else {
                GateSummaryAdoption.PROMPT_FOR_CHOICE
            }
        }
        return GateSummaryAdoption.ADOPT
    }

    /** 確認の回答で、確認待ちの復帰要約をどうするか（sub 5394）。 */
    enum class GateSummaryAnswerAction {
        // 「要約」: 中継に既にある依頼をそのまま採用して流す。
        // 新しい依頼を作り直さない（対象は作成時点で確定済みで、
        // 作り直すと二重要約・対象ずれになるため）。
        ADOPT_EXISTING,
        // 「流す」「キュー削除」: 要約は辞退として墓標化し、
        // 遅着パートも再提示も止める。「流す」で流れるのは
        // 残っている原文クリップだけで、ゲート蓄積分は本文のみ／
        // 原文ack済みのため原文再生はできない（確認文で明示）。
        DECLINE_TOMBSTONE,
        // 「保留」（無回答タイムアウト・中止含む）: 依頼を残し、
        // 次の遷移で改めて確認する。
        KEEP_DEFERRED,
        NONE
    }

    fun gateSummaryAnswerAction(
        answer: String,
        pendingGateRequestId: String?,
        tombstoneIds: Set<String>,
        provisionalTombstoneIds: Set<String> = emptySet()
    ): GateSummaryAnswerAction {
        if (pendingGateRequestId.isNullOrBlank() ||
            (pendingGateRequestId in tombstoneIds &&
                pendingGateRequestId !in provisionalTombstoneIds)
        ) {
            return GateSummaryAnswerAction.NONE
        }
        return when (answer) {
            "summary" -> GateSummaryAnswerAction.ADOPT_EXISTING
            "play", "discard" ->
                GateSummaryAnswerAction.DECLINE_TOMBSTONE
            "hold" -> GateSummaryAnswerAction.KEEP_DEFERRED
            else -> GateSummaryAnswerAction.NONE
        }
    }

    // ---------- sub 5394: 要約作成の進捗表示 ----------
    // v4.0.64 で段階＋件数表示へ変更（ひろむ承認済み）。
    // 本文作成中は数字なし、本文分割後は「音声 2/7」、再生中は
    // 「再生 3/7」を主に出し、割合表示は出さない。総数・生成済みは
    // 中継の total_parts / generated_parts を取り込み、欠落・
    // null の旧中継・予備中継ではクリップ一覧の
    // summary_part / summary_total と再生済みパート記録で数える
    // 従来の数え方へ戻る。数は大きい方を残し、後ろへ戻さない。

    enum class SummaryProgressPhase {
        // 総パート数未確定（本文生成・最初のパート生成中）。
        CREATING,
        // 総数確定・パート生成中（再生開始前）。
        GENERATING,
        // 再生開始後（生成が追いついていない場合を含む）。
        PLAYING,
        // 最終パートまで再生済み。
        DONE
    }

    data class SummaryProgress(
        val generatedParts: Int,
        val totalParts: Int,
        val playedPart: Int,
        val phase: SummaryProgressPhase,
        // v4.0.65: いま流しているパート番号 (0=再生中でない)。
        // 文字はこの番号、バーは聞き終えた数 (playedPart) と
        // 役割を分ける (くろこ先生レビュー直し①)。
        val currentPart: Int = 0
    ) {
        /**
         * 進捗バー・ProgressStyle セグメントの現在位置。
         * 「聞いた数」（再生済みパート）専用で、生成済み数では
         * 進めない。生成で先に進んだバーが再生開始で後ろへ
         * 戻る見え方をなくすため（v4.0.64）。
         */
        val barParts: Int
            get() = if (totalParts > 0) {
                playedPart.coerceIn(0, totalParts)
            } else {
                0
            }

        /**
         * 通知本文・ライブ通知に出す1行 (v4.0.65、sub5759)。
         * 数字は1種類だけ、主語を文字で言う。再生中の文字は
         * 「いま流しているパート番号」で、聞き終えた数は
         * バーだけが示す。裸の n/m は出さない。
         */
        fun displayText(): String = when (phase) {
            SummaryProgressPhase.CREATING -> "要約を作成中…"
            SummaryProgressPhase.GENERATING ->
                "要約を作成中（全${totalParts}パートのうち" +
                    "${generatedParts}パート分できた）"
            SummaryProgressPhase.PLAYING -> when {
                currentPart > 0 && totalParts > 0 ->
                    "要約を再生中：全${totalParts}パートのうち、" +
                        "いま${currentPart}番目"
                currentPart > 0 -> "要約を再生中"
                generatedParts < totalParts ->
                    "次のパートを作成中"
                totalParts > 0 ->
                    "要約を再生中：全${totalParts}パートのうち、" +
                        "いま${playedPart + 1}番目"
                else -> "要約を再生中"
            }
            SummaryProgressPhase.DONE -> "要約を聞き終えたよ"
        }

        /** ライブ通知チップ用の短い表示。数字は出さない。 */
        fun chipText(): String = when (phase) {
            SummaryProgressPhase.CREATING,
            SummaryProgressPhase.GENERATING -> "要約 作成中"
            SummaryProgressPhase.PLAYING -> "要約 再生中"
            SummaryProgressPhase.DONE -> "要約完了"
        }
    }

    /**
     * 要約の作成進捗。生成済みは「再生済みパート」「届いている
     * パート番号の最大」「記録済み生成済み」「中継の
     * generated_parts」の大きい方（パートは順に生成され、
     * 再生済みは一覧から消えるため）。総数は届いたパートの
     * summary_total、記録済み総数、中継の total_parts の
     * 大きい方。中継の値が欠落・null（旧中継・予備中継）の
     * 場合はクリップと記録だけで数える従来の数え方に戻る。
     * どの経路でも数は減らさない。総数がどこからも分からな
     * ければ本文作成中（数字なし）として扱う。
     */
    fun summaryProgress(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        requestId: String?,
        playedPart: Int,
        recordedTotal: Int,
        recordedGenerated: Int = 0,
        relayTotalParts: Int? = null,
        relayGeneratedParts: Int? = null,
        currentPart: Int = 0
    ): SummaryProgress {
        val parts = clips.filter { clip ->
            isSummaryClip(clip) &&
                isSummaryClipForRequest(clip, requestId) &&
                clip.id !in playedIds
        }
        val total = maxOf(
            recordedTotal,
            relayTotalParts ?: 0,
            parts.maxOfOrNull { it.summaryTotal } ?: 0
        ).coerceAtLeast(0)
        val played = playedPart.coerceAtLeast(0)
        val generated = maxOf(
            recordedGenerated,
            relayGeneratedParts ?: 0,
            played,
            parts.maxOfOrNull { it.summaryPart } ?: 0
        ).let { if (total > 0) it.coerceAtMost(total) else it }
        val current = currentPart.coerceAtLeast(0)
        val phase = when {
            total > 0 && played >= total && current == 0 ->
                SummaryProgressPhase.DONE
            // 1本目再生中 (played=0) から再生中にする。
            current > 0 || played > 0 ->
                SummaryProgressPhase.PLAYING
            total > 0 -> SummaryProgressPhase.GENERATING
            else -> SummaryProgressPhase.CREATING
        }
        return SummaryProgress(
            generatedParts = generated,
            totalParts = total,
            playedPart = played,
            phase = phase,
            currentPart = current)
    }

    /**
     * 記録済みの進捗（クリップ一覧を持たない常駐通知側）から
     * 表示を作る。再生中かどうかは再生済みパートで判定する。
     */
    fun summaryProgressFromRecorded(
        generatedParts: Int,
        totalParts: Int,
        playedPart: Int,
        currentPart: Int = 0
    ): SummaryProgress = summaryProgress(
        clips = emptyList(),
        playedIds = emptySet(),
        requestId = null,
        playedPart = playedPart,
        recordedTotal = totalParts,
        recordedGenerated = generatedParts,
        currentPart = currentPart)

    /**
     * 要約状態GETの間隔 (v4.0.65、くろこ先生レビュー直し②)。
     * 3秒間隔は生成中だけ。生成が終わったら (生成済みが総数に
     * 到達、または状態が done) 通常の15秒へ戻す。総数未確定の
     * 間は生成中として3秒。
     */
    fun summaryStatusIntervalMs(
        generatedParts: Int,
        totalParts: Int,
        statusDone: Boolean
    ): Long = if (statusDone ||
        (totalParts > 0 && generatedParts >= totalParts)
    ) {
        SUMMARY_STATUS_INTERVAL_DONE_MS
    } else {
        SUMMARY_STATUS_INTERVAL_MS
    }

    // 要約状態GETの間隔。生成中は3秒（total_parts /
    // generated_parts の変化を進捗表示へ遅れず取り込む、
    // v4.0.64）、生成完了後は通常の15秒（v4.0.65）。
    const val SUMMARY_STATUS_INTERVAL_MS = 3_000L
    const val SUMMARY_STATUS_INTERVAL_DONE_MS = 15_000L

    // ---------- sub 5404: ProgressStyle 表示 ----------
    // ひろむ決定（井戸端 #2977）: 要約の進み具合を Android 16
    // （API 36）の ProgressStyle で出す。今の進捗バー
    // （setProgress）は残し、API 36 以上の時だけ足す。
    // 総数未確定の間は ProgressStyle を出さず、従来の不定バーと
    // 「作成中…」表示のままにする（数字を捏造しない）。
    // v4.0.64: セグメントは「聞いた数」専用。生成済み数や
    // 再生中のパート番号では進めず、再生開始で後ろへ戻らない。

    /** ProgressStyle に渡す値（純粋データ、テスト対象）。 */
    data class SummaryProgressStyleSpec(
        val totalParts: Int,
        val currentPart: Int
    )

    /** API 36 以上かつ総数確定の時だけ ProgressStyle を使う。 */
    fun shouldUseSummaryProgressStyle(
        sdkInt: Int,
        progress: SummaryProgress?
    ): Boolean =
        sdkInt >= 36 && progress != null && progress.totalParts > 0

    /**
     * ProgressStyle の現在位置。聞いた数（再生済みパート）だけ。
     * 生成中は0のまま、再生が進むにつれてだけ増える。
     */
    fun summaryProgressStyleSpec(
        progress: SummaryProgress
    ): SummaryProgressStyleSpec =
        SummaryProgressStyleSpec(
            totalParts = progress.totalParts.coerceAtLeast(0),
            currentPart = progress.barParts)

    /**
     * 「要約を終わる」ボタンを出すか（sub 5394 追加要望）。
     * 要約が進行中の間だけ出す。一時停止（再開できる）とは
     * 別ボタンで、押したら再開しない終了になる。
     */
    fun shouldShowEndSummaryButton(
        queueDecision: String?,
        summaryRequestId: String?
    ): Boolean =
        queueDecision == "summary" && !summaryRequestId.isNullOrBlank()

    /** 再生済みIDの上限付きマージ（古い順に破棄、重複は末尾へ寄せる）。 */
    fun mergePlayedIds(existing: List<String>, add: Collection<String>, max: Int): List<String> {
        val list = existing.toMutableList()
        for (id in add) {
            list.remove(id)
            list.add(id)
        }
        while (list.size > max) list.removeAt(0)
        return list
    }

    /**
     * サーバー側の未再生一覧から、今再生できる対象を順序どおり返す。
     * イヤホン接続待ちのクリップだけを飛ばし、後続は塞がない。
     * イヤホンがつながれば保留分も対象へ戻る。
     */
    fun clipsToPlay(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        earphoneHoldIds: Set<String> = emptySet(),
        hasEarphones: Boolean = false
    ): List<VoiceClip> = clips.filter {
        isNormalClip(it) && it.id !in playedIds &&
            !isClipHeldForEarphones(it.id, earphoneHoldIds, hasEarphones)
    }

    /**
     * 中断・エラーでも再生済み扱いにして流し直さないか（sub 3377）。
     * 通常の中断は、3秒以上聞いていた、または半分以上進んでいたら
     * 流し直さない。ただしイヤホン切断は例外で、進捗によらず
     * 再生済みにせず、次回イヤホン接続時に最初から流し直す。
     */
    fun shouldMarkPlayedOnInterrupt(
        progressMs: Long,
        durationMs: Long,
        earphoneDisconnected: Boolean = false
    ): Boolean {
        if (earphoneDisconnected) return false
        if (progressMs >= 3_000L) return true
        return durationMs > 0 && progressMs * 2 >= durationMs
    }

    /**
     * イヤホン切断で止めたクリップを、次にイヤホンがつながるまで
     * 待たせるか（sub 3384 レビュー修正）。再生進捗によらず保留し、
     * スピーカーで続きや最初からを流さない。
     */
    fun shouldHoldClipUntilEarphones(earphoneDisconnected: Boolean): Boolean =
        earphoneDisconnected

    /** このクリップが今、イヤホン接続待ちで止まっているか。 */
    fun isClipHeldForEarphones(
        clipId: String,
        holdClipIds: Set<String>,
        hasEarphones: Boolean
    ): Boolean = clipId in holdClipIds && !hasEarphones

    fun clipsPath(): String = "/voice/clips"

    fun clipPath(id: String): String = "/voice/clips/${encodeSegment(id)}"

    fun ackPath(id: String): String = "/voice/clips/${encodeSegment(id)}/ack"

    // v3.9.101 (sub 3480): キュー削除は中継側の行も消す。
    fun deletePath(id: String): String =
        "/voice/clips/${encodeSegment(id)}/delete"

    fun earphoneEventsPath(): String = "/earphone/events"

    fun earphonePromptPath(count: Int): String = "/earphone/prompt/$count"

    // v3.9.116 (sub 3652): 要約リクエストの投入と状態取得（read key）。
    fun summaryRequestsPath(): String = "/voice/summary-requests"

    fun summaryRequestPath(id: String): String =
        "/voice/summary-requests/${encodeSegment(id)}"

    // item16 sub5394: 再生可否状態の通知先（read key）。
    fun playableStatePath(): String = "/voice/playable-state"

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}

/**
 * 現在の端末状態で decide() を評価する。再生判定と常駐通知の
 * 声状態・保留理由表示で同じ判定を共有するための入口（sub 3384）。
 * おやすみ（DND）は公開APIの
 * NotificationManager.getCurrentInterruptionFilter() を主判定にする
 * （くろこ先生再レビュー指摘）。非公開の Settings.Global "zen_mode"
 * （0=オフ、1=重要な通知のみ、2=通知なし、3=アラームのみ）は、
 * 読めない端末で既定値0に倒れてスピーカーで鳴る恐れがあるため、
 * 主判定が取得できない・UNKNOWN の時だけの予備に回す。
 */
internal fun currentVoiceDecision(context: Context): VoiceAutoplayLogic.Decision {
    val appContext = context.applicationContext
    val manager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    val devices = try {
        manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.map {
            VoiceAutoplayLogic.DeviceSnapshot(it.type, it.productName?.toString())
        } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }
    val interruptionFilter = try {
        (appContext.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager)?.currentInterruptionFilter
    } catch (_: Exception) {
        null
    }
    // 主判定が使える時は zen_mode を読まない。取得できない・UNKNOWN の
    // 時だけ予備として読む（読めなければ null で、おやすみでない扱い）。
    val zenMode = if (interruptionFilter == null ||
        interruptionFilter == NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    ) {
        try {
            Settings.Global.getInt(appContext.contentResolver, "zen_mode", 0)
        } catch (_: Exception) {
            null
        }
    } else {
        null
    }
    val dnd = VoiceAutoplayLogic.resolveDnd(interruptionFilter, zenMode)
    val hasEarphones = VoiceAutoplayLogic.hasEarphones(devices)
    val decision = VoiceAutoplayLogic.decide(
        enabled = Prefs.isVoiceAutoplayEnabled(appContext),
        earphonesOnly = Prefs.isVoiceEarphonesOnly(appContext),
        hasEarphones = hasEarphones,
        inCall = manager != null && manager.mode != AudioManager.MODE_NORMAL,
        dnd = dnd,
        ringerSilent = manager != null &&
            manager.ringerMode != AudioManager.RINGER_MODE_NORMAL,
        musicVolumeZero = manager != null &&
            manager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0,
        manualPaused = Prefs.isVoiceManualPaused(appContext)
    )
    // sub 5550: ドライブモード中＋インカム接続の通話中は全種別
    // 再生可。再生・表示・playable 報告で同じ実効判定を使う。
    return VoiceAutoplayLogic.effectiveDecision(
        decision, Prefs.isDriveActive(appContext), hasEarphones,
        inCommunication = manager?.mode ==
            AudioManager.MODE_IN_COMMUNICATION,
        hasNonSpeakerExit =
            VoiceAutoplayLogic.hasNonSpeakerExit(devices))
}

internal class VoiceAutoplay(
    context: Context,
    private val handler: Handler,
    private val configProvider: () -> RelayCredentials.Config?,
    private val onPlaybackStarted: (label: String) -> Unit,
    // v3.9.101 (sub 3480): 溜まった音声の確認状態が変わったら
    // 常駐（ライブ）通知へ件数と選択ボタンを反映させる。
    private val onQueuePromptChanged: () -> Unit = {},
    // sub3770: 主へ戻った直後・起動直後に予備の残りを捌く宛先。
    // 立っている間は声取得を「予備→主」の順で両方行い、予備に
    // 未処理の通常クリップが無いことを確認したら onDrainEmpty で
    // 落とす（v4.0.5: 保留等が残っていても終了し、状態変化で
    // 再開する）。共有状態（保留・承認・要約・確認・挨拶イベント）
    // の所有者は現在の宛先（configProvider）だけで、drain pass は
    // 予備側クリップの再生・破棄・ack だけを行う。
    private val drainConfigProvider: () -> RelayCredentials.Config? =
        { null },
    private val onDrainEmpty: () -> Unit = {},
    // v4.0.5: 予備設定そのもの（drain 中かどうかによらない）。
    // 共有IDの不在掃除をしてよいかの判定と、drain 再開の要否に使う。
    private val standbyConfigProvider: () -> RelayCredentials.Config? =
        { null },
    // v4.0.5: drain 終了後に予備側クリップが処理可能になった
    // （回答・中止・イヤホン接続等）時に drain を再開してもらう。
    // 再開できたら drain 宛先を返す（予備中・手動固定では null）。
    private val requestDrainRearm: () -> RelayCredentials.Config? =
        { null },
    // v4.0.5 P2-2: ポーリングのたび（声オフ・条件待ち・画面OFF
    // でも）に呼ばれる。予備中の主復帰 probe の駆動用。
    private val onPollTick: () -> Unit = {},
    // 声一覧取得1回の結果（HTTPコード、接続失敗は null）を
    // 自動切替判定へ渡す。画面OFFで信号ポーリングが止まっている
    // 間も切替できるようにするため。
    private val onRelayFetchResult:
        (RelayCredentials.Config, Int?) -> Unit = { _, _ -> }
) {
    /** 1つの宛先に対する処理結果。drain 側の結果で主側を
     *  続けるか決める。 */
    private enum class PassResult { EMPTY, CONTINUE, BLOCKED }

    @Volatile private var lastFetchHttpCode: Int? = null

    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val network = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voice-autoplay").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)
    // busy 診断用: 処理中 pass の開始時刻と種別 (sub 4045)。
    // 再生中・取得中は正常でも busy 表示になるため、固着かどうかは
    // 開始からの経過で見分ける。
    @Volatile private var busySinceMs: Long = 0L
    @Volatile private var busyKind: String = ""
    @Volatile private var started = false

    // v4.0.24 (sub 5142): 画面OFF＋聞こえる状態の間だけCPUを
    // 起こしておく部分WakeLockと、DozeでHandlerが止まった時の
    // allowWhileIdleアラーム保険。条件・電池の考え方は
    // VoiceAutoplayLogic.shouldHoldScreenOffWakeLock が正。
    private val keepAliveLock = Any()
    private var screenOffWakeLock: PowerManager.WakeLock? = null
    @Volatile private var screenOffKeepAliveHeld = false
    @Volatile private var lastPeriodicPollElapsedMs = 0L

    private fun screenOffPollPendingIntent(): PendingIntent {
        val intent = Intent(appContext, MascotService::class.java)
            .setAction(MascotService.ACTION_VOICE_POLL_WAKEUP)
        return PendingIntent.getService(
            appContext, SCREEN_OFF_POLL_REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * 画面スリープ中の保持を現在の条件へ合わせる (sub 5142)。
     * 保持する時はタイムアウト付きで取り直して期限を延ばし、
     * 次回ポーリング時刻にallowWhileIdleアラームも張る。
     * 条件が外れたらWakeLockとアラームを即解放する。
     * 深いDozeではWakeLock・ネットワークが無視され得るため、
     * アラームはOSの間引き（概ね9分以上間隔）を受けながら
     * 起床の保険になる。その起床でも聞こえる期間は続いている
     * ため、届いていた新着は確認なしで通常再生される。
     */
    private fun refreshScreenOffKeepAlive() {
        try {
            val power = appContext.getSystemService(
                Context.POWER_SERVICE) as? PowerManager
            val interactive = power?.isInteractive ?: true
            val hold = VoiceAutoplayLogic.shouldHoldScreenOffWakeLock(
                started, currentDecision(), interactive)
            synchronized(keepAliveLock) {
                val alarmManager = appContext.getSystemService(
                    Context.ALARM_SERVICE) as? AlarmManager
                if (hold) {
                    val lock = screenOffWakeLock ?: power?.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "mascot:voice-screen-off")?.apply {
                        setReferenceCounted(false)
                    }.also { screenOffWakeLock = it }
                    if (lock?.isHeld == true) lock.release()
                    lock?.acquire(
                        VoiceAutoplayLogic
                            .SCREEN_OFF_WAKE_LOCK_TIMEOUT_MS)
                    alarmManager?.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + POLL_INTERVAL_MS,
                        screenOffPollPendingIntent())
                } else {
                    if (screenOffWakeLock?.isHeld == true) {
                        screenOffWakeLock?.release()
                    }
                    alarmManager?.cancel(screenOffPollPendingIntent())
                }
                screenOffKeepAliveHeld =
                    hold && screenOffWakeLock?.isHeld == true
            }
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                appContext, "refreshScreenOffKeepAlive", e)
        }
    }

    /** allowWhileIdleアラームで起きた時の入口 (sub 5142)。 */
    fun onPollWakeupAlarm() {
        refreshScreenOffKeepAlive()
        pollNow(forceDrain = false, periodic = true)
    }

    // sub 3434: 接続遷移検知と、回答イベント送信専用スレッド。
    // 回答は processQueue が待ち受けている間に届くため、同じ
    // 単一スレッドへ積むと送信が待ちの後ろへ回ってしまう。
    private val eventNetwork = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "earphone-events").apply { isDaemon = true }
    }
    @Volatile private var prevTargetConnected: Boolean? = null
    @Volatile private var promptRequestSentKey: String? = null
    // v3.9.116 (sub 3652): 要約リクエスト状態の直近取得結果。
    // 旧Workerでは取得できないため null のままタイムアウト判定で進める。
    @Volatile private var lastSummaryStatus:
        VoiceAutoplayLogic.SummaryRequestStatus? = null
    @Volatile private var lastSummaryStatusRequestId: String? = null
    @Volatile private var lastSummaryStatusAtMs: Long = 0L
    @Volatile private var lastSummarySendAttemptMs: Long = 0L

    // v4.0.0 (sub 3679): ドライブモード。状態の中継同期と位置・速度。
    @Volatile private var driveCleanupPending: Boolean = false
    @Volatile private var lastDriveSyncSignature: String? = null
    @Volatile private var lastDriveSyncAtMs: Long = 0L
    // item16 sub5394: 再生可否状態の直近送信成功分と送信中印。
    // 失敗時は署名を更新せず次ポーリングで再送する。送信中印は
    // 中継障害時にイベント用スレッドへ滞留させないため。
    @Volatile private var lastPlayableStateSignature: String? = null
    @Volatile private var lastPlayableStateSentAtMs: Long = 0L
    private val playableStateSendInFlight = AtomicBoolean(false)
    // sub 5394 採用漏れ修正: POST応答を取りこぼしても、
    // GET /voice/playable-state の pending_summary_request_id
    // を定期同期で拾って採用する。読み取りを増やしすぎない
    // よう60秒間隔に抑える。
    @Volatile private var lastPlayableStateGetAtMs: Long = 0L
    private val playableStateGetInFlight = AtomicBoolean(false)
    // アプリが持つのは read key だけで、GETが write key
    // 専用の中継では401になる。その場合は長く間引いて
    // 失敗リクエストを繰り返さず、POST応答採用を本命にする。
    @Volatile private var playableStateGetForbiddenUntilMs: Long = 0L
    @Volatile private var playableStateGetForbiddenUrl: String? = null
    // item16 sub5394（井戸端#2899）: false→true 復帰の30秒後
    // 安定再送。予約のたびに世代を進め、古い予約（ばたつきで
    // 上書きされた分）は発火時に捨てる。
    private val playableStableResendGeneration =
        java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var driveSpeedKmh: Double? = null
    @Volatile private var driveSpeedAtMs: Long = 0L
    @Volatile private var driveFastSinceMs: Long = 0L
    @Volatile private var driveStartLocation: Location? = null
    @Volatile private var driveWatchingLocation: Boolean = false
    @Volatile private var playbackStartedAtMs: Long = 0L
    private val driveLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onDriveLocation(location)
        }
        @Deprecated("deprecated in API")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    // v3.9.94: 聞こえる状態への遷移検知と中止。
    private val audibleLock = Any()
    private var prevAudible: VoiceAutoplayLogic.AudibleSnapshot? = null
    private var inaudibleSinceMs: Long = 0L
    private var earphoneAbsentSinceMs: Long = 0L
    // sub 4051 P0-1: 予約は「確認の借り」として Prefs にも
    // 残す。消えるのは溜まり0件・回答・確認開始の時だけで、
    // 聞こえなくなっただけでは消さない。プロセスが落ちても
    // 開始時に借りを復元する。
    @Volatile private var pendingQueueTrigger:
        VoiceAutoplayLogic.QueuePromptTrigger? = null
        set(value) {
            field = value
            try {
                Prefs.setPendingQueueTriggerDebt(appContext, value?.name)
            } catch (_: Exception) {
            }
        }
    // sub 4045: 開始時刻（開始直後接続の免除・診断用）と、
    // 聞こえない間に接続した印、要約中の再接続印、承認なし再生の
    // 直近診断（本文なし）。
    @Volatile private var serviceStartedAtMs: Long = 0L
    @Volatile private var earphoneConnectedWhileInaudible: Boolean =
        false
    @Volatile private var summaryReconnectDeferred: Boolean = false
    // sub 5260: 長い手動一時停止・再起動をまたいだ要約では、
    // 止めている間に届いた分まで新着として流さず確認へ回す。
    @Volatile private var summaryFreshReleaseSuppressed: Boolean = false
    // sub 5136: 長い一時停止からの再開で立てた確認は、保留と
    // 答えた同じセットでも聞き直す（明示再開のため）。
    @Volatile private var manualPauseForcePrompt: Boolean = false
    @Volatile private var lastUnapprovedPlayDiagnostic: String? = null
    // sub 3657: イヤホン（対象を問わない）の接続検知時刻。
    // キュー流しディレイの起点。再接続で数え直し、切断で消す。
    @Volatile private var earphoneConnectedAtMs: Long = 0L
    @Volatile private var abortPending: Boolean = false
    // 中止が押された時刻。開始ガード（中止時点で存在した分の
    // 開始を止める）の起点 (sub 4031)。
    @Volatile private var abortStartedAtMs: Long = 0L
    // v4.0.5 P1-4: 中止の後始末は現在の宛先と予備の両側で行う。
    // 中止時点の宛先集合を記録し、両側で保留へ回し終えるまで
    // abortPending を残す（片側だけ保留して反対側が次ポーリングで
    // 再生されるのを防ぐ）。
    private val abortLock = Any()
    private var abortExpectedDestinations: Set<String> = emptySet()
    private var abortHandledDestinations: Set<String> = emptySet()
    // v4.0.5: drain の直近取得と結果。保留等だけで処理できる
    // クリップが無い回は、予備への取得を間引く（読み取りを
    // 増やさない）。状態変化（強制ポーリング）では間引かない。
    @Volatile private var lastDrainFetchAtMs: Long = 0L
    @Volatile private var lastDrainBlockedOnly: Boolean = false
    // v4.0.5: 直近の drain 一覧の未再生通常クリップID。確認
    // セッションの候補を主側と合算するために使う。
    @Volatile private var lastDrainPendingNormalIds: Map<String, Long> =
        emptyMap()
    // sub 4106: 回答直前に届いた確認対象分も「流す／破棄／要約」
    // の対象から漏らさないため、主・予備それぞれの直近未再生
    // 通常クリップと作成時刻を覚える。
    @Volatile private var lastOwnerPendingNormalCreatedAtMs:
        Map<String, Long> = emptyMap()
    // v4.0.5: 直近の drain 一覧に進行中要約の未再生パートが
    // あったか。要約完了判定が予備側パートを見落として原文を
    // 片付けないための防壁。
    @Volatile private var drainHasUnplayedSummaryPart: Boolean = false
    // sub 5400: 再生中通知の残り件数表示用。主・予備それぞれの
    // 直近取得時点の未再生通常クリップ数（概数として出す）。
    @Volatile private var lastOwnerPendingNormalCount: Int = 0
    @Volatile private var lastDrainPendingNormalCount: Int = 0
    // sub 3614: 繋ぎ目の間（CLIP_GAP_MS）用に直近の再生終了時刻
    // （elapsedRealtime）を保持する。実際に聞こえた再生だけ記録。
    @Volatile private var lastPlaybackEndedElapsedMs: Long = 0L
    @Volatile private var lastPlaybackHadEarphones: Boolean = false
    // 繋ぎ目の間待ち中か。中止ボタンは再生中と同じ扱いにする。
    @Volatile private var inClipGapWait: Boolean = false
    // sub 3535: 同じ分の時刻アナウンス連続省略用。
    @Volatile private var lastTimeAnnounceText: String? = null
    @Volatile private var lastTimeAnnounceAtMs: Long = 0L
    // 確認セッションの開始・合流・回答・タイムアウトを直列化する。
    private val promptLock = Any()
    // v4.0.5 P2-3: ack/delete の再送待ちは宛先URL付きで持つ。
    // 反対側の中継へ送って 404 で詰まる／届かないのを防ぐ。
    private val pendingDeleteIds =
        LinkedHashMap<String, MutableSet<String>>()
    @Volatile private var lastPromptNotifyKey: String? = null
    // sub 5394: ライブ通知の要約進捗表示の出し直しキー。
    @Volatile private var lastSummaryProgressKey: String? = null
    private val targetDebounceRunnable = Runnable { confirmTargetConnection() }
    // v3.9.108 (sub 3518): ラグ明けに15秒ポーリングを待たず挨拶を始める。
    private val greetingDelayRunnable = Runnable { pollNow() }
    // sub 3657: スマホを開いた時（画面オン／ロック解除）に
    // キュー確認通知を提示する。画面オフでは専用通知を引っ込め、
    // 開いた時に出し直す（無回答タイムアウトは初回提示から数える）。
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
          try {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    cancelQueuePromptNotification()
                    // sub 5142: 画面が消えた瞬間に保持条件を
                    // 評価する。取得自体は次の定期ポーリングで
                    // 行い、中継読み取りは増やさない。
                    refreshScreenOffKeepAlive()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    if (isScreenOpenForPrompt() &&
                        Prefs.earphoneQueueDecision(appContext) == "pending" &&
                        !greetingSequenceBlockingNow(
                            System.currentTimeMillis())
                    ) {
                        Prefs.queuePromptSessionId(appContext)?.let { session ->
                            showQueuePromptNotification(
                                session,
                                maxOf(
                                    Prefs.earphoneQueueHeldIds(appContext).size,
                                    Prefs.earphoneQueuePromptCount(appContext)
                                )
                            )
                        }
                    }
                    pollNow()
                }
            }
          } catch (e: Exception) {
            Prefs.recordVoiceException(
                appContext, "screenReceiver", e)
          }
        }
    }

    // v3.9.82 (sub 3364): 実機で流れない時の切り分け診断。
    // 取得・再生の直近結果を保持し、ポーリングのたびに設定画面へ残す。
    // 要約1回分の計測 (sub 4030)。完了後も直近分を診断に残す。
    @Volatile private var summaryMetrics:
        VoiceAutoplayLogic.SummaryMetrics? = null

    private fun metricsFor(
        requestId: String?
    ): VoiceAutoplayLogic.SummaryMetrics {
        val current = summaryMetrics
        if (current != null && current.requestId == requestId) {
            return current
        }
        val created = VoiceAutoplayLogic.SummaryMetrics(
            requestId, Prefs.summaryStartedAtMs(appContext))
        summaryMetrics = created
        return created
    }

    // 要約パート生成待ちの間だけ短い間隔で取り直す (sub 4030)。
    // 通常15秒ポーリングのままだと、パート到着後も最大15秒
    // 無音が伸びる。待ちが終われば通常周期へ戻る。
    private val summaryWaitRunnable = Runnable {
        try {
            if (started &&
                Prefs.earphoneQueueDecision(appContext) == "summary"
            ) {
                pollNow(forceDrain = false)
            }
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                appContext, "summaryWaitRunnable", e)
        }
    }

    private fun scheduleSummaryWaitPoll() {
        handler.removeCallbacks(summaryWaitRunnable)
        handler.postDelayed(
            summaryWaitRunnable, SUMMARY_WAIT_POLL_MS)
    }

    @Volatile private var lastFetchResult = "未取得"
    @Volatile private var lastPlayResult = "未再生"

    private fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有線ヘッドセット"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有線イヤホン"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USBヘッドセット"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLEヘッドセット"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLEスピーカー"
        AudioDeviceInfo.TYPE_HEARING_AID -> "補聴器"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "本体スピーカー"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "受話口"
        else -> "型$type"
    }

    private fun outputDevices(): List<VoiceAutoplayLogic.DeviceSnapshot> {
        val manager = audioManager ?: return emptyList()
        val devices = try {
            manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) {
            return emptyList()
        }
        return devices.map {
            VoiceAutoplayLogic.DeviceSnapshot(
                it.type,
                it.productName?.toString(),
                // AudioDeviceInfo.getAddress は API 28 追加。
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    try { it.address?.takeIf { a -> a.isNotBlank() } }
                    catch (_: Exception) { null }
                } else null
            )
        }
    }

    /** 設定画面「音声自動再生：診断」へ直近状態を残す（本文・鍵なし）。 */
    private fun recordDiagnostic(stage: String) {
        // 診断の失敗で再生・ack を巻き込まない。
        try {
            recordDiagnosticInternal(stage)
        } catch (_: Exception) {
        }
    }

    private fun recordDiagnosticInternal(stage: String) {
        val time = SimpleDateFormat("M/d H:mm:ss", Locale.JAPAN).format(Date())
        val devices = outputDevices()
        val earphones = devices.filter { VoiceAutoplayLogic.isEarphoneDevice(it.type) }
        val earphoneText = if (earphones.isEmpty()) {
            "なし（出力: ${devices.joinToString("・") { deviceTypeName(it.type) }.ifEmpty { "不明" }}）"
        } else {
            "あり（${earphones.joinToString("・") { device ->
                val name = device.productName?.take(40)?.ifBlank { null }
                if (name == null) deviceTypeName(device.type)
                else "${deviceTypeName(device.type)}:$name"
            }}）"
        }
        val greetingText =
            "挨拶:${if (Prefs.isEarphoneStartEnabled(appContext)) "オン" else "オフ"}・" +
                "挨拶対象${if (VoiceAutoplayLogic.hasTargetEarphone(devices, Prefs.earphoneStartDevices(appContext))) "接続" else "未接続"}・" +
                "完了${Prefs.earphoneStartCompletedDate(appContext) ?: "なし"}・" +
                "待ち${Prefs.earphoneStartPendingDate(appContext) ?: "なし"}・" +
                "試行${Prefs.earphoneStartAttemptDate(appContext) ?: "なし"}" +
                "に${Prefs.earphoneStartAttemptCount(appContext)}回・" +
                "ラグ${Prefs.earphoneStartDelaySec(appContext)}秒・" +
                "キュー判断${Prefs.earphoneQueueDecision(appContext) ?: "なし"}"
        val modeText = when (audioManager?.mode) {
            AudioManager.MODE_NORMAL -> "通常"
            AudioManager.MODE_IN_CALL -> "通話中"
            AudioManager.MODE_IN_COMMUNICATION -> "通信中"
            AudioManager.MODE_RINGTONE -> "着信中"
            else -> "不明(${audioManager?.mode})"
        }
        // ドライブOFFにしたら再生中のドライブの話も止め、残りは
        // 次の取得で捨てる（溜めて後から流さない、sub 3679）。
        if (!Prefs.isDriveActive(appContext)) {
            driveCleanupPending = true
            val currentClip = synchronized(playbackLock) { playbackClip }
            if (currentClip != null &&
                VoiceAutoplayLogic.isDriveClip(currentClip)
            ) {
                finishPlayback(
                    PlayResult.INTERRUPTED, "ドライブモードOFF",
                    markPlayedEligible = true
                )
            }
        }
        // sub 5136: 設定画面の再開保存がサービスへ届かなかった
        // 場合でも、Prefs の確認の借りを拾って確認へ回す。
        if (synchronized(audibleLock) { pendingQueueTrigger } ==
            null) {
            Prefs.pendingQueueTriggerDebt(appContext)?.let { name ->
                try {
                    synchronized(audibleLock) {
                        pendingQueueTrigger =
                            VoiceAutoplayLogic.QueuePromptTrigger
                                .valueOf(name)
                    }
                } catch (_: Exception) {
                }
            }
        }
        updateDriveOuting(System.currentTimeMillis())
        syncDriveStateAsync()
        val mode = VoiceAutoplayLogic.voiceMode(
            Prefs.isVoiceAutoplayEnabled(appContext),
            Prefs.isVoiceEarphonesOnly(appContext)
        )
        val decision = currentDecision()
        val text = "音声自動再生 $time $stage\n" +
            "声:${VoiceAutoplayLogic.voiceModeLabel(mode)}・" +
            "判定:${VoiceAutoplayLogic.decisionLabel(decision)}・" +
            "中継設定${if (configProvider() != null) "あり" else "なし"}・" +
            "イヤホン$earphoneText・音声モード$modeText・$greetingText\n" +
            "取得: $lastFetchResult／再生: $lastPlayResult\n" +
            "画面:${if ((appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true) "オン" else "オフ"}・" +
            "スリープ保持:${if (screenOffKeepAliveHeld) "あり" else "なし"}・" +
            "電池最適化:${VoiceAutoplayLogic.batteryOptimizationLabel(try { (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isIgnoringBatteryOptimizations(appContext.packageName) == true } catch (_: Exception) { false })}" +
            (summaryMetrics?.let {
                "\n" + it.format(System.currentTimeMillis())
            } ?: "") +
            (lastUnapprovedPlayDiagnostic?.let {
                "\n承認なし再生: $it"
            } ?: "") +
            (Prefs.voiceLastException(appContext)?.let {
                "\n直近例外: $it"
            } ?: "") +
            (Prefs.lastExitDiagnostic(appContext)?.let {
                "\n前回終了: $it"
            } ?: "") +
            (Prefs.voiceDecisionHistory(appContext)?.let {
                "\n確認遷移:\n$it"
            } ?: "")
        Prefs.setEdgePeekDiagnostic(appContext, Prefs.KEY_VOICE_DIAGNOSTIC, text)
    }

    /** 再生完了したが ack がまだ通っていないID→宛先URL
     *  （次回ポーリングでその宛先へだけ再送、v4.0.5 P2-3）。 */
    private val pendingAckIds =
        LinkedHashMap<String, MutableSet<String>>()

    private fun addPendingAck(config: RelayCredentials.Config, id: String) {
        synchronized(pendingAckIds) {
            pendingAckIds.getOrPut(id) { linkedSetOf() }
                .add(config.url.toExternalForm())
        }
    }

    private fun removePendingAck(
        config: RelayCredentials.Config,
        id: String
    ) {
        synchronized(pendingAckIds) {
            val urls = pendingAckIds[id] ?: return
            urls.remove(config.url.toExternalForm())
            if (urls.isEmpty()) pendingAckIds.remove(id)
        }
    }

    private fun addPendingDelete(
        config: RelayCredentials.Config,
        id: String
    ) {
        synchronized(pendingDeleteIds) {
            pendingDeleteIds.getOrPut(id) { linkedSetOf() }
                .add(config.url.toExternalForm())
        }
    }

    private fun removePendingDelete(
        config: RelayCredentials.Config,
        id: String
    ) {
        synchronized(pendingDeleteIds) {
            val urls = pendingDeleteIds[id] ?: return
            urls.remove(config.url.toExternalForm())
            if (urls.isEmpty()) pendingDeleteIds.remove(id)
        }
    }

    /**
     * 原文の所属が分からない削除（確認の破棄・要約完了の片付け）。
     * delete は未知IDでも成功扱い（中継側で冪等）なので、現在の
     * 宛先と予備の両方へ再送待ちを積み、それぞれの pass で消す。
     */
    private fun addPendingDeleteBothSides(id: String) {
        configProvider()?.let { addPendingDelete(it, id) }
        standbyConfigProvider()?.let { addPendingDelete(it, id) }
    }

    private fun pendingAckDeleteCountFor(
        config: RelayCredentials.Config
    ): Int {
        val url = config.url.toExternalForm()
        val acks = synchronized(pendingAckIds) {
            VoiceAutoplayLogic.pendingIdsForDestination(
                pendingAckIds, url).size
        }
        val deletes = synchronized(pendingDeleteIds) {
            VoiceAutoplayLogic.pendingIdsForDestination(
                pendingDeleteIds, url).size
        }
        return acks + deletes
    }

    private enum class PlayResult { COMPLETED, INTERRUPTED, ERROR, NOT_STARTED }

    // sub 3611: 先頭クリップの取得・再生失敗で後続まで止まらないよう、
    // 「次へ進んでよい」「このクリップだけ飛ばして次を試す」
    // 「条件が外れたので止める」を分ける。
    private enum class PlaySettleResult { DONE, SKIP_CLIP, STOP }

    private data class PlayOutcome(
        val result: PlayResult,
        val reason: String,
        val progressMs: Long,
        // 十分に聞いていたら再生済み扱いにしてよい中断か。
        val markPlayedEligible: Boolean,
        // イヤホンが外れて止めた中断か。進捗によらず再生済みにせず、
        // スピーカーで流し直さず次にイヤホンがつながるまで待たせる。
        val earphoneDisconnected: Boolean = false,
        // 通知の「中止」で止めたか。中止した分は再生済みにして流し直さない。
        val userAborted: Boolean = false,
        // 繋ぎ目の間待ち中に中止が押された等、再生せずにキューを
        // 止めるだけの結果か。このクリップ自体は消費しない。
        val stopQueue: Boolean = false,
        // 音声フォーカス喪失・取得失敗で止まったか (sub 4101)。
        // 要約は失敗扱いにせず、他メディア終了後の再開か
        // 上限到達時の保留復帰へ回す。
        val focusBlocked: Boolean = false,
        // 一時停止上限までフォーカスが戻らなかったか (sub 4101)。
        val focusBlockedLong: Boolean = false
    )

    private val playbackLock = Any()
    private var player: MediaPlayer? = null
    private var playbackLatch: CountDownLatch? = null
    private var playbackResult: PlayResult? = null
    private var playbackReason: String = ""
    private var playbackProgressMs: Long = 0L
    private var playbackMarkPlayedEligible: Boolean = false
    private var playbackEarphoneDisconnected: Boolean = false
    private var playbackUserAborted: Boolean = false
    private var playbackFocusBlocked: Boolean = false
    private var playbackFocusBlockedLong: Boolean = false
    @Volatile private var playbackFocusLostPermanent: Boolean = false
    // 要約がフォーカス喪失で止まり始めた時刻 (sub 4101)。
    // 開始時点でフォーカスが取れない周期が続く場合の上限判定用。
    @Volatile private var summaryFocusBlockedSinceMs: Long = 0L
    @Volatile private var summaryFocusBlockedRequestId: String? = null
    private var playbackClipId: String? = null
    private var playbackClip: VoiceClip? = null
    @Volatile private var playbackPaused: Boolean = false
    // sub 4845: 本人の一時停止で止めているか。フォーカス一時喪失の
    // playbackPaused とは別に持ち、どちらか一方でも止まっていれば
    // 鳴らさない。手動分は上限なし（ポッドキャストが終わるまで）。
    @Volatile private var playbackManualPaused: Boolean = false
    // sub 5550: ナビ音声案内が始まって一時停止しているか。
    // drive_talk 以外は案内終了後に続きから再開する。
    @Volatile private var playbackNavPaused: Boolean = false
    // sub 4845: 開始直前に手動一時停止され、まだ鳴らしていない
    // クリップ。再開時に開始処理をやり直す。
    private var pendingManualStartClip: VoiceClip? = null
    private var pendingManualStartFile: File? = null
    // 手動キャンセル済みか (sub 4031)。自動一時停止
    // （フォーカス一時喪失）とは分離し、キャンセル後は
    // フォーカスが戻っても再開・一時停止しない。
    @Volatile private var playbackCancelled: Boolean = false
    private var focusRequest: AudioFocusRequest? = null
    // sub 5247: 現在のフォーカスが一時停止型（動画・
    // ポッドキャスト推測）か。終了時の返却猶予に使う。
    @Volatile private var focusPauseType: Boolean = false
    // sub 5247 レビューP1: 遅延返却待ちの一時停止型要求。
    // これが残る間は相手が止まっていて再生中判定にならない
    // ため、再判定せず一時停止型を維持する（粘着）。
    private var pendingPauseAbandon: AudioFocusRequest? = null
    private var pendingPauseAbandonRunnable: Runnable? = null

    /** 遅延返却待ちを即返却する（中止・手動一時停止・停止時）。 */
    private fun flushPendingPauseAbandon() {
        val request: AudioFocusRequest?
        val runnable: Runnable?
        synchronized(playbackLock) {
            request = pendingPauseAbandon
            runnable = pendingPauseAbandonRunnable
            pendingPauseAbandon = null
            pendingPauseAbandonRunnable = null
        }
        if (runnable != null) handler.removeCallbacks(runnable)
        if (request != null) {
            try {
                audioManager?.abandonAudioFocusRequest(request)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * sub 5247: 取得するフォーカスの種類。音楽・不明は従来の
     * MAY_DUCK（裏で小さく）、動画・ポッドキャスト推測時は
     * TRANSIENT（相手は一時停止し、返却で再開するのが
     * Android の約束）。設定オフなら常に MAY_DUCK。
     */
    private fun focusGainType(): Int {
        // 粘着: 自分が止めた相手の返却猶予中は一時停止型を維持。
        val sticky = synchronized(playbackLock) {
            pendingPauseAbandon != null
        }
        val pause = sticky ||
            (Prefs.isPauseVideoPodcastEnabled(appContext) &&
            MediaKindDetector.currentKind(appContext) ==
            MediaKindLogic.Kind.PAUSE)
        focusPauseType = pause
        return if (pause) {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        } else {
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        }
    }

    // sub 5556: 案内音声の開始を1秒ポーリング待ちにせず掴む。
    // 再生構成が変わった瞬間に判定し、ドライブ再生中なら即
    // 一時停止 (drive_talk は停止) して頭の被りを無くす。
    private val playbackCallback =
        object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(
                configs: MutableList<AudioPlaybackConfiguration>?
            ) {
                try {
                    if (!navGuidanceActiveNow()) return
                    if (!Prefs.isDriveActive(appContext)) return
                    val clip = synchronized(playbackLock) {
                        playbackClip
                    } ?: return
                    if (VoiceAutoplayLogic.isDriveClip(clip)) {
                        handler.post {
                            finishPlayback(
                                PlayResult.INTERRUPTED,
                                "ナビ案内を優先して停止",
                                markPlayedEligible = true)
                        }
                    } else if (!playbackNavPaused &&
                        !playbackManualPaused) {
                        playbackNavPaused = true
                        handler.post { pausePlayback() }
                        recordDiagnostic(
                            "ナビ案内を優先して一時停止")
                    }
                } catch (e: Exception) {
                    Prefs.recordVoiceException(
                        appContext, "playbackCallback", e)
                }
            }
        }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            try {
                updateTargetConnection()
                updateAudibleState()
                // item16 sub5394: 接続で再生可へ変わる分を
                // ポーリング待ちにせず中継へ知らせる。
                syncPlayableStateAsync()
                // イヤホンが繋がったら15秒ポーリングを待たずに確認する。
                if (hasEarphones()) pollNow()
            } catch (e: Exception) {
                Prefs.recordVoiceException(
                    appContext, "onAudioDevicesAdded", e)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
          try {
            updateTargetConnection()
            updateAudibleState()
            // item16 sub5394: 切断で保留へ変わる分を
            // ポーリング待ちにせず中継へ知らせる。
            syncPlayableStateAsync()
            // 再生中にイヤホンが外れたら止める。スピーカー状態でも、
            // イヤホン経由で鳴っていた音をスピーカーへ勝手に切り替えない。
            // 進捗によらず再生済みにせず、次にイヤホンがつながるまで
            // そのクリップを待たせて最初から流し直す（sub 3384）。
            // 挨拶・件数プロンプトは XM5 が外れた時点で止める（sub 3434）。
            val removedEarphone = removedDevices?.any {
                VoiceAutoplayLogic.isEarphoneDevice(it.type)
            } == true
            val currentClip = synchronized(playbackLock) { playbackClip }
            val targetClip = currentClip != null &&
                (VoiceAutoplayLogic.isGreetingClip(currentClip) ||
                    VoiceAutoplayLogic.isQueuePromptClip(currentClip))
            if (isPlaying() && removedEarphone &&
                (!hasEarphones() || (targetClip && !hasTargetEarphone()))
            ) {
                finishPlayback(
                    PlayResult.INTERRUPTED,
                    "イヤホン切断",
                    markPlayedEligible = true,
                    earphoneDisconnected = true
                )
            }
          } catch (e: Exception) {
            Prefs.recordVoiceException(
                appContext, "onAudioDevicesRemoved", e)
          }
        }
    }

    /**
     * XM5 の無→有遷移だけを拾う（sub 3434）。サービス開始直後の
     * 初回判定は基準値として記録するだけで発火しない。
     */
    private fun updateTargetConnection() {
        val current = hasTargetEarphone()
        val previous = prevTargetConnected
        prevTargetConnected = current
        if (previous == false && current) {
            // v3.9.108 (sub 3518): 挨拶待ちは接続検知の瞬間に記録する。
            // 以前は1.5秒のデバウンス後に記録していたため、その間に
            // イヤホン接続トリガーのキュー確認が先に始まって挨拶と
            // バッティングし、挨拶が潰れることがあった。接続時刻も
            // ここで固定し、ラグは検知時点から数える。
            if (Prefs.isVoiceAutoplayEnabled(appContext) &&
                Prefs.isEarphoneStartEnabled(appContext)
            ) {
                val now = System.currentTimeMillis()
                val date = VoiceAutoplayLogic.serviceDate(now)
                if (Prefs.earphoneStartCompletedDate(appContext) != date) {
                    if (Prefs.earphoneStartPendingDate(appContext) != date) {
                        Prefs.setEarphoneStartPending(appContext, date, now)
                    } else if (Prefs.earphoneStartAttemptDate(appContext) != date ||
                        Prefs.earphoneStartAttemptCount(appContext) == 0
                    ) {
                        // 再接続でもラグを数え直す（つけるまでの時間）。
                        Prefs.refreshEarphoneStartConnectedAt(appContext, now)
                    }
                    // 先行していた確認通知は挨拶完了後に改めて出す。
                    cancelQueuePromptNotification()
                }
            }
            handler.removeCallbacks(targetDebounceRunnable)
            handler.postDelayed(targetDebounceRunnable, TARGET_DEBOUNCE_MS)
        } else if (!current) {
            handler.removeCallbacks(targetDebounceRunnable)
            handler.removeCallbacks(greetingDelayRunnable)
            // デバウンス中に外れた接続は揺れとして扱い、挨拶待ちを
            // 取り消す（次に繋いだ時にラグからやり直す）。生成依頼を
            // 送信済みの場合はその日の挨拶として残す。
            val date = VoiceAutoplayLogic.serviceDate(System.currentTimeMillis())
            if (Prefs.earphoneStartPendingDate(appContext) == date &&
                Prefs.earphoneStartCompletedDate(appContext) != date &&
                Prefs.earphoneStartEventSentDate(appContext) != date
            ) {
                Prefs.clearEarphoneStartPending(appContext)
            }
        }
    }

    private fun confirmTargetConnection() {
        try {
            confirmTargetConnectionInternal()
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                appContext, "confirmTargetConnection", e)
        }
    }

    private fun confirmTargetConnectionInternal() {
        if (!started || !hasTargetEarphone()) return
        if (!Prefs.isVoiceAutoplayEnabled(appContext) ||
            !Prefs.isEarphoneStartEnabled(appContext)
        ) {
            // オフの間に接続しても、その日の1回は消費しない。
            return
        }
        val now = System.currentTimeMillis()
        val date = VoiceAutoplayLogic.serviceDate(now)
        if (Prefs.earphoneStartCompletedDate(appContext) == date) return
        if (Prefs.earphoneStartPendingDate(appContext) != date) {
            Prefs.setEarphoneStartPending(appContext, date, now)
        }
        pollNow()
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            try {
                // 定期ポーリングは drain 取得の間引き対象。状態変化の
                // pollNow()（既定）では間引かない。
                pollNow(forceDrain = false, periodic = true)
            } catch (e: Exception) {
                // sub 4045: 例外で次回予約まで消えないようにする。
                Prefs.recordVoiceException(
                    appContext, "pollRunnable", e)
                lastFetchResult = "例外 ${e.javaClass.simpleName}"
            } finally {
                if (started) {
                    handler.removeCallbacks(this)
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        serviceStartedAtMs = System.currentTimeMillis()
        // 要約中に再起動したら、後回し分は確認へ回す側に倒す
        // (sub 4045)。止まっている間に届いた分は聞こえる状態で
        // 届いたと証明できないため新着枠も止める (sub 5260)。
        if (Prefs.earphoneQueueDecision(appContext) == "summary") {
            summaryReconnectDeferred = true
            summaryFreshReleaseSuppressed = true
        }
        // 開始時点で既にXM5がつながっている場合は基準値として記録する。
        // ただし今日の挨拶が未完了で挨拶待ちも無い場合は、夜間の
        // プロセス終了で接続遷移を取りこぼした可能性があるため、
        // 開始時点を接続検知とみなして挨拶待ちを復旧する (sub 3611)。
        // 完了済み・試行上限の場合は従来どおり発火しない。
        val targetConnectedAtStart = hasTargetEarphone()
        prevTargetConnected = targetConnectedAtStart
        val startNow = System.currentTimeMillis()
        val startDate = VoiceAutoplayLogic.serviceDate(startNow)
        if (VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
                Prefs.isVoiceAutoplayEnabled(appContext),
                Prefs.isEarphoneStartEnabled(appContext),
                Prefs.earphoneStartPendingDate(appContext),
                Prefs.earphoneStartCompletedDate(appContext),
                startDate,
                targetConnectedAtStart,
                Prefs.earphoneStartAttemptDate(appContext),
                Prefs.earphoneStartAttemptCount(appContext),
                Prefs.earphoneStartAttemptAtMs(appContext),
                startNow
            )
        ) {
            Prefs.setEarphoneStartPending(appContext, startDate, startNow)
            cancelQueuePromptNotification()
            recordDiagnostic("開始時点でXM5接続中のため挨拶待ちを復旧")
        }
        // 聞こえる状態は開始時点を基準値にする。ただし保留キューが
        // 残ったまま既に流せる状態（イヤホン接続中／スピーカー再生可）
        // の場合は遷移が起きず選択が出ないため、その時だけ初回に
        // 選択を出す (sub 3480、イヤホン側は sub 3652)。
        // マナー・おやすみ・音量0・通話中は decision が PLAY に
        // ならないため出さず、聞こえる状態への遷移で改めて出す。
        synchronized(audibleLock) {
            val snapshot = audibleSnapshot()
            prevAudible = snapshot
            // 開始時点で既にイヤホン接続中なら、開始時点を接続検知と
            // みなしてキュー流しディレイを掛ける (sub 3657)。
            earphoneConnectedAtMs =
                if (snapshot.hasEarphones) System.currentTimeMillis() else 0L
            val now = System.currentTimeMillis()
            inaudibleSinceMs =
                if (snapshot.decision != VoiceAutoplayLogic.Decision.PLAY) now else 0L
            earphoneAbsentSinceMs = if (!snapshot.hasEarphones) now else 0L
            // sub 4051 P0-2: プロセス開始時は聞こえる期間の
            // 開始を「今」にする。開始前に溜まった分は未承認
            // なら鳴らさず確認へ回る。
            Prefs.setAudiblePeriodStartedAtMs(appContext, now)
            // sub 5260: 開始前の溜まりは全部確認候補（下限なし）。
            Prefs.setBacklogWindowStartMs(appContext, 0L)
            // sub 4051 P0-1: 確認の借りが残っていれば復元し、
            // 開始時トリガーで上書きして消さない。
            val debt = try {
                Prefs.pendingQueueTriggerDebt(appContext)?.let {
                    VoiceAutoplayLogic.QueuePromptTrigger.valueOf(it)
                }
            } catch (_: Exception) {
                null
            }
            pendingQueueTrigger = debt
                ?: VoiceAutoplayLogic.startQueuePromptTrigger(
                    snapshot.decision,
                    snapshot.hasEarphones,
                    Prefs.earphoneQueueHeldIds(appContext).size,
                    Prefs.earphoneQueueDecision(appContext)
                )
        }
        // 確認待ちのまま再起動した場合は、専用通知も出し直す
        // （ライブ通知側は常駐通知の組み立てで出る、sub 3652）。
        // 音声プロンプトの再生可否は従来どおり条件判定に従う。
        if (Prefs.earphoneQueueDecision(appContext) == "pending") {
            Prefs.queuePromptSessionId(appContext)?.let { session ->
                showQueuePromptNotification(
                    session,
                    maxOf(
                        Prefs.earphoneQueueHeldIds(appContext).size,
                        Prefs.earphoneQueuePromptCount(appContext)
                    )
                )
            }
        }
        try {
            appContext.registerReceiver(
                screenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register screen receiver: ${e.javaClass.simpleName}")
        }
        try {
            audioManager?.registerAudioDeviceCallback(deviceCallback, handler)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                audioManager?.registerAudioPlaybackCallback(
                    playbackCallback, handler)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register audio device callback: ${e.javaClass.simpleName}")
        }
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
        refreshScreenOffKeepAlive()
    }

    fun stop() {
        started = false
        releaseHandsFreeSession()
        // sub 5142: 停止時はWakeLockと起床アラームを必ず解放。
        refreshScreenOffKeepAlive()
        stopDriveLocationUpdates()
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(targetDebounceRunnable)
        handler.removeCallbacks(greetingDelayRunnable)
        handler.removeCallbacks(summaryWaitRunnable)
        try {
            audioManager?.unregisterAudioDeviceCallback(deviceCallback)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                audioManager?.unregisterAudioPlaybackCallback(
                    playbackCallback)
            }
        } catch (_: Exception) {
        }
        try {
            appContext.unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        flushPendingPauseAbandon()
        focusPauseType = false
        finishPlayback(PlayResult.INTERRUPTED, "サービス停止")
        cancelPlaybackNotification()
        cancelQueuePromptNotification()
        network.shutdownNow()
        eventNetwork.shutdownNow()
    }

    /**
     * 設定トグル・通知の声切替・中継設定が変わった時に呼ぶ。
     * オフ、またはイヤホンだけへ切り替えてイヤホンが無い場合は
     * 再生も止める（スピーカーで鳴り続けない）。
     */
    fun settingsChanged() {
        // 挨拶対象の選択変更で遷移基準値が古くならないよう、発火
        // させずに現在値へ寄せる (sub 3616 レビュー指摘)。
        prevTargetConnected = hasTargetEarphone()
        // 声3状態の切替（スピーカーオン等）を遷移として拾う。
        updateAudibleState()
        // item16 sub5394: 声オフ等では pollNow を通らないため、
        // 切替直後の再生可否をここでも中継へ知らせる。
        syncPlayableStateAsync()
        if (!Prefs.isEarphoneStartEnabled(appContext)) {
            val currentClip = synchronized(playbackLock) { playbackClip }
            if (currentClip != null &&
                (VoiceAutoplayLogic.isGreetingClip(currentClip) ||
                    VoiceAutoplayLogic.isQueuePromptClip(currentClip))
            ) {
                finishPlayback(PlayResult.INTERRUPTED, "イヤホン挨拶オフ")
            }
            Prefs.clearEarphoneStartPending(appContext)
        }
        val mode = VoiceAutoplayLogic.voiceMode(
            Prefs.isVoiceAutoplayEnabled(appContext),
            Prefs.isVoiceEarphonesOnly(appContext)
        )
        when {
            mode == VoiceAutoplayLogic.VoiceMode.OFF -> {
                finishPlayback(PlayResult.INTERRUPTED, "設定オフ")
                recordDiagnostic("声オフのため停止中")
            }
            mode == VoiceAutoplayLogic.VoiceMode.EARPHONES_ONLY && !hasEarphones() -> {
                finishPlayback(PlayResult.INTERRUPTED, "イヤホンだけに切替")
                recordDiagnostic("イヤホン未検知のため保留中")
            }
            else -> pollNow()
        }
        // sub 5142: 声オフ・イヤホン待ちへ切り替えた時は
        // pollNowを通らないため、ここで保持を解放する。
        refreshScreenOffKeepAlive()
    }

    /**
     * 即時確認（ポーリング周期とは独立）。実行中なら何もしない。
     * forceDrain=true（状態変化による呼び出し）では drain 取得の
     * 間引きをせず、drain 終了後でも必要なら再開する。
     */
    fun pollNow(forceDrain: Boolean = true, periodic: Boolean = false) {
        // sub 4045: 前半（遷移検知・タイムアウト判定等）の例外で
        // ポーリング全体が死なないよう入口で受ける。クラス名は
        // 診断へ残す。
        try {
            pollNowInternal(forceDrain, periodic)
        } catch (e: Exception) {
            Prefs.recordVoiceException(appContext, "pollNow", e)
            lastFetchResult = "例外 ${e.javaClass.simpleName}"
            recordDiagnostic("ポーリング前半で例外")
        }
    }

    private fun pollNowInternal(
        forceDrain: Boolean = true,
        periodic: Boolean = false
    ) {
        if (!started) return
        // sub 5142: Handler周期と起床アラームの二重取得を防ぐ。
        // 捨てる側でも保持とアラームの張り直しは行う。
        if (periodic) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (VoiceAutoplayLogic.shouldSkipPeriodicPoll(
                    lastPeriodicPollElapsedMs, nowElapsed)) {
                refreshScreenOffKeepAlive()
                return
            }
            lastPeriodicPollElapsedMs = nowElapsed
        }
        refreshScreenOffKeepAlive()
        // v4.0.5 P2-2: 声オフ・条件待ち・画面OFFでも予備中の
        // 主復帰 probe を駆動する。probe 自体は5分間隔に制限
        // されているため、読み取りは増えない。
        onPollTick()
        // ドライブのおでかけ状態（終了判定・自動ON・中継同期）は
        // 声オフの間も進める。生成側が古い状態で喋り続けないため。
        updateDriveOuting(System.currentTimeMillis())
        syncDriveStateAsync()
        // 音量・マナー・おやすみ・通話の変化はポーリングで拾う。
        updateAudibleState()
        // item16 sub5394: 再生可否を中継へ知らせる。声オフ・
        // 手動一時停止の早期returnより前に置く（その状態こそ
        // 生成側が知る必要がある）。送信は非同期で、失敗しても
        // 再生・取得は止めない。
        syncPlayableStateAsync()
        // 確認待ちのタイムアウトは取得成否・声オンオフと独立に判定し、
        // ライブ通知のボタン差し替えが無期限に残らないようにする。
        // 確認タイムアウトの queue_answer は現在の宛先へだけ送る
        // （v4.0.5 P2-1。drain 側へ送ると生成側が主へ戻っている
        // 時に届かない）。
        checkQueuePromptTimeout(
            configProvider(),
            VoiceAutoplayLogic.serviceDate(System.currentTimeMillis()),
            System.currentTimeMillis()
        )
        // 要約の15分タイムアウトも取得成否・声オンオフと独立に判定し、
        // 原文を保留へ戻す（sub 3652）。状態取得は再生ループ側で行う。
        checkSummaryTimeoutOnly(System.currentTimeMillis())
        if (!Prefs.isVoiceAutoplayEnabled(appContext)) {
            recordDiagnostic("声オフのため停止中")
            return
        }
        // sub 4845: 手動一時停止中は取得も再生もしない（中継
        // 読み取りも増やさない）。溜まった分は再開時の遷移で
        // 確認へ回る。再生中クリップは handleManualPauseToggle
        // 側で止めており、ここでは触らない。
        if (Prefs.isVoiceManualPaused(appContext)) {
            recordDiagnostic("手動一時停止中")
            return
        }
        val config = configProvider()
        if (config == null) {
            // 中継設定（送り先と読み取り鍵）が無いと無言で止まっていた。
            recordDiagnostic("中継設定が無いため取得できない")
            return
        }
        if (!busy.compareAndSet(false, true)) {
            // 再生・取得の処理中は正常。次回ポーリングで再判定
            // する旨と、処理中 pass の開始時刻・種別・経過を
            // 診断に出す (sub 4045)。
            val busyElapsedSec = if (busySinceMs > 0L) {
                (System.currentTimeMillis() - busySinceMs) / 1000L
            } else {
                -1L
            }
            val busyStart = if (busySinceMs > 0L) {
                SimpleDateFormat("M/d H:mm:ss", Locale.JAPAN)
                    .format(Date(busySinceMs))
            } else {
                "不明"
            }
            recordDiagnostic(
                "再生・取得処理中（次回再判定、開始 $busyStart・" +
                    "${busyKind.ifEmpty { "種別不明" }}・" +
                    "経過${if (busyElapsedSec >= 0) "${busyElapsedSec}秒" else "不明"}）"
            )
            // ラグ明けの起床が busy で消費されても挨拶を遅らせない。
            val date = VoiceAutoplayLogic.serviceDate(System.currentTimeMillis())
            if (Prefs.earphoneStartPendingDate(appContext) == date &&
                Prefs.earphoneStartCompletedDate(appContext) != date
            ) {
                handler.removeCallbacks(greetingDelayRunnable)
                handler.postDelayed(greetingDelayRunnable, 1_000L)
            }
            return
        }
        busySinceMs = System.currentTimeMillis()
        busyKind = "取得・再生pass"
        try {
            network.execute {
                try {
                    // sub3770 / v4.0.5: 予備の残り（古い順）を先に
                    // 捌いてから現在の宛先へ進む。共有状態の所有者は
                    // 現在の宛先の pass だけで、drain pass が止まって
                    // いても主側の確認・要約・挨拶は止めない（P1-3）。
                    // drain 側の通常再生は1周期あたり上限を付け、
                    // 主側のドライブ開始声かけ等を後ろへ回しすぎ
                    // ない（P2-6）。
                    var drainConfig = drainConfigProvider()
                    if (drainConfig == null) {
                        drainConfig = maybeRearmDrain(forceDrain)
                    }
                    val drainUsable = drainConfig != null &&
                        drainConfig.url.toExternalForm() !=
                            config.url.toExternalForm()
                    if (drainUsable &&
                        !shouldThrottleDrain(forceDrain)
                    ) {
                        busyKind = "予備側の取得・再生"
                    }
                    val drainResult = when {
                        !drainUsable -> PassResult.EMPTY
                        shouldThrottleDrain(forceDrain) ->
                            PassResult.CONTINUE
                        else -> processQueue(
                            drainConfig!!, isDrainPass = true)
                    }
                    if (drainUsable && drainResult == PassResult.EMPTY) {
                        onDrainEmpty()
                    }
                    busyKind = "主側の取得・再生"
                    processQueue(config, isDrainPass = false)
                } catch (e: Exception) {
                    Log.w(TAG, "Voice autoplay failed: ${e.javaClass.simpleName}")
                    lastFetchResult = "例外 ${e.javaClass.simpleName}"
                    recordDiagnostic("処理で例外")
                } finally {
                    busy.set(false)
                    busySinceMs = 0L
                    busyKind = ""
                }
            }
        } catch (_: Exception) {
            busy.set(false)
            busySinceMs = 0L
            busyKind = ""
        }
    }

    /**
     * drain 終了後に予備側クリップが処理可能になっていたら drain を
     * 再開する（v4.0.5 P1-3）。保留・承認・イヤホン保留・確認・
     * 要約・挨拶待ち・中止・遷移トリガー・ドライブ中・予備宛て
     * ack/delete の残りがある時だけ再開し、定期ポーリングでは
     * 直近の drain 取得から5分空ける（予備の読み取りを増やさない）。
     */
    private fun maybeRearmDrain(
        forceDrain: Boolean
    ): RelayCredentials.Config? {
        val standby = standbyConfigProvider() ?: return null
        val owner = configProvider() ?: return null
        if (standby.url.toExternalForm() == owner.url.toExternalForm()) {
            return null
        }
        val decision = Prefs.earphoneQueueDecision(appContext)
        val date = VoiceAutoplayLogic.serviceDate(
            System.currentTimeMillis())
        val trigger = synchronized(audibleLock) { pendingQueueTrigger }
        val mayHaveStandbyClips =
            Prefs.earphoneQueueHeldIds(appContext).isNotEmpty() ||
                Prefs.queueApprovedIds(appContext).isNotEmpty() ||
                Prefs.voiceEarphoneHoldClipIds(appContext).isNotEmpty() ||
                decision == "pending" || decision == "summary" ||
                abortPending || trigger != null ||
                Prefs.isDriveActive(appContext) ||
                pendingAckDeleteCountFor(standby) > 0 ||
                (Prefs.earphoneStartPendingDate(appContext) == date &&
                    Prefs.earphoneStartCompletedDate(appContext) != date)
        if (!mayHaveStandbyClips) return null
        if (!forceDrain && lastDrainFetchAtMs > 0L &&
            System.currentTimeMillis() - lastDrainFetchAtMs <
            DRAIN_REARM_INTERVAL_MS
        ) {
            return null
        }
        return requestDrainRearm()
    }

    /**
     * drain 取得の間引き（v4.0.5 P1-3）。前回 drain で処理できる
     * クリップが無かった（保留等だけ／取得失敗）周期は、定期
     * ポーリングでの予備取得を60秒間隔に落とす。確認・要約・
     * 中止・遷移トリガーがある間は間引かない（候補合流・要約
     * パート・保留化を遅らせない）。
     */
    private fun shouldThrottleDrain(forceDrain: Boolean): Boolean {
        if (forceDrain || !lastDrainBlockedOnly) return false
        val decision = Prefs.earphoneQueueDecision(appContext)
        if (decision == "pending" || decision == "summary" ||
            abortPending
        ) {
            return false
        }
        if (synchronized(audibleLock) { pendingQueueTrigger } != null) {
            return false
        }
        return System.currentTimeMillis() - lastDrainFetchAtMs <
            DRAIN_RECHECK_INTERVAL_MS
    }

    /**
     * sub 3434: 1本再生するたびに一覧を取り直し、挨拶＞件数プロンプト＞
     * 通常の順で最優先を選ぶ。再生中クリップは止めない（この関数は
     * 再生終了後にだけ次を選ぶ）。回答待ち・fallback生成待ちで
     * スレッドを塞がず、保留IDと時刻を Prefs に残して15秒ポーリングで
     * 再判定する。回答待ちの間に届いた新着通常クリップは保留対象外
     * なので通常どおり再生できる。
     *
     * 1つの宛先に対する処理（v4.0.5 で所有権を明確化）。
     * - 所有者 pass（isDrainPass=false、現在の宛先）: 共有状態
     *   （保留・承認・イヤホン保留・確認・要約・挨拶イベント）の
     *   開始・回答・再送・状態取得・タイムアウトを全部担う。
     * - drain pass（予備）: 予備側クリップの再生・破棄・ack と、
     *   確認中セッションへの候補合流だけを行う。共有IDの不在掃除・
     *   イベント送信・確認開始・要約リクエスト再送はしない。
     *   挨拶・要約パート・確認プロンプトのクリップが予備側に
     *   ある場合は再生だけ行い、イベントは現在の宛先へ送る。
     */
    private fun processQueue(
        config: RelayCredentials.Config,
        isDrainPass: Boolean = false
    ): PassResult {
        retryPendingAcks(config)
        var iterations = 0
        var normalPlaysThisPass = 0
        var playsThisPass = 0
        // sub 3611: 先頭クリップの取得・再生失敗で後続まで止めない。
        // この回の処理では失敗したクリップを飛ばして次を試し、
        // 失敗が続く場合（回線断など）は3件で打ち切る。
        val failedClipIds = mutableSetOf<String>()
        while (started && Prefs.isVoiceAutoplayEnabled(appContext) && iterations < 60) {
            iterations++
            updateAudibleState()
            // sub 4845: 取得中に一時停止されたら副作用を進めない。
            if (Prefs.isVoiceManualPaused(appContext)) {
                if (isDrainPass) {
                    lastDrainBlockedOnly = playsThisPass == 0
                }
                recordDiagnostic("手動一時停止中")
                return PassResult.BLOCKED
            }
            val now = System.currentTimeMillis()
            val date = VoiceAutoplayLogic.serviceDate(now)
            val decision = currentDecision()
            val greetingRelevant = VoiceAutoplayLogic.isGreetingRelevant(
                Prefs.isEarphoneStartEnabled(appContext),
                Prefs.earphoneStartPendingDate(appContext),
                Prefs.earphoneStartCompletedDate(appContext),
                date,
                hasTargetEarphone()
            )
            val promptPending = Prefs.earphoneQueueDecision(appContext) == "pending"
            // 要約リクエストの再送・状態取得・失敗判定は所有者
            // （現在の宛先）だけが行う（v4.0.5 P1-2）。回答・再送・
            // 状態・完了の宛先を一本化し、drain 中でも要約が
            // 止まらないようにする。聞こえない間でも進める。
            if (!isDrainPass &&
                Prefs.earphoneQueueDecision(appContext) == "summary") {
                retryPendingSummaryRequest(config)
                if (checkSummaryRevert(
                        config, now,
                        audible = decision ==
                            VoiceAutoplayLogic.Decision.PLAY)) continue
            }
            val abortForThisPass = abortPending &&
                !isAbortHandledFor(config)
            // decision は実効判定 (sub 5550)。ドライブ中＋
            // インカム接続の通話中は PLAY になってここを通る。
            if (decision != VoiceAutoplayLogic.Decision.PLAY &&
                !greetingRelevant && !promptPending && !abortForThisPass &&
                !driveCleanupPending
            ) {
                if (isDrainPass) {
                    lastDrainBlockedOnly = playsThisPass == 0
                }
                recordDiagnostic(VoiceAutoplayLogic.decisionLabel(decision))
                return PassResult.BLOCKED
            }
            if (isDrainPass) lastDrainFetchAtMs = now
            val clips = fetchClips(config)
            // 切替判定の票は現在の宛先（主）の取得結果だけ。
            // drain（予備）の成否で主の票を消したり増やしたりしない。
            if (!isDrainPass) {
                onRelayFetchResult(config, lastFetchHttpCode)
            }
            if (clips == null) {
                if (isDrainPass) {
                    lastDrainBlockedOnly = playsThisPass == 0
                    // v4.0.41 確認点①: 予備側一覧が取れない間は
                    // 未再生有無が不明。古い false を残して完了
                    // 判定に使わせず、未再生ありとして倒す。
                    drainHasUnplayedSummaryPart = true
                }
                // v4.0.41 確認点①: パート一覧取得失敗は未再生
                // 有無が不明な観測。status 取得が成功していても
                // done 猶予の起点を消して数え直す（一覧取得失敗
                // を hasUnplayed=false と誤認しない）。
                resetSummaryDoneGraceOnClipsFetchFailure(now)
                recordDiagnostic("取得に失敗")
                return PassResult.CONTINUE
            }
            if (isDrainPass) {
                val playedNow = Prefs.voicePlayedClipIds(appContext).toSet()
                lastDrainPendingNormalIds =
                    VoiceAutoplayLogic.pendingNormalClips(clips, playedNow)
                        .associate { it.id to it.createdAtMs }
                val summaryId =
                    if (Prefs.earphoneQueueDecision(appContext) ==
                        "summary"
                    ) {
                        Prefs.summaryRequestId(appContext)
                    } else {
                        null
                    }
                drainHasUnplayedSummaryPart =
                    VoiceAutoplayLogic.hasUnplayedSummaryPart(
                        clips, playedNow, summaryId)
            }
            val clipIds = clips.mapTo(mutableSetOf()) { it.id }
            var playedIds = Prefs.voicePlayedClipIds(appContext).toSet()
            // sub 5400: 残り件数表示の材料を更新する。
            val pendingNormalCount = VoiceAutoplayLogic
                .pendingNormalClips(clips, playedIds).size
            if (isDrainPass) {
                lastDrainPendingNormalCount = pendingNormalCount
            } else {
                lastOwnerPendingNormalCount = pendingNormalCount
            }
            // v4.0.5 P1-1: 共有ID（保留・承認・イヤホン保留）の
            // 不在掃除は、予備が無い単一宛先の所有者 pass だけ。
            // 予備がある間はどちらの一覧にも反対側のクリップが
            // 載らないため、不在で消すと保留クリップが確認なしに
            // 再生されたり、イヤホン保留が消えてスピーカーで
            // 流れたりする。代わりに再生済みIDとの重なりだけを
            // 両 pass で畳む（単調に減るだけなので安全）。
            val narrowSharedIds = VoiceAutoplayLogic.shouldNarrowSharedIds(
                isDrainPass, standbyConfigProvider() != null)
            if (narrowSharedIds) {
                val remainingHoldIds =
                    Prefs.voiceEarphoneHoldClipIds(appContext)
                        .filterTo(linkedSetOf()) { it in clipIds }
                if (remainingHoldIds !=
                    Prefs.voiceEarphoneHoldClipIds(appContext)
                ) {
                    Prefs.setVoiceEarphoneHoldClipIds(
                        appContext, remainingHoldIds)
                }
                // 回答待ちの保留IDのうち、サーバーから消えたものは片付ける。
                val heldIds = Prefs.earphoneQueueHeldIds(appContext)
                val remainingHeld =
                    heldIds.filterTo(linkedSetOf()) { it in clipIds }
                if (remainingHeld != heldIds &&
                    Prefs.earphoneQueueDecision(appContext) != "pending"
                ) {
                    Prefs.setEarphoneQueueDecision(
                        appContext,
                        Prefs.earphoneQueueDecisionDate(appContext) ?: date,
                        Prefs.earphoneQueueDecision(appContext) ?: "hold",
                        remainingHeld
                    )
                }
                val approvedIds = Prefs.queueApprovedIds(appContext)
                val remainingApproved =
                    approvedIds.filterTo(linkedSetOf()) { it in clipIds }
                if (remainingApproved != approvedIds) {
                    Prefs.setQueueApprovedIds(appContext, remainingApproved)
                }
            } else {
                val earphoneHold = Prefs.voiceEarphoneHoldClipIds(appContext)
                if (earphoneHold.any { it in playedIds }) {
                    Prefs.setVoiceEarphoneHoldClipIds(
                        appContext, earphoneHold - playedIds)
                }
                val approved = Prefs.queueApprovedIds(appContext)
                if (approved.any { it in playedIds }) {
                    Prefs.setQueueApprovedIds(
                        appContext, approved - playedIds)
                }
            }
            // 再生済みだがサーバーに残っている分は ack 再送だけする。
            for (clip in clips) {
                if (clip.id in playedIds) {
                    Prefs.removeVoiceEarphoneHoldClipId(appContext, clip.id)
                    val approved = Prefs.queueApprovedIds(appContext)
                    if (clip.id in approved) {
                        Prefs.setQueueApprovedIds(
                            appContext, approved - clip.id)
                    }
                    if (ack(config, clip.id)) {
                        removePendingAck(config, clip.id)
                    } else {
                        addPendingAck(config, clip.id)
                    }
                }
            }
            // 古い挨拶・完了済みの日の挨拶は鳴らさず片付ける。
            val stale = VoiceAutoplayLogic.staleGreetingClips(
                clips, date, Prefs.earphoneStartCompletedDate(appContext), playedIds
            )
            for (clip in stale) {
                Prefs.addVoicePlayedClipId(appContext, clip.id)
                if (!ack(config, clip.id)) {
                    addPendingAck(config, clip.id)
                }
            }
            if (stale.isNotEmpty()) {
                playedIds = Prefs.voicePlayedClipIds(appContext).toSet()
            }
            // 進行中リクエストに属さない要約・繋ぎ声は鳴らさず片付ける
            // （タイムアウト後に届いた分・前の要約の残り、sub 3652）。
            val activeSummaryId =
                if (Prefs.earphoneQueueDecision(appContext) == "summary") {
                    Prefs.summaryRequestId(appContext)
                } else {
                    null
                }
            // sub 3663: 進行中セッションに属さない要約を無音でackしない。
            // タイムアウト後に届いた正規パートは採用して再生し、
            // 24時間超の古い分だけ診断を残して片付ける。
            // v4.0.5: 遅着要約パートの採用は、クリップが載っている
            // 側の pass で行う（不在ではなく実在に基づく状態変更
            // なので drain pass でも安全）。要約リクエストの再送・
            // 状態取得・完了判定は所有者 pass だけ。
            val orphanSummary = clips.filter { clip ->
                VoiceAutoplayLogic.isSummaryRelatedClip(clip) &&
                    clip.id !in playedIds &&
                    !VoiceAutoplayLogic.isSummaryClipForRequest(
                        clip, activeSummaryId)
            }
            var adoptedSummary = false
            var promptedGateSummary = false
            val tombstoneIds =
                Prefs.summaryTombstoneIds(appContext).toSet()
            val provisionalTombstoneIds = Prefs
                .summaryProvisionalTombstoneIds(appContext).toSet()
            for (clip in orphanSummary) {
                when (VoiceAutoplayLogic.orphanSummaryAction(
                    clip, activeSummaryId, now, tombstoneIds,
                    provisionalTombstoneIds)) {
                    VoiceAutoplayLogic.OrphanSummaryAction.ADOPT -> {
                        val requestId = clip.summaryRequestId ?: continue
                        synchronized(promptLock) {
                            if (!Prefs
                                    .isReconnectSummaryAutoPlayEnabled(
                                        appContext)) {
                                // sub 5394 設定OFF: 遅着パート経由でも
                                // 自動採用しない。POST/GET応答を
                                // 取りこぼしていても、パートの実在で
                                // 確認へ回して放置しない。保留と
                                // 答えた分（記録済み＋hold）は
                                // 聞き直さず、確認待ち中は合流させる。
                                val verdict = VoiceAutoplayLogic
                                    .gateSummaryAdoption(
                                        requestId,
                                        Prefs.earphoneQueueDecision(
                                            appContext),
                                        null,
                                        Prefs.summaryTombstoneIds(
                                            appContext).toSet(),
                                        autoPlayEnabled = false,
                                        alreadyDeferred = Prefs
                                            .pendingGateSummaryRequestId(
                                                appContext) ==
                                            requestId,
                                        provisionalPartPresent =
                                            requestId in
                                                provisionalTombstoneIds &&
                                                clip.summaryPart == 1)
                                when (verdict) {
                                    VoiceAutoplayLogic
                                        .GateSummaryAdoption
                                        .PROMPT_FOR_CHOICE -> {
                                        Prefs
                                            .setPendingGateSummaryRequestId(
                                                appContext, requestId)
                                        startQueuePromptSessionLocked(
                                            VoiceAutoplayLogic
                                                .QueuePromptTrigger
                                                .AUDIBLE_RESTORED,
                                            Prefs
                                                .earphoneQueueHeldIds(
                                                    appContext)
                                                .toList(),
                                            now, date)
                                        promptedGateSummary = true
                                    }
                                    VoiceAutoplayLogic
                                        .GateSummaryAdoption
                                        .BLOCKED_PENDING_PROMPT -> {
                                        if (Prefs
                                                .pendingGateSummaryRequestId(
                                                    appContext) ==
                                            null) {
                                            Prefs
                                                .setPendingGateSummaryRequestId(
                                                    appContext,
                                                    requestId)
                                            Prefs.queuePromptSessionId(
                                                appContext)
                                                ?.let { session ->
                                                    showQueuePromptNotificationLocked(
                                                        session,
                                                        Prefs
                                                            .earphoneQueuePromptCount(
                                                                appContext))
                                                }
                                            promptedGateSummary = true
                                        }
                                    }
                                    else -> Unit
                                }
                            } else if (
                                // 保留へ戻った要約と、trailing 疑いで
                                // 弾いたがパートが届いた本物の要約
                                // (sub 5452) だけ採用する。確認待ち・
                                // 再生承認済み・中止/完了済み（墓標）は
                                // 復活させない (sub 3663 レビュー指摘)。
                                VoiceAutoplayLogic
                                    .shouldAdoptOrphanSummaryPart(
                                        Prefs.earphoneQueueDecision(
                                            appContext),
                                        Prefs.earphoneQueueHeldIds(
                                            appContext)
                                            .isNotEmpty(),
                                        isTrailingSuspect = requestId in
                                            Prefs
                                                .gateSummaryTrailingSuspectIds(
                                                    appContext),
                                        tombstoned = requestId in
                                            Prefs
                                                .summaryTombstoneIds(
                                                    appContext),
                                        isProvisionalTombstone =
                                            requestId in
                                                provisionalTombstoneIds &&
                                                clip.summaryPart == 1)
                            ) {
                                // 仮墓標の救済は一度だけ。採用時に
                                // 墓標ごと外し、再生開始ガード
                                // (shouldStartClip) を通す。次に
                                // 完了・中止すれば通常の墓標に戻る。
                                Prefs.removeSummaryTombstone(
                                    appContext, requestId)
                                Prefs.setSummaryRequest(
                                    appContext, requestId,
                                    Prefs.queuePromptSessionId(appContext),
                                    now)
                                // 既に中継にあるリクエストなので再送しない。
                                Prefs.setSummaryPendingSend(
                                    appContext, requestId, false)
                                if (Prefs
                                        .pendingGateSummaryRequestId(
                                            appContext) ==
                                    requestId) {
                                    Prefs
                                        .setPendingGateSummaryRequestId(
                                            appContext, null)
                                }
                                Prefs.setEarphoneQueueDecision(
                                    appContext, date, "summary",
                                    Prefs.earphoneQueueHeldIds(appContext),
                                    lastAnswerAtMs = now)
                                // 新しい要約が始まるので前回の
                                // 放出ゲートは消す (sub 4031)。
                                Prefs.clearSummaryReleaseGate(appContext)
                                adoptedSummary = true
                            }
                        }
                        if (adoptedSummary) {
                            lastPlayResult =
                                "遅れて届いた要約パート${clip.summaryPart}" +
                                "/${clip.summaryTotal}を採用"
                            recordDiagnostic("遅着要約を採用して再生へ")
                        } else if (promptedGateSummary) {
                            lastPlayResult = "復帰要約は確認待ち"
                            recordDiagnostic(
                                "遅着要約パートを自動採用せず" +
                                    "キュー確認へ回した")
                            promptedGateSummary = false
                        }
                    }
                    VoiceAutoplayLogic.OrphanSummaryAction.CLEANUP -> {
                        lastPlayResult =
                            "古い未再生要約パート${clip.summaryPart}" +
                            "/${clip.summaryTotal}を片付け"
                        recordDiagnostic("24時間超の未再生要約を片付け")
                        Prefs.addVoicePlayedClipId(appContext, clip.id)
                        if (!ack(config, clip.id)) {
                            addPendingAck(config, clip.id)
                        }
                    }
                    VoiceAutoplayLogic.OrphanSummaryAction.KEEP -> Unit
                }
            }
            if (orphanSummary.isNotEmpty()) {
                playedIds = Prefs.voicePlayedClipIds(appContext).toSet()
            }
            // ドライブ用クリップの期限切れ・OFF・別のおでかけ分は
            // 再生せず捨てる。確認・要約の対象には入れない (sub 3679)。
            val driveDiscards = clips.filter { clip ->
                VoiceAutoplayLogic.isDriveClip(clip) &&
                    clip.id !in playedIds &&
                    driveGate(clip, now).name.startsWith("DISCARD")
            }
            for (clip in driveDiscards) {
                Prefs.addVoicePlayedClipId(appContext, clip.id)
                Prefs.removeVoiceEarphoneHoldClipId(appContext, clip.id)
                if (!ack(config, clip.id)) {
                    addPendingAck(config, clip.id)
                }
            }
            if (driveDiscards.isNotEmpty()) {
                playedIds = Prefs.voicePlayedClipIds(appContext).toSet()
                lastPlayResult =
                    "ドライブの古い話${driveDiscards.size}件を捨てた"
                recordDiagnostic("ドライブ期限切れ等を破棄")
            }
            // ドライブ破棄の強制取得フラグは所有者 pass でだけ落とす。
            // drain pass が先に消費すると主側の破棄が条件待ちで
            // 遅れるため。
            if (!isDrainPass) {
                driveCleanupPending = false
                checkQueuePromptTimeout(config, date, now)
            }

            // sub 5549→5550: decision は実効判定なので、ここへ
            // 来る HOLD_CALL は例外条件 (ドライブ中＋インカム
            // 接続) を満たさない通話中だけ。全種別保留し、
            // 挨拶・要約・通常へ進ませない。期限切れドライブ分は
            // 上の driveDiscards で既に捨てている。
            if (decision == VoiceAutoplayLogic.Decision.HOLD_CALL) {
                val driveNext = DriveModeLogic.selectNextDriveClip(
                    clips, playedIds, failedClipIds,
                    clips.filter { clip ->
                        VoiceAutoplayLogic.isDriveClip(clip) &&
                            driveGate(clip, System.currentTimeMillis()) ==
                            DriveModeLogic.Gate.ALLOW
                    }.map { it.id }.toSet()
                )
                if (driveNext == null || !canPlayClipNow(driveNext)) {
                    recordDiagnostic(
                        if (driveNext == null) {
                            "通話中のため保留中"
                        } else {
                            "通話中のため保留中"
                        })
                    if (isDrainPass) {
                        lastDrainBlockedOnly = playsThisPass == 0
                    }
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
                when (playAndSettle(config, driveNext)) {
                    PlaySettleResult.DONE -> playsThisPass++
                    PlaySettleResult.SKIP_CLIP -> {
                        failedClipIds.add(driveNext.id)
                        if (failedClipIds.size >= 3) {
                            if (isDrainPass) {
                                lastDrainBlockedOnly = playsThisPass == 0
                            }
                            return PassResult.CONTINUE
                        }
                    }
                    PlaySettleResult.STOP -> {
                        if (isDrainPass) {
                            lastDrainBlockedOnly = playsThisPass == 0
                        }
                        return if (isDrainPass) {
                            PassResult.CONTINUE
                        } else {
                            PassResult.BLOCKED
                        }
                    }
                }
                continue
            }

            val greetingEnabled = Prefs.isEarphoneStartEnabled(appContext)
            val completedDate = Prefs.earphoneStartCompletedDate(appContext)
            var pendingDate = Prefs.earphoneStartPendingDate(appContext)
            // 接続遷移を取りこぼしていた場合の復旧 (sub 3611)。
            // XM5接続中・朝の時間帯・今日未完了・待ちなし・試行許可なら
            // 現在時刻を接続検知として挨拶待ちを立てる。これでラグ・
            // connectedイベント・生成待ち・条件待ち制限の起点がそろい、
            // 古い接続時刻のまま通話中で即時見送りになることもない。
            // 挨拶待ちの復旧（状態の作成）は所有者 pass だけ。
            if (!isDrainPass &&
                VoiceAutoplayLogic.shouldRecoverGreetingOnStart(
                    Prefs.isVoiceAutoplayEnabled(appContext),
                    greetingEnabled,
                    pendingDate,
                    completedDate,
                    date,
                    hasTargetEarphone(),
                    Prefs.earphoneStartAttemptDate(appContext),
                    Prefs.earphoneStartAttemptCount(appContext),
                    Prefs.earphoneStartAttemptAtMs(appContext),
                    now
                )
            ) {
                Prefs.setEarphoneStartPending(appContext, date, now)
                pendingDate = date
                cancelQueuePromptNotification()
                recordDiagnostic("XM5接続中だが挨拶待ちが無いため復旧")
            }
            // greeting_played の送達保証（v3.9.93）。送信失敗やVM側の
            // イベント失効で完了が伝わらないままにならないよう、
            // 送れるまでポーリングのたびに再送する（dedupeで冪等）。
            // greeting_played の再送は現在の宛先へだけ（P2-1）。
            // drain 側へ送ると送信済み記録が付き、生成側が主へ
            // 戻っている時に主へ届かない。
            if (!isDrainPass && completedDate == date &&
                Prefs.earphoneStartPlayedEventSentDate(appContext) != date
            ) {
                if (sendEarphoneEvent(
                        config, "greeting_played", date,
                        Prefs.earphoneStartConnectedAtMs(appContext),
                        greetingState = "played"
                    )
                ) {
                    Prefs.setEarphoneStartPlayedEventSentDate(appContext, date)
                }
            }
            val greeting = VoiceAutoplayLogic.greetingClipForDate(clips, date, playedIds)
            // 挨拶クリップが予備側にあっても再生は drain pass で行い、
            // greeting_played イベントは現在の宛先へ送る（P2-1）。
            val eventConfig = configProvider() ?: config

            if (greeting != null && !greetingEnabled) {
                // 挨拶オフの間は鳴らさず片付け、通常キューを塞がない。
                Prefs.addVoicePlayedClipId(appContext, greeting.id)
                if (!ack(config, greeting.id)) {
                    addPendingAck(config, greeting.id)
                }
                continue
            }
            // sub 4020: 要約モード中は挨拶も後回しにする（パートの
            // 隙に割り込ませない）。挨拶待ち・クリップは残るので、
            // 要約完了後に通常の直列化で再生される。
            // レビュー P2-4: イテレーション冒頭のスナップ
            // ショットだと要約開始と競合して挨拶が1回割り込む
            // 窓がある。使う直前に毎回読み直す。
            fun summaryActiveNow(): Boolean = VoiceAutoplayLogic
                .shouldDeferNonSummaryForSummary(
                    Prefs.earphoneQueueDecision(appContext))
            if (greeting != null && completedDate != date &&
                !summaryActiveNow()) {
                // v3.9.108 (sub 3518): 接続検知→ラグ→挨拶の直列化。
                // ラグの間は挨拶もキュー確認も通常再生も始めず、
                // ラグ明けに挨拶を最後まで流してから確認へ進む。
                val delayRemainingMs = VoiceAutoplayLogic.greetingDelayRemainingMs(
                    Prefs.earphoneStartConnectedAtMs(appContext), now,
                    Prefs.earphoneStartDelaySec(appContext)
                )
                if (delayRemainingMs > 0L && hasTargetEarphone()) {
                    handler.removeCallbacks(greetingDelayRunnable)
                    handler.postDelayed(greetingDelayRunnable, delayRemainingMs)
                    recordDiagnostic(
                        "イヤホン挨拶は接続後のラグ待ち（あと" +
                            "${(delayRemainingMs + 999L) / 1000L}秒）"
                    )
                    // drain pass は通常再生もせずに譲る。所有者 pass は
                    // 自分で同じラグ判定をして止まる（P2-1: drain の
                    // 生成待ち・ラグ待ちで主側挨拶を遅らせない）。
                    if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
                if (canPlayTargetClip()) {
                    // 試行ゲート（v3.9.93）: 早期中断でも繰り返さない。
                    when (VoiceAutoplayLogic.greetingAttemptDecision(
                        Prefs.earphoneStartAttemptDate(appContext),
                        Prefs.earphoneStartAttemptCount(appContext),
                        Prefs.earphoneStartAttemptAtMs(appContext),
                        date, now
                    )) {
                        VoiceAutoplayLogic.GreetingAttemptDecision.EXHAUSTED -> {
                            Prefs.addVoicePlayedClipId(appContext, greeting.id)
                            if (!ack(config, greeting.id)) {
                                addPendingAck(config, greeting.id)
                            }
                            Prefs.completeEarphoneStart(appContext, date)
                            if (sendEarphoneEvent(
                                    eventConfig, "greeting_played", date,
                                    Prefs.earphoneStartConnectedAtMs(appContext),
                                    greetingState = "skipped"
                                )
                            ) {
                                Prefs.setEarphoneStartPlayedEventSentDate(
                                    appContext, date)
                            }
                            recordDiagnostic("イヤホン挨拶は試行上限で見送り")
                            continue
                        }
                        VoiceAutoplayLogic.GreetingAttemptDecision.COOLDOWN -> {
                            // 再試行まで挨拶だけ待たせ、通常キューは塞がない。
                            recordDiagnostic("イヤホン挨拶の再試行待ち")
                        }
                        VoiceAutoplayLogic.GreetingAttemptDecision.ALLOW -> {
                            // 再生直前にも要約開始と競合していない
                            // か読み直す (P2-4)。割り込んでいたら
                            // 試行として数えず次回へ回す。
                            if (summaryActiveNow()) {
                                continue
                            }
                            Prefs.recordEarphoneStartAttempt(
                                appContext, date, now)
                            val played = playAndSettle(config, greeting) ==
                                PlaySettleResult.DONE
                            if (played) {
                                playsThisPass++
                                Prefs.completeEarphoneStart(appContext, date)
                                if (sendEarphoneEvent(
                                        eventConfig, "greeting_played", date,
                                        Prefs.earphoneStartConnectedAtMs(
                                            appContext),
                                        greetingState = "played"
                                    )
                                ) {
                                    Prefs.setEarphoneStartPlayedEventSentDate(
                                        appContext, date)
                                }
                                recordDiagnostic("イヤホン挨拶を再生完了")
                                continue
                            }
                            // 早期中断: 試行として記録済み。次回ポーリングは
                            // クールダウンで弾かれ、繰り返し再生にならない。
                            if (isDrainPass) {
                                lastDrainBlockedOnly = playsThisPass == 0
                            }
                            return if (isDrainPass) {
                                PassResult.CONTINUE
                            } else {
                                PassResult.BLOCKED
                            }
                        }
                    }
                } else if (hasTargetEarphone()) {
                    // XM5接続中だが通話中・音量0。優先を守って通常も待たせ、
                    // 制限時間を過ぎたらその日は見送る。
                    val connectedAt = Prefs.earphoneStartConnectedAtMs(appContext)
                    val limit = if (musicVolumeZero()) {
                        GREETING_VOLUME_HOLD_MS
                    } else {
                        GREETING_CALL_HOLD_MS
                    }
                    if (connectedAt > 0L && now - connectedAt > limit) {
                        Prefs.addVoicePlayedClipId(appContext, greeting.id)
                        if (!ack(config, greeting.id)) {
                            addPendingAck(config, greeting.id)
                        }
                        Prefs.completeEarphoneStart(appContext, date)
                        if (sendEarphoneEvent(
                                eventConfig, "greeting_played", date, connectedAt,
                                greetingState = "skipped"
                            )
                        ) {
                            Prefs.setEarphoneStartPlayedEventSentDate(
                                appContext, date)
                        }
                        recordDiagnostic("イヤホン挨拶は条件が戻らず見送り")
                        continue
                    }
                    recordDiagnostic("イヤホン挨拶を条件待ちで保留中")
                    if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
                // XM5が外れている間は通常再生を塞がない。
            }
            if (greeting == null && greetingEnabled && pendingDate == date &&
                completedDate != date && !summaryActiveNow()
            ) {
                // sub 4020: 要約モード中は挨拶の生成依頼も送らない
                // （声生成スロットを要約に譲り、挨拶の生成待ちで
                // 要約再生を塞がない）。要約後に改めて送る。
                val connectedAt = Prefs.earphoneStartConnectedAtMs(appContext)
                // connected（生成依頼）は現在の宛先へだけ送る（P2-1）。
                // デバウンス確定前に生成依頼を送らない。揺れで外れたら
                // 挨拶待ちを取り消して次回ラグからやり直せるようにする。
                if (!isDrainPass && !summaryActiveNow() &&
                    Prefs.earphoneStartEventSentDate(appContext) != date &&
                    now - connectedAt >=
                    VoiceAutoplayLogic.GREETING_DEBOUNCE_MS
                ) {
                    if (sendEarphoneEvent(config, "connected", date, connectedAt)) {
                        Prefs.setEarphoneStartEventSentDate(appContext, date)
                    }
                }
                if (isDrainPass && greetingSequenceBlockingNow(now)) {
                    // 挨拶シーケンス中は予備側の通常再生も始めない。
                    // ただし主側 pass は止めない（挨拶クリップが主側に
                    // あればそちらで再生される）。
                    lastDrainBlockedOnly = playsThisPass == 0
                    return PassResult.CONTINUE
                }
                if (hasTargetEarphone() &&
                    VoiceAutoplayLogic.shouldHoldNormalForGreeting(
                        pendingDate, date, completedDate,
                        greetingPresent = false,
                        connectedAtMs = connectedAt, nowMs = now,
                        // ラグ分だけ生成待ちの上限も後ろへずらす (sub 3518)。
                        holdMs = 180_000L +
                            Prefs.earphoneStartDelaySec(appContext) * 1000L,
                        suppressDate = Prefs
                            .summarySuppressGreetingPromptDate(appContext)
                    )
                ) {
                    val delayRemainingMs =
                        VoiceAutoplayLogic.greetingDelayRemainingMs(
                            connectedAt, now,
                            Prefs.earphoneStartDelaySec(appContext)
                        )
                    if (delayRemainingMs > 0L) {
                        handler.removeCallbacks(greetingDelayRunnable)
                        handler.postDelayed(
                            greetingDelayRunnable, delayRemainingMs)
                        recordDiagnostic(
                            "イヤホン挨拶は接続後のラグ待ち（あと" +
                                "${(delayRemainingMs + 999L) / 1000L}秒）"
                        )
                    } else {
                        recordDiagnostic("イヤホン挨拶の生成待ち")
                    }
                    if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
            }

            // 中止の後始末（v3.9.94、v4.0.5 P1-4 で両側化）。
            // 中止したクリップは再生済み済みで一覧から消えているため、
            // 残りの未再生を全部保留へ回し、次に聞こえる状態へ
            // 遷移した時に改めて聞く。現在の宛先と予備の両側で
            // 行い、片側だけ保留して反対側が次ポーリングで再生
            // されるのを防ぐ。共有状態の畳み込み（承認クリア・
            // 要約取りやめ等）は最初に処理した側で1回だけ行う。
            if (abortPending && !isAbortHandledFor(config)) {
                val firstHandler = synchronized(abortLock) {
                    abortHandledDestinations.isEmpty()
                }
                // sub 4045: 要約中の中止では、保留残の確認を
                // 終了後に再発火させる。
                val summaryAbort =
                    Prefs.earphoneQueueDecision(appContext) ==
                        "summary" ||
                        (!firstHandler && synchronized(audibleLock) {
                            pendingQueueTrigger
                        } != null)
                val pendingNormal =
                    VoiceAutoplayLogic.pendingNormalClips(clips, playedIds)
                val held = VoiceAutoplayLogic.abortHeldIds(
                    pendingNormal.map { it.id }, null) +
                    Prefs.earphoneQueueHeldIds(appContext)
                if (firstHandler) {
                    Prefs.clearQueueApprovedIds(appContext)
                    // ドライブの話を中止したら10分静かにする (sub 3679)。
                    if (Prefs.isDriveActive(appContext)) {
                        Prefs.setDriveQuietUntilMs(
                            appContext, now + 10 * 60_000L)
                    }
                    // 要約の途中で中止したら要約も取りやめ、原文は保留へ戻す。
                    // 墓標で遅着パートの再生・採用を止める。生成側への
                    // キャンセル伝播は中継に取消口が無いため未実装で、
                    // 届いたパートを墓標で片付けるのが現行の伝播範囲
                    // (sub 4031、設計は実装記録)。
                    Prefs.setSummaryTombstone(
                        appContext, Prefs.summaryRequestId(appContext))
                    Prefs.clearSummaryRequest(appContext)
                    // 中止時は残り全部が保留へ回るので放出ゲートは不要。
                    Prefs.clearSummaryReleaseGate(appContext)
                }
                Prefs.setEarphoneQueueDecision(
                    appContext, date, "hold", held.toSet(),
                    // 要約中止の再確認は同じセット抑制で食わせない。
                    lastAnswerAtMs = if (summaryAbort) {
                        now - VoiceAutoplayLogic
                            .QUEUE_PROMPT_SAME_SET_COOLDOWN_MS
                    } else {
                        now
                    }
                )
                if (summaryAbort &&
                    (held.isNotEmpty() ||
                        Prefs.pendingGateSummaryRequestId(
                            appContext) != null) &&
                    currentDecision() ==
                    VoiceAutoplayLogic.Decision.PLAY
                ) {
                    synchronized(audibleLock) {
                        pendingQueueTrigger = VoiceAutoplayLogic
                            .QueuePromptTrigger.AUDIBLE_RESTORED
                    }
                    summaryReconnectDeferred = false
                    summaryFreshReleaseSuppressed = false
                    // sub 5260: 中止の残り全部を1回の確認へ。
                    Prefs.setBacklogWindowStartMs(appContext, 0L)
                }
                cancelQueuePromptNotification()
                cancelPlaybackNotification()
                summaryFocusBlockedSinceMs = 0L
                summaryFocusBlockedRequestId = null
                markAbortHandled(config)
                recordDiagnostic("再生を中止して残り${held.size}件を保留")
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return PassResult.BLOCKED
            }

            // sub 3657: イヤホン接続直後はキューを流し始めない。
            // 挨拶がある時は挨拶ラグ・直列化が先に効き、挨拶が無い
            // 接続でも確認セッション開始・確認プロンプト・要約・
            // 通常再生の前に同じラグだけ待つ。トリガーは保持したまま
            // ラグ明けにポーリングを待たず再判定する。
            val queueDelayRemainingMs =
                VoiceAutoplayLogic.earphoneQueueDelayRemainingMs(
                    earphoneRouteAvailable(), earphoneConnectedAtMs, now,
                    Prefs.earphoneStartDelaySec(appContext)
                )
            if (queueDelayRemainingMs > 0L) {
                handler.removeCallbacks(greetingDelayRunnable)
                handler.postDelayed(
                    greetingDelayRunnable, queueDelayRemainingMs)
                recordDiagnostic(
                    "イヤホン接続後のキュー流しディレイ待ち（あと" +
                        "${(queueDelayRemainingMs + 999L) / 1000L}秒）"
                )
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }

            if (!isDrainPass) {
                lastOwnerPendingNormalCreatedAtMs =
                    VoiceAutoplayLogic.pendingNormalClips(clips, playedIds)
                        .associate { it.id to it.createdAtMs }
            }
            // v4.0.5: 確認中セッションへ予備側の溜まった分も合流
            // させる（候補の実在に基づく合流なので drain pass でも
            // 安全）。確認の開始・回答・イベントは所有者だけ。
            // 放出ゲート中はここで合流させない (sub 4031)。
            // 畳み込み・予算判定を通してから確認回し分だけ合流する。
            // sub 4045: 所有者 pass でも確認中に届いた新着を合流
            // させる。従来は所有者側の新着が保留集合に入らず、
            // 確認を待たずそのまま流れていた。
            if (Prefs.earphoneQueueDecision(appContext) == "pending" &&
                Prefs.summaryReleaseGate(appContext)
                    ?.isActive(now) != true
            ) {
                val mergeIds = VoiceAutoplayLogic.pendingPromptMergeIds(
                    clips, playedIds,
                    Prefs.earphoneQueueHeldIds(appContext),
                    Prefs.queueApprovedIds(appContext),
                    extraIds = if (isDrainPass) {
                        emptyList()
                    } else if (now - lastDrainFetchAtMs <=
                        10 * 60_000L
                    ) {
                        lastDrainPendingNormalIds.keys
                    } else {
                        emptyList()
                    },
                    promptStartedAtMs =
                        Prefs.earphoneQueuePromptStartedAtMs(appContext),
                    extraCreatedAtMs = lastDrainPendingNormalIds)
                if (mergeIds.isNotEmpty()) {
                    mergeIntoPendingQueuePrompt(mergeIds, now)
                }
            }
            // 確認候補は主側と予備側（直近 drain 一覧）の合算。
            // 古すぎる drain 一覧のIDは使わない（消えたクリップを
            // 確認件数に入れない）。
            val drainCandidateIds = if (isDrainPass ||
                now - lastDrainFetchAtMs > 10 * 60_000L
            ) {
                emptyList()
            } else {
                lastDrainPendingNormalIds.keys.filter {
                    it !in playedIds
                }
            }

            // sub 4106: 既に確認待ちなら、確認開始後の新着を
            // 候補合流で保留へ入れない。開始時刻不明なら全部入れる。
            fun pendingScopeIds(
                candidateIds: List<String>,
                clipsForTimes: List<VoiceClip>
            ): List<String> {
                val promptStartedAtMs =
                    Prefs.earphoneQueuePromptStartedAtMs(appContext)
                if (promptStartedAtMs <= 0L) return candidateIds
                val createdAtById = clipsForTimes.associate {
                    it.id to it.createdAtMs
                } + lastDrainPendingNormalIds
                return candidateIds.filter { id ->
                    createdAtById[id]?.let {
                        it <= promptStartedAtMs
                    } == true
                }
            }

            // sub 5394: 記録済みの復帰要約（設定OFFで確認待ち・
            // 別の要約の進行中に記録した分、再起動をまたいだ分）を
            // 放置しない。設定をONへ戻していたらここで採用し、
            // OFFで保留以外なら確認を出し直す。保留と答えた分は
            // 下の遷移トリガーで改めて聞く。放出ゲート中・挨拶
            // シーケンス中は既存の直列化を先に通す。
            if (!isDrainPass &&
                decision == VoiceAutoplayLogic.Decision.PLAY &&
                Prefs.pendingGateSummaryRequestId(appContext) !=
                null &&
                Prefs.earphoneQueueDecision(appContext) !in
                setOf("pending", "summary") &&
                (Prefs.summaryReleaseGate(appContext)
                    ?.isActive(now) != true ||
                    Prefs.summaryReleaseGate(appContext)
                        ?.joinHeld == true) &&
                !greetingSequenceBlockingNow(now)
            ) {
                val gateRequestId =
                    Prefs.pendingGateSummaryRequestId(appContext)
                if (Prefs.isReconnectSummaryAutoPlayEnabled(
                        appContext)) {
                    if (adoptGateSummaryIfNeeded(
                            gateRequestId, now)) {
                        continue
                    }
                } else if (Prefs.earphoneQueueDecision(
                        appContext) != "hold") {
                    startQueuePromptSession(
                        VoiceAutoplayLogic.QueuePromptTrigger
                            .AUDIBLE_RESTORED,
                        Prefs.earphoneQueueHeldIds(appContext)
                            .toList(),
                        now, date)
                    recordDiagnostic(
                        "記録済みの復帰要約をキュー確認へ回した")
                    continue
                }
            }

            // 挨拶完了後の件数確認を1日1回だけ始める。
            // 要約待ちの間は確認を重ねない（原文は要約対象として保留中。
            // 新着通常クリップは要約完了まで後回し、sub 4020）。
            // sub 4045: 要約中は挨拶後確認も遷移トリガーも捨てず、
            // 要約終了後へ繰り越す。トリガーが立っている間は
            // トリガー側の判定（同じセット抑制含む）を先に通し、
            // 挨拶後確認でトリガーを食わない。
            if (!isDrainPass &&
                synchronized(audibleLock) { pendingQueueTrigger } ==
                null &&
                // 放出ゲート中はゲート判定を先に通す (sub 4031)。
                Prefs.summaryReleaseGate(appContext)
                    ?.isActive(now) != true &&
                VoiceAutoplayLogic.shouldStartGreetingQueuePrompt(
                    greetingEnabled, completedDate,
                    Prefs.earphoneQueuePromptDate(appContext),
                    Prefs.summarySuppressGreetingPromptDate(appContext),
                    date,
                    Prefs.earphoneQueueDecision(appContext))
            ) {
                val approved = Prefs.queueApprovedIds(appContext)
                // sub 5260: 挨拶中に届いた新着は確認対象に入れず
                // 挨拶の後にそのまま流す。対象は保留分と期間開始
                // 以前の溜まりだけ。
                val candidates = VoiceAutoplayLogic
                    .queuePromptCandidateIds(
                        VoiceAutoplayLogic.pendingNormalClips(
                            clips, playedIds),
                        lastDrainPendingNormalIds.filterKeys {
                            it in drainCandidateIds
                        },
                        approved,
                        Prefs.earphoneQueueHeldIds(appContext),
                        Prefs.audiblePeriodStartedAtMs(appContext),
                        backlogAfterMs =
                            Prefs.backlogWindowStartMs(appContext))
                val gateDeferredOff =
                    Prefs.pendingGateSummaryRequestId(appContext) !=
                        null &&
                        !Prefs.isReconnectSummaryAutoPlayEnabled(
                            appContext)
                when {
                    candidates.isEmpty() && gateDeferredOff &&
                        Prefs.earphoneQueueDecision(appContext) !=
                        "pending" ->
                        // 原文0件でも復帰要約の確認を出す
                        // （確認済み記録で消さない）。
                        startQueuePromptSession(
                            VoiceAutoplayLogic.QueuePromptTrigger
                                .GREETING,
                            Prefs.earphoneQueueHeldIds(appContext)
                                .toList(),
                            now, date)
                    candidates.isEmpty() &&
                        Prefs.earphoneQueueDecision(appContext) ==
                        "pending" ->
                        // 既に出ている確認（復帰要約含む）を
                        // 確認済み記録で消さない。
                        Prefs.markEarphoneQueueGreetingPromptDate(
                            appContext, date)
                    candidates.isEmpty() ->
                        Prefs.markEarphoneQueuePromptDone(appContext, date, 0)
                    Prefs.earphoneQueueDecision(appContext) == "pending" -> {
                        // 既に確認中なら二重に聞かず、対象へ合流させる。
                        mergeIntoPendingQueuePrompt(
                            pendingScopeIds(candidates, clips), now)
                        Prefs.markEarphoneQueueGreetingPromptDate(appContext, date)
                    }
                    candidates.all { it in Prefs.earphoneQueueHeldIds(appContext) } &&
                        Prefs.earphoneQueueDecision(appContext) == "hold" &&
                        !gateDeferredOff -> {
                        // 既に聞いて保留・中止した同じセットは聞き直さない。
                        Prefs.markEarphoneQueueGreetingPromptDate(appContext, date)
                    }
                    else -> startQueuePromptSession(
                        VoiceAutoplayLogic.QueuePromptTrigger.GREETING,
                        candidates, now, date
                    )
                }
                synchronized(audibleLock) { pendingQueueTrigger = null }
                continue
            }

            // 聞こえる状態への遷移で、溜まっていた分を確認する（v3.9.94）。
            // 挨拶の途中では挨拶直後の確認に任せて二重に聞かない。
            val trigger = synchronized(audibleLock) { pendingQueueTrigger }
            if (!isDrainPass && trigger != null &&
                Prefs.earphoneQueueDecision(appContext) == "summary"
            ) {
                // sub 4045: 要約中の遷移トリガーは捨てず終了後へ
                // 繰り越す。後回し分は自動放出せず確認へ回すため
                // 予算0の印も付ける。
                summaryReconnectDeferred = true
            } else if (!isDrainPass && trigger != null &&
                decision == VoiceAutoplayLogic.Decision.PLAY &&
                // 放出ゲート中はトリガーを保持したままゲート判定を
                // 先に通す (sub 4031)。ただし保留復帰（joinHeld）は
                // 確認をゲート期限まで遅らせず、その場で聞く
                // (sub 4045)。
                (Prefs.summaryReleaseGate(appContext)
                    ?.isActive(now) != true ||
                    Prefs.summaryReleaseGate(appContext)
                        ?.joinHeld == true)
            ) {
                // v3.9.108 (sub 3518): 挨拶シーケンス中はキュー確認を
                // 始めない。トリガーは保持したまま、挨拶完了後の
                // GREETING確認へ一本化される。
                val greetingInProgress = greetingSequenceBlockingNow(now)
                if (!greetingInProgress) {
                    // sub 5260: 確認対象は保留分と期間開始以前の
                    // 溜まりだけ。再生中・トリガー未消費の間に
                    // 届いた新着を合流させると確認ループになる。
                    val pendingIds = VoiceAutoplayLogic
                        .queuePromptCandidateIds(
                            VoiceAutoplayLogic.pendingNormalClips(
                                clips, playedIds),
                            lastDrainPendingNormalIds.filterKeys {
                                it in drainCandidateIds
                            },
                            Prefs.queueApprovedIds(appContext),
                            Prefs.earphoneQueueHeldIds(appContext),
                            Prefs.audiblePeriodStartedAtMs(
                                appContext),
                            backlogAfterMs =
                                Prefs.backlogWindowStartMs(
                                    appContext))
                    when (VoiceAutoplayLogic.queuePromptDecision(
                        pendingIds,
                        Prefs.queueApprovedIds(appContext),
                        Prefs.earphoneQueueHeldIds(appContext),
                        Prefs.queuePromptLastAnswerAtMs(appContext),
                        now,
                        // sub 5136: 長い一時停止からの再開は
                        // 明示操作として同じセット抑制を迂回する。
                        explicitSpeakerOn = trigger ==
                            VoiceAutoplayLogic.QueuePromptTrigger.SPEAKER_ON ||
                            manualPauseForcePrompt
                    )) {
                        VoiceAutoplayLogic.QueuePromptDecision.NO_BACKLOG,
                        VoiceAutoplayLogic.QueuePromptDecision.SUPPRESS_SAME_SET -> {
                            // sub 5394: 原文候補が無くても、保留中の
                            // 復帰要約があれば遷移のたびに確認を
                            // 出し直す。ただし保留と答えた直後の
                            // 付け外しの揺れでは聞き直さない
                            // （同じセット抑制と同じ間隔。長い
                            // 一時停止からの再開は明示操作として除く）。
                            val gateDeferredOff =
                                Prefs.pendingGateSummaryRequestId(
                                    appContext) != null &&
                                    !Prefs
                                        .isReconnectSummaryAutoPlayEnabled(
                                            appContext) &&
                                    Prefs.earphoneQueueDecision(
                                        appContext) != "pending"
                            val justHeld = Prefs
                                .earphoneQueueDecision(appContext) ==
                                "hold" &&
                                now - Prefs.queuePromptLastAnswerAtMs(
                                    appContext) <
                                VoiceAutoplayLogic
                                    .QUEUE_PROMPT_SAME_SET_COOLDOWN_MS &&
                                !manualPauseForcePrompt
                            synchronized(audibleLock) { pendingQueueTrigger = null }
                            manualPauseForcePrompt = false
                            if (gateDeferredOff && !justHeld) {
                                startQueuePromptSession(
                                    trigger,
                                    Prefs.earphoneQueueHeldIds(
                                        appContext).toList(),
                                    now, date)
                                recordDiagnostic(
                                    "保留中の復帰要約を" +
                                        "キュー確認へ回した")
                                continue
                            }
                        }
                        VoiceAutoplayLogic.QueuePromptDecision.PROMPT -> {
                            val candidates = pendingIds.filter {
                                it !in Prefs.queueApprovedIds(appContext)
                            }
                            if (Prefs.earphoneQueueDecision(appContext) == "pending") {
                                mergeIntoPendingQueuePrompt(
                                    pendingScopeIds(candidates, clips), now)
                            } else {
                                startQueuePromptSession(
                                    trigger, candidates, now, date)
                            }
                            synchronized(audibleLock) { pendingQueueTrigger = null }
                            manualPauseForcePrompt = false
                            continue
                        }
                    }
                }
            }

            // 件数プロンプトの再生（資産優先、無ければ生成依頼＋クリップ待ち）。
            val promptSession = Prefs.queuePromptSessionId(appContext)
            val promptTrigger = queuePromptTrigger()
            // v3.9.108 (sub 3518): 先に始まっていた確認セッションが
            // あっても、挨拶シーケンス中は確認の音声・通知を出さず、
            // 挨拶を最後まで流してから確認へ進む。
            val greetingBlockingPrompt = greetingSequenceBlockingNow(now)
            // プロンプト音声再生済みでも、画面オフで引っ込めた通知は
            // スマホを開いた後のポーリングで出し直す (sub 3657)。
            if (!isDrainPass && !greetingBlockingPrompt &&
                isScreenOpenForPrompt() &&
                Prefs.earphoneQueueDecision(appContext) == "pending" &&
                promptSession != null &&
                lastPromptNotifyKey !=
                promptNotifyKey(
                    promptSession,
                    Prefs.earphoneQueuePromptCount(appContext))
            ) {
                showQueuePromptNotification(
                    promptSession,
                    Prefs.earphoneQueuePromptCount(appContext)
                )
            }
            // 確認プロンプトのクリップが予備側にある場合は再生だけ
            // drain pass で行う。資産取得・生成依頼
            // （queue_prompt_request）は現在の宛先だけ（P2-1）。
            // 資産が予備に無いことを「通知のみ」として再生済みに
            // しない。
            if (isDrainPass && !greetingBlockingPrompt &&
                isScreenOpenForPrompt() &&
                Prefs.earphoneQueueDecision(appContext) == "pending" &&
                promptSession != null &&
                Prefs.pendingGateSummaryRequestId(appContext) ==
                null &&
                Prefs.queuePromptPlayedKey(appContext) != promptSession &&
                canPlayQueuePrompt(promptTrigger)
            ) {
                val drainPromptClip = clips.firstOrNull {
                    VoiceAutoplayLogic.isQueuePromptClip(it) &&
                        it.id !in playedIds
                }
                if (drainPromptClip != null) {
                    val played = playAndSettle(config, drainPromptClip) ==
                        PlaySettleResult.DONE
                    if (played) {
                        playsThisPass++
                        Prefs.markEarphoneQueuePromptPlayed(
                            appContext, promptSession,
                            if (promptTrigger ==
                                VoiceAutoplayLogic.QueuePromptTrigger.GREETING
                            ) date else null
                        )
                        continue
                    }
                    lastDrainBlockedOnly = playsThisPass == 0
                    return PassResult.CONTINUE
                }
            }
            if (!isDrainPass && !greetingBlockingPrompt &&
                isScreenOpenForPrompt() &&
                Prefs.earphoneQueueDecision(appContext) == "pending" &&
                promptSession != null &&
                Prefs.queuePromptPlayedKey(appContext) != promptSession
            ) {
                showQueuePromptNotification(
                    promptSession,
                    Prefs.earphoneQueuePromptCount(appContext)
                )
                if (canPlayQueuePrompt(promptTrigger) &&
                    Prefs.pendingGateSummaryRequestId(appContext) !=
                    null) {
                    // sub 5394: 復帰要約を含む確認は通知のみ。
                    // 既存の件数プロンプト資産・生成依頼は原文
                    // 件数だけの文言で、「流す」で要約が流れない
                    // ことを言えないため使わない。選択は専用通知・
                    // ライブ通知のボタンで受ける。
                    Prefs.markEarphoneQueuePromptPlayed(
                        appContext, promptSession,
                        if (promptTrigger ==
                            VoiceAutoplayLogic.QueuePromptTrigger
                                .GREETING
                        ) date else null)
                    recordDiagnostic(
                        "復帰要約の確認は通知のみ（ボタンで選択）")
                    continue
                }
                if (canPlayQueuePrompt(promptTrigger)) {
                    val rawCount = Prefs.earphoneQueuePromptCount(appContext)
                    val count = VoiceAutoplayLogic.queuePromptAssetCount(rawCount)
                    // 51件以上は旧文言資産だと音声件数が50に丸められて
                    // 嘘になる（100件超も同様）。資産を使わず、実件数の
                    // 新文言で生成を依頼して表示と音声を一致させる。
                    val asset = if (VoiceAutoplayLogic.shouldUseQueuePromptAsset(rawCount)) {
                        downloadPromptAsset(config, count)
                    } else {
                        null
                    }
                    if (asset != null && !isScreenOpenForPrompt()) {
                        // 取得中に画面を閉じたら鳴らさず、開いた時に改める。
                        asset.first.delete()
                        return PassResult.CONTINUE
                    }
                    if (asset != null) {
                        val promptClip = VoiceClip(
                            id = "queue-prompt-asset-$promptSession-$count",
                            label = VoiceAutoplayLogic.queuePromptText(
                                Prefs.earphoneQueuePromptCount(appContext)
                            ),
                            durationMs = asset.second,
                            bytes = asset.first.length(),
                            kind = VoiceAutoplayLogic.KIND_EARPHONE_QUEUE_PROMPT
                        )
                        val outcome = playBlocking(promptClip, asset.first)
                        asset.first.delete()
                        if (outcome.result == PlayResult.COMPLETED ||
                            outcome.markPlayedEligible ||
                            outcome.progressMs > 0L ||
                            outcome.userAborted
                        ) {
                            // 少しでも聞こえたら再生済みにして繰り返さない。
                            // 中止された場合も同じ（後始末は abortPending 側）。
                            Prefs.markEarphoneQueuePromptPlayed(
                                appContext, promptSession,
                                if (promptTrigger ==
                                    VoiceAutoplayLogic.QueuePromptTrigger.GREETING
                                ) date else null
                            )
                            playsThisPass++
                            recordDiagnostic("溜まった音声の確認を再生")
                            continue
                        }
                        // 開始できなかった場合だけ次回ポーリングで再試行。
                        // 同じループで即座に流し直すと繰り返しになる。
                        recordDiagnostic("溜まった音声の確認を開始できなかった")
                        return PassResult.CONTINUE
                    }
                    if (promptTrigger !=
                        VoiceAutoplayLogic.QueuePromptTrigger.GREETING &&
                        VoiceAutoplayLogic.shouldUseQueuePromptAsset(rawCount)
                    ) {
                        // 資産が無い場合は通知の確認だけにし、繰り返し
                        // 取得を試みない。
                        Prefs.markEarphoneQueuePromptPlayed(
                            appContext, promptSession)
                        recordDiagnostic("溜まった音声の確認は通知のみ")
                        continue
                    }
                    // 資産が無い日だけ生成を依頼し、クリップ到着を待つ。
                    val requestKey = "$date:$rawCount"
                    if (promptRequestSentKey != requestKey) {
                        if (sendEarphoneEvent(
                                config, "queue_prompt_request", date,
                                Prefs.earphoneQueuePromptStartedAtMs(appContext),
                                pendingCount = rawCount
                            )
                        ) {
                            promptRequestSentKey = requestKey
                        }
                    }
                    val promptClip = clips.firstOrNull {
                        VoiceAutoplayLogic.isQueuePromptClip(it) && it.id !in playedIds
                    }
                    if (promptClip != null) {
                        val played = playAndSettle(config, promptClip) ==
                            PlaySettleResult.DONE
                        if (played) {
                            playsThisPass++
                            Prefs.markEarphoneQueuePromptPlayed(
                                appContext, promptSession,
                                if (promptTrigger ==
                                    VoiceAutoplayLogic.QueuePromptTrigger.GREETING
                                ) date else null
                            )
                            continue
                        }
                        return PassResult.CONTINUE
                    }
                }
                // プロンプトが鳴らせない間も、新着通常クリップは塞がない。
            }

            if (decision != VoiceAutoplayLogic.Decision.PLAY) {
                recordDiagnostic(VoiceAutoplayLogic.decisionLabel(decision))
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }
            // v3.9.108 (sub 3518): 取得中にXM5が接続された場合も含め、
            // 通常再生の直前に挨拶シーケンスを再判定する。
            // sub 4020: 要約モード中は挨拶シーケンスで要約を塞がない。
            if (!summaryActiveNow() &&
                greetingSequenceBlockingNow(System.currentTimeMillis())) {
                recordDiagnostic("イヤホン挨拶を優先して通常再生を保留中")
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }
            if (musicVolumeZero() && !callExceptionActive()) {
                // イヤホン経路でも音量0では聞こえない。ただし通話中
                // 例外は通話経路 (別系統) なので止めない (sub 5550)。
                // 再生済みにせず
                // 保留し、音量が戻った遷移で確認する（v3.9.94）。
                recordDiagnostic("メディア音量0のため保留中")
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }
            // 朝ブリーフィング優先再生 (sub 5406、ひろむ決定
            // 2026-12-24): 要約作成中・要約パート再生中・キュー
            // 確認待ちでも、要約クリップや通常クリップより先に
            // 流す。再生中の1クリップは途中で止めず、次の選択で
            // 朝ブリーフィングを先にする（要約パートの途中で
            // 割り込む形）。挨拶はここより前で処理済みなので挨拶が
            // 先。確認対象・保留集合には入れていないため、確認に
            // 答えていない間も止まらない。一時停止中・聞こえない
            // 状態は上の decision 判定で既に止まっている（優先は
            // 順序だけ）。
            val morningNext = VoiceAutoplayLogic.selectNextMorningClip(
                clips, playedIds,
                Prefs.voiceEarphoneHoldClipIds(appContext),
                earphoneRouteAvailable(),
                failedClipIds
            )
            if (morningNext != null) {
                if (!canPlayClipNow(morningNext)) {
                    recordDiagnostic(
                        "朝ブリーフィング直前に条件が外れたため保留中")
                    if (isDrainPass) {
                        lastDrainBlockedOnly = playsThisPass == 0
                    }
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
                when (playAndSettle(config, morningNext)) {
                    PlaySettleResult.DONE -> playsThisPass++
                    PlaySettleResult.SKIP_CLIP -> {
                        failedClipIds.add(morningNext.id)
                        if (failedClipIds.size >= 3) {
                            recordDiagnostic(
                                "取得・再生失敗が${failedClipIds.size}件" +
                                    "続いたため保留中")
                            if (isDrainPass) {
                                lastDrainBlockedOnly =
                                    playsThisPass == 0
                            }
                            return PassResult.CONTINUE
                        }
                    }
                    PlaySettleResult.STOP -> {
                        if (isDrainPass) {
                            lastDrainBlockedOnly = playsThisPass == 0
                        }
                        return if (isDrainPass) {
                            PassResult.CONTINUE
                        } else {
                            PassResult.BLOCKED
                        }
                    }
                }
                continue
            }
            // 要約ブリーフィングは排他で再生する（sub 3652 の優先に
            // sub 4020 で排他を追加）。繋ぎ声→パート順。次のパートが
            // まだ生成されていない隙でも通常・ドライブ開始へ落とさず
            // 待ち、完了・失敗・タイムアウト・中止で要約モードが
            // 終わってから溜まった通常クリップを流す。drain pass
            // （予備側）でも同じ排他を効かせ、予備側の通常クリップが
            // 主側の要約パートの隙に割り込む経路も塞ぐ。
            // 要約パートの再生は、パートが載っている側の pass で行う。
            // 完了判定（状態取得・原文片付け）は所有者だけ（P1-2）。
            var summaryYieldToNormal = false
            if (Prefs.earphoneQueueDecision(appContext) == "summary") {
                if (!isDrainPass &&
                    checkSummaryComplete(config, clips, playedIds, now)) {
                    continue
                }
                val metrics = metricsFor(
                    Prefs.summaryRequestId(appContext))
                metrics.onDeferred(
                    VoiceAutoplayLogic.pendingNormalClips(
                        clips, playedIds).size)
                // sub 5394: 要約作成の進捗を記録し、ライブ通知・
                // 再生中通知へ出す。v4.0.64: 本文作成中は数字なし、
                // 総数が分かったら「音声 n/m」、再生が進んだら
                // 「再生 n/m」（summaryProgress）。中継の
                // total_parts / generated_parts は状態取得時に
                // 記録済み進捗へ取り込み済みで、ここでは
                // クリップ側の数と大きい方を残す。
                val summaryProgress = VoiceAutoplayLogic
                    .summaryProgress(
                        clips, playedIds,
                        Prefs.summaryRequestId(appContext),
                        Prefs.summaryPlayedPart(appContext),
                        Prefs.summaryTotal(appContext),
                        Prefs.summaryGeneratedParts(appContext),
                        currentPart =
                            Prefs.summaryCurrentPart(appContext))
                val progressChanged = Prefs.updateSummaryProgress(
                    appContext,
                    Prefs.summaryRequestId(appContext),
                    summaryProgress.generatedParts,
                    summaryProgress.totalParts)
                val progressKey =
                    "${Prefs.summaryRequestId(appContext)}:" +
                        summaryProgress.displayText()
                if (progressChanged ||
                    lastSummaryProgressKey != progressKey) {
                    lastSummaryProgressKey = progressKey
                    onQueuePromptChanged()
                }
                val missingPart =
                    VoiceAutoplayLogic.summaryMissingPart(
                        clips, playedIds,
                        Prefs.summaryRequestId(appContext),
                        Prefs.summaryPlayedPart(appContext),
                        failedClipIds)
                metrics.onMissing(missingPart)
                val summaryNext = VoiceAutoplayLogic.selectNextSummaryClip(
                    clips, playedIds,
                    Prefs.summaryRequestId(appContext),
                    Prefs.voiceEarphoneHoldClipIds(appContext),
                    earphoneRouteAvailable(),
                    failedClipIds,
                    playedPart = Prefs.summaryPlayedPart(appContext)
                )
                // sub 4101: 期待パートが「ある」だけでは進捗
                // ハートビートを打たない。フォーカス喪失等で
                // 再生できないパートが残っている間も打ち続けると
                // 停滞判定が効かず、要約排他で通常音声まで
                // 無期限に止まる。進捗はパート再生完了
                // （recordSummaryProgress）でのみ更新する。
                val gate = VoiceAutoplayLogic.summaryGate(
                    Prefs.earphoneQueueDecision(appContext),
                    summaryNext != null,
                    VoiceAutoplayLogic
                        .summaryBlockedOnlyByEarphoneHold(
                            clips, playedIds,
                            Prefs.summaryRequestId(appContext),
                            Prefs.voiceEarphoneHoldClipIds(appContext),
                            earphoneRouteAvailable(), failedClipIds))
                if (gate ==
                    VoiceAutoplayLogic.SummaryGate.WAIT_FOR_PART
                ) {
                    metrics.onWaitStart(now)
                    scheduleSummaryWaitPoll()
                    // sub 4101: 生成・フォーカス待ちの間も中止
                    // できるよう、要約中通知を出しておく。
                    showSummaryWaitNotification()
                    recordDiagnostic(
                        if (missingPart != null) {
                            "要約パート${missingPart}が欠けているため" +
                                "後続を流さず作り直し待ち" +
                                "（通常音声は要約の後へ後回し）"
                        } else {
                            "要約パートの生成待ち" +
                                "（通常音声は要約の後へ後回し）"
                        })
                    if (isDrainPass) {
                        lastDrainBlockedOnly = playsThisPass == 0
                    }
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
                if (summaryNext != null) {
                    if (!canPlayClipNow(summaryNext)) {
                        recordDiagnostic("再生直前に条件が外れたため保留中")
                        if (isDrainPass) {
                            lastDrainBlockedOnly = playsThisPass == 0
                        }
                        return if (isDrainPass) {
                            PassResult.CONTINUE
                        } else {
                            PassResult.BLOCKED
                        }
                    }
                    // v4.0.65: パート開始で「いま何番目」を
                    // 出し直す (1本目から再生中表示)。
                    if (VoiceAutoplayLogic
                            .isSummaryClip(summaryNext)) {
                        Prefs.setSummaryCurrentPart(
                            appContext,
                            summaryNext.summaryRequestId,
                            summaryNext.summaryPart)
                        onQueuePromptChanged()
                    }
                    val summaryOutcome =
                        playAndSettle(config, summaryNext)
                    if (VoiceAutoplayLogic
                            .isSummaryClip(summaryNext)) {
                        Prefs.setSummaryCurrentPart(
                            appContext,
                            summaryNext.summaryRequestId, 0)
                        onQueuePromptChanged()
                    }
                    when (summaryOutcome) {
                        PlaySettleResult.DONE -> playsThisPass++
                        PlaySettleResult.SKIP_CLIP -> {
                            failedClipIds.add(summaryNext.id)
                            if (failedClipIds.size >= 3) {
                                recordDiagnostic(
                                    "取得・再生失敗が${failedClipIds.size}件" +
                                        "続いたため保留中")
                                if (isDrainPass) {
                                    lastDrainBlockedOnly =
                                        playsThisPass == 0
                                }
                                return PassResult.CONTINUE
                            }
                        }
                        PlaySettleResult.STOP -> {
                            if (isDrainPass) {
                                lastDrainBlockedOnly = playsThisPass == 0
                            }
                            return if (isDrainPass) {
                                PassResult.CONTINUE
                            } else {
                                PassResult.BLOCKED
                            }
                        }
                    }
                    continue
                }
                if (gate == VoiceAutoplayLogic.SummaryGate
                        .YIELD_TO_NORMAL_EARPHONE_HOLD) {
                    // 先頭パートがイヤホン保留で鳴らせない間は
                    // 通常・ドライブをスピーカーで先に流す。
                    // 要約は再接続後に続きから (P2-3)。
                    summaryYieldToNormal = true
                    recordDiagnostic(
                        "要約パートがイヤホン保留のため通常音声を先に再生")
                }
            }
            // ドライブ開始声かけ（sample、sub 3702）は通常クリップ
            // より先に流す。モードに入った合図なので、溜まった通常
            // クリップの後ろで待たせない。挨拶・要約・確認プロンプト
            // の優先は従来どおり（ここより前で処理済み）。ゲートの
            // 免除範囲は従来の sample と同じ（間隔・総量・深夜・
            // 静粛期間は免除、通話・マナー・ナビ・期限・経路は免除
            // しない）。
            val startClip = DriveModeLogic.selectNextDriveClip(
                clips, playedIds, failedClipIds,
                clips.filter { clip ->
                    DriveModeLogic.isStartClip(clip) &&
                        driveGate(clip, System.currentTimeMillis()) ==
                        DriveModeLogic.Gate.ALLOW
                }.map { it.id }.toSet()
            )?.takeIf { DriveModeLogic.isStartClip(it) }
            if (startClip != null) {
                if (!canPlayClipNow(startClip)) {
                    recordDiagnostic("ドライブ開始声かけ直前に条件が外れたため保留中")
                    if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
                when (playAndSettle(config, startClip)) {
                    PlaySettleResult.DONE -> playsThisPass++
                    PlaySettleResult.SKIP_CLIP -> {
                        failedClipIds.add(startClip.id)
                        if (failedClipIds.size >= 3) {
                            if (isDrainPass) {
                                lastDrainBlockedOnly = playsThisPass == 0
                            }
                            return PassResult.CONTINUE
                        }
                    }
                    PlaySettleResult.STOP -> {
                        if (isDrainPass) {
                            lastDrainBlockedOnly = playsThisPass == 0
                        }
                        return if (isDrainPass) {
                            PassResult.CONTINUE
                        } else {
                            PassResult.BLOCKED
                        }
                    }
                }
                continue
            }
            // v4.0.5 P2-6: drain 側の通常再生は1周期あたり上限まで。
            // 残りは次の周期で捌き、主側の優先クリップを先に流す。
            if (isDrainPass &&
                normalPlaysThisPass >= DRAIN_NORMAL_PLAYS_PER_CYCLE
            ) {
                lastDrainBlockedOnly = false
                return PassResult.CONTINUE
            }
            // 要約終了直後の保留放出ゲート (sub 4031)。要約中に
            // 溜まった通常クリップを、畳み込み・重複排除・
            // 期限切れ・予算の判定を通してから流す。判定で
            // 状態が変わったら一覧を取り直して再判定する。
            if (applyDeferredReleaseGate(
                    config, clips, playedIds, now, date, isDrainPass)
            ) {
                continue
            }
            val promptBlockedIds = if (
                Prefs.earphoneQueueDecision(appContext) == "pending"
            ) {
                VoiceAutoplayLogic.pendingPromptBlockedIds(
                    clips,
                    Prefs.queueApprovedIds(appContext),
                    Prefs.earphoneQueuePromptStartedAtMs(appContext),
                    Prefs.audiblePeriodStartedAtMs(appContext),
                    backlogAfterMs =
                        Prefs.backlogWindowStartMs(appContext))
            } else {
                emptySet()
            }
            val next = VoiceAutoplayLogic.selectNextNormalClip(
                clips, playedIds,
                Prefs.voiceEarphoneHoldClipIds(appContext),
                hasEarphones(),
                Prefs.earphoneQueueHeldIds(appContext),
                failedClipIds + promptBlockedIds,
                // sub 5260: 新着を古い承認済み保留より先に。
                freshAfterMs =
                    Prefs.audiblePeriodStartedAtMs(appContext),
                backlogAfterMs =
                    Prefs.backlogWindowStartMs(appContext),
                approvedIds = Prefs.queueApprovedIds(appContext)
            )
            // sub 4045 fail-closed: 確認トリガー未消費・挨拶後確認
            // 未実施・確認待ち・要約中の間は、保留集合に入って
            // いない未承認バックログも流さない。drain pass が
            // 所有者より先に通常再生する経路もここで止める。
            // 承認済みだけは従来どおり流す。
            val greetingPromptDue = VoiceAutoplayLogic
                .shouldStartGreetingQueuePrompt(
                    greetingEnabled, completedDate,
                    Prefs.earphoneQueuePromptDate(appContext),
                    Prefs.summarySuppressGreetingPromptDate(appContext),
                    date,
                    Prefs.earphoneQueueDecision(appContext))
            if (next != null && VoiceAutoplayLogic
                    .shouldBlockUnapprovedNormal(
                        pendingTrigger = synchronized(audibleLock) {
                            pendingQueueTrigger
                        } != null,
                        greetingPromptDue = greetingPromptDue,
                        queueDecision = Prefs.earphoneQueueDecision(
                            appContext),
                        summaryYieldToNormal = summaryYieldToNormal,
                        clipApproved = next.id in
                            Prefs.queueApprovedIds(appContext),
                        clipCreatedAtMs = next.createdAtMs,
                        audiblePeriodStartedAtMs =
                            Prefs.audiblePeriodStartedAtMs(appContext),
                        promptStartedAtMs =
                            Prefs.earphoneQueuePromptStartedAtMs(
                                appContext),
                        backlogAfterMs =
                            Prefs.backlogWindowStartMs(appContext))
            ) {
                // sub 4051 P0-2: 溜まりで止めた場合は確認の借り
                // を立て直す。予約をどこで落としても、最悪でも
                // 確認が1回多いだけで済む。確認中・要約中・
                // 挨拶後確認が控えている時は重ねない。
                if (next.id !in Prefs.queueApprovedIds(appContext) &&
                    VoiceAutoplayLogic.isBacklogClip(
                        next.createdAtMs,
                        Prefs.audiblePeriodStartedAtMs(appContext)) &&
                    !greetingPromptDue &&
                    Prefs.earphoneQueueDecision(appContext) !in
                        setOf("pending", "summary") &&
                    synchronized(audibleLock) {
                        pendingQueueTrigger
                    } == null
                ) {
                    synchronized(audibleLock) {
                        pendingQueueTrigger = VoiceAutoplayLogic
                            .QueuePromptTrigger.AUDIBLE_RESTORED
                    }
                    // sub 5260: 溜まり不変条件の再発火は下限なし
                    // （予約を落とした溜まりを確実に拾う）。
                    Prefs.setBacklogWindowStartMs(appContext, 0L)
                }
                recordDiagnostic(
                    "確認が済むまで未承認の通常音声を保留中")
                if (isDrainPass) {
                    lastDrainBlockedOnly = playsThisPass == 0
                }
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }
            if (next == null) {
                // 通常クリップが無い時だけドライブの話を選ぶ。
                // ゲート（間隔・総量・期限・ナビ・深夜等）を通った
                // 先頭の1本だけ再生し、残りは期限まで待つか捨てる。
                val driveNext = if (
                    Prefs.earphoneQueueDecision(appContext) == "pending" ||
                    Prefs.earphoneQueueDecision(appContext) == "summary"
                ) {
                    // 確認待ち・要約待ちの間はドライブの話を挟まない。
                    null
                } else {
                    DriveModeLogic.selectNextDriveClip(
                        clips, playedIds, failedClipIds,
                        clips.filter { clip ->
                            VoiceAutoplayLogic.isDriveClip(clip) &&
                                driveGate(
                                    clip, System.currentTimeMillis()
                                ) == DriveModeLogic.Gate.ALLOW
                        }.map { it.id }.toSet()
                    )
                }
                if (driveNext != null) {
                    if (!canPlayClipNow(driveNext)) {
                        recordDiagnostic("ドライブ再生直前に条件が外れたため保留中")
                        if (isDrainPass) {
                            lastDrainBlockedOnly = playsThisPass == 0
                        }
                        return if (isDrainPass) {
                            PassResult.CONTINUE
                        } else {
                            PassResult.BLOCKED
                        }
                    }
                    when (playAndSettle(config, driveNext)) {
                        PlaySettleResult.DONE -> {
                            playsThisPass++
                            normalPlaysThisPass++
                        }
                        PlaySettleResult.SKIP_CLIP -> {
                            failedClipIds.add(driveNext.id)
                            if (failedClipIds.size >= 3) {
                                if (isDrainPass) {
                                    lastDrainBlockedOnly =
                                        playsThisPass == 0
                                }
                                return PassResult.CONTINUE
                            }
                        }
                        PlaySettleResult.STOP -> {
                            if (isDrainPass) {
                                lastDrainBlockedOnly = playsThisPass == 0
                            }
                            return if (isDrainPass) {
                                PassResult.CONTINUE
                            } else {
                                PassResult.BLOCKED
                            }
                        }
                    }
                    continue
                }
                val heldCount = Prefs.earphoneQueueHeldIds(appContext)
                    .count { it in clipIds }
                recordDiagnostic(
                    when {
                        clips.isEmpty() -> "待っている音声なし"
                        Prefs.earphoneQueueDecision(appContext) ==
                            "pending" &&
                            Prefs.pendingGateSummaryRequestId(
                                appContext) != null ->
                            "復帰要約は選択待ち" +
                                "（ライブ通知で流す・要約・キュー削除）"
                        heldCount > 0 &&
                            Prefs.earphoneQueueDecision(appContext) ==
                            "pending" ->
                            "溜まった${heldCount}件は選択待ち" +
                                "（ライブ通知で流す・要約・キュー削除）"
                        heldCount > 0 &&
                            Prefs.earphoneQueueDecision(appContext) ==
                            "summary" ->
                            "溜まった${heldCount}件は要約待ち" +
                                "（要約が届いたら優先再生）"
                        heldCount > 0 ->
                            "溜まった${heldCount}件は保留中" +
                                "（スピーカー切替で選択が出る）"
                        else -> "再生できる音声なし"
                    }
                )
                if (!isDrainPass) {
                    return if (clips.isEmpty() &&
                        Prefs.earphoneQueueDecision(appContext) !=
                        "summary" &&
                        Prefs.earphoneQueueDecision(appContext) !=
                        "pending" &&
                        !(Prefs.earphoneStartPendingDate(appContext) ==
                            date &&
                            Prefs.earphoneStartCompletedDate(appContext) !=
                            date)
                    ) PassResult.EMPTY else PassResult.CONTINUE
                }
                // v4.0.5 P1-3: drain 終了は「予備に未処理の通常
                // クリップが無い」こと。保留・イヤホン保留・挨拶・
                // 確認・要約待ちが残っていても終了し、状態変化で
                // 再開する。通常運用で drain が終わらず両方へ
                // 取得し続ける状態をなくす。
                val drained = VoiceAutoplayLogic.isDrainDrained(
                    clips = clips,
                    playedIds = playedIds,
                    queueHeldIds = Prefs.earphoneQueueHeldIds(appContext),
                    earphoneHoldIds =
                        Prefs.voiceEarphoneHoldClipIds(appContext),
                    hasEarphones = earphoneRouteAvailable(),
                    activeSummaryRequestId = activeSummaryId,
                    summaryAdoptable =
                        (Prefs.earphoneQueueDecision(appContext) ==
                            "hold" &&
                            Prefs.earphoneQueueHeldIds(appContext)
                                .isNotEmpty()) ||
                            Prefs.summaryProvisionalTombstoneIds(
                                appContext).isNotEmpty(),
                    summaryTombstoneIds =
                        Prefs.summaryTombstoneIds(appContext).toSet(),
                    summaryProvisionalTombstoneIds = Prefs
                        .summaryProvisionalTombstoneIds(appContext)
                        .toSet(),
                    failedClipIds = failedClipIds,
                    driveDiscardIds =
                        driveDiscards.map { it.id }.toSet(),
                    pendingAckDeleteForDrain =
                        pendingAckDeleteCountFor(config),
                    nowMs = now
                )
                lastDrainBlockedOnly = !drained && playsThisPass == 0
                return if (drained) {
                    PassResult.EMPTY
                } else {
                    PassResult.CONTINUE
                }
            }
            if (!canPlayClipNow(next)) {
                recordDiagnostic("再生直前に条件が外れたため保留中")
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }
            // sub 4045: 承認なし再生が起きたら、経路を特定できる
            // 診断を残す（本文なし）。
            if (next.id !in Prefs.queueApprovedIds(appContext)) {
                val triggerNow = synchronized(audibleLock) {
                    pendingQueueTrigger
                }
                lastUnapprovedPlayDiagnostic =
                    "pass=${if (isDrainPass) "drain" else "owner"} " +
                    "decision=" +
                    "${Prefs.earphoneQueueDecision(appContext)} " +
                    "trigger=${triggerNow?.name ?: "なし"} " +
                    "held=" +
                    "${Prefs.earphoneQueueHeldIds(appContext).size} " +
                    "approved=" +
                    "${Prefs.queueApprovedIds(appContext).size} " +
                    "clipAgeSec=" + if (next.createdAtMs > 0L) {
                        "${(now - next.createdAtMs) / 1000L}"
                    } else {
                        "不明"
                    } + " 開始経過Sec=" +
                    if (serviceStartedAtMs > 0L) {
                        "${(now - serviceStartedAtMs) / 1000L}"
                    } else {
                        "不明"
                    }
            }
            when (playAndSettle(config, next)) {
                PlaySettleResult.DONE -> {
                    playsThisPass++
                    normalPlaysThisPass++
                }
                PlaySettleResult.SKIP_CLIP -> {
                    failedClipIds.add(next.id)
                    if (failedClipIds.size >= 3) {
                        recordDiagnostic(
                            "取得・再生失敗が${failedClipIds.size}件続いたため保留中")
                        if (isDrainPass) {
                            lastDrainBlockedOnly = playsThisPass == 0
                        }
                        return PassResult.CONTINUE
                    }
                    // 失敗したクリップだけ飛ばして後続を試す。
                }
                PlaySettleResult.STOP -> {
                    if (isDrainPass) {
                        lastDrainBlockedOnly = playsThisPass == 0
                    }
                    return if (isDrainPass) {
                        PassResult.CONTINUE
                    } else {
                        PassResult.BLOCKED
                    }
                }
            }
            // 次の1本は一覧を取り直して優先順を再判定する。
        }
        if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
        return PassResult.CONTINUE
    }

    /**
     * 要約終了直後の保留放出ゲートを適用する (sub 4031)。
     * 状態を変えたら true（呼び出し側は一覧を取り直す）。
     *
     * - 畳み込み・重複: 再生済みにして ack（原文片付けと違い
     *   delete はしない。同じIDが反対側にあってもそちらは
     *   そちらの pass で同じ判定を通る）。
     * - 自動放出: 承認済みにして予算を消費する。予算は Prefs
     *   で主・予備共有。
     * - 確認回し: 完了直後（joinHeld=false）は確認セッション
     *   へ。所有者がその場で開始し、予備側分は保留集合＋
     *   開始待ち印で所有者へ渡す。既に確認中なら合流させる。
     *   保留復帰（joinHeld=true）は原文の保留集合へ合流させ、
     *   次の遷移確認でまとめて聞く。
     */
    private fun applyDeferredReleaseGate(
        config: RelayCredentials.Config,
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        now: Long,
        date: String,
        isDrainPass: Boolean
    ): Boolean {
        val gate = Prefs.summaryReleaseGate(appContext) ?: return false
        if (!gate.isActive(now)) {
            Prefs.clearSummaryReleaseGate(appContext)
            return false
        }
        val decision = Prefs.earphoneQueueDecision(appContext)
        if (decision == "summary") return false
        // 予備側が置いた確認回し分の開始待ちを所有者が受ける。
        // 「保留」と答えた後（decision=hold）は聞き直さず、
        // 保留集合に残して次の遷移確認に任せる。ただし確認
        // トリガーが繰り越されている保留復帰では開始する
        // (sub 4045)。
        if (!isDrainPass &&
            (!gate.joinHeld ||
                synchronized(audibleLock) {
                    pendingQueueTrigger
                } != null) &&
            decision in setOf(
                "none", "play", "discard", "hold", null) &&
            Prefs.summaryReleasePromptPending(appContext)
        ) {
            val held = Prefs.earphoneQueueHeldIds(appContext)
            Prefs.setSummaryReleasePromptPending(appContext, false)
            if (held.isNotEmpty()) {
                startQueuePromptSession(
                    VoiceAutoplayLogic.QueuePromptTrigger
                        .AUDIBLE_RESTORED,
                    held.toList(), now, date)
                synchronized(audibleLock) {
                    pendingQueueTrigger = null
                }
                recordDiagnostic(
                    "要約後の保留${held.size}件を確認へ回した")
                return true
            }
        }
        val heldIds = Prefs.earphoneQueueHeldIds(appContext)
        val approvedIds = Prefs.queueApprovedIds(appContext)
        val candidates = VoiceAutoplayLogic
            .pendingNormalClips(clips, playedIds)
            .filter { it.id !in heldIds && it.id !in approvedIds }
        if (candidates.isEmpty()) return false
        val plan = VoiceAutoplayLogic.planDeferredRelease(
            candidates, heldIds, approvedIds,
            gate.watermarkMs, now, gate.budgetClips, gate.budgetMs,
            // sub 5260: 新着枠と到着上限を渡す。ゲート作成後の
            // 到着は計画対象外で通常の新着として流れる。
            freshAfterMs = if (gate.freshAfterMs > 0L) {
                gate.freshAfterMs
            } else {
                gate.watermarkMs
            },
            freshBudgetClips = gate.freshBudgetClips,
            freshBudgetMs = gate.freshBudgetMs,
            deferredUntilMs = gate.cutoffMs)
        if (plan.isEmpty) return false
        for (id in plan.foldedIds + plan.duplicateIds) {
            Prefs.addVoicePlayedClipId(appContext, id)
            Prefs.removeVoiceEarphoneHoldClipId(appContext, id)
            if (!ack(config, id)) addPendingAck(config, id)
        }
        if (plan.autoIds.isNotEmpty()) {
            Prefs.addQueueApprovedIds(appContext, plan.autoIds)
            Prefs.setSummaryReleaseGate(
                appContext,
                gate.copy(
                    budgetClips = maxOf(
                        0,
                        gate.budgetClips - plan.autoBacklogClips),
                    budgetMs = maxOf(
                        0L, gate.budgetMs - plan.autoBacklogMs),
                    freshBudgetClips = maxOf(
                        0,
                        gate.freshBudgetClips - plan.autoFreshClips),
                    freshBudgetMs = maxOf(
                        0L, gate.freshBudgetMs - plan.autoFreshMs)))
        }
        if (plan.promptIds.isNotEmpty()) {
            // sub 4045: 確認トリガーが繰り越されている間は、
            // 保留復帰（joinHeld）でも保留へ合流させるだけで
            // 終わらせず、確認セッションへ回す。
            val triggerCarried = synchronized(audibleLock) {
                pendingQueueTrigger
            } != null
            when {
                decision == "pending" -> {
                    mergeIntoPendingQueuePrompt(plan.promptIds, now)
                    synchronized(audibleLock) {
                        pendingQueueTrigger = null
                    }
                }
                gate.joinHeld && !triggerCarried ->
                    Prefs.setEarphoneQueueDecision(
                        appContext,
                        Prefs.earphoneQueueDecisionDate(appContext)
                            ?: date,
                        decision ?: "hold",
                        heldIds + plan.promptIds,
                        lastAnswerAtMs = now)
                !isDrainPass &&
                    decision in setOf(
                        "none", "play", "discard", "hold", null) -> {
                    // 保留復帰で原文が保留集合に残っている場合は
                    // 原文も含めて確認対象にする。
                    val promptIds = if (gate.joinHeld) {
                        (heldIds + plan.promptIds).distinct()
                    } else {
                        plan.promptIds
                    }
                    startQueuePromptSession(
                        VoiceAutoplayLogic.QueuePromptTrigger
                            .AUDIBLE_RESTORED,
                        promptIds, now, date)
                    synchronized(audibleLock) {
                        pendingQueueTrigger = null
                    }
                }
                else -> {
                    // 予備側の確認回し分。保留集合へ入れて所有者の
                    // 確認開始を待つ（decision は変えない）。
                    Prefs.setEarphoneQueueDecision(
                        appContext,
                        Prefs.earphoneQueueDecisionDate(appContext)
                            ?: date,
                        decision ?: "none",
                        heldIds + plan.promptIds)
                    Prefs.setSummaryReleasePromptPending(
                        appContext, true)
                }
            }
        }
        summaryMetrics?.onReleasePlan(plan)
        recordDiagnostic(
            "要約後の保留放出: 自動${plan.autoIds.size}件・" +
                "確認回し${plan.promptIds.size}件" +
                "（期限切れ${plan.expiredIds.size}件）・" +
                "畳み込み${plan.foldedIds.size}件・" +
                "重複${plan.duplicateIds.size}件")
        return true
    }

    /**
     * 1本をダウンロードして再生し、再生済み・ack・イヤホン保留を畳む。
     * DONE=次へ進んでよい、SKIP_CLIP=このクリップだけ飛ばして
     * 後続を試してよい、STOP=条件が外れたので止める (sub 3611)。
     */
    private fun playAndSettle(
        config: RelayCredentials.Config,
        clip: VoiceClip
    ): PlaySettleResult {
        // 要約計測の開始時点 (sub 4030)。取得開始で近似する。
        val summaryAttemptStartMs = System.currentTimeMillis()
        val file = downloadClip(config, clip)
        if (file == null) {
            recordDiagnostic("音声ファイルの取得に失敗")
            return PlaySettleResult.SKIP_CLIP
        }
        // v3.9.110 (sub 3535): 溜まった分の前には作成時刻の
        // アナウンスを直列で流す。アナウンス中に中止・イヤホン
        // 切断・条件喪失が起きたら本体は流さず、その結果で畳む
        // （中止した分は流し直さず、切断分はイヤホン待ちへ）。
        // アナウンスが用意できていない時は飛ばして本体を流す。
        if (VoiceAutoplayLogic.isSummaryRelatedClip(clip)) {
            metricsFor(Prefs.summaryRequestId(appContext))
                .onClipStart(
                    VoiceAutoplayLogic.isSummaryFillerClip(clip),
                    summaryAttemptStartMs)
        }
        val announceOutcome = playTimeAnnouncementIfNeeded(config, clip)
        val outcome = announceOutcome ?: playBlocking(clip, file)
        if (VoiceAutoplayLogic.isSummaryRelatedClip(clip) &&
            outcome.result == PlayResult.COMPLETED
        ) {
            metricsFor(Prefs.summaryRequestId(appContext))
                .onClipEnd(
                    VoiceAutoplayLogic.isSummaryFillerClip(clip),
                    System.currentTimeMillis())
        }
        file.delete()
        val progressSec = outcome.progressMs / 1000
        val isTarget = VoiceAutoplayLogic.isGreetingClip(clip) ||
            VoiceAutoplayLogic.isQueuePromptClip(clip)
        // sub 3663: 要約・繋ぎ声は中断・エラーで再生済みにしない。
        // 完了か明示的中止だけ消費し、それ以外は再試行に残す。
        val isSummaryRelated =
            VoiceAutoplayLogic.isSummaryRelatedClip(clip)
        val markPlayed = outcome.result == PlayResult.COMPLETED ||
            outcome.userAborted ||
            (!isSummaryRelated && outcome.markPlayedEligible &&
                VoiceAutoplayLogic.shouldMarkPlayedOnInterrupt(
                    outcome.progressMs, clip.durationMs,
                    outcome.earphoneDisconnected
                ))
        // 挨拶・プロンプトはXM5切断で止めても通常のイヤホン保留には
        // 入れない（DT01等で鳴らさないため）。pendingが残るので
        // XM5再接続時に改めて判定する。
        val holdUntilEarphones = !isTarget &&
            outcome.result != PlayResult.COMPLETED &&
            VoiceAutoplayLogic.shouldHoldClipUntilEarphones(
                outcome.earphoneDisconnected
            )
        // ドライブ発話は間隔・総量の材料として記録する。イヤホン
        // 切断で保留して流し直す分は、流し直しを間隔で塞がないよう
        // ここでは数えない (sub 3679)。
        if (VoiceAutoplayLogic.isDriveClip(clip) && !holdUntilEarphones &&
            (outcome.result == PlayResult.COMPLETED ||
                outcome.progressMs > 0L)
        ) {
            val heardMs = if (outcome.result == PlayResult.COMPLETED) {
                maxOf(outcome.progressMs, clip.durationMs)
            } else {
                outcome.progressMs
            }
            Prefs.recordDriveSpeech(
                appContext, System.currentTimeMillis(), heardMs
            )
        }
        if (holdUntilEarphones) {
            Prefs.addVoiceEarphoneHoldClipId(appContext, clip.id)
        } else if (markPlayed) {
            Prefs.removeVoiceEarphoneHoldClipId(appContext, clip.id)
        }
        lastPlayResult = when (outcome.result) {
            PlayResult.COMPLETED -> "再生完了（${progressSec}秒）"
            PlayResult.INTERRUPTED ->
                "中断: ${outcome.reason}（${progressSec}秒まで再生）" +
                    when {
                        outcome.userAborted -> "・中止した分は流し直さず残りを保留"
                        markPlayed -> "・再生済み扱いで流し直さない"
                        holdUntilEarphones -> "・イヤホンがつながるまで保留"
                        else -> "・次回再試行"
                    }
            PlayResult.ERROR ->
                "再生エラー: ${outcome.reason}（${progressSec}秒まで再生）" +
                    if (markPlayed) "・再生済み扱いで流し直さない"
                    else "・次回再試行"
            PlayResult.NOT_STARTED -> "開始できなかった: ${outcome.reason}・次回再試行"
        }
        recordDiagnostic("再生結果を記録")
        // sub 4101: 要約が音声フォーカス喪失で止まった場合は
        // クリップ失敗にしない（failedClipIds に入れると期待
        // パート欠落扱いで後続も止まる）。他メディア終了後の
        // 次周期で同じパートから再開する。上限まで止まり
        // 続けたら要約を保留へ戻して通常音声を解放する。
        if (isSummaryRelated && outcome.focusBlocked &&
            !outcome.userAborted) {
            val requestId = Prefs.summaryRequestId(appContext)
            val nowMs = System.currentTimeMillis()
            if (summaryFocusBlockedRequestId != requestId ||
                summaryFocusBlockedSinceMs <= 0L) {
                summaryFocusBlockedRequestId = requestId
                summaryFocusBlockedSinceMs = if (
                    outcome.focusBlockedLong) {
                    nowMs - VoiceAutoplayLogic
                        .SUMMARY_FOCUS_BLOCK_TIMEOUT_MS
                } else {
                    nowMs
                }
            }
            showSummaryWaitNotification()
            if (VoiceAutoplayLogic.isSummaryFocusBlockTimedOut(
                    summaryFocusBlockedSinceMs, nowMs)) {
                summaryFocusBlockedSinceMs = 0L
                summaryFocusBlockedRequestId = null
                // 墓標で同じ要約の再採用を止め、原文は保留へ。
                Prefs.setSummaryTombstone(appContext, requestId)
                revertSummaryToHold(
                    nowMs,
                    "他メディアで音声フォーカスが戻らないため" +
                        "要約を保留へ戻した")
                cancelPlaybackNotification()
            } else {
                recordDiagnostic(
                    "他メディア優先で要約を一時停止中" +
                        "（終わったら続きから再生）")
                // 再試行は通常ポーリング（15秒）に任せる。
                // 3秒間隔でフォーカスを取りに行かない。
            }
            return PlaySettleResult.STOP
        }
        if (isSummaryRelated && outcome.result ==
            PlayResult.COMPLETED) {
            summaryFocusBlockedSinceMs = 0L
            summaryFocusBlockedRequestId = null
        }
        if (!markPlayed) {
            // イヤホン切断・中止は条件が外れたので止める。
            // 取得済みファイルの再生エラー等はこのクリップだけ
            // 飛ばして後続を試す（先頭で詰まらせない、sub 3611）。
            return if (outcome.earphoneDisconnected || outcome.userAborted ||
                outcome.stopQueue
            ) {
                PlaySettleResult.STOP
            } else {
                PlaySettleResult.SKIP_CLIP
            }
        }
        Prefs.addVoicePlayedClipId(appContext, clip.id)
        // 承認IDは再生済みで畳む。予備がある間は不在掃除をしない
        // ため、ここで消さないと承認集合が増え続ける（v4.0.5）。
        val approvedNow = Prefs.queueApprovedIds(appContext)
        if (clip.id in approvedNow) {
            Prefs.setQueueApprovedIds(appContext, approvedNow - clip.id)
        }
        // 朝ブリーフィングは保留集合に入れない (sub 5406)。
        // 旧版で通常クリップとして保留に入っていた分も、再生
        // できたら保留から外して確認件数に残さない。
        if (VoiceAutoplayLogic.isMorningClip(clip)) {
            val heldNow = Prefs.earphoneQueueHeldIds(appContext)
            val decisionNow = Prefs.earphoneQueueDecision(appContext)
            val decisionDateNow =
                Prefs.earphoneQueueDecisionDate(appContext)
            if (clip.id in heldNow && decisionNow != null &&
                decisionDateNow != null) {
                Prefs.setEarphoneQueueDecision(
                    appContext, decisionDateNow, decisionNow,
                    heldNow - clip.id)
            }
        }
        if (VoiceAutoplayLogic.isSummaryClip(clip)) {
            // ackで一覧から消えても完了判定できるよう進捗を残す。
            Prefs.recordSummaryProgress(
                appContext, clip.summaryRequestId,
                clip.summaryPart, clip.summaryTotal
            )
        }
        if (!ack(config, clip.id)) {
            addPendingAck(config, clip.id)
        }
        return if (outcome.result == PlayResult.COMPLETED || isTarget ||
            outcome.userAborted
        ) {
            PlaySettleResult.DONE
        } else {
            PlaySettleResult.STOP
        }
    }

    private fun musicVolumeZero(): Boolean =
        audioManager != null &&
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0

    private fun inCall(): Boolean =
        audioManager != null && audioManager.mode != AudioManager.MODE_NORMAL

    /** LINE等のVoIP通話中か。着信中・通常電話は含めない (sub 5550)。 */
    private fun inCommunication(): Boolean =
        audioManager?.mode == AudioManager.MODE_IN_COMMUNICATION

    private fun hasTargetEarphone(): Boolean =
        VoiceAutoplayLogic.hasTargetEarphone(
            outputDevices(), Prefs.earphoneStartDevices(appContext)
        )

    /**
     * 挨拶・件数プロンプトを今鳴らしてよいか（sub 3434）。
     * XM5接続が必須でスピーカーでは鳴らさない。マナー・おやすみは
     * イヤホン経路なので止めない。通話中と音量0だけ保留する。
     */
    /** 挨拶シーケンス中かを Prefs 再読で判定する（古いスナップショット回避）。 */
    private fun greetingSequenceBlockingNow(now: Long): Boolean {
        val date = VoiceAutoplayLogic.serviceDate(now)
        return hasTargetEarphone() &&
            VoiceAutoplayLogic.isGreetingSequenceBlocking(
                Prefs.isEarphoneStartEnabled(appContext),
                Prefs.earphoneStartPendingDate(appContext),
                Prefs.earphoneStartCompletedDate(appContext),
                date,
                Prefs.earphoneStartConnectedAtMs(appContext), now,
                Prefs.earphoneStartDelaySec(appContext),
                attemptCount =
                    if (Prefs.earphoneStartAttemptDate(appContext) == date) {
                        Prefs.earphoneStartAttemptCount(appContext)
                    } else {
                        0
                    },
                suppressDate =
                    Prefs.summarySuppressGreetingPromptDate(appContext)
            )
    }

    /** 通話中例外が効いているか (sub 5550)。 */
    private fun callExceptionActive(): Boolean =
        inCommunication() && Prefs.isDriveActive(appContext) &&
            hasEarphones()

    private fun canPlayTargetClip(): Boolean =
        started && Prefs.isVoiceAutoplayEnabled(appContext) &&
            Prefs.isEarphoneStartEnabled(appContext) &&
            hasTargetEarphone() &&
            (!inCall() || (Prefs.isDriveActive(appContext) &&
                inCommunication())) &&
            (callExceptionActive() || !musicVolumeZero())

    private fun checkQueuePromptTimeout(
        config: RelayCredentials.Config?,
        date: String,
        now: Long
    ) {
        synchronized(promptLock) {
            checkQueuePromptTimeoutLocked(config, date, now)
        }
    }

    private fun checkQueuePromptTimeoutLocked(
        config: RelayCredentials.Config?,
        date: String,
        now: Long
    ) {
        if (Prefs.earphoneQueueDecision(appContext) != "pending") return
        // sub 3657: 無回答タイムアウトは提示時点から数える。
        // sub 4045: 提示は提示試行時点で記録する（通知無効でも
        // 進む）。未提示のまま上限を超えたら保留へ倒して
        // 再発火させ、pending の永久固着を防ぐ。挨拶シーケンス
        // 中はどちらも進めない (sub 3518)。
        val sessionId = Prefs.queuePromptSessionId(appContext)
        val shown = sessionId != null &&
            Prefs.queuePromptShownSessionId(appContext) == sessionId
        val startedAt = Prefs.earphoneQueuePromptStartedAtMs(appContext)
        val action = VoiceAutoplayLogic.queuePromptTimeoutAction(
            Prefs.earphoneQueueDecision(appContext), shown,
            startedAt, now, greetingSequenceBlockingNow(now))
        if (action == VoiceAutoplayLogic.QueuePromptTimeoutAction.NONE) {
            return
        }
        val promptDate = Prefs.earphoneQueuePromptDate(appContext) ?: date
        val refire = action == VoiceAutoplayLogic
            .QueuePromptTimeoutAction.UNPRESENTED_HOLD_REFIRE
        // 無回答の既定は保留。勝手に流したり破棄したりしない。
        Prefs.setEarphoneQueueDecision(
            appContext, promptDate, "hold",
            // 再発火分は同じセット抑制で食わせない。
            lastAnswerAtMs = if (refire) {
                now - VoiceAutoplayLogic
                    .QUEUE_PROMPT_SAME_SET_COOLDOWN_MS
            } else {
                now
            })
        cancelQueuePromptNotification()
        if (refire &&
            (Prefs.earphoneQueueHeldIds(appContext).isNotEmpty() ||
                Prefs.pendingGateSummaryRequestId(appContext) != null)
        ) {
            synchronized(audibleLock) {
                pendingQueueTrigger = VoiceAutoplayLogic
                    .QueuePromptTrigger.AUDIBLE_RESTORED
            }
            // sub 5260: 対象は保留分だけ。新着は流す。
            Prefs.setBacklogWindowStartMs(appContext, now)
        }
        if (config != null && queuePromptTrigger() ==
            VoiceAutoplayLogic.QueuePromptTrigger.GREETING
        ) {
            sendEarphoneEvent(
                config, "queue_answer", promptDate, startedAt,
                pendingCount = Prefs.earphoneQueuePromptCount(appContext),
                answer = "hold", extraSeed = "timeout"
            )
        }
        recordDiagnostic(
            if (refire) {
                "溜まった音声の確認が未提示のまま固着したため" +
                    "保留へ倒して再発火"
            } else {
                "溜まった音声の確認は無回答のため保留"
            })
    }

    /**
     * 要約リクエストを中継へ送る（sub 3652）。read key で
     * POST /voice/summary-requests へ {id, session_id, clip_ids,
     * trigger} を送る。旧Worker（口なし）や通信失敗では false を
     * 返し、呼び出し側が pendingSummaryRequest として保持して
     * 再試行する。同ID再送は中継側で冪等。
     */
    private fun sendSummaryRequest(
        config: RelayCredentials.Config,
        requestId: String,
        sessionId: String?,
        clipIds: Collection<String>,
        trigger: String
    ): Boolean {
        return try {
            val body = JSONObject()
                .put("id", requestId)
                .put("session_id", sessionId ?: "")
                .put("clip_ids", JSONArray(clipIds.toList()))
                .put("trigger", trigger)
            val connection = openConnection(
                config, VoiceAutoplayLogic.summaryRequestsPath()
            )
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
                connection.responseCode in 200..299
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 要約リクエストの状態を取得する（sub 3652、v4.0.41 で
     * status と確定パート数 final_part_count の両方を返す形へ）。
     * 旧Worker・通信失敗・想定外応答では status / finalPartCount
     * とも null を返し、完了判定は確定数不明の保険（total /
     * 60秒猶予）へ倒す。取得は SUMMARY_STATUS_INTERVAL_MS
     * （要約待ちの3秒ポーリングと同じ間隔）に抑え、失敗した分も
     * その間隔で再取得する。キャッシュは現行リクエストID一致の
     * 時だけ使う。
     * v4.0.64: 応答に total_parts / generated_parts があれば
     * 進捗表示用の記録へ取り込む（大きい方を残し後ろへ
     * 戻さない。Prefs.updateSummaryProgress が保証する）。
     * 欠落・null の旧中継・予備中継では何も記録せず、表示は
     * クリップ側で数える従来の数え方へ戻る。完了判定
     * （final_part_count 等）には触らない。
     */
    private fun fetchSummaryStatus(
        config: RelayCredentials.Config,
        requestId: String,
        now: Long
    ): VoiceAutoplayLogic.SummaryRequestStatus {
        val cached = lastSummaryStatus
        // v4.0.65: 3秒間隔は生成中だけ。生成完了後は15秒。
        val intervalMs = VoiceAutoplayLogic
            .summaryStatusIntervalMs(
                Prefs.summaryGeneratedParts(appContext),
                Prefs.summaryTotal(appContext),
                cached?.status == "done")
        if (cached != null &&
            lastSummaryStatusRequestId == requestId &&
            now - lastSummaryStatusAtMs < intervalMs
        ) {
            return cached
        }
        val result = try {
            val connection = openConnection(
                config, VoiceAutoplayLogic.summaryRequestPath(requestId)
            )
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    VoiceAutoplayLogic.SummaryRequestStatus(null, null)
                } else {
                    val body = connection.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0
                        while (total < buffer.size) {
                            val read = input.read(
                                buffer, total, buffer.size - total)
                            if (read < 0) break
                            total += read
                        }
                        String(buffer, 0, total, Charsets.UTF_8)
                    }
                    VoiceAutoplayLogic.parseSummaryRequestStatus(body)
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            VoiceAutoplayLogic.SummaryRequestStatus(null, null)
        }
        lastSummaryStatus = result
        lastSummaryStatusRequestId = requestId
        lastSummaryStatusAtMs = now
        if (result.totalParts != null ||
            result.generatedParts != null) {
            var changed = Prefs.updateSummaryProgress(
                appContext, requestId,
                result.generatedParts ?: 0,
                result.totalParts ?: 0)
            // v4.0.65: 表示総数は確定パート数へ合わせる。
            val finalCount = result.finalPartCount
            if (finalCount != null &&
                Prefs.alignSummaryTotalToFinal(
                    appContext, requestId, finalCount)) {
                changed = true
            }
            if (changed) onQueuePromptChanged()
        }
        return result
    }

    /** 送信未了の要約リクエストを再送する（sub 3652）。 */
    private fun retryPendingSummaryRequest(config: RelayCredentials.Config) {
        if (!Prefs.summaryPendingSend(appContext)) return
        // 送信失敗が続く時に再生ループを塞がないよう間隔を空ける。
        val now = System.currentTimeMillis()
        if (now - lastSummarySendAttemptMs <
            SUMMARY_SEND_RETRY_INTERVAL_MS) {
            return
        }
        lastSummarySendAttemptMs = now
        val requestId = Prefs.summaryRequestId(appContext) ?: return
        val sent = sendSummaryRequest(
            config, requestId,
            Prefs.summarySessionId(appContext),
            Prefs.earphoneQueueHeldIds(appContext),
            queuePromptTrigger().name.lowercase(Locale.ROOT)
        )
        if (sent) {
            Prefs.setSummaryPendingSend(appContext, requestId, false)
            recordDiagnostic("要約リクエストを送信")
        }
    }

    /**
     * 要約を諦めて原文を保留へ戻す（sub 3652）。原文は消さず、
     * 次回遷移で改めて確認を出す。要約状態だけクリアする。
     */
    private fun revertSummaryToHold(now: Long, reason: String) {
        synchronized(promptLock) {
            if (Prefs.earphoneQueueDecision(appContext) != "summary") return
            val date = Prefs.earphoneQueueDecisionDate(appContext)
                ?: VoiceAutoplayLogic.serviceDate(now)
            val summaryStartedAtMs =
                Prefs.summaryStartedAtMs(appContext)
            Prefs.clearSummaryRequest(appContext)
            // heldIds はそのまま保持し、保留として残す。
            Prefs.setEarphoneQueueDecision(
                appContext, date, "hold", lastAnswerAtMs = now)
            // 要約を聞いていないので畳み込みはしない
            // (watermark=0)。ただし要約中に溜まった新着が
            // 保留復帰と同時に一斉に流れるのは防ぎ、予算超過・
            // 期限切れ・重複は原文の保留へ合流させる (sub 4031)。
            // sub 4045: 要約中に再接続していたら後回し分は
            // 自動放出せず確認へ回す（予算0）。
            val budgets = VoiceAutoplayLogic.summaryReleaseBudgets(
                summaryReconnectDeferred,
                suppressFresh = summaryFreshReleaseSuppressed)
            Prefs.setSummaryReleaseGate(
                appContext,
                VoiceAutoplayLogic.SummaryReleaseGate(
                    watermarkMs = 0L,
                    budgetClips = budgets.backlogClips,
                    budgetMs = budgets.backlogMs,
                    untilMs = now +
                        VoiceAutoplayLogic.SUMMARY_RELEASE_GATE_MS,
                    joinHeld = true,
                    // sub 5260: 畳み込みはしないが、要約中に
                    // 届いた新着は新着枠でそのまま流す。
                    freshAfterMs = summaryStartedAtMs,
                    cutoffMs = now,
                    freshBudgetClips = budgets.freshClips,
                    freshBudgetMs = budgets.freshMs))
            summaryReconnectDeferred = false
            summaryFreshReleaseSuppressed = false
            // 保留残があり聞こえる状態なら確認を必ず再発火させる。
            // sub 5394: 要約中に記録した復帰要約（確認待ち）だけ
            // でも再発火させる（原文0件で放置しない）。
            if ((Prefs.earphoneQueueHeldIds(appContext)
                    .isNotEmpty() ||
                    Prefs.pendingGateSummaryRequestId(appContext) !=
                    null) &&
                currentDecision() ==
                VoiceAutoplayLogic.Decision.PLAY
            ) {
                synchronized(audibleLock) {
                    pendingQueueTrigger = VoiceAutoplayLogic
                        .QueuePromptTrigger.AUDIBLE_RESTORED
                }
                // sub 5260: 対象は原文保留だけ。要約中の新着は
                // 放出ゲートの新着枠で流す。
                Prefs.setBacklogWindowStartMs(appContext, now)
            }
            lastSummaryStatus = null
            lastSummaryStatusRequestId = null
            cancelQueuePromptNotification()
            cancelPlaybackNotification()
            summaryFocusBlockedSinceMs = 0L
            summaryFocusBlockedRequestId = null
            handler.removeCallbacks(summaryWaitRunnable)
            summaryMetrics?.onWaitEnd(now)
            recordDiagnostic(reason)
        }
    }

    /** 15分タイムアウトだけの判定（取得・声オンオフと独立、sub 3652）。 */
    private fun checkSummaryTimeoutOnly(now: Long) {
        // sub 4845: 手動一時停止中は要約の時計を止める。
        if (Prefs.isVoiceManualPaused(appContext)) return
        if (Prefs.earphoneQueueDecision(appContext) != "summary") return
        val total = Prefs.summaryTotal(appContext)
        if (total > 0 && Prefs.summaryPlayedPart(appContext) >= total) {
            return
        }
        val startedAt = Prefs.summaryStartedAtMs(appContext)
        val graceUntil = Prefs.summaryTimeoutGraceUntilMs(
            appContext, Prefs.summaryRequestId(appContext))
        if (Prefs.summaryRequestId(appContext) == null ||
            startedAt <= 0L ||
            (now >= graceUntil &&
                VoiceAutoplayLogic.isSummaryTimedOut(startedAt, now))
        ) {
            revertSummaryToHold(now, "要約が完了しないため原文を保留へ戻した")
        }
    }

    /**
     * 要約の失敗・タイムアウト判定（sub 3652）。
     * 保留へ戻したら true。状態取得に失敗した場合は
     * タイムアウト判定のみで進める。
     */
    private fun checkSummaryRevert(
        config: RelayCredentials.Config,
        now: Long,
        audible: Boolean = false
    ): Boolean {
        if (Prefs.earphoneQueueDecision(appContext) != "summary") {
            return false
        }
        val requestId = Prefs.summaryRequestId(appContext)
        if (requestId == null) {
            revertSummaryToHold(now, "要約状態が無いため原文を保留へ戻した")
            return true
        }
        // 最終パートまで聞き終えていたら、片付け前にタイムアウトで
        // 保留へ戻さない（完了判定は再生側で行う）。v4.0.41:
        // 確定パート数の取得待ち・確定数不明の保険判定の間も、
        // 聞き終えた要約の原文を保留へ戻して二重に聞かせない
        // ため、この倒し方は残す。
        val total = Prefs.summaryTotal(appContext)
        if (total > 0 && Prefs.summaryPlayedPart(appContext) >= total) {
            return false
        }
        // 送信未了の間は中継にリクエストが無いので状態は聞かない。
        val status = if (Prefs.summaryPendingSend(appContext)) {
            null
        } else {
            fetchSummaryStatus(config, requestId, now).status
        }
        val graceUntil = Prefs.summaryTimeoutGraceUntilMs(
            appContext, requestId)
        if (status != "failed" && now < graceUntil) return false
        if (VoiceAutoplayLogic.shouldRevertSummary(
                status, Prefs.summaryStartedAtMs(appContext), now,
                lastProgressAtMs =
                    Prefs.summaryLastProgressAtMs(appContext),
                audible = audible)
        ) {
            revertSummaryToHold(
                now,
                when {
                    status == "failed" ->
                        "要約生成に失敗したため原文を保留へ戻した"
                    Prefs.summaryStartedAtMs(appContext) <= 0L ->
                        "要約の開始記録が無いため原文を保留へ戻した"
                    audible && VoiceAutoplayLogic.isSummaryStalled(
                        Prefs.summaryLastProgressAtMs(appContext),
                        now) ->
                        "要約パートの進捗が止まったため原文を保留へ戻した"
                    else ->
                        "要約が完了しないため原文を保留へ戻した"
                }
            )
            return true
        }
        return false
    }

    /**
     * パート一覧取得失敗時に done 猶予の起点を消す
     * (v4.0.41 確認点①)。未再生有無が不明な観測では猶予を
     * 進めず、復旧後の観測から数え直す。要約中でなければ
     * 何もしない。
     */
    private fun resetSummaryDoneGraceOnClipsFetchFailure(now: Long) {
        if (Prefs.earphoneQueueDecision(appContext) != "summary") {
            return
        }
        val requestId = Prefs.summaryRequestId(appContext) ?: return
        val previousDoneFirstSeenAtMs =
            Prefs.summaryDoneFirstSeenAtMs(appContext, requestId)
        val doneFirstSeenAtMs = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                previousDoneFirstSeenAtMs,
                status = null, hasUnplayedSummaryPart = false,
                nowMs = now, clipsFetchFailed = true)
        if (doneFirstSeenAtMs != previousDoneFirstSeenAtMs) {
            Prefs.setSummaryDoneFirstSeenAtMs(
                appContext, requestId, doneFirstSeenAtMs)
        }
    }

    /**
     * 要約を全部聞き終えていたら原文を片付ける（sub 3652）。
     * 原文 heldIds は再生済み記録＋deleteClip で消し、
     * decision=none・heldIds空・要約状態クリアにする。
     * 片付けたら true。
     */
    private fun checkSummaryComplete(
        config: RelayCredentials.Config,
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        now: Long
    ): Boolean {
        if (Prefs.earphoneQueueDecision(appContext) != "summary") {
            return false
        }
        val requestId = Prefs.summaryRequestId(appContext) ?: return false
        // 完了で開始記録が消える前に計測を掴む (sub 4030)。
        val metrics = metricsFor(requestId)
        // v4.0.5 P1-2: 予備側に未再生パートが残っている間は完了に
        // しない。主側一覧だけ見て原文を片付けると、予備側パートが
        // 孤児化して二度と再生されない。
        val hasUnplayed = VoiceAutoplayLogic.hasUnplayedSummaryPart(
            clips, playedIds, requestId) || drainHasUnplayedSummaryPart
        val playedPart = Prefs.summaryPlayedPart(appContext)
        val total = Prefs.summaryTotal(appContext)
        // v4.0.41: 現行リクエストの status と確定パート数を
        // 取得する。クリップ側 total 到達でも状態を聞かずに
        // 完了にはしない（確定数が total より多い場合は確定数が
        // 正で、未再生の後続を墓標で弾かないため）。確定数が
        // 来ない旧中継では total / 60秒猶予の保険で完了する。
        val fetchedStatus = if (Prefs.summaryPendingSend(appContext)) {
            VoiceAutoplayLogic.SummaryRequestStatus(null, null)
        } else {
            fetchSummaryStatus(config, requestId, now)
        }
        // v4.0.42: 確定数は依頼IDごとに Prefs 保持する。
        // 観測が null（予備・旧中継・取得失敗・送信未了）でも
        // 保持済み確定数を消さず、それを正として判定する。
        val effectiveFinalPartCount =
            Prefs.recordSummaryFinalPartCount(
                appContext, requestId, fetchedStatus.finalPartCount)
        val summaryStatus = fetchedStatus.copy(
            finalPartCount = effectiveFinalPartCount)
        // done 猶予の起点を観測ごとに更新して永続化する
        // （再起動またぎ可）。ここは clips 取得成功後の観測で、
        // 一覧取得失敗時は呼び出し側で起点を消している
        // （確認点①）。
        val previousDoneFirstSeenAtMs =
            Prefs.summaryDoneFirstSeenAtMs(appContext, requestId)
        val doneFirstSeenAtMs = VoiceAutoplayLogic
            .summaryDoneFirstSeenAfterObservation(
                previousDoneFirstSeenAtMs,
                summaryStatus.status, hasUnplayed, now)
        if (doneFirstSeenAtMs != previousDoneFirstSeenAtMs) {
            Prefs.setSummaryDoneFirstSeenAtMs(
                appContext, requestId, doneFirstSeenAtMs)
        }
        if (!VoiceAutoplayLogic.isSummaryComplete(
                playedPart, total, hasUnplayed, summaryStatus.status,
                summaryStatus.finalPartCount,
                doneFirstSeenAtMs = doneFirstSeenAtMs, nowMs = now)
        ) {
            return false
        }
        val heldIds = Prefs.earphoneQueueHeldIds(appContext)
        // 放出ゲートのウォーターマーク用に開始時刻を掴む
        // (sub 4031)。clearSummaryRequest で消える前に読む。
        val summaryStartedAtMs = Prefs.summaryStartedAtMs(appContext)
        val date = Prefs.earphoneQueueDecisionDate(appContext)
            ?: VoiceAutoplayLogic.serviceDate(now)
        synchronized(promptLock) {
            if (Prefs.earphoneQueueDecision(appContext) != "summary" ||
                Prefs.summaryRequestId(appContext) != requestId
            ) {
                return false
            }
            Prefs.setSummaryTombstone(appContext, requestId)
            // v4.0.42: 確定数不明・空一覧・60秒猶予だけの完了は
            // 仮墓標にし、1番パート遅着を一度だけ救済する。
            if (VoiceAutoplayLogic.isProvisionalSummaryCompletion(
                    playedPart, total, hasUnplayed,
                    summaryStatus.status,
                    summaryStatus.finalPartCount,
                    doneFirstSeenAtMs = doneFirstSeenAtMs,
                    nowMs = now)) {
                Prefs.setSummaryProvisionalTombstone(
                    appContext, requestId)
            }
            // sub 5452: 完了直後に現れる未処理依頼（連鎖した
            // trailing）を採用しないための文脈として残す。
            Prefs.setLastSummaryCompletedAtMs(appContext, now)
            // 要約中に後回しにした挨拶が残っていたら、挨拶後
            // 確認を抑制する印を付ける (P1)。これが無いと挨拶
            // 完了直後に確認が発火し、溜まった通常音声が
            // 無回答の間ずっと保留になる。
            val today = VoiceAutoplayLogic.serviceDate(now)
            if (VoiceAutoplayLogic
                    .shouldSuppressGreetingPromptAfterSummary(
                        Prefs.earphoneStartPendingDate(appContext),
                        Prefs.earphoneStartCompletedDate(appContext),
                        today)) {
                Prefs.setSummarySuppressGreetingPromptDate(
                    appContext, today)
                Prefs.markEarphoneQueueGreetingPromptDate(
                    appContext, today)
            }
            for (id in heldIds) Prefs.addVoicePlayedClipId(appContext, id)
            Prefs.setQueueApprovedIds(
                appContext, Prefs.queueApprovedIds(appContext) - heldIds)
            Prefs.clearSummaryRequest(appContext)
            Prefs.setEarphoneQueueDecision(
                appContext, date, "none", emptySet(), lastAnswerAtMs = now)
            lastSummaryStatus = null
            lastSummaryStatusRequestId = null
        }
        // 原文は中継側の行も消す。失敗分は再試行対象に残す。
        for (id in heldIds) {
            if (!deleteClip(config, id)) {
                addPendingDeleteBothSides(id)
            } else {
                // 主側で消えても予備側に原文が残ることがある。
                standbyConfigProvider()?.let { addPendingDelete(it, id) }
            }
        }
        cancelQueuePromptNotification()
        cancelPlaybackNotification()
        summaryFocusBlockedSinceMs = 0L
        summaryFocusBlockedRequestId = null
        handler.removeCallbacks(summaryWaitRunnable)
        metrics.onComplete(now)
        // 要約中に溜まった通常クリップの一斉放出を防ぐ
        // (sub 4031)。次の周期から放出ゲートが畳み込み・
        // 重複・期限切れ・予算を判定し、残りは確認へ回す。
        // sub 4045: 要約中に再接続していたら後回し分は自動
        // 放出せず確認へ回す（予算0）。
        val budgets = VoiceAutoplayLogic.summaryReleaseBudgets(
            summaryReconnectDeferred,
            suppressFresh = summaryFreshReleaseSuppressed)
        summaryReconnectDeferred = false
        summaryFreshReleaseSuppressed = false
        Prefs.setSummaryReleaseGate(
            appContext,
            VoiceAutoplayLogic.SummaryReleaseGate(
                watermarkMs = summaryStartedAtMs,
                budgetClips = budgets.backlogClips,
                budgetMs = budgets.backlogMs,
                untilMs = now +
                    VoiceAutoplayLogic.SUMMARY_RELEASE_GATE_MS,
                joinHeld = false,
                freshAfterMs = summaryStartedAtMs,
                cutoffMs = now,
                freshBudgetClips = budgets.freshClips,
                freshBudgetMs = budgets.freshMs))
        // sub 5260: 後回し分が残っていても確認トリガーは
        // 立てない。超過分は放出ゲート自身が確認セッションを
        // 開始し、新着はそのまま流れる。トリガーを立てると
        // ゲート期限後に同じ保留を聞き直す経路になる。
        recordDiagnostic("要約を再生完了し原文${heldIds.size}件を片付けた")
        return true
    }

    /**
     * 通知ボタンの回答（sub 3434、要約は sub 3652）。流す=保留解除して
     * 承認済みにし、聞こえない間に答えた場合も次の遷移で聞き直さない。
     * 要約=原文を保留したまま要約リクエストを送る。保留=保留維持
     * （無回答タイムアウトと中止用）。破棄=対象を再生済み扱いにしてack。
     * 挨拶直後の回答だけ中継へ記録する。
     */
    fun handleQueuePromptAnswer(answer: String, sessionKey: String?) {
        synchronized(promptLock) {
            handleQueuePromptAnswerLocked(answer, sessionKey)
        }
    }

    private fun handleQueuePromptAnswerLocked(answer: String, sessionKey: String?) {
        val session = Prefs.queuePromptSessionId(appContext)
        val date = Prefs.earphoneQueueDecisionDate(appContext)
            ?: VoiceAutoplayLogic.serviceDate(System.currentTimeMillis())
        if (Prefs.earphoneQueueDecision(appContext) != "pending") return
        // セッションが一致しない古い通知の回答は無視する。
        // 旧版の通知（日付入り）だけ日付一致で受ける。
        if (sessionKey != null && sessionKey != session &&
            sessionKey != Prefs.earphoneQueuePromptDate(appContext)
        ) {
            return
        }
        val promptStartedAtMs =
            Prefs.earphoneQueuePromptStartedAtMs(appContext)
        val playedIds = Prefs.voicePlayedClipIds(appContext).toSet()
        val knownPendingIds = (
            lastOwnerPendingNormalCreatedAtMs +
                lastDrainPendingNormalIds
            ).filter { (id, createdAtMs) ->
                id !in playedIds &&
                    (promptStartedAtMs <= 0L ||
                        createdAtMs <= promptStartedAtMs)
            }.keys
        // sub 4106: 合流ポーリングの直後に届いた確認対象分も、
        // 回答の対象に含める。確認開始後の新着は含めない。
        val heldIds = Prefs.earphoneQueueHeldIds(appContext) +
            knownPendingIds
        val now = System.currentTimeMillis()
        // sub 5394: 確認に復帰要約が含まれている場合の扱い。
        // 「要約」は既存依頼を採用、「流す」「キュー削除」は
        // 要約を辞退として墓標化、「保留」は依頼を残す。
        val gateRequestId =
            Prefs.pendingGateSummaryRequestId(appContext)
        val gateAction = VoiceAutoplayLogic.gateSummaryAnswerAction(
            answer, gateRequestId,
            Prefs.summaryTombstoneIds(appContext).toSet(),
            Prefs.summaryProvisionalTombstoneIds(appContext)
                .toSet())
        val adoptedGateSummary = gateAction ==
            VoiceAutoplayLogic.GateSummaryAnswerAction.ADOPT_EXISTING
        when (answer) {
            "play" -> {
                if (gateAction == VoiceAutoplayLogic
                        .GateSummaryAnswerAction.DECLINE_TOMBSTONE) {
                    // ゲート蓄積分は原文クリップが無いため
                    // 「流す」では流れない。要約は辞退として
                    // 墓標化し、遅着パート・再提示を止める
                    // （確認文で明示済み）。流れるのは残っている
                    // 原文クリップだけ。
                    Prefs.setSummaryTombstone(
                        appContext, gateRequestId)
                }
                Prefs.addQueueApprovedIds(appContext, heldIds)
                Prefs.setEarphoneQueueDecision(
                    appContext, date, "play", emptySet(), lastAnswerAtMs = now
                )
            }
            "hold" -> Prefs.setEarphoneQueueDecision(
                appContext, date, "hold", lastAnswerAtMs = now)
            "summary" -> {
                summaryReconnectDeferred = false
                summaryFreshReleaseSuppressed = false
                // 原文 heldIds は保持したまま要約待ちにする。
                // 復帰要約が確認に含まれている時は、中継に既に
                // ある依頼をそのまま採用する（作り直すと対象が
                // ずれて二重要約になるため）。それ以外は従来どおり
                // リクエストIDを先に保存し、送信失敗時は
                // 再試行対象に残す。
                val requestId = if (adoptedGateSummary) {
                    gateRequestId!!
                } else {
                    UUID.randomUUID().toString()
                }
                // 新しい要約が始まるので前回の放出ゲートは消す。
                Prefs.clearSummaryReleaseGate(appContext)
                if (adoptedGateSummary) {
                    Prefs.setPendingGateSummaryRequestId(
                        appContext, null)
                    // 仮墓標の救済採用は一度だけ（墓標ごと外す）。
                    Prefs.removeSummaryTombstone(
                        appContext, requestId)
                }
                Prefs.setSummaryRequest(appContext, requestId, session, now)
                if (adoptedGateSummary) {
                    // 既に中継にあるリクエストなので再送しない。
                    Prefs.setSummaryPendingSend(
                        appContext, requestId, false)
                }
                Prefs.setEarphoneQueueDecision(
                    appContext, date, "summary", heldIds,
                    lastAnswerAtMs = now
                )
                lastSummaryStatus = null
                lastSummaryStatusRequestId = null
                lastSummaryStatusAtMs = 0L
            }
            "discard" -> {
                if (gateAction == VoiceAutoplayLogic
                        .GateSummaryAnswerAction.DECLINE_TOMBSTONE) {
                    Prefs.setSummaryTombstone(
                        appContext, gateRequestId)
                }
                for (id in heldIds) Prefs.addVoicePlayedClipId(appContext, id)
                Prefs.setQueueApprovedIds(
                    appContext, Prefs.queueApprovedIds(appContext) - heldIds)
                Prefs.setEarphoneQueueDecision(
                    appContext, date, "discard", emptySet(), lastAnswerAtMs = now
                )
            }
            else -> return
        }
        cancelQueuePromptNotification()
        if (answer == "summary") {
            // 作成進捗（作成中…）をすぐ見せる。
            showSummaryWaitNotification()
            onQueuePromptChanged()
        }
        recordDiagnostic("溜まった音声の確認に回答")
        val config = configProvider()
        if (answer == "discard" && config == null) {
            for (id in heldIds) addPendingDeleteBothSides(id)
        }
        if (config != null) {
            try {
                eventNetwork.execute {
                    if (answer == "summary" &&
                        !adoptedGateSummary) {
                        val requestId = Prefs.summaryRequestId(appContext)
                        if (requestId != null && sendSummaryRequest(
                                config, requestId, session, heldIds,
                                queuePromptTrigger().name
                                    .lowercase(Locale.ROOT)
                            )
                        ) {
                            Prefs.setSummaryPendingSend(
                                appContext, requestId, false)
                        }
                        // 失敗時は pendingSummaryRequest として保持し、
                        // 再生ループで再試行する。
                    }
                    if (answer == "discard") {
                        // 本人の明示操作の時だけ、中継側の行も消す。
                        // 原文が予備側にある分も消えるよう、予備宛て
                        // の削除も積む（delete は冪等、v4.0.5 P2-3）。
                        for (id in heldIds) {
                            if (!deleteClip(config, id)) {
                                addPendingDeleteBothSides(id)
                            } else {
                                standbyConfigProvider()?.let {
                                    addPendingDelete(it, id)
                                }
                            }
                        }
                    }
                    if (queuePromptTrigger() ==
                        VoiceAutoplayLogic.QueuePromptTrigger.GREETING
                    ) {
                        sendEarphoneEvent(
                            config, "queue_answer", date,
                            Prefs.earphoneQueuePromptStartedAtMs(appContext),
                            pendingCount = Prefs.earphoneQueuePromptCount(appContext),
                            answer = answer
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        pollNow()
    }

    /**
     * 中止を開始する（v4.0.5 P1-4）。後始末の対象は現在の宛先と
     * 予備の両側。drain が終わっていても再開して予備側の未再生分
     * も保留へ回す。
     */
    private fun beginAbort() {
        val owner = configProvider()
        val standby = standbyConfigProvider()
        synchronized(abortLock) {
            abortExpectedDestinations = buildSet {
                owner?.let { add(it.url.toExternalForm()) }
                if (standby != null && owner != null &&
                    standby.url.toExternalForm() !=
                    owner.url.toExternalForm()
                ) {
                    add(standby.url.toExternalForm())
                }
            }
            abortHandledDestinations = emptySet()
        }
        abortPending = true
        abortStartedAtMs = System.currentTimeMillis()
        if (standby != null && owner != null &&
            standby.url.toExternalForm() != owner.url.toExternalForm() &&
            drainConfigProvider() == null
        ) {
            requestDrainRearm()
        }
    }

    private fun isAbortHandledFor(
        config: RelayCredentials.Config
    ): Boolean = synchronized(abortLock) {
        config.url.toExternalForm() in abortHandledDestinations
    }

    private fun markAbortHandled(config: RelayCredentials.Config) {
        synchronized(abortLock) {
            abortHandledDestinations =
                abortHandledDestinations + config.url.toExternalForm()
            if (abortExpectedDestinations.isEmpty() ||
                VoiceAutoplayLogic.isAbortFullyHandled(
                    abortExpectedDestinations,
                    abortHandledDestinations)
            ) {
                abortPending = false
                abortExpectedDestinations = emptySet()
            }
        }
    }

    /**
     * 再生中の中止（v3.9.94、sub 3434）。現在のクリップを止めて
     * 再生済みにし、残りは保留へ回して次の遷移で改めて聞く。
     * 確認待ちの間に押されたら「保留」と同じ扱いにする。
     */
    fun handleAbort() {
        flushPendingPauseAbandon()
        val current = synchronized(playbackLock) { playbackClip }
        if (current == null) {
            // 繋ぎ目の間待ち中（sub 3614）は再生中と同じ扱いにし、
            // 確認待ちの「保留」回答に化けさせない。間待ち側が
            // abortPending を見て次のクリップを開始しない。
            if (inClipGapWait) {
                beginAbort()
                recordDiagnostic("繋ぎ目の間待ち中に中止")
            } else if (Prefs.earphoneQueueDecision(appContext) == "pending") {
                handleQueuePromptAnswer(
                    "hold", Prefs.queuePromptSessionId(appContext))
            } else {
                beginAbort()
                pollNow()
            }
            return
        }
        beginAbort()
        finishPlayback(
            PlayResult.INTERRUPTED, "ユーザーが中止",
            markPlayedEligible = true, userAborted = true
        )
        recordDiagnostic("再生を中止")
    }

    /**
     * 要約だけを終わらせる（sub 5394 追加要望、本人の
     * 「一時停止の他に要約流してる間要約を終わるボタンも
     * 欲しい」）。一時停止（再開できる）・中止（残り全部を
     * 保留へ回す）とは別で、要約の残りパートだけを止めて
     * 通常の声キューへ戻る。再開はしない。
     *
     * - 進行中リクエストを墓標化し、遅着パート・GET定期
     *   同期の pending_summary_request_id からの再採用を
     *   防ぐ。未再生パートは次周期の孤児片付け
     *   （orphanSummary CLEANUP）がackする。中継に要約取消口
     *   が無いため生成自体は止められないが、アプリ側では
     *   二度と流れない（中止時と同じ伝播範囲、sub 4031）。
     * - 原文（heldIds）は要約完了時と同じく「要約済み」と
     *   して消す。本人が要約を選んで聞き、途中で終わらせた
     *   分を保留へ戻して確認を出し直すと、通常キューへ
     *   戻るという操作の意味と矛盾するため。ゲート蓄積分の
     *   本文ログは中継側で畳み込み済みで、アプリ側に消す
     *   対象は無い。
     * - 要約中に溜まった通常クリップは完了時と同じ放出
     *   ゲートを通す（一斉放出防止・新着はそのまま流れる）。
     *   通常クリップ自体は止めない（abortPendingは立てない）。
     */
    fun handleEndSummary() {
        val now = System.currentTimeMillis()
        val ended = synchronized(promptLock) {
            if (Prefs.earphoneQueueDecision(appContext) !=
                "summary"
            ) {
                null
            } else {
                val requestId =
                    Prefs.summaryRequestId(appContext)
                if (requestId == null) {
                    null
                } else {
                    val heldIds =
                        Prefs.earphoneQueueHeldIds(appContext)
                    val summaryStartedAtMs =
                        Prefs.summaryStartedAtMs(appContext)
                    val date =
                        Prefs.earphoneQueueDecisionDate(appContext)
                            ?: VoiceAutoplayLogic.serviceDate(now)
                    // 墓標が再採用・遅着パート再生の防壁。
                    Prefs.setSummaryTombstone(appContext, requestId)
                    // sub 5452: 終了直後の連鎖分（trailing）を
                    // 採用しないための文脈（完了時と同じ）。
                    Prefs.setLastSummaryCompletedAtMs(appContext, now)
                    // 要約中に後回しにした挨拶の後確認を抑制する
                    // （完了時と同じ。無いと終了直後に確認が発火し
                    // 通常音声が無回答の間ずっと保留になる）。
                    val today =
                        VoiceAutoplayLogic.serviceDate(now)
                    if (VoiceAutoplayLogic
                            .shouldSuppressGreetingPromptAfterSummary(
                                Prefs.earphoneStartPendingDate(
                                    appContext),
                                Prefs.earphoneStartCompletedDate(
                                    appContext),
                                today)) {
                        Prefs.setSummarySuppressGreetingPromptDate(
                            appContext, today)
                        Prefs.markEarphoneQueueGreetingPromptDate(
                            appContext, today)
                    }
                    for (id in heldIds) {
                        Prefs.addVoicePlayedClipId(appContext, id)
                    }
                    Prefs.setQueueApprovedIds(
                        appContext,
                        Prefs.queueApprovedIds(appContext) - heldIds)
                    Prefs.clearSummaryRequest(appContext)
                    Prefs.setEarphoneQueueDecision(
                        appContext, date, "none", emptySet(),
                        lastAnswerAtMs = now)
                    lastSummaryStatus = null
                    lastSummaryStatusRequestId = null
                    Triple(requestId, heldIds, summaryStartedAtMs)
                }
            }
        } ?: return
        val (requestId, heldIds, summaryStartedAtMs) = ended
        flushPendingPauseAbandon()
        // 再生中の要約パートだけ止める。通常クリップが鳴って
        // いる場合は触らない（要約終了で通常を止めない）。
        val current = synchronized(playbackLock) { playbackClip }
        if (current != null &&
            VoiceAutoplayLogic.isSummaryRelatedClip(current) &&
            (current.summaryRequestId == null ||
                current.summaryRequestId == requestId)
        ) {
            finishPlayback(
                PlayResult.INTERRUPTED, "要約を終わらせた",
                markPlayedEligible = true, userAborted = true
            )
        }
        cancelQueuePromptNotification()
        if (current != null &&
            !VoiceAutoplayLogic.isSummaryRelatedClip(current)
        ) {
            // 通常クリップ再生中（イヤホン保留で譲っていた分）は
            // 通知を消さず、「要約を終わる」だけ外して出し直す。
            showPlaybackNotification()
        } else {
            cancelPlaybackNotification()
        }
        summaryFocusBlockedSinceMs = 0L
        summaryFocusBlockedRequestId = null
        handler.removeCallbacks(summaryWaitRunnable)
        summaryMetrics?.onWaitEnd(now)
        // 要約中に溜まった通常クリップの一斉放出を防ぐ
        // （完了時と同じ放出ゲート、sub 4031/4045/5260）。
        val budgets = VoiceAutoplayLogic.summaryReleaseBudgets(
            summaryReconnectDeferred,
            suppressFresh = summaryFreshReleaseSuppressed)
        summaryReconnectDeferred = false
        summaryFreshReleaseSuppressed = false
        Prefs.setSummaryReleaseGate(
            appContext,
            VoiceAutoplayLogic.SummaryReleaseGate(
                watermarkMs = summaryStartedAtMs,
                budgetClips = budgets.backlogClips,
                budgetMs = budgets.backlogMs,
                untilMs = now +
                    VoiceAutoplayLogic.SUMMARY_RELEASE_GATE_MS,
                joinHeld = false,
                freshAfterMs = summaryStartedAtMs,
                cutoffMs = now,
                freshBudgetClips = budgets.freshClips,
                freshBudgetMs = budgets.freshMs))
        // 原文は中継側の行も消す（完了時と同じ）。通信は
        // イベント用スレッドで行い、失敗分は再送待ちに残す。
        if (heldIds.isNotEmpty()) {
            try {
                eventNetwork.execute {
                    val config = configProvider()
                    for (id in heldIds) {
                        if (config == null ||
                            !deleteClip(config, id)
                        ) {
                            addPendingDeleteBothSides(id)
                        } else {
                            standbyConfigProvider()?.let {
                                addPendingDelete(it, id)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                for (id in heldIds) addPendingDeleteBothSides(id)
            }
        }
        recordDiagnostic(
            "要約を終わらせて通常キューへ戻した" +
                "（原文${heldIds.size}件を要約済みとして片付け）")
        pollNow()
    }

    /**
     * 本人の一時停止／再開（sub 4845）。ポッドキャスト等の間、
     * 好きな時に声を止めておくための操作。
     * - 一時停止: 再生中ならその場で止め、再開したら続きから。
     *   以後の取得・再生・挨拶・要約・ドライブも止まる。
     * - 再開: 元の声3状態のまま戻る。8秒以上止めていたら
     *   聞こえる状態への遷移として、溜まった分は既存の
     *   キュー確認（流す／要約／削除）へ回る。短い一時停止は
     *   確認を挟まず続きと新着をそのまま流す。
     */
    fun handleManualPauseToggle() {
        setManualPaused(!Prefs.isVoiceManualPaused(appContext))
    }

    /**
     * sub 5136: 長い一時停止からの再開で、溜まった分を必ず
     * 確認へ回す。従来は聞こえる状態への遷移検知だけに頼って
     * いたため、止めたまま再起動・画面スリープをまたいだり、
     * 既に聞こえない状態で止めたりすると、遷移が記録されず
     * 再開時に確認なしで雪崩れることがあった。一時停止の
     * 開始時刻を永続化し、再開時にここで明示的に立てる。
     * 生成側は止めない（止めると要約対象の文章まで残らない
     * ため）。溜まること自体は中継側の仕様として受け入れ、
     * 再開時に流す／要約／削除を選べる形で捌く。
     */
    private fun forceQueuePromptAfterLongPause(nowMs: Long) {
        // 止める前に「流す」と答えていた分の承認は取り消す。
        // 止めている間に届いた分まで承認済み扱いにしない。
        Prefs.clearQueueApprovedIds(appContext)
        if (Prefs.earphoneQueueDecision(appContext) == "summary") {
            // 要約中は確認を重ねず、終了後の確認へ繰り越す。
            // 止めている間に届いた分は新着枠でも流さない。
            summaryReconnectDeferred = true
            summaryFreshReleaseSuppressed = true
        }
        synchronized(audibleLock) {
            // 明示スピーカーオンのトリガーは格下げしない。
            if (pendingQueueTrigger !=
                VoiceAutoplayLogic.QueuePromptTrigger.SPEAKER_ON) {
                pendingQueueTrigger = VoiceAutoplayLogic
                    .QueuePromptTrigger.AUDIBLE_RESTORED
            }
        }
        // sub 5260: 長い一時停止は残り全部を1回の確認へ回す。
        Prefs.setBacklogWindowStartMs(appContext, 0L)
        // 要約放出ゲートの自動承認予算は0にし、確認前に
        // 自動で流れないようにする（要約中再接続と同じ扱い）。
        Prefs.summaryReleaseGate(appContext)?.let { gate ->
            if (gate.isActive(nowMs) &&
                (gate.budgetClips > 0 || gate.budgetMs > 0L ||
                    gate.freshBudgetClips > 0 ||
                    gate.freshBudgetMs > 0L)) {
                Prefs.setSummaryReleaseGate(
                    appContext,
                    gate.copy(
                        budgetClips = 0, budgetMs = 0L,
                        freshBudgetClips = 0, freshBudgetMs = 0L))
            }
        }
        // いま聞こえる状態なら、ここ以前に作られた分を溜まり
        // 扱いにする。聞こえない状態（イヤホン待ち等）では
        // 期間開始を進めず、トリガーだけ保持して聞こえる
        // 状態への遷移時に確認する。
        if (currentDecision() ==
            VoiceAutoplayLogic.Decision.PLAY) {
            Prefs.setAudiblePeriodStartedAtMs(appContext, nowMs)
        }
        manualPauseForcePrompt = true
        recordDiagnostic("長い一時停止からの再開で確認へ回す")
    }

    fun setManualPaused(paused: Boolean) {
        val nowMs = System.currentTimeMillis()
        // 再開判定用に、保存で消える前の開始時刻を控える。
        val pausedAtMs = Prefs.voiceManualPausedAtMs(appContext)
        if (Prefs.isVoiceManualPaused(appContext) == paused) {
            // 設定画面は先に保存してから通知するため、同じ値でも
            // 再生中クリップと遷移記録は揃える。
            updateAudibleState()
            if (paused) {
                pausePlaybackManual()
                DeviceTts.shutdown(appContext)
                showPausedNotificationIfNeeded()
            } else {
                if (Prefs.earphoneQueueDecision(appContext) ==
                    "summary") {
                    Prefs.setSummaryTimeoutGrace(
                        appContext,
                        Prefs.summaryRequestId(appContext),
                        System.currentTimeMillis() +
                            VoiceAutoplayLogic.SUMMARY_TIMEOUT_MS)
                }
                // sub 5136: 設定画面が先に保存した経路でも、
                // 止めていた長さで確認が要るか判定する。
                if (VoiceAutoplayLogic.manualPauseResumeNeedsPrompt(
                        pausedAtMs, nowMs,
                        Prefs.voiceManualPauseLastDurationMs(
                            appContext))) {
                    forceQueuePromptAfterLongPause(nowMs)
                }
                Prefs.clearVoiceManualPauseLastDuration(appContext)
                resumePlaybackManual()
                pollNow()
            }
            // sub 5142: 一時停止中は保持しない／再開で戻す。
            refreshScreenOffKeepAlive()
            onQueuePromptChanged()
            return
        }
        Prefs.setVoiceManualPaused(appContext, paused, nowMs)
        // 遷移（聞こえる→聞こえない／その逆）を記録する。
        // 再開時はここで確認トリガーが立つことがある。
        updateAudibleState()
        if (paused) {
            pausePlaybackManual()
            // 端末の声の読み上げ中・待ち行列も止める。
            DeviceTts.shutdown(appContext)
            showPausedNotificationIfNeeded()
            recordDiagnostic("手動一時停止")
        } else {
            // 要約を長く止めていた場合、再開直後に60分
            // タイムアウトで保留へ戻さない猶予を付ける。
            if (Prefs.earphoneQueueDecision(appContext) == "summary") {
                Prefs.setSummaryTimeoutGrace(
                    appContext, Prefs.summaryRequestId(appContext),
                    System.currentTimeMillis() +
                        VoiceAutoplayLogic.SUMMARY_TIMEOUT_MS)
                Prefs.touchSummaryProgress(
                    appContext, System.currentTimeMillis())
            }
            // sub 5136: 遷移検知に頼らず、止めていた長さで
            // 確認トリガーを明示的に立てる。
            if (VoiceAutoplayLogic.manualPauseResumeNeedsPrompt(
                    pausedAtMs, nowMs,
                    Prefs.voiceManualPauseLastDurationMs(
                        appContext))) {
                forceQueuePromptAfterLongPause(nowMs)
            }
            Prefs.clearVoiceManualPauseLastDuration(appContext)
            resumePlaybackManual()
            recordDiagnostic("手動一時停止を解除")
            pollNow()
        }
        // sub 5142: 一時停止中は保持しない／再開で戻す。
        refreshScreenOffKeepAlive()
        // 常駐（ライブ）通知のボタン・チップを差し替える。
        onQueuePromptChanged()
    }

    /**
     * 一時停止中の再開入口通知は、止めたクリップがある時と
     * 要約待ちの時だけ出す。何も再生していない時は常駐通知の
     * 「再開」ボタンが入口で、通知を増やさない。
     */
    private fun showPausedNotificationIfNeeded() {
        val hasClip = synchronized(playbackLock) {
            playbackClip != null
        }
        if (hasClip ||
            Prefs.earphoneQueueDecision(appContext) == "summary") {
            showPlaybackNotification()
        }
    }

    /** 再生中クリップを手動で止める（フォーカス停止とは別管理）。 */
    private fun pausePlaybackManual() {
        // 一時停止したらすぐボタンを手放す（再生中クリップが
        // 無い／キャンセル済みの経路でも有効なまま残さない）。
        // 再開して実際に鳴り始めた時に updateHandsFreeSession(true)
        // が再有効化する。
        updateHandsFreeSession(false)
        flushPendingPauseAbandon()
        if (playbackCancelled) return
        synchronized(playbackLock) {
            if (playbackLatch == null) return
            playbackManualPaused = true
            try {
                val mediaPlayer = player
                if (mediaPlayer != null && mediaPlayer.isPlaying) {
                    mediaPlayer.pause()
                }
            } catch (_: Exception) {
            }
            // 止めている間は音声フォーカスを手放す。保持した
            // ままだとポッドキャスト開始で AUDIOFOCUS_LOSS が
            // 来て、通常クリップが中断扱いで畳まれてしまう。
            // 再開時に取り直す（playbackFocusLostPermanent）。
            val request = focusRequest
            if (request != null) {
                focusRequest = null
                playbackFocusLostPermanent = true
                try {
                    audioManager?.abandonAudioFocusRequest(request)
                } catch (_: Exception) {
                }
            }
        }
        lastPlayResult = "手動一時停止中"
    }

    /**
     * 手動一時停止を解く（sub 5400）。フォーカス停止が重なって
     * いてもここで止まらない。手動一時停止でフォーカス要求を
     * 手放しているため、待っても GAIN は来ない。明示再開として
     * resumePlayback 側でフォーカスを取り直す。マナー等の保留
     * 条件は resumePlayback が止めたまま待つ形に寄せる。
     */
    private fun resumePlaybackManual() {
        val clip: VoiceClip?
        val focusPaused: Boolean
        synchronized(playbackLock) {
            focusPaused = playbackPaused
            if (!playbackManualPaused) {
                clip = null
            } else {
                playbackManualPaused = false
                clip = playbackClip
            }
        }
        val action = VoiceAutoplayLogic.manualResumeAction(
            hasClip = clip != null ||
                synchronized(playbackLock) { playbackClip } != null,
            focusPaused = focusPaused,
            canPlayNow = canPlayClipNow(clip))
        if (action ==
            VoiceAutoplayLogic.ManualResumeAction.NO_CLIP) {
            // 止めたクリップが無い一時停止通知は残さない。
            if (Prefs.earphoneQueueDecision(appContext) == "summary") {
                showSummaryWaitNotification()
            } else {
                cancelPlaybackNotification()
            }
            return
        }
        handler.post { resumePlayback(manualResume = true) }
    }

    private fun audibleSnapshot(): VoiceAutoplayLogic.AudibleSnapshot =
        VoiceAutoplayLogic.AudibleSnapshot(
            decision = currentDecision(),
            hasEarphones = hasEarphones(),
            mode = VoiceAutoplayLogic.voiceMode(
                Prefs.isVoiceAutoplayEnabled(appContext),
                Prefs.isVoiceEarphonesOnly(appContext)
            )
        )

    /**
     * 聞こえる状態への遷移を検知する（v3.9.94）。音量・マナー・
     * おやすみ・通話の変化は15秒ポーリングで拾う。聞こえなくなった
     * 時点で「流す」と答えていた分は承認を取り消し、次の遷移で
     * 改めて聞く（答えた後に聞こえない間に溜まった分として扱う）。
     * ただし聞こえない間に答えた分は、遷移が済んだ後なので残る。
     */
    private fun updateAudibleState() {
        val now = System.currentTimeMillis()
        val snapshot = audibleSnapshot()
        synchronized(audibleLock) {
            val prev = prevAudible
            if (prev == null) {
                prevAudible = snapshot
                inaudibleSinceMs =
                    if (snapshot.decision != VoiceAutoplayLogic.Decision.PLAY) {
                        now
                    } else {
                        0L
                    }
                earphoneAbsentSinceMs = if (!snapshot.hasEarphones) now else 0L
                return
            }
            val inaudibleMs =
                if (prev.decision != VoiceAutoplayLogic.Decision.PLAY &&
                    inaudibleSinceMs > 0L
                ) {
                    now - inaudibleSinceMs
                } else {
                    0L
                }
            val earphoneAbsentMs =
                if (!prev.hasEarphones && earphoneAbsentSinceMs > 0L) {
                    now - earphoneAbsentSinceMs
                } else {
                    0L
                }
            if (!prev.hasEarphones && snapshot.hasEarphones &&
                snapshot.decision != VoiceAutoplayLogic.Decision.PLAY
            ) {
                earphoneConnectedWhileInaudible = true
            }
            // sub 5260: リセット前に聞こえなかった期間の開始を掴む。
            val inaudibleSinceBeforeReset = inaudibleSinceMs
            val trigger = VoiceAutoplayLogic
                .audibleTriggerWithExemptions(
                    prev, snapshot, inaudibleMs, earphoneAbsentMs,
                    serviceElapsedMs = if (serviceStartedAtMs > 0L) {
                        now - serviceStartedAtMs
                    } else {
                        Long.MAX_VALUE
                    },
                    connectedWhileInaudible =
                        earphoneConnectedWhileInaudible)
            if (snapshot.decision ==
                VoiceAutoplayLogic.Decision.PLAY
            ) {
                earphoneConnectedWhileInaudible = false
            }
            if (snapshot.decision !=
                VoiceAutoplayLogic.Decision.PLAY
            ) {
                if (prev.decision == VoiceAutoplayLogic.Decision.PLAY) {
                    inaudibleSinceMs = now
                }
                // sub 4051 P0-1: 聞こえなくなっただけでは確認の
                // 予約（借り）を消さない。一瞬切れて戻っても
                // 予約が残り、確認なしに溜まりが流れない。
                // sub 5260: 「流す」の承認も取り消さない。承認は
                // 回答したIDだけに付くため、聞こえない間に届いた
                // 新着は承認されず、取り消しは残りの承認済み
                // 保留を再確認対象にするだけだった。
            } else {
                inaudibleSinceMs = 0L
            }
            if (!snapshot.hasEarphones) {
                if (prev.hasEarphones) earphoneAbsentSinceMs = now
            } else {
                earphoneAbsentSinceMs = 0L
            }
            if (trigger != null) {
                pendingQueueTrigger = trigger
                // sub 4051 P0-2: 新しい聞こえる期間の開始。
                // sub 5260: 溜まり扱いは聞こえなかった期間に
                // 届いた分だけ。それ以前の再生待ち新着は流す。
                Prefs.setAudiblePeriodStartedAtMs(appContext, now)
                Prefs.setBacklogWindowStartMs(
                    appContext,
                    VoiceAutoplayLogic.backlogWindowStartMs(
                        prevWasPlay = prev.decision ==
                            VoiceAutoplayLogic.Decision.PLAY,
                        inaudibleSinceMs = inaudibleSinceBeforeReset,
                        serviceElapsedMs =
                            if (serviceStartedAtMs > 0L) {
                                now - serviceStartedAtMs
                            } else {
                                Long.MAX_VALUE
                            },
                        nowMs = now))
                // 要約中の再接続等は捨てず、終了後の確認へ繰り越す
                // (sub 4045)。自動放出予算も0にする印を付ける。
                if (Prefs.earphoneQueueDecision(appContext) ==
                    "summary"
                ) {
                    summaryReconnectDeferred = true
                }
            }
            // sub 3657: キュー流しディレイの起点。再接続で数え直し、
            // 切断で消す（揺れで外れて繋ぎ直した場合も同じ）。
            if (!prev.hasEarphones && snapshot.hasEarphones) {
                earphoneConnectedAtMs = now
            } else if (!snapshot.hasEarphones) {
                earphoneConnectedAtMs = 0L
            }
            prevAudible = snapshot
        }
    }

    private fun queuePromptTrigger(): VoiceAutoplayLogic.QueuePromptTrigger =
        try {
            VoiceAutoplayLogic.QueuePromptTrigger.valueOf(
                Prefs.queuePromptTrigger(appContext) ?: "GREETING")
        } catch (_: Exception) {
            VoiceAutoplayLogic.QueuePromptTrigger.GREETING
        }

    /** 確認セッションを開始して通知を出す。音声プロンプトは次ループで流す。 */
    private fun startQueuePromptSession(
        trigger: VoiceAutoplayLogic.QueuePromptTrigger,
        heldIds: List<String>,
        now: Long,
        date: String
    ) {
        synchronized(promptLock) {
            startQueuePromptSessionLocked(trigger, heldIds, now, date)
        }
    }

    private fun startQueuePromptSessionLocked(
        trigger: VoiceAutoplayLogic.QueuePromptTrigger,
        heldIds: List<String>,
        now: Long,
        date: String
    ) {
        val sessionId = "${trigger.name.lowercase(Locale.ROOT)}-$now"
        Prefs.setEarphoneQueuePrompt(
            appContext, date, heldIds.size, heldIds, now,
            sessionId = sessionId,
            trigger = trigger.name,
            updateGreetingDate =
                trigger == VoiceAutoplayLogic.QueuePromptTrigger.GREETING
        )
        showQueuePromptNotification(sessionId, heldIds.size)
        recordDiagnostic("溜まった音声の確認を開始")
    }

    /** 確認中のセッションへ、後から溜まった分を合流させる。 */
    private fun mergeIntoPendingQueuePrompt(newIds: List<String>, now: Long) {
        synchronized(promptLock) {
            mergeIntoPendingQueuePromptLocked(newIds, now)
        }
    }

    private fun mergeIntoPendingQueuePromptLocked(newIds: List<String>, now: Long) {
        val session = Prefs.queuePromptSessionId(appContext) ?: return
        val held = (Prefs.earphoneQueueHeldIds(appContext) + newIds)
            .toSet()
        Prefs.setEarphoneQueuePrompt(
            appContext,
            Prefs.earphoneQueueDecisionDate(appContext)
                ?: VoiceAutoplayLogic.serviceDate(now),
            held.size, held,
            Prefs.earphoneQueuePromptStartedAtMs(appContext),
            sessionId = session,
            trigger = queuePromptTrigger().name,
            updateGreetingDate = false
        )
        showQueuePromptNotification(session, held.size)
    }

    /**
     * 件数プロンプトを今鳴らしてよいか。挨拶直後はXM5必須のまま、
     * それ以外は現在の経路（スピーカー／イヤホン）で鳴らす。
     * 音量0・通話中は経路によらず鳴らさない。
     */
    private fun canPlayQueuePrompt(
        trigger: VoiceAutoplayLogic.QueuePromptTrigger
    ): Boolean =
        if (trigger == VoiceAutoplayLogic.QueuePromptTrigger.GREETING) {
            canPlayTargetClip()
        } else {
            started && Prefs.isVoiceAutoplayEnabled(appContext) &&
                currentDecision() == VoiceAutoplayLogic.Decision.PLAY &&
                (callExceptionActive() || !musicVolumeZero())
        }

    /** スマホを開いた状態か（画面オン＋ロック解除、sub 3657）。 */
    private fun isScreenOpenForPrompt(): Boolean = try {
        val power = appContext.getSystemService(Context.POWER_SERVICE)
            as? PowerManager
        val keyguard = appContext.getSystemService(Context.KEYGUARD_SERVICE)
            as? KeyguardManager
        VoiceAutoplayLogic.shouldPresentQueuePrompt(
            screenInteractive = power?.isInteractive ?: true,
            keyguardLocked = keyguard?.isKeyguardLocked ?: false
        )
    } catch (_: Exception) {
        // 判定できない端末では従来どおり提示する。
        true
    }

    /** 通知出し直しのキー。復帰要約の合流でも文面が変わるため含める。 */
    private fun promptNotifyKey(sessionId: String, count: Int): String =
        "$sessionId:$count:" +
            if (Prefs.pendingGateSummaryRequestId(appContext) !=
                null) {
                "gate"
            } else {
                "plain"
            }

    private fun showQueuePromptNotification(sessionId: String, count: Int) {
        // 回答・タイムアウト・合流と競合しないよう promptLock 内で
        // 現在のセッションか再確認してから提示する (sub 3657 レビュー)。
        synchronized(promptLock) {
            showQueuePromptNotificationLocked(sessionId, count)
        }
    }

    private fun showQueuePromptNotificationLocked(sessionId: String, count: Int) {
        if (Prefs.earphoneQueueDecision(appContext) != "pending" ||
            Prefs.queuePromptSessionId(appContext) != sessionId
        ) {
            return
        }
        // sub 3657: スリープ中・ロック中・挨拶シーケンス中は提示
        // しない。セッションと保留は保持したまま、スマホを開いた時・
        // 挨拶完了後に出し直す。
        if (!isScreenOpenForPrompt() ||
            greetingSequenceBlockingNow(System.currentTimeMillis())
        ) {
            cancelQueuePromptNotificationLocked()
            return
        }
        // sub 4045: 提示試行時点で提示済みにし、無回答
        // タイムアウトの起点にする。通知が無効でもライブ通知
        // 側で選べるため、実際に専用通知が出たかで進みを
        // 止めない。
        Prefs.markQueuePromptShown(appContext, sessionId)
        var notified = false
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager
                ?: throw IllegalStateException("no notification manager")
            manager.createNotificationChannel(
                NotificationChannel(
                    QUEUE_PROMPT_CHANNEL_ID, "溜まった音声の確認",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "溜まった音声を流すか聞く"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                }
            )
            fun actionIntent(action: String, requestCode: Int): PendingIntent {
                val intent = Intent(appContext, MascotService::class.java).apply {
                    this.action = action
                    putExtra(MascotService.EXTRA_EARPHONE_SERVICE_DATE, sessionId)
                }
                // sub 5400: 確認ボタンも前景サービス起動で届ける。
                return PendingIntent.getForegroundService(
                    appContext, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val publicVersion = Notification.Builder(appContext, QUEUE_PROMPT_CHANNEL_ID)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle("みゅーちゃん")
                .setContentText("確認があるよ")
                .build()
            val gatePending =
                Prefs.pendingGateSummaryRequestId(appContext) != null
            val promptText = if (gatePending) {
                VoiceAutoplayLogic.gateSummaryPromptText(count)
            } else {
                "${VoiceAutoplayLogic.queuePromptDisplayText(count)}溜まってるけど流す？" +
                    VoiceAutoplayLogic.queuePromptGuidanceText(count)
            }
            val notification = Notification.Builder(appContext, QUEUE_PROMPT_CHANNEL_ID)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle("溜まった音声があるよ")
                .setContentText(promptText)
                .setStyle(
                    Notification.BigTextStyle().bigText(promptText))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, "流す", actionIntent(
                    MascotService.ACTION_EARPHONE_QUEUE_PLAY, 34341))
                .addAction(0, "要約", actionIntent(
                    MascotService.ACTION_EARPHONE_QUEUE_SUMMARY, 34345))
                .addAction(0, "キュー削除", actionIntent(
                    MascotService.ACTION_EARPHONE_QUEUE_DISCARD, 34343))
                .build()
            if (manager.areNotificationsEnabled()) {
                manager.notify(QUEUE_PROMPT_NOTIFICATION_ID, notification)
                notified = true
            }
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                appContext, "showQueuePromptNotification", e)
        }
        if (!notified) {
            // 専用通知が出なくても提示試行済みとして扱う。
            // ライブ通知のボタン差し替えは下のキー変化で促す。
            lastPlayResult =
                "確認の専用通知は出せなかった（ライブ通知で選択可）"
        }
        val key = promptNotifyKey(sessionId, count)
        if (lastPromptNotifyKey != key) {
            lastPromptNotifyKey = key
            onQueuePromptChanged()
        }
    }

    private fun cancelQueuePromptNotification() {
        synchronized(promptLock) {
            cancelQueuePromptNotificationLocked()
        }
    }

    private fun cancelQueuePromptNotificationLocked() {
        try {
            (appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager)?.cancel(QUEUE_PROMPT_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
        // ライブ通知側のボタン差し替えも必ず再構築させる
        // （キーが既に null でも画面状態・提示状態が変わっている）。
        lastPromptNotifyKey = null
        onQueuePromptChanged()
    }

    /** 記録済み進捗から表示用進捗を作る（sub 5394）。 */
    private fun recordedSummaryProgress():
        VoiceAutoplayLogic.SummaryProgress =
        VoiceAutoplayLogic.summaryProgressFromRecorded(
            Prefs.summaryGeneratedParts(appContext),
            Prefs.summaryTotal(appContext),
            Prefs.summaryPlayedPart(appContext),
            Prefs.summaryCurrentPart(appContext))

    /** 要約待ち中も中止できる通知 (sub 4101)。
     *  題に作成進捗を出し、開かずに分かるようにする (sub 5394)。 */
    private fun showSummaryWaitNotification() {
        showPlaybackNotification(
            recordedSummaryProgress().displayText())
    }

    /**
     * 再生中の「一時停止／再開」「中止」ボタン通知（v3.9.94、
     * sub 4845）。本文は出さない。手動一時停止中は再開入口に
     * なるため、再生していなくても出す。
     * 要約進行中だけ「要約を終わる」も出す（sub 5394 追加
     * 要望）。一時停止は再開できる止め方、要約を終わるは
     * 再開しない終了で、題とボタン名で区別する。
     */
    private fun showPlaybackNotification(
        title: String? = null
    ) {
        val manualPaused = Prefs.isVoiceManualPaused(appContext)
        val summaryActive = VoiceAutoplayLogic
            .shouldShowEndSummaryButton(
                Prefs.earphoneQueueDecision(appContext),
                Prefs.summaryRequestId(appContext))
        val summaryProgress = if (summaryActive) {
            recordedSummaryProgress()
        } else {
            null
        }
        val currentClip = synchronized(playbackLock) { playbackClip }
        val playingSummaryPart = currentClip
            ?.takeIf {
                VoiceAutoplayLogic.isSummaryClip(it) &&
                    it.summaryPart > 0
            }
        val effectiveTitle = when {
            manualPaused && summaryActive ->
                "要約を一時停止中（再開で続きから）"
            manualPaused -> "みゅーちゃんの声を一時停止中"
            summaryActive && title == null &&
                (playingSummaryPart != null ||
                    summaryProgress?.phase ==
                    VoiceAutoplayLogic.SummaryProgressPhase
                        .PLAYING) -> "要約を再生中"
            summaryActive && title == null ->
                summaryProgress?.displayText() ?: "要約を作成中…"
            else -> title ?: "みゅーちゃんの声を再生中"
        }
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    PLAYBACK_CHANNEL_ID, "音声の再生",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "みゅーちゃんの声の再生中に出る中止ボタン"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                }
            )
            // sub 5400: 通知ボタンは前景サービス起動で届ける。
            // 通常サービス起動だと画面OFF・背面時に届かず、
            // 「再開ができない」形になることがある。
            val abortIntent = PendingIntent.getForegroundService(
                appContext, 34344,
                Intent(appContext, MascotService::class.java).apply {
                    action = MascotService.ACTION_VOICE_ABORT
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // sub 5401: 反転でなく目標状態を入れ、requestCode を分ける。
            val pauseTargetPaused =
                VoiceAutoplayLogic.pauseButtonTargetPaused(manualPaused)
            val pauseIntent = PendingIntent.getForegroundService(
                appContext,
                VoiceAutoplayLogic.pauseButtonRequestCode(
                    pauseTargetPaused, 48451, 48452),
                Intent(appContext, MascotService::class.java).apply {
                    action = MascotService.ACTION_VOICE_PAUSE_TOGGLE
                    putExtra(
                        MascotService.EXTRA_VOICE_PAUSED,
                        pauseTargetPaused)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = Notification.Builder(appContext, PLAYBACK_CHANNEL_ID)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle(effectiveTitle)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(
                    0, if (manualPaused) "再開" else "一時停止",
                    pauseIntent)
            if (summaryProgress == null && currentClip != null) {
                // sub 5400: 種別と残り件数を開かずに分かる形で。
                builder.setContentText(
                    VoiceAutoplayLogic.playbackRemainingText(
                        currentClip,
                        lastOwnerPendingNormalCount +
                            lastDrainPendingNormalCount))
            }
            if (summaryProgress != null) {
                // sub 5394: 作成進捗を開かずに分かるよう、本文と
                // 進捗バーにも出す。v4.0.64: 本文は段階＋件数
                // （作成中…／音声 n/m／再生 n/m）。バーは聞いた数
                // 専用で、生成済み数や再生中のパート番号では
                // 進めない（再生開始で後ろへ戻らない）。
                // 総数未確定の間は不定バーにする。
                builder.setContentText(summaryProgress.displayText())
                if (summaryProgress.totalParts > 0) {
                    builder.setProgress(
                        summaryProgress.totalParts,
                        summaryProgress.barParts,
                        false)
                } else {
                    builder.setProgress(0, 0, true)
                }
                // sub 5404: API 36 以上では ProgressStyle も足す
                // （従来バーは残す。総数未確定では出さない）。
                applySummaryProgressStyle(builder, summaryProgress)
            }
            if (summaryActive) {
                // 要約中だけ。一時停止（再開できる）と並べて、
                // 再開しない終了であることを名前で分ける。
                val endSummaryIntent = PendingIntent.getForegroundService(
                    appContext, 53941,
                    Intent(appContext, MascotService::class.java).apply {
                        action = MascotService.ACTION_VOICE_END_SUMMARY
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(0, "要約を終わる", endSummaryIntent)
            }
            val notification = builder
                .addAction(0, "中止", abortIntent)
                .build()
            manager.notify(PLAYBACK_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun cancelPlaybackNotification() {
        try {
            (appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager)?.cancel(PLAYBACK_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    /** /earphone/events へ1件送る。位置情報は含めない。 */
    private fun sendEarphoneEvent(
        config: RelayCredentials.Config,
        eventType: String,
        serviceDate: String,
        connectedAtMs: Long,
        greetingState: String? = null,
        pendingCount: Int? = null,
        answer: String? = null,
        extraSeed: String = ""
    ): Boolean {
        return try {
            val seed = "$serviceDate|$eventType|$connectedAtMs|" +
                "${pendingCount ?: ""}|${answer ?: ""}|$extraSeed"
            val dedupe = MessageDigest.getInstance("SHA-256")
                .digest(seed.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val body = JSONObject()
                .put("dedupe_key", dedupe)
                .put("event_type", eventType)
                .put("service_date", serviceDate)
                .put("device_name", (
                    VoiceAutoplayLogic.targetEarphoneName(
                        outputDevices(), Prefs.earphoneStartDevices(appContext)
                    ) ?: Prefs.earphoneStartDevices(appContext)
                        ?.firstOrNull()?.name ?: "WF-1000XM5"
                    ).take(80))
                .put("connected_at_ms", connectedAtMs)
            if (greetingState != null) body.put("greeting_state", greetingState)
            if (pendingCount != null) body.put("pending_count", pendingCount)
            if (answer != null) body.put("answer", answer)
            val connection = openConnection(
                config, VoiceAutoplayLogic.earphoneEventsPath()
            )
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
                connection.responseCode in 200..299
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 溜まったクリップの前に作成時刻アナウンスを流す（sub 3535、
     * 生成方式は sub 3572）。対象外・アナウンス未用意・最後まで
     * 再生できた場合は null を返し、呼び出し側は本体再生へ進む。
     * 中止・切断・条件喪失で止まった場合はその PlayOutcome を返し、
     * 本体は流さない。
     */
    private fun playTimeAnnouncementIfNeeded(
        config: RelayCredentials.Config,
        clip: VoiceClip
    ): PlayOutcome? {
        val now = System.currentTimeMillis()
        if (!VoiceAutoplayLogic.shouldAnnounceClipTime(
                clip, Prefs.queueApprovedIds(appContext), now
            )
        ) {
            return null
        }
        val text = VoiceAutoplayLogic.timeAnnounceText(clip.createdAtMs)
        // 同じ分の連続アナウンスは省略する（分割生成された長文が
        // 溜まった時に断片ごとに挟まって流れが切れるため）。
        if (text == lastTimeAnnounceText &&
            now - lastTimeAnnounceAtMs < 10 * 60 * 1000L
        ) {
            return null
        }
        // 一覧取得後に生成が終わっていることもあるため、hasAnnounce
        // が false でも取得を試す。無ければ（404）飛ばして本体へ。
        val asset = downloadAnnounceClip(config, clip)
        if (asset == null) {
            recordDiagnostic("時刻アナウンス未用意のため省略（$text）")
            return null
        }
        val (file, durationMs) = asset
        try {
            recordDiagnostic("時刻アナウンス再生（$text）")
            val announceClip = VoiceClip(
                // 本体と同じIDにして、イヤホン保留・中止の判定が
                // 本体クリップの経路を引き継ぐようにする。
                id = clip.id,
                label = text,
                durationMs = durationMs,
                bytes = file.length()
            )
            val outcome = playBlocking(announceClip, file)
            if (outcome.result == PlayResult.COMPLETED) {
                // 同じ分抑制は最後まで聞けた時だけ記録する。切断や
                // 失敗で聞けなかった分は再試行時に改めて言う。
                lastTimeAnnounceText = text
                lastTimeAnnounceAtMs = System.currentTimeMillis()
            } else {
                if (VoiceAutoplayLogic.shouldPropagateAnnounceOutcome(
                        outcome.result == PlayResult.NOT_STARTED,
                        outcome.userAborted,
                        outcome.earphoneDisconnected
                    )
                ) {
                    return outcome
                }
                // アナウンスの再生エラー等は省略に倒し、本体を流す。
                recordDiagnostic("時刻アナウンス再生失敗のため省略（$text）")
            }
            return null
        } finally {
            file.delete()
        }
    }

    /**
     * クリップ専用アナウンスを取得する（sub 3572）。文はその都度
     * 作られるためキャッシュせず毎回取る。無ければ null。
     */
    private fun downloadAnnounceClip(
        config: RelayCredentials.Config,
        clip: VoiceClip
    ): Pair<File, Long>? {
        val dir = File(appContext.cacheDir, "voice-clips")
        if (!dir.exists() && !dir.mkdirs()) return null
        val safeId = clip.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val file = File(dir, "announce-$safeId.mp3")
        return try {
            val connection = openConnection(
                config, VoiceAutoplayLogic.announcePath(clip.id)
            )
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    return null
                }
                val durationMs = connection
                    .getHeaderField("X-Voice-Duration-Ms")?.toLongOrNull() ?: 0L
                var total = 0L
                val tmp = File(dir, "announce-$safeId.mp3.tmp")
                connection.inputStream.use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_ANNOUNCE_BYTES) {
                                tmp.delete()
                                return null
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                val declared = connection.contentLengthLong
                if (total <= 0L ||
                    (declared > 0L && total != declared) ||
                    !tmp.renameTo(file)
                ) {
                    tmp.delete()
                    null
                } else {
                    file to durationMs
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 件数プロンプト資産を取得する。無ければ null（生成依頼へ回す）。 */
    private fun downloadPromptAsset(
        config: RelayCredentials.Config,
        count: Int
    ): Pair<File, Long>? {
        val dir = File(appContext.cacheDir, "voice-clips")
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, "earphone-queue-prompt-$count.mp3")
        return try {
            val connection = openConnection(
                config, VoiceAutoplayLogic.earphonePromptPath(count)
            )
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    return null
                }
                val durationMs = connection
                    .getHeaderField("X-Voice-Duration-Ms")?.toLongOrNull() ?: 0L
                var total = 0L
                connection.inputStream.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_PROMPT_ASSET_BYTES) return null
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (total <= 0L) {
                    file.delete()
                    null
                } else {
                    file to durationMs
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            file.delete()
            null
        }
    }

    /**
     * ack/delete の再送（v4.0.5 P2-3）。この宛先宛ての分だけ試す。
     * 反対側の中継へ送ると ack は 404 で詰まり、delete は届かない。
     */
    private fun retryPendingAcks(config: RelayCredentials.Config) {
        val url = config.url.toExternalForm()
        val ids = synchronized(pendingAckIds) {
            VoiceAutoplayLogic.pendingIdsForDestination(pendingAckIds, url)
        }
        for (id in ids) {
            if (ack(config, id)) {
                removePendingAck(config, id)
            }
        }
        val deleteIds = synchronized(pendingDeleteIds) {
            VoiceAutoplayLogic.pendingIdsForDestination(
                pendingDeleteIds, url)
        }
        for (id in deleteIds) {
            if (deleteClip(config, id)) {
                removePendingDelete(config, id)
            }
        }
    }

    private fun canPlayNow(): Boolean =
        currentDecision() == VoiceAutoplayLogic.Decision.PLAY

    /** このクリップを今鳴らしてよいか（種別ごとの条件で判定）。 */
    private fun canPlayClipNow(clip: VoiceClip?): Boolean {
        // 停止後誤再生防止 (sub 4031)。選択・ダウンロード中に
        // 中止や要約終了が起きても、開始・再開の直前で塞ぐ。
        // 自動一時停止（フォーカス一時喪失）は対象外で、続き
        // 再生できる（手動キャンセルとの分離）。
        if (clip != null) {
            val decision = Prefs.earphoneQueueDecision(appContext)
            if (!VoiceAutoplayLogic.shouldStartClip(
                    clip, decision,
                    if (decision == "summary") {
                        Prefs.summaryRequestId(appContext)
                    } else {
                        null
                    },
                    Prefs.summaryTombstoneIds(appContext).toSet(),
                    abortPending, abortStartedAtMs,
                    System.currentTimeMillis())
            ) {
                return false
            }
        }
        if (clip != null &&
            (VoiceAutoplayLogic.isGreetingClip(clip) ||
                VoiceAutoplayLogic.isQueuePromptClip(clip))
        ) {
            // sub 5550: 挨拶・確認プロンプトもドライブ中は
            // ナビ案内中だけ開始しない。
            if (Prefs.isDriveActive(appContext) &&
                navGuidanceHoldNow()
            ) {
                return false
            }
            return canPlayTargetClip()
        }
        if (clip != null && VoiceAutoplayLogic.isDriveClip(clip)) {
            // 通話中例外は実効判定 PLAY に含まれる (sub 5550)。
            // 通話経路はメディア音量と別系統なので、例外中は
            // musicVolumeZero では止めない。ナビ案内中は
            // driveGate HOLD_NAV が弾く。
            return canPlayNow() &&
                (callExceptionActive() || !musicVolumeZero()) &&
                driveGate(clip, System.currentTimeMillis()) ==
                DriveModeLogic.Gate.ALLOW
        }
        // sub 5550: ドライブモード中はナビ音声案内中だけ全種別
        // 開始しない。案内が終われば保留のまま次周期で流れる。
        if (Prefs.isDriveActive(appContext) &&
            navGuidanceHoldNow()
        ) {
            return false
        }
        return canPlayNow() && (clip == null ||
            !VoiceAutoplayLogic.isClipHeldForEarphones(
                clip.id,
                Prefs.voiceEarphoneHoldClipIds(appContext),
                earphoneRouteAvailable()
            ))
    }

    /** 現在の端末状態で decide() を評価する（通知表示と共有）。 */
    private fun currentDecision(): VoiceAutoplayLogic.Decision =
        currentVoiceDecision(appContext)

    private fun hasEarphones(): Boolean =
        VoiceAutoplayLogic.hasEarphones(outputDevices())

    // sub 5553: ナビ案内音声を最後に観測した時刻。
    @Volatile private var lastNavGuidanceActiveAtMs: Long = 0L
    // sub 5556: 案内バーストの終了時刻と現在の再開待ち。
    // 短い間隔で案内が繰り返す区間では待ちを7秒へ伸ばす。
    @Volatile private var lastNavGuidanceBurstEndAtMs: Long = 0L
    @Volatile private var navGuidanceWasActive: Boolean = false
    @Volatile private var currentNavGuidanceHoldMs: Long =
        DriveModeLogic.NAV_GUIDANCE_HOLD_MS
    // sub 5559 穴①: メディア扱い発話の連続開始時刻と、
    // 長尺 (ポッドキャスト・動画) とみなして案内扱いを
    // やめるラッチ。発話が途切れたら解除する。
    @Volatile private var mediaSpeechSinceMs: Long = 0L
    @Volatile private var mediaSpeechLongSuppressed: Boolean =
        false
    // sub 5559: 手を使わず黙らせる手段。自分の声が鳴っている
    // 間だけメディアセッションを有効にし、インカム／イヤホン
    // の再生・一時停止ボタンで手動一時停止へ倒す。鳴って
    // いない間は無効にして他アプリのボタン操作を奪わない。
    // 通話中はボタンの意味が通話操作と競合するため有効に
    // しない (止める時は通知の一時停止ボタン)。
    private var handsFreeSession: MediaSession? = null

    private fun updateHandsFreeSession(playing: Boolean) {
        try {
            if (!VoiceAutoplayLogic.handsFreeSessionActive(
                    playing = playing,
                    manualPaused =
                        Prefs.isVoiceManualPaused(appContext),
                    inCommunication = inCommunication())) {
                handsFreeSession?.isActive = false
                return
            }
            val session = handsFreeSession ?: MediaSession(
                appContext, "myuchan-voice").also { created ->
                created.setCallback(
                    object : MediaSession.Callback() {
                        override fun onPause() {
                            handler.post {
                                if (!Prefs.isVoiceManualPaused(
                                        appContext)) {
                                    setManualPaused(true)
                                    recordDiagnostic(
                                        "メディアボタンで一時停止")
                                }
                            }
                        }

                        override fun onStop() {
                            onPause()
                        }
                    }, handler)
                handsFreeSession = created
            }
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setState(
                        PlaybackState.STATE_PLAYING,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        1.0f)
                    .setActions(
                        PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_STOP)
                    .build())
            session.isActive = true
        } catch (_: Exception) {
        }
    }

    private fun releaseHandsFreeSession() {
        try {
            handsFreeSession?.isActive = false
            handsFreeSession?.release()
        } catch (_: Exception) {
        }
        handsFreeSession = null
    }

    /**
     * ナビ案内音声が今実際に鳴っているか。AudioManager の
     * 再生中構成で USAGE_ASSISTANCE_NAVIGATION_GUIDANCE を
     * 見る (通知更新時刻では判定しない)。観測したら時刻を
     * 更新し、止まってからの再開待ち判定に使う。案内の
     * 開始・終了の遷移でバースト間隔を測り、短い間隔で
     * 繰り返す区間では再開待ちを伸ばす (sub 5556)。
     */
    private fun navGuidanceActiveNow(): Boolean {
        val manager = audioManager ?: return false
        val active = try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                val playbacks =
                    manager.activePlaybackConfigurations.map {
                        it.audioAttributes.usage to
                            it.audioAttributes.contentType
                    }
                // sub 5559: 自分の再生は CONTENT_TYPE_UNKNOWN
                // なので構成に載っても案内判定には入らず、
                // 件数の差し引きはしない (穴②)。メディア扱い
                // 発話の連続長と長尺抑制ラッチをここで追う。
                val nowForSpeech = System.currentTimeMillis()
                val mediaSpeechPresent = playbacks.any {
                    VoiceAutoplayLogic.isMediaSpeechPlayback(
                        it.first, it.second)
                }
                if (mediaSpeechPresent) {
                    if (mediaSpeechSinceMs == 0L) {
                        mediaSpeechSinceMs = nowForSpeech
                    }
                    if (nowForSpeech - mediaSpeechSinceMs >=
                        VoiceAutoplayLogic
                            .MEDIA_SPEECH_GUIDANCE_MAX_MS) {
                        mediaSpeechLongSuppressed = true
                    }
                } else {
                    mediaSpeechSinceMs = 0L
                    mediaSpeechLongSuppressed = false
                }
                val continuousMs = if (mediaSpeechSinceMs > 0L) {
                    nowForSpeech - mediaSpeechSinceMs
                } else {
                    0L
                }
                VoiceAutoplayLogic.guidanceLikeActive(
                    playbacks,
                    VoiceAutoplayLogic.navNotificationRecent(
                        nowForSpeech,
                        SpeechListener
                            .lastNavigationUpdateAtMs),
                    continuousMs,
                    mediaSpeechLongSuppressed)
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
        val nowMs = System.currentTimeMillis()
        if (active) {
            lastNavGuidanceActiveAtMs = nowMs
            if (!navGuidanceWasActive) {
                val gapMs = if (lastNavGuidanceBurstEndAtMs > 0L) {
                    nowMs - lastNavGuidanceBurstEndAtMs
                } else {
                    null
                }
                currentNavGuidanceHoldMs =
                    VoiceAutoplayLogic.navGuidanceHoldMsForGap(gapMs)
            }
        } else if (navGuidanceWasActive) {
            lastNavGuidanceBurstEndAtMs = nowMs
        }
        navGuidanceWasActive = active
        return active
    }

    private fun navGuidanceHoldNow(): Boolean {
        val nowMs = System.currentTimeMillis()
        return VoiceAutoplayLogic.navGuidanceHold(
            nowMs, lastNavGuidanceActiveAtMs,
            navGuidanceActiveNow(), currentNavGuidanceHoldMs) ||
            VoiceAutoplayLogic.navNotificationWarnHold(
                nowMs,
                SpeechListener.lastNavigationUpdateAtMs,
                lastNavGuidanceActiveAtMs)
    }

    /**
     * イヤホン保留クリップを選んでよい経路か (sub 5553)。
     * 本体スピーカー以外の出口がある時はイヤホン接続時と
     * 同じ扱いで、イヤホン保留の要約・通常・朝
     * ブリーフィングも流す。出口が本体スピーカーだけなら
     * 流さない (ドライブ切り忘れ時の漏れ防止)。
     * 接続遷移・挨拶判定の hasEarphones() 自体は実機器の
     * まま変えない (挨拶の誤発火防止)。
     */
    private fun earphoneRouteAvailable(): Boolean =
        VoiceAutoplayLogic.hasNonSpeakerExit(outputDevices())

    private fun isPlaying(): Boolean = synchronized(playbackLock) { playbackLatch != null }

    // ---------- 再生 ----------

    /**
     * 連続再生の繋ぎ目に句点くらいの間を空ける（sub 3614）。
     * 前の再生が終わってから CLIP_GAP_MS 経っていない分だけ待つ。
     * ダウンロード等で既に空いていれば待たない。開始しない場合は
     * その PlayOutcome を返し、このクリップは消費しない。
     *
     * 中止: 間待ちの前後（ダウンロード中・待ち終了直前）に押された
     * 分も含め、abortPending が立っていたら開始しない。後始末は
     * abortPending 側が残りを保留へ回す。
     * 切断: 直前の再生がイヤホン経路で、連続再生の途中（終了から
     * 10秒以内）にイヤホンが外れていたら、スピーカーへ切り替えず
     * イヤホン待ちにする（既存方針）。間が空いた後の新規再生は
     * 従来どおりスピーカー可。
     * マナー等の条件喪失は開始直前チェックが従来どおり拾う。
     */
    private fun waitClipGap(): PlayOutcome? {
        // sub 4845: 繋ぎ目で手動一時停止されたら次のクリップを
        // 開始せず、消費もしない。再開後の周期で改めて流れる。
        if (Prefs.isVoiceManualPaused(appContext)) {
            return PlayOutcome(
                PlayResult.NOT_STARTED, "手動一時停止中",
                0L, false, stopQueue = true
            )
        }
        val sinceEndMs = SystemClock.elapsedRealtime() -
            lastPlaybackEndedElapsedMs
        if (lastPlaybackEndedElapsedMs > 0L && sinceEndMs <= 10_000L) {
            if (abortPending) {
                return PlayOutcome(
                    PlayResult.NOT_STARTED, "繋ぎ目の間待ち中に中止",
                    0L, false, stopQueue = true
                )
            }
            if (lastPlaybackHadEarphones && !hasEarphones()) {
                return PlayOutcome(
                    PlayResult.NOT_STARTED, "繋ぎ目でイヤホンが外れた",
                    0L, false, earphoneDisconnected = true
                )
            }
        }
        inClipGapWait = true
        try {
            while (true) {
                val remaining = VoiceAutoplayLogic.clipGapRemainingMs(
                    lastPlaybackEndedElapsedMs, SystemClock.elapsedRealtime()
                )
                if (remaining <= 0L) break
                if (abortPending) {
                    return PlayOutcome(
                        PlayResult.NOT_STARTED, "繋ぎ目の間待ち中に中止",
                        0L, false, stopQueue = true
                    )
                }
                try {
                    Thread.sleep(minOf(remaining, 50L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            // 最後のスリープ中に押された中止も拾う。
            if (lastPlaybackEndedElapsedMs > 0L &&
                SystemClock.elapsedRealtime() -
                lastPlaybackEndedElapsedMs <= 10_000L && abortPending
            ) {
                return PlayOutcome(
                    PlayResult.NOT_STARTED, "繋ぎ目の間待ち中に中止",
                    0L, false, stopQueue = true
                )
            }
            return null
        } finally {
            inClipGapWait = false
        }
    }

    /** メインスレッドで再生を開始し、終了までネットワークスレッドで待つ。 */
    private fun playBlocking(clip: VoiceClip, file: File): PlayOutcome {
        waitClipGap()?.let { return it }
        val latch = CountDownLatch(1)
        synchronized(playbackLock) {
            if (playbackLatch != null) {
                return PlayOutcome(PlayResult.INTERRUPTED, "再生中のため開始しない", 0L, false)
            }
            playbackLatch = latch
            playbackResult = null
            playbackReason = ""
            playbackProgressMs = 0L
            playbackMarkPlayedEligible = false
            playbackEarphoneDisconnected = false
            playbackUserAborted = false
            playbackFocusBlocked = false
            playbackFocusBlockedLong = false
            playbackFocusLostPermanent = false
            playbackClipId = clip.id
            playbackClip = clip
            playbackPaused = false
            playbackNavPaused = false
            playbackManualPaused =
                Prefs.isVoiceManualPaused(appContext)
            playbackCancelled = false
            playbackStartedAtMs = System.currentTimeMillis()
        }
        handler.post { startPlaybackOnMain(clip, file) }
        val timeoutMs = ((clip.durationMs.takeIf { it > 0 } ?: DEFAULT_DURATION_MS) +
            PLAYBACK_TIMEOUT_MARGIN_MS).coerceAtMost(MAX_PLAYBACK_TIMEOUT_MS)
        // 一時停止中は制限時間を延ばす（続きから再生するため）が、
        // フォーカスが戻らないまま busy を塞がないよう合計に上限を置く。
        var deadline = SystemClock.elapsedRealtime() + timeoutMs
        var pausedTotalMs = 0L
        var lastFocusRetryPausedTotalMs = 0L
        var finished = false
        try {
            while (true) {
                val waitMs = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (latch.await(minOf(waitMs, 1_000L), TimeUnit.MILLISECONDS)) {
                    finished = true
                    break
                }
                // エラー後は currentPosition が読めないことがあるため、
                // 再生中に最後に確認できた位置を保持しておく。
                samplePlaybackProgress()
                // sub 5556: 再生開始後に通話が始まったら、保持中の
                // フォーカス (MAY_DUCK) を即手放す。保持したままだと
                // 通話側がダッキングされ相手の声が小さくなる。
                if (inCommunication() &&
                    Prefs.isDriveActive(appContext)) {
                    val held = synchronized(playbackLock) {
                        val r = focusRequest
                        focusRequest = null
                        r
                    }
                    if (held != null) {
                        try {
                            audioManager
                                ?.abandonAudioFocusRequest(held)
                        } catch (_: Exception) {
                        }
                        recordDiagnostic(
                            "通話開始でフォーカスを手放した")
                    }
                }
                // ドライブ再生中にナビ案内が始まったら即止める。
                // 止めた話は流し直さない（期限・鮮度優先、sub 3679）。
                // sub 5550: drive_talk 以外もドライブモード中は
                // ナビ案内中だけ一時停止し、案内が静かになったら
                // 続きから再開する（保留・要約仕様は壊さない）。
                val playingClip = synchronized(playbackLock) { playbackClip }
                if (playingClip != null &&
                    VoiceAutoplayLogic.isDriveClip(playingClip) &&
                    navGuidanceActiveNow()
                ) {
                    finishPlayback(
                        PlayResult.INTERRUPTED, "ナビ案内を優先して停止",
                        markPlayedEligible = true
                    )
                    finished = true
                    break
                }
                if (playingClip != null &&
                    !VoiceAutoplayLogic.isDriveClip(playingClip) &&
                    Prefs.isDriveActive(appContext) &&
                    !playbackManualPaused &&
                    !Prefs.isVoiceManualPaused(appContext)
                ) {
                    val navHold = navGuidanceHoldNow()
                    if (!playbackNavPaused && navHold) {
                        playbackNavPaused = true
                        handler.post { pausePlayback() }
                        recordDiagnostic(
                            "ナビ案内を優先して一時停止")
                    } else if (playbackNavPaused && !navHold) {
                        playbackNavPaused = false
                        handler.post { resumePlayback() }
                        recordDiagnostic(
                            "ナビ案内が終わったので再開")
                    }
                }
                // sub 4845 自己修復: 設定経由の通知が届かなくても
                // Prefs の希望値へ寄せる。
                if (Prefs.isVoiceManualPaused(appContext) &&
                    !playbackManualPaused) {
                    pausePlaybackManual()
                }
                if (playbackManualPaused) {
                    // sub 4845: 手動一時停止は上限なし。制限時間
                    // だけ延ばし、フォーカス停止の上限・再取得
                    // 判定には数えない。再開済みで保留条件も
                    // 解けたら続きから鳴らす。
                    deadline += 1_000L
                    // sub 5400: フォーカス停止が重なっていても、
                    // 本人が再開済みなら取り直して続きから鳴らす。
                    if (!Prefs.isVoiceManualPaused(appContext) &&
                        canPlayClipNow(clip)) {
                        playbackManualPaused = false
                        handler.post {
                            resumePlayback(manualResume = true)
                        }
                    }
                } else if (playbackPaused) {
                    // sub 5550: ナビ一時停止はフォーカス停止の
                    // 上限に数えない（案内が長くても畳まない）。
                    if (!playbackNavPaused) {
                        pausedTotalMs += 1_000L
                    }
                    deadline += 1_000L
                    // sub 4101: AUDIOFOCUS_LOSS（他メディアが
                    // フォーカスを取った）では GAIN が来ないため、
                    // 他メディアが鳴っていない時にフォーカスを
                    // 取り直して続きから再開する。鳴っている間に
                    // 取り直すとダッキングで重なるのでしない。
                    if (!playbackNavPaused &&
                        VoiceAutoplayLogic.shouldRetryAudioFocus(
                            audioManager?.isMusicActive == true,
                            pausedTotalMs,
                            lastFocusRetryPausedTotalMs,
                            permanentLoss =
                                playbackFocusLostPermanent,
                            inCall = inCall())) {
                        lastFocusRetryPausedTotalMs = pausedTotalMs
                        val request = synchronized(playbackLock) {
                            focusRequest
                        }
                        val regained = request != null && try {
                            audioManager?.requestAudioFocus(request) ==
                                AudioManager
                                    .AUDIOFOCUS_REQUEST_GRANTED
                        } catch (_: Exception) {
                            false
                        }
                        if (regained) {
                            // 中止・切断と競合して所有者を失った
                            // 要求は即放棄する (レビュー P2-2)。
                            val stillOurs =
                                synchronized(playbackLock) {
                                    focusRequest === request &&
                                        playbackPaused &&
                                        playbackLatch != null
                                }
                            if (stillOurs) {
                                handler.post { resumePlayback() }
                            } else if (request != null) {
                                try {
                                    audioManager
                                        ?.abandonAudioFocusRequest(
                                            request)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    if (pausedTotalMs >= VoiceAutoplayLogic
                            .maxPauseTotalMs(
                                VoiceAutoplayLogic
                                    .isSummaryRelatedClip(clip))) {
                        finishPlayback(
                            PlayResult.INTERRUPTED,
                            "音声フォーカスが戻らず一時停止が長すぎる",
                            markPlayedEligible = true,
                            focusBlocked = true,
                            focusBlockedLong = true
                        )
                        finished = true
                        break
                    }
                } else {
                    // 再開したら連続遮断時間を数え直す (P2-4)。
                    pausedTotalMs = 0L
                    lastFocusRetryPausedTotalMs = 0L
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        break
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (!finished) {
            finishPlayback(PlayResult.ERROR, "再生が制限時間を超えた", markPlayedEligible = true)
        }
        val outcome = synchronized(playbackLock) {
            PlayOutcome(
                playbackResult ?: PlayResult.ERROR,
                playbackReason.ifEmpty { "理由不明" },
                playbackProgressMs,
                playbackMarkPlayedEligible,
                playbackEarphoneDisconnected,
                playbackUserAborted,
                focusBlocked = playbackFocusBlocked,
                focusBlockedLong = playbackFocusBlockedLong
            )
        }
        // 実際に聞こえた再生だけ繋ぎ目の起点にする（開始できな
        // かった分で次の開始を遅らせない）。
        if (outcome.result == PlayResult.COMPLETED || outcome.progressMs > 0L) {
            lastPlaybackEndedElapsedMs = SystemClock.elapsedRealtime()
            lastPlaybackHadEarphones = hasEarphones()
        }
        return outcome
    }

    private fun startPlaybackOnMain(clip: VoiceClip, file: File) {
        // sub 4045: 開始処理全体をガードし、例外でメイン
        // スレッドごと落とさない。クラス名は診断へ残す。
        try {
            startPlaybackOnMainInternal(clip, file)
        } catch (e: Throwable) {
            Prefs.recordVoiceException(
                appContext, "startPlaybackOnMain", e)
            finishPlayback(
                PlayResult.ERROR,
                "再生開始で例外 ${e.javaClass.simpleName}",
                markPlayedEligible = true)
        }
    }

    private fun startPlaybackOnMainInternal(clip: VoiceClip, file: File) {
        // sub 4845: 開始直前に手動一時停止されたら、クリップを
        // 消費せず止めたまま待つ。再開時に resumePlayback が
        // 続き（最初）から鳴らす。プレイヤーはまだ無いので、
        // 再開側で開始し直せるよう開始処理をやり直す印を付ける。
        if (Prefs.isVoiceManualPaused(appContext)) {
            playbackManualPaused = true
            showPlaybackNotification()
            // 再開時にこの開始処理を再実行する（下の resume 側）。
            synchronized(playbackLock) {
                pendingManualStartClip = clip
                pendingManualStartFile = file
            }
            return
        }
        // 開始直前の再確認（ダウンロード中に外れた場合に鳴らさない）。
        if (!started || !Prefs.isVoiceAutoplayEnabled(appContext) || !canPlayClipNow(clip)) {
            finishPlayback(PlayResult.NOT_STARTED, "開始直前に条件が外れた")
            return
        }
        val inCallNow = inCommunication()
        val attributes = AudioAttributes.Builder()
            .setUsage(VoiceAutoplayLogic.playbackUsage(
                inCallNow, Prefs.isDriveActive(appContext)))
            .setContentType(VoiceAutoplayLogic.ownPlaybackContentType())
            .build()
        // フォーカスはクリップごとに取得・解放する (sub 4031
        // 判断)。要約中保持すると生成待ち（停滞判定まで最大
        // 20分）の間ずっと音楽がダッキングされ、他アプリの
        // フォーカスも塞ぐ。繋ぎ目の短い無音で音楽が一瞬戻る
        // 副作用より、長時間ダッキングの害が大きいため保持
        // しない。保持するなら生成待ち上限付きが前提になる。
        val request = AudioFocusRequest.Builder(focusGainType())
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
              try {
                when (change) {
                    // チャット送信音や通知音などの一時的な割り込みでは
                    // 止めず一時停止し、戻ったら続きから再生する。
                    // 以前は中断扱いで ack されず、次回ポーリングで
                    // 最初から流れて二重に聞こえた（sub 3377）。
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pausePlayback()
                    AudioManager.AUDIOFOCUS_GAIN -> resumePlayback()
                    // sub 4101: 他メディアがフォーカスを取った
                    // AUDIOFOCUS_LOSS でも即中断にしない。一時
                    // 停止して、他メディア終了後にフォーカスを
                    // 取り直して続きから再開する（上限は
                    // playBlocking 側）。従来は要約パートが中断
                    // 扱いで再試行待ちになり、排他で通常音声
                    // まで止まっていた。
                    AudioManager.AUDIOFOCUS_LOSS ->
                        if (playbackManualPaused ||
                            Prefs.isVoiceManualPaused(appContext) ||
                            VoiceAutoplayLogic
                                .isSummaryRelatedClip(clip)) {
                            playbackFocusLostPermanent = true
                            pausePlayback()
                        } else {
                            finishPlayback(
                                PlayResult.INTERRUPTED,
                                "音声フォーカス喪失",
                                markPlayedEligible = true,
                                focusBlocked = true)
                        }
                    // LOSS_TRANSIENT_CAN_DUCK は音量が下がるだけなので続ける。
                }
              } catch (e: Exception) {
                Prefs.recordVoiceException(
                    appContext, "audioFocusChange", e)
              }
            }, handler)
            .build()
        // sub 5549→5550: 通話中例外の再生はフォーカスを取らない
        // (通話側をダッキング/停止させない)。ナビ優先は
        // navGuidanceHold + 再生中の一時停止で止める。
        val requestFocus = VoiceAutoplayLogic
            .shouldRequestAudioFocus(
                inCallNow, Prefs.isDriveActive(appContext))
        val focusResult = if (!requestFocus) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else try {
            audioManager?.requestAudioFocus(request)
        } catch (_: Exception) {
            null
        }
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            finishPlayback(
                PlayResult.NOT_STARTED, "音声フォーカスが取れなかった",
                focusBlocked = true)
            return
        }
        // sub 5556: 取得していない要求を保持・放棄しない。
        // 未取得要求の abandon は相手側のフォーカス状態を
        // 揺らす恐れがあるため、取得した時だけ保持する。
        synchronized(playbackLock) {
            focusRequest = if (requestFocus) request else null
        }
        // 新しい一時停止型が上に乗ったので旧要求は即返してよい。
        flushPendingPauseAbandon()
        try {
            val mediaPlayer = MediaPlayer()
            synchronized(playbackLock) { player = mediaPlayer }
            mediaPlayer.setAudioAttributes(attributes)
            // sub 5142: 再生中は画面OFFでもCPUを起こしておく
            // （公式の背景再生手順）。一時停止・終了で解放される。
            try {
                mediaPlayer.setWakeMode(
                    appContext, PowerManager.PARTIAL_WAKE_LOCK)
            } catch (_: Exception) {
            }
            // v3.9.109 (sub 3522): 設定の声の音量（既定80%）を
            // イヤホン／スピーカー共通で適用する。
            val gain = VoiceAutoplayLogic.voiceVolumeGain(
                Prefs.voiceVolumePercent(appContext)
            ) * VoiceAutoplayLogic.playbackGainScale(
                inCallNow, Prefs.isDriveActive(appContext))
            mediaPlayer.setVolume(gain, gain)
            mediaPlayer.setDataSource(file.absolutePath)
            mediaPlayer.setOnCompletionListener {
                try {
                    finishPlayback(PlayResult.COMPLETED, "最後まで再生")
                } catch (e: Exception) {
                    Prefs.recordVoiceException(
                        appContext, "playbackCompletion", e)
                }
            }
            mediaPlayer.setOnErrorListener { _, what, extra ->
                try {
                    finishPlayback(PlayResult.ERROR, "再生エラー($what/$extra)", markPlayedEligible = true)
                } catch (e: Exception) {
                    Prefs.recordVoiceException(
                        appContext, "playbackError", e)
                }
                true
            }
            mediaPlayer.prepare()
            // sub 4845: prepare 中に手動一時停止されたら鳴らさず
            // 止めたまま待つ（再開時に resumePlayback が start）。
            if (Prefs.isVoiceManualPaused(appContext)) {
                playbackManualPaused = true
                showPlaybackNotification()
                return
            }
            // prepare の間にも条件が変わり得るため、start の直前にもう一度見る。
            if (!canPlayClipNow(clip)) {
                finishPlayback(PlayResult.NOT_STARTED, "開始直前に条件が外れた")
                return
            }
            // sub 4101: prepare 中にフォーカスを失って一時
            // 停止状態なら開始しない。再開時に resumePlayback
            // が start する。
            if (!playbackPaused && !playbackManualPaused) {
                mediaPlayer.start()
                updateHandsFreeSession(true)
            }
            showPlaybackNotification()
            if (clip.label.isNotBlank()) onPlaybackStarted(clip.label)
        } catch (e: Throwable) {
            // デコードOOM等も含め、再生開始の失敗として畳む。
            Log.w(TAG, "Voice playback failed: ${e.javaClass.simpleName}")
            Prefs.recordVoiceException(
                appContext, "startPlaybackPrepare", e)
            finishPlayback(PlayResult.ERROR, "再生開始で例外 ${e.javaClass.simpleName}", markPlayedEligible = true)
        }
    }

    private fun pausePlayback() {
        // 自動一時停止（フォーカス喪失・ナビ案内）でも、鳴って
        // いない間はボタンを手放す。再開時に再有効化する。
        updateHandsFreeSession(false)
        // 自動一時停止はフォーカス一時喪失だけ。手動キャンセル
        // 済みの再生を一時停止状態にしない (sub 4031)。
        if (playbackCancelled) return
        var pausedNow = false
        synchronized(playbackLock) {
            val mediaPlayer = player ?: return
            try {
                // sub 4101: prepare 直後等 isPlaying がまだ
                // false でも一時停止状態にする。そうしないと
                // フォーカス喪失後に start して重なる／再開
                // 判定が効かない。
                if (mediaPlayer.isPlaying) {
                    mediaPlayer.pause()
                }
                if (!playbackPaused) {
                    playbackPaused = true
                    pausedNow = true
                }
            } catch (_: Exception) {
            }
        }
        if (pausedNow) {
            lastPlayResult = "一時停止中（音声フォーカス一時喪失）"
            recordDiagnostic("再生を一時停止")
        }
    }

    private fun samplePlaybackProgress() {
        synchronized(playbackLock) {
            val mediaPlayer = player ?: return
            try {
                val position = mediaPlayer.currentPosition.toLong()
                if (position > playbackProgressMs) playbackProgressMs = position
            } catch (_: Exception) {
            }
        }
    }

    private fun resumePlayback(manualResume: Boolean = false) {
        // 手動キャンセル後はフォーカスが戻っても再開しない。
        if (playbackCancelled) return
        // sub 4845: 手動一時停止中はフォーカスが戻っても鳴らさ
        // ない。フォーカス停止の印だけ落として待つ。
        if (playbackManualPaused ||
            Prefs.isVoiceManualPaused(appContext)) {
            playbackPaused = false
            return
        }
        // sub 4845: 開始直前に止められていた分は開始からやり直す。
        val pendingClip: VoiceClip?
        val pendingFile: File?
        synchronized(playbackLock) {
            pendingClip = pendingManualStartClip
            pendingFile = pendingManualStartFile
            pendingManualStartClip = null
            pendingManualStartFile = null
        }
        if (pendingClip != null && pendingFile != null) {
            startPlaybackOnMain(pendingClip, pendingFile)
            return
        }
        // 再生中（止まっていない）に来た GAIN では何もしない。
        if (!manualResume && !playbackPaused) return
        // 再開時も開始時と同じ条件を確認する（イヤホン接続待ちの分を含む）。
        val clip = synchronized(playbackLock) { playbackClip }
        if (!started || !Prefs.isVoiceAutoplayEnabled(appContext) || !canPlayClipNow(clip)) {
            if (manualResume && started &&
                Prefs.isVoiceAutoplayEnabled(appContext)) {
                // 手動再開だがマナー等の保留条件が重なっている。
                // クリップを畳まず止めたまま待ち、条件が戻ったら
                // playBlocking 側が再開する。
                playbackManualPaused = true
                showPlaybackNotification()
                return
            }
            finishPlayback(PlayResult.INTERRUPTED, "再開時に条件が外れていた")
            return
        }
        // 手動一時停止で手放したフォーカスを取り直す。
        // sub 5556: 通話中 (ドライブ) は取り直さない。取得すると
        // 通話側がダッキングされ相手の声が小さくなるため。
        if (playbackFocusLostPermanent &&
            VoiceAutoplayLogic.shouldRequestAudioFocus(
                inCommunication(),
                Prefs.isDriveActive(appContext))) {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(VoiceAutoplayLogic.ownPlaybackContentType())
                .build()
            val request = AudioFocusRequest.Builder(focusGainType())
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener({ change ->
                    try {
                        when (change) {
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                                pausePlayback()
                            AudioManager.AUDIOFOCUS_GAIN ->
                                resumePlayback()
                            AudioManager.AUDIOFOCUS_LOSS -> {
                                val current = synchronized(
                                    playbackLock) { playbackClip }
                                if (playbackManualPaused ||
                                    Prefs.isVoiceManualPaused(
                                        appContext) ||
                                    (current != null &&
                                        VoiceAutoplayLogic
                                            .isSummaryRelatedClip(
                                                current))) {
                                    playbackFocusLostPermanent = true
                                    pausePlayback()
                                } else {
                                    finishPlayback(
                                        PlayResult.INTERRUPTED,
                                        "音声フォーカス喪失",
                                        markPlayedEligible = true,
                                        focusBlocked = true)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Prefs.recordVoiceException(
                            appContext, "audioFocusChange", e)
                    }
                }, handler)
                .build()
            val granted = try {
                audioManager?.requestAudioFocus(request) ==
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } catch (_: Exception) {
                false
            }
            if (granted) {
                synchronized(playbackLock) {
                    focusRequest = request
                }
                flushPendingPauseAbandon()
                playbackFocusLostPermanent = false
            }
            // 取れなくても本人の明示再開なので鳴らす（ダッキング）。
        }
        synchronized(playbackLock) {
            // sub 4845: 手動再開ではフォーカス停止でなくても
            // 止まっているプレイヤーを start する。
            val mediaPlayer = player ?: return
            try {
                // 一時停止中に設定が変わっていたら再開時に反映する。
                val gain = VoiceAutoplayLogic.voiceVolumeGain(
                    Prefs.voiceVolumePercent(appContext)
                ) * VoiceAutoplayLogic.playbackGainScale(
                    inCommunication(), Prefs.isDriveActive(appContext))
                mediaPlayer.setVolume(gain, gain)
                mediaPlayer.start()
                playbackPaused = false
                updateHandsFreeSession(true)
                if (manualResume) {
                    recordDiagnostic("一時停止から再開した")
                }
                Unit
            } catch (_: Exception) {
                // 再開できなければ中断として畳む。進捗次第で流し直さない。
                handler.post {
                    finishPlayback(PlayResult.INTERRUPTED, "一時停止から再開できなかった", markPlayedEligible = true)
                }
            }
        }
    }

    /** 再生を畳む（冪等）。結果は playBlocking 側へ latch で返す。 */
    private fun finishPlayback(
        result: PlayResult,
        reason: String,
        markPlayedEligible: Boolean = false,
        earphoneDisconnected: Boolean = false,
        userAborted: Boolean = false,
        focusBlocked: Boolean = false,
        focusBlockedLong: Boolean = false
    ) {
        val latch: CountDownLatch
        val mediaPlayer: MediaPlayer?
        val request: AudioFocusRequest?
        synchronized(playbackLock) {
            latch = playbackLatch ?: return
            playbackLatch = null
            playbackResult = result
            playbackReason = reason
            playbackMarkPlayedEligible = markPlayedEligible
            playbackEarphoneDisconnected = earphoneDisconnected
            playbackUserAborted = userAborted
            playbackFocusBlocked = focusBlocked
            playbackFocusBlockedLong = focusBlockedLong
            if (userAborted) playbackCancelled = true
            playbackPaused = false
            playbackNavPaused = false
            playbackManualPaused = false
            pendingManualStartClip = null
            pendingManualStartFile = null
            mediaPlayer = player
            // 流し直すかの判定用に、どこまで再生したかを残す。
            playbackProgressMs = maxOf(
                playbackProgressMs,
                try {
                    mediaPlayer?.currentPosition?.toLong() ?: 0L
                } catch (_: Exception) {
                    0L
                }
            )
            player = null
            playbackClip = null
            playbackClipId = null
            request = focusRequest
            focusRequest = null
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        if (request != null) {
            // sub 5247: 一時停止型（動画・ポッドキャスト）では
            // 返却を少し遅らせる。文ごとのクリップの繋ぎ目
            // （約0.45秒）で相手が一瞬再開して途切れるのを
            // 防ぐ。次のクリップが始まれば新しい要求が上に
            // 乗るので、遅れた返却で相手は再開しない。中止・
            // フォーカス喪失時は即返して相手を戻す。
            if (focusPauseType && !userAborted && !focusBlocked) {
                val runnable = Runnable {
                    synchronized(playbackLock) {
                        if (pendingPauseAbandon === request) {
                            pendingPauseAbandon = null
                            pendingPauseAbandonRunnable = null
                        }
                    }
                    try {
                        audioManager?.abandonAudioFocusRequest(request)
                    } catch (_: Exception) {
                    }
                }
                synchronized(playbackLock) {
                    pendingPauseAbandon = request
                    pendingPauseAbandonRunnable = runnable
                }
                handler.postDelayed(runnable, 1500L)
            } else {
                try {
                    audioManager?.abandonAudioFocusRequest(request)
                } catch (_: Exception) {
                }
            }
        }
        // sub 4101: 要約セッション中はパートの繋ぎ目・待ち
        // 状態でも中止入口を残す。要約でなければ従来どおり消す。
        if (Prefs.isVoiceManualPaused(appContext) &&
            Prefs.earphoneQueueDecision(appContext) == "summary") {
            // sub 4845: 要約待ちの一時停止中は再開入口を残す。
            showPlaybackNotification()
        } else if (!userAborted &&
            Prefs.earphoneQueueDecision(appContext) == "summary") {
            showSummaryWaitNotification()
        } else {
            cancelPlaybackNotification()
        }
        updateHandsFreeSession(false)
        latch.countDown()
    }

    // ---------- 中継サーバー ----------

    private fun fetchClips(config: RelayCredentials.Config): List<VoiceClip>? {
        return try {
            val connection = openConnection(config, VoiceAutoplayLogic.clipsPath())
            try {
                lastFetchHttpCode = connection.responseCode
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    lastFetchResult = if (connection.responseCode == 401) {
                        "HTTP 401（中継の鍵が合わない。設定の中継で再ペアリングが必要）"
                    } else {
                        "HTTP ${connection.responseCode}"
                    }
                    return null
                }
                val body = connection.inputStream.use { input ->
                    val buffer = ByteArray(MAX_LIST_BYTES + 1)
                    var total = 0
                    while (total < buffer.size) {
                        val read = input.read(buffer, total, buffer.size - total)
                        if (read < 0) break
                        total += read
                    }
                    if (total > MAX_LIST_BYTES) {
                        // HTTP 200 自体は「中継は生きている」証拠。
                        // 切替の票にはせず、票も消す（v4.0.5 P2-5）。
                        lastFetchResult = "応答が大きすぎる"
                        return null
                    }
                    String(buffer, 0, total, Charsets.UTF_8)
                }
                try {
                    parseClips(body).also {
                        lastFetchResult = "HTTP 200・${it.size}件"
                    }
                } catch (e: Exception) {
                    // 本文パース失敗でも HTTP 200 は接続失敗ではない。
                    // lastFetchHttpCode=200 のまま返し、切替の票に
                    // しない（v4.0.5 P2-5）。
                    lastFetchResult =
                        "HTTP 200・本文パース失敗 ${e.javaClass.simpleName}"
                    null
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            lastFetchHttpCode = null
            Log.w(TAG, "Voice clip list fetch failed: ${e.javaClass.simpleName}")
            lastFetchResult = "例外 ${e.javaClass.simpleName}"
            null
        }
    }

    private fun parseClips(body: String): List<VoiceClip> {
        val array = JSONObject(body).optJSONArray("clips") ?: return emptyList()
        val clips = ArrayList<VoiceClip>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (id.isEmpty()) continue
            clips.add(
                VoiceClip(
                    id = id,
                    label = item.optString("label"),
                    durationMs = item.optLong("duration_ms"),
                    bytes = item.optLong("bytes"),
                    kind = if (item.isNull("kind")) null else
                        item.optString("kind").trim()
                            .ifEmpty { null },
                    createdAtMs = VoiceAutoplayLogic.parseCreatedAtMs(
                        item.optString("created_at")
                    ),
                    hasAnnounce = item.optBoolean("announce"),
                    // 明示的JSON nullはoptStringが文字列"null"を返す
                    // ため、isNullで先に弾く (sub 3663)。
                    summaryRequestId =
                        if (item.isNull("summary_request_id")) null else
                            item.optString("summary_request_id")
                                .trim().ifEmpty { null },
                    summaryPart = item.optInt("summary_part"),
                    summaryTotal = item.optInt("summary_total"),
                    driveCategory =
                        if (item.isNull("drive_category")) null else
                            item.optString("drive_category")
                                .trim().ifEmpty { null },
                    driveOutingId =
                        if (item.isNull("drive_outing_id")) null else
                            item.optString("drive_outing_id")
                                .trim().ifEmpty { null },
                    expiresAtMs = VoiceAutoplayLogic.parseCreatedAtMs(
                        item.optString("expires_at")
                    )
                )
            )
        }
        return clips
    }

    private fun downloadClip(config: RelayCredentials.Config, clip: VoiceClip): File? {
        val dir = File(appContext.cacheDir, "voice-clips")
        if (!dir.exists() && !dir.mkdirs()) return null
        val safeId = clip.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val file = File(dir, "$safeId.mp3")
        return try {
            val connection = openConnection(config, VoiceAutoplayLogic.clipPath(clip.id))
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    lastFetchResult = if (connection.responseCode == 401) {
                        "音声取得 HTTP 401（中継の鍵が合わない。再ペアリングが必要）"
                    } else {
                        "音声取得 HTTP ${connection.responseCode}"
                    }
                    return null
                }
                var total = 0L
                connection.inputStream.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_CLIP_BYTES) return null
                            output.write(buffer, 0, read)
                        }
                    }
                }
                // 空、または申告サイズより短い（途中で切れた）ものは再生しない。
                if (total <= 0L || (clip.bytes > 0 && total < clip.bytes)) {
                    file.delete()
                    null
                } else {
                    file
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Voice clip download failed: ${e.javaClass.simpleName}")
            lastFetchResult = "音声取得 例外 ${e.javaClass.simpleName}"
            file.delete()
            null
        }
    }

    private fun ack(config: RelayCredentials.Config, id: String): Boolean {
        return try {
            val connection = openConnection(config, VoiceAutoplayLogic.ackPath(id))
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(0)
                connection.outputStream.use { }
                // 404 はクリップが既に無い（削除・期限切れ・掃除済み）
                // 状態で、ack の目的は達成済みとして畳む。再送待ちに
                // 残すと反対側宛ての誤送信等で永久に詰まる（P2-3）。
                connection.responseCode == HttpURLConnection.HTTP_OK ||
                    connection.responseCode ==
                    HttpURLConnection.HTTP_NO_CONTENT ||
                    connection.responseCode ==
                    HttpURLConnection.HTTP_NOT_FOUND
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * キュー削除（v3.9.101、sub 3480）。中継側の行を物理削除する。
     * 旧Worker（削除口なし）では404/405になるため、その場合は
     * ackで保留キューから外す形へ倒す。既に無い（404の削除口
     * 応答と区別できない）場合もackで確定させる。
     */
    private fun deleteClip(config: RelayCredentials.Config, id: String): Boolean {
        return try {
            val connection =
                openConnection(config, VoiceAutoplayLogic.deletePath(id))
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(0)
                connection.outputStream.use { }
                when (connection.responseCode) {
                    HttpURLConnection.HTTP_OK,
                    HttpURLConnection.HTTP_NO_CONTENT -> true
                    // 旧Worker（削除口なし）だけackへ倒す。
                    // それ以外の失敗は削除自体を再試行する。
                    HttpURLConnection.HTTP_NOT_FOUND,
                    HttpURLConnection.HTTP_BAD_METHOD -> ack(config, id)
                    else -> false
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun openConnection(
        config: RelayCredentials.Config,
        path: String
    ): HttpURLConnection {
        // 宛先はグロー中継設定から導く。接頭辞つき予備でも通るよう
        // 設定URLの接頭辞を保って組み立てる（sub3770）。
        val url = config.resolve(path)
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("X-Relay-Read-Key", config.key)
            // 既定UAだと Cloudflare のエッジに弾かれることがある（sub 1961 実測）。
            setRequestProperty("User-Agent", MascotService.GLOW_RELAY_USER_AGENT)
        }
    }


    // ---------- ドライブモード段1 (sub 3679) ----------

    private fun driveGate(
        clip: VoiceClip,
        nowMs: Long
    ): DriveModeLogic.Gate {
        val hourJst = Instant.ofEpochMilli(nowMs)
            .atZone(ZoneId.of("Asia/Tokyo")).hour
        val speed = if (driveSpeedAtMs > 0L &&
            nowMs - driveSpeedAtMs <= 30_000L
        ) {
            driveSpeedKmh
        } else {
            null
        }
        return DriveModeLogic.gate(
            DriveModeLogic.GateInput(
                clip = clip,
                nowMs = nowMs,
                hourJst = hourJst,
                outingActive = Prefs.isDriveActive(appContext),
                outingId = Prefs.driveOutingId(appContext),
                preset = Prefs.drivePreset(appContext),
                more = Prefs.isDriveMore(appContext),
                hasEarphones = hasEarphones(),
                lastNavUpdateMs = if (navGuidanceActiveNow()) {
                    System.currentTimeMillis()
                } else {
                    lastNavGuidanceActiveAtMs
                },
                lastDriveEndedMs = Prefs.driveLastEndedMs(appContext),
                recentSpeech = Prefs.driveSpeechHistory(appContext),
                speedKmh = speed,
                quietUntilMs = Prefs.driveQuietUntilMs(appContext),
                // 未選択（null）は 0＝口数プリセットの間隔が有効。
                // 明示選択した時だけその値で上書きする (v4.0.66)。
                intervalOverrideMs = DriveModeLogic.intervalOverrideMs(
                    Prefs.talkIntervalSec(appContext)
                ),
                talkEnabled = Prefs.isTalkEnabled(appContext)
            )
        )
    }

    /**
     * おでかけ状態を進める。終了（手動OFFは設定側、ここでは
     * インカム切断30分・12時間上限）と、自動ON時の開始
     * （インカム接続＋走行確定）だけを扱う。手動ONは設定画面が
     * 直接 Prefs へ書く。位置権限が無くても手動ONは止めない。
     */
    private fun updateDriveOuting(nowMs: Long) {
        val intercomConnected = IntercomRecorder.state.connected
        if (intercomConnected == false) {
            // 切断を観測したら手動オフの尊重を解除し、次回接続で
            // 自動開始できるようにする (sub 5561)。
            Prefs.setDriveAutoSuppressed(appContext, false)
        }
        if (Prefs.isDriveActive(appContext)) {
            if (intercomConnected == false) {
                if (Prefs.driveDisconnectedSinceMs(appContext) <= 0L) {
                    Prefs.setDriveDisconnectedSinceMs(appContext, nowMs)
                }
            } else if (intercomConnected == true) {
                Prefs.setDriveDisconnectedSinceMs(appContext, 0L)
            }
            val endReason = DriveModeLogic.endReason(
                startedAtMs = Prefs.driveStartedAtMs(appContext),
                intercomConnected = intercomConnected,
                disconnectedSinceMs =
                    Prefs.driveDisconnectedSinceMs(appContext),
                nowMs = nowMs
            )
            if (endReason != null) {
                // sub 3718: 消える前に捕捉して接続記録へ出す。
                val outingId = Prefs.driveOutingId(appContext)
                val origin = Prefs.driveOrigin(appContext)
                Prefs.endDriveOuting(appContext)
                IntercomRecorder.appendDriveOuting(
                    appContext, IntercomType.DRIVE_OUTING_ENDED,
                    outingId, origin, reason = endReason
                )
                driveCleanupPending = true
                driveStartLocation = null
                driveFastSinceMs = 0L
                recordDiagnostic("ドライブのおでかけを終了")
            }
        }
        val wantLocation = Prefs.isDriveActive(appContext) ||
            DriveModeLogic.shouldAutoStart(
                autoStartEnabled = Prefs.isDriveAutoStart(appContext),
                intercomConnected = intercomConnected,
                suppressedUntilReconnect =
                    Prefs.isDriveAutoSuppressed(appContext),
                outingActive = false
            )
        if (wantLocation) {
            startDriveLocationUpdates()
        } else {
            stopDriveLocationUpdates()
            if (!Prefs.isDriveActive(appContext)) {
                driveStartLocation = null
                driveFastSinceMs = 0L
            }
        }
    }

    private fun hasLocationPermission(): Boolean =
        appContext.checkSelfPermission(
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            appContext.checkSelfPermission(
                android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    private fun startDriveLocationUpdates() {
        if (driveWatchingLocation || !hasLocationPermission()) return
        val manager = appContext.getSystemService(
            Context.LOCATION_SERVICE
        ) as? LocationManager ?: return
        handler.post {
            if (driveWatchingLocation || !hasLocationPermission()) {
                return@post
            }
            try {
                // 待ち受け・走行中とも10秒間隔。座標は端末内だけで
                // 使い、中継へは送らない（速度・距離の判定のみ）。
                for (provider in listOf(
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER
                )) {
                    try {
                        manager.requestLocationUpdates(
                            provider, 10_000L, 10f,
                            driveLocationListener,
                            android.os.Looper.getMainLooper()
                        )
                    } catch (_: Exception) {
                    }
                }
                driveWatchingLocation = true
            } catch (_: Exception) {
            }
        }
    }

    private fun stopDriveLocationUpdates() {
        if (!driveWatchingLocation) return
        driveWatchingLocation = false
        val manager = appContext.getSystemService(
            Context.LOCATION_SERVICE
        ) as? LocationManager ?: return
        handler.post {
            try {
                manager.removeUpdates(driveLocationListener)
            } catch (_: Exception) {
            }
        }
    }

    private fun onDriveLocation(location: Location) {
        val nowMs = System.currentTimeMillis()
        if (driveStartLocation == null) {
            driveStartLocation = Location(location)
        }
        val speedKmh = if (location.hasSpeed()) {
            location.speed * 3.6
        } else {
            null
        }
        if (speedKmh != null) {
            driveSpeedKmh = speedKmh
            driveSpeedAtMs = nowMs
        }
        val distanceM = driveStartLocation?.let {
            try {
                it.distanceTo(location).toDouble()
            } catch (_: Exception) {
                null
            }
        }
        val (confirmed, fastSince) = DriveModeLogic.advanceConfirm(
            driveFastSinceMs, speedKmh, distanceM, nowMs
        )
        driveFastSinceMs = fastSince
        if (!confirmed) return
        if (Prefs.isDriveActive(appContext)) {
            if (!Prefs.isDriveConfirmed(appContext)) {
                Prefs.setDriveConfirmed(appContext, true)
                // sub 3718: 手動ON中の走行確定も記録する（origin は
                // 開始時のまま。日記では manual 単独でバイクにしない）。
                IntercomRecorder.appendDriveOuting(
                    appContext, IntercomType.DRIVE_OUTING_CONFIRMED,
                    Prefs.driveOutingId(appContext),
                    Prefs.driveOrigin(appContext),
                    confirmMethod = DriveModeLogic.confirmMethod(distanceM)
                )
                syncDriveStateAsync()
            }
            return
        }
        // 自動ON: インカム (選択機器=DT01) 接続中＋走行確定で
        // だけ開始する。手動オフ直後は次回接続まで戻らない。
        if (DriveModeLogic.shouldAutoStart(
                autoStartEnabled = Prefs.isDriveAutoStart(appContext),
                intercomConnected = IntercomRecorder.state.connected,
                suppressedUntilReconnect =
                    Prefs.isDriveAutoSuppressed(appContext),
                outingActive = Prefs.isDriveActive(appContext)
            ) &&
            Prefs.isVoiceAutoplayEnabled(appContext)
        ) {
            val outingId = UUID.randomUUID().toString()
            val boundary = IntercomStamp.now(appContext)
            if (!Prefs.startDriveOuting(appContext, outingId, boundary, DriveModeLogic.ORIGIN_AUTO)) {
                driveStartLocation = null
                driveFastSinceMs = 0L
                return
            }
            Prefs.setDriveConfirmed(appContext, true)
            // sub 3718: 自動開始は開始と走行確定を同じ判定で出す。
            // 日記ではこの auto 確定区間が最優先のバイク信号になる。
            IntercomRecorder.appendDriveOuting(
                appContext, IntercomType.DRIVE_OUTING_STARTED,
                outingId, DriveModeLogic.ORIGIN_AUTO, stamp = boundary
            )
            IntercomRecorder.appendDriveOuting(
                appContext, IntercomType.DRIVE_OUTING_CONFIRMED,
                outingId, DriveModeLogic.ORIGIN_AUTO,
                confirmMethod = DriveModeLogic.confirmMethod(distanceM), stamp = boundary
            )
            recordDiagnostic("ドライブを自動開始（走行確定）")
            syncDriveStateAsync()
            pollNow()
        }
    }

    /**
     * ドライブ状態を中継へ送る。生成側はこれを読んで、ドライブ中は
     * ドライブ側が話し、既存のインカム声かけは止まる。位置情報は
     * 送らない（状態・口数・開始時刻だけ）。変化時と、活動中は
     * 60秒ごとの生存確認で送る。
     */
    private fun syncDriveStateAsync() {
        val config = configProvider() ?: return
        val nowMs = System.currentTimeMillis()
        val active = Prefs.isDriveActive(appContext)
        val signature = listOf(
            // sub3770: 宛先が切り替わったら同じ状態でも送り直す。
            config.url.toExternalForm(),
            active,
            Prefs.driveOutingId(appContext) ?: "",
            Prefs.drivePreset(appContext).key,
            Prefs.isDriveMore(appContext),
            Prefs.isDriveConfirmed(appContext),
            Prefs.isVoiceAutoplayEnabled(appContext),
            Prefs.driveStartedAtMs(appContext),
            Prefs.isTalkEnabled(appContext),
            Prefs.isTravelEnabled(appContext),
            Prefs.talkIntervalSec(appContext) ?: "unset",
            Prefs.talkLength(appContext) ?: "unset"
        ).joinToString("|")
        if (signature == lastDriveSyncSignature &&
            (!active || nowMs - lastDriveSyncAtMs < 60_000L)
        ) {
            return
        }
        try {
            eventNetwork.execute {
                if (sendDriveState(config, nowMs)) {
                    lastDriveSyncSignature = signature
                    lastDriveSyncAtMs = System.currentTimeMillis()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun sendDriveState(
        config: RelayCredentials.Config,
        nowMs: Long
    ): Boolean {
        return try {
            val body = JSONObject()
                .put("active", Prefs.isDriveActive(appContext))
                .put("outing_id", Prefs.driveOutingId(appContext) ?: "")
                .put("preset", Prefs.drivePreset(appContext).key)
                .put("more", Prefs.isDriveMore(appContext))
                .put("confirmed", Prefs.isDriveConfirmed(appContext))
                .put(
                    "voice_enabled",
                    Prefs.isVoiceAutoplayEnabled(appContext)
                )
                .put("started_at_ms", Prefs.driveStartedAtMs(appContext))
                .put("talk_enabled", Prefs.isTalkEnabled(appContext))
                .put("travel_enabled", Prefs.isTravelEnabled(appContext))
                .put(
                    // 統一設定（2027-01-02）。送信互換のため
                    // 全 kind へ同じ値を入れる。旅行もドライブと統一。
                    // 未選択は null でモード既定。
                    "talk_intervals", JSONObject()
                        .put("drive_sec",
                            Prefs.talkIntervalSec(appContext)
                                ?: JSONObject.NULL)
                        .put("walk_sec",
                            Prefs.talkIntervalSec(appContext)
                                ?: JSONObject.NULL)
                        .put("everyday_outing_sec",
                            Prefs.talkIntervalSec(appContext)
                                ?: JSONObject.NULL)
                        .put("everyday_home_sec",
                            Prefs.talkIntervalSec(appContext)
                                ?: JSONObject.NULL)
                )
                .put(
                    "talk_lengths", JSONObject()
                        .put("drive",
                            Prefs.talkLength(appContext)
                                ?: JSONObject.NULL)
                        .put("travel",
                            Prefs.talkLength(appContext)
                                ?: JSONObject.NULL)
                        .put("walk",
                            Prefs.talkLength(appContext)
                                ?: JSONObject.NULL)
                        .put("everyday_outing",
                            Prefs.talkLength(appContext)
                                ?: JSONObject.NULL)
                        .put("everyday_home",
                            Prefs.talkLength(appContext)
                                ?: JSONObject.NULL)
                )
                .put("updated_at_ms", nowMs)
            val connection = openConnection(config, "/drive/state")
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty(
                    "Content-Type", "application/json"
                )
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
                connection.responseCode in 200..299
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 再生可否状態を中継へ送る（item16 sub5394、井戸端#2899）。
     * 宛先は現在の主／予備（configProvider）で、認証・接頭辞
     * 解決は既存の openConnection に乗る。decide 変化・宛先
     * 切替時は即送信し、同じ状態では5分ごとに再送する。
     * false→true 復帰時は true を即送ったうえで、30秒後も
     * PLAY なら同じ true を再送する（安定再送。要約起動の
     * ばたつき対策で、生成ゲートは遅らせない。理由は
     * VoiceAutoplayLogic.PLAYABLE_STATE_STABLE_RESEND_MS）。
     * 送信はイベント用スレッドで行い、失敗しても再生・取得・
     * 要約・挨拶のどの経路も止めない（署名を更新しないので
     * 次ポーリングで再送される）。位置情報は含めない。
     *
     * stableResend=true は安定再送の発火時だけ使う。予約時と
     * 宛先が違う、または既に PLAY でなくなっていたら送らない
     * （false への変化はその時点で即送信済み）。
     */
    private fun syncPlayableStateAsync(
        stableResend: Boolean = false,
        expectedDestinationUrl: String? = null
    ) {
        if (!started) return
        val config = configProvider() ?: return
        if (stableResend &&
            config.url.toExternalForm() != expectedDestinationUrl
        ) {
            return
        }
        val decision = currentDecision()
        if (stableResend &&
            decision != VoiceAutoplayLogic.Decision.PLAY
        ) {
            return
        }
        val signature = VoiceAutoplayLogic.playableStateSignature(
            config.url.toExternalForm(), decision)
        val nowMs = System.currentTimeMillis()
        // sub 5394 採用漏れ修正: POSTが間引きで送られない回でも、
        // 復帰要約の取りこぼし回復としてGET同期を回す。
        maybeSyncPendingGateSummaryAsync(config, nowMs)
        if (!stableResend &&
            !VoiceAutoplayLogic.shouldSendPlayableState(
                lastPlayableStateSignature, signature,
                lastPlayableStateSentAtMs, nowMs)
        ) {
            return
        }
        if (!playableStateSendInFlight.compareAndSet(false, true)) {
            return
        }
        try {
            eventNetwork.execute {
                try {
                    if (sendPlayableState(config, decision, nowMs)) {
                        val previousSignature =
                            lastPlayableStateSignature
                        lastPlayableStateSignature = signature
                        lastPlayableStateSentAtMs =
                            System.currentTimeMillis()
                        if (!stableResend &&
                            VoiceAutoplayLogic
                                .shouldScheduleStablePlayableResend(
                                    previousSignature, signature,
                                    decision)
                        ) {
                            scheduleStablePlayableResend(
                                config.url.toExternalForm())
                        }
                    }
                } finally {
                    playableStateSendInFlight.set(false)
                }
            }
        } catch (_: Exception) {
            playableStateSendInFlight.set(false)
        }
    }

    /**
     * 30秒後の安定再送を予約する（井戸端#2899）。予約のたびに
     * 世代を進めるため、ばたついて再び PLAY になった場合は
     * 最後の復帰から30秒安定した分だけが再送される。
     */
    private fun scheduleStablePlayableResend(destinationUrl: String) {
        val generation =
            playableStableResendGeneration.incrementAndGet()
        handler.postDelayed(
            {
                if (generation ==
                    playableStableResendGeneration.get()
                ) {
                    syncPlayableStateAsync(
                        stableResend = true,
                        expectedDestinationUrl = destinationUrl
                    )
                }
            },
            VoiceAutoplayLogic.PLAYABLE_STATE_STABLE_RESEND_MS
        )
    }

    private fun sendPlayableState(
        config: RelayCredentials.Config,
        decision: VoiceAutoplayLogic.Decision,
        nowMs: Long
    ): Boolean {
        return try {
            val body = JSONObject()
                .put(
                    "playable",
                    VoiceAutoplayLogic.isPlayable(decision)
                )
                .put("decision", decision.name)
                .put("updated_at_ms", nowMs)
                // v4.0.65: 短い中断 (5分未満) 判定の正は端末の
                // 経過時間。中継は false/true 両方の値の差で
                // 測り、無い時だけ中継受け取り時刻差へ戻る。
                .put(
                    "elapsed_realtime_ms",
                    android.os.SystemClock.elapsedRealtime())
            val connection = openConnection(
                config, VoiceAutoplayLogic.playableStatePath()
            )
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty(
                    "Content-Type", "application/json"
                )
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
                if (connection.responseCode !in 200..299) {
                    false
                } else {
                    // sub 5394 採用漏れ修正: 復帰で自動作成された
                    // 要約は応答の summary_request_id で知らされる。
                    // 本文を捨てると decision=summary が立たず、
                    // 要約パートが未再生のまま残る（実機不具合）。
                    // 採用に失敗しても送信成功自体は成功として扱い、
                    // 取りこぼしはGET定期同期で回復する。
                    try {
                        val responseBody =
                            readSmallResponseBody(connection)
                        // sub 5452: 今作られた分（justCreated）と
                        // 未処理の最古（trailing 連鎖分が混ざる）を
                        // 区別して採用判定へ渡す。
                        VoiceAutoplayLogic
                            .parsePlayableStateSummaryCandidate(
                                responseBody)
                            ?.let { candidate ->
                                adoptGateSummaryIfNeeded(
                                    candidate.requestId,
                                    System.currentTimeMillis(),
                                    trigger = candidate.trigger,
                                    justCreated =
                                        candidate.justCreated)
                            }
                    } catch (_: Exception) {
                    }
                    true
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 小さいJSON応答だけ読む（上限64KB、要約状態取得と同じ）。 */
    private fun readSmallResponseBody(
        connection: HttpURLConnection
    ): String = connection.inputStream.use { input ->
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        String(buffer, 0, total, Charsets.UTF_8)
    }

    /**
     * 復帰要約の取りこぼし回復（sub 5394）。POST応答を
     * 取りこぼした場合に備え、GET /voice/playable-state の
     * pending_summary_request_id を60秒間隔で拾って同じ採用
     * 手順へ回す。フィールドが無い旧中継は無視する
     * （後方互換）。要約進行中も聞く（設定OFFで後続の復帰要約を
     * 記録しておき、進行中の要約が終わったら確認へ回すため。
     * 進行中の要約自体は差し替えない）。
     *
     * 注意: アプリが保持するのは read key だけ（ペアリング
     * 交換で受け取るのは read_key のみ）で、GETが write key
     * 専用の中継では401になる。その宛先では6時間間引いて
     * 失敗を繰り返さず、採用はPOST応答（summary_request_id）
     * が本命になる。read key で読める中継へ変われば間引き
     * 明けに自動で回復する。
     */
    private fun maybeSyncPendingGateSummaryAsync(
        config: RelayCredentials.Config,
        nowMs: Long
    ) {
        if (playableStateGetForbiddenUrl ==
            config.url.toExternalForm() &&
            nowMs < playableStateGetForbiddenUntilMs
        ) {
            return
        }
        if (nowMs - lastPlayableStateGetAtMs <
            PLAYABLE_STATE_GET_INTERVAL_MS
        ) {
            return
        }
        if (!playableStateGetInFlight.compareAndSet(false, true)) {
            return
        }
        lastPlayableStateGetAtMs = nowMs
        try {
            eventNetwork.execute {
                try {
                    val connection = openConnection(
                        config,
                        VoiceAutoplayLogic.playableStatePath())
                    try {
                        when (connection.responseCode) {
                            HttpURLConnection.HTTP_OK ->
                                VoiceAutoplayLogic
                                    .parsePlayableStateSummaryCandidate(
                                        readSmallResponseBody(
                                            connection))
                                    ?.let { candidate ->
                                        adoptGateSummaryIfNeeded(
                                            candidate.requestId,
                                            System
                                                .currentTimeMillis(),
                                            trigger =
                                                candidate.trigger,
                                            justCreated =
                                                candidate
                                                    .justCreated)
                                    }
                            HttpURLConnection.HTTP_UNAUTHORIZED,
                            HttpURLConnection.HTTP_FORBIDDEN -> {
                                // read keyでは読めない宛先。
                                // 長く間引く（上の注意参照）。
                                playableStateGetForbiddenUrl =
                                    config.url.toExternalForm()
                                playableStateGetForbiddenUntilMs =
                                    System.currentTimeMillis() +
                                        PLAYABLE_STATE_GET_FORBIDDEN_MS
                            }
                            else -> Unit
                        }
                    } finally {
                        connection.disconnect()
                    }
                } catch (_: Exception) {
                } finally {
                    playableStateGetInFlight.set(false)
                }
            }
        } catch (_: Exception) {
            playableStateGetInFlight.set(false)
        }
    }

    /**
     * ゲート復帰で自動作成された要約を扱う（sub 5394）。
     * 設定「再接続時に要約を自動で流す」がONなら従来どおり採用
     * する。手順は遅着パート採用（orphanSummary ADOPT）と同一:
     * setSummaryRequest＋setSummaryPendingSend(false)＋
     * decision=summary（heldIdsは現状維持）＋放出ゲート消去。
     * heldIds非空は条件にしない（ゲート蓄積は本文のみで原文
     * クリップが無く、heldIdsが空のため）。
     *
     * OFFなら自動採用せず、依頼IDを永続化して既存のキュー確認
     * （流す／要約／キュー削除、無回答は保留）を出す。確認待ち
     * 中はその確認へ合流させ、別の要約の進行中は記録だけして
     * 終了後に確認へ回す。保留と答えた分はGET定期同期で
     * 聞き直さず、次の遷移で改めて確認する。墓標は再提示しない。
     * どの経路でも、確認なしに原文・要約パートは再生されない
     * （decision=pending の間は保留分が止まり、要約パートは
     * 進行中リクエストに属さないため選ばれない）。
     *
     * sub 5452: 前の要約の後続（trailing）らしい依頼は採用も
     * 確認提示もしない。生成側で通常クリップへ変換される分
     * (sub 5423) なので、要約排他を立てず通常再生へ任せる。
     * 判別は trigger 明示・進行中に見えた記録・完了直後の
     * 文脈（isTrailingGateSummaryCandidate）。本物の要約
     * だった場合は要約パート到着時の孤児採用（設定ON）／
     * 確認提示（設定OFF）で救済する。
     * 採用したら true。
     */
    private fun adoptGateSummaryIfNeeded(
        requestId: String?,
        nowMs: Long,
        trigger: String? = null,
        justCreated: Boolean = false
    ): Boolean {
        if (requestId.isNullOrBlank()) return false
        var prompted = false
        var trailingBlocked = false
        val adopted = synchronized(promptLock) {
            val decision = Prefs.earphoneQueueDecision(appContext)
            val trailingSuspect = VoiceAutoplayLogic
                .isTrailingGateSummaryCandidate(
                    trigger = trigger,
                    seenDuringActiveSummary = requestId in Prefs
                        .gateSummaryTrailingSuspectIds(appContext),
                    justCreated = justCreated,
                    lastSummaryCompletedAtMs = Prefs
                        .lastSummaryCompletedAtMs(appContext),
                    nowMs = nowMs)
            val verdict = VoiceAutoplayLogic.gateSummaryAdoption(
                requestId,
                decision,
                if (decision == "summary") {
                    Prefs.summaryRequestId(appContext)
                } else {
                    null
                },
                Prefs.summaryTombstoneIds(appContext).toSet(),
                autoPlayEnabled = Prefs
                    .isReconnectSummaryAutoPlayEnabled(appContext),
                alreadyDeferred = Prefs
                    .pendingGateSummaryRequestId(appContext) ==
                    requestId,
                trailingSuspect = trailingSuspect)
            when (verdict) {
                VoiceAutoplayLogic.GateSummaryAdoption.ADOPT -> {
                    Prefs.setPendingGateSummaryRequestId(
                        appContext, null)
                    Prefs.setSummaryRequest(
                        appContext, requestId,
                        Prefs.queuePromptSessionId(appContext),
                        nowMs)
                    // 既に中継にあるリクエストなので再送しない。
                    Prefs.setSummaryPendingSend(
                        appContext, requestId, false)
                    Prefs.setEarphoneQueueDecision(
                        appContext,
                        VoiceAutoplayLogic.serviceDate(nowMs),
                        "summary",
                        Prefs.earphoneQueueHeldIds(appContext),
                        lastAnswerAtMs = nowMs)
                    // 新しい要約が始まるので前回の放出ゲートは消す。
                    Prefs.clearSummaryReleaseGate(appContext)
                    true
                }
                VoiceAutoplayLogic.GateSummaryAdoption
                    .PROMPT_FOR_CHOICE -> {
                    Prefs.setPendingGateSummaryRequestId(
                        appContext, requestId)
                    // 原文クリップが0件でも確認セッションを出す。
                    // 出さないと要約が通知にも再生にも回らない
                    // （16:45不具合の形）。
                    startQueuePromptSessionLocked(
                        VoiceAutoplayLogic.QueuePromptTrigger
                            .AUDIBLE_RESTORED,
                        Prefs.earphoneQueueHeldIds(appContext)
                            .toList(),
                        nowMs,
                        VoiceAutoplayLogic.serviceDate(nowMs))
                    prompted = true
                    false
                }
                VoiceAutoplayLogic.GateSummaryAdoption
                    .BLOCKED_PENDING_PROMPT -> {
                    // 既に出ている確認へ合流させる。「要約」を
                    // 選んだ時にこの依頼を採用できるよう記録し、
                    // 文面が変わる場合だけ通知を出し直す。
                    if (Prefs.pendingGateSummaryRequestId(
                            appContext) != requestId) {
                        Prefs.setPendingGateSummaryRequestId(
                            appContext, requestId)
                        Prefs.queuePromptSessionId(appContext)
                            ?.let { session ->
                                showQueuePromptNotificationLocked(
                                    session,
                                    Prefs.earphoneQueuePromptCount(
                                        appContext))
                            }
                        prompted = true
                    }
                    false
                }
                VoiceAutoplayLogic.GateSummaryAdoption
                    .BLOCKED_ACTIVE_SUMMARY -> {
                    // 進行中の要約は差し替えない。sub 5452:
                    // 進行中に現れた未処理依頼は、前の要約完了に
                    // 連鎖した trailing の形そのものなので疑い
                    // として記録し、終了後に採用・確認へ回さない
                    // （通常クリップ変換分をそのまま流す。本物の
                    // 要約ならパート到着で救済する）。
                    if (requestId !in Prefs
                            .gateSummaryTrailingSuspectIds(
                                appContext)) {
                        Prefs.setGateSummaryTrailingSuspectId(
                            appContext, requestId)
                    }
                    if (Prefs.pendingGateSummaryRequestId(
                            appContext) != requestId) {
                        Prefs.setPendingGateSummaryRequestId(
                            appContext, requestId)
                    }
                    false
                }
                VoiceAutoplayLogic.GateSummaryAdoption
                    .BLOCKED_TRAILING -> {
                    // sub 5452: trailing は採用も確認提示も
                    // しない。疑い記録を残して GET 同期・POST
                    // 応答・記録済み経路のどれから来ても採用
                    // し直さず、確認待ち記録は外す（確認文に
                    // 混ぜない）。墓標にはしない。
                    trailingBlocked = requestId !in Prefs
                        .gateSummaryTrailingSuspectIds(appContext) ||
                        Prefs.pendingGateSummaryRequestId(
                            appContext) == requestId
                    Prefs.setGateSummaryTrailingSuspectId(
                        appContext, requestId)
                    if (Prefs.pendingGateSummaryRequestId(
                            appContext) == requestId) {
                        Prefs.setPendingGateSummaryRequestId(
                            appContext, null)
                    }
                    false
                }
                VoiceAutoplayLogic.GateSummaryAdoption
                    .ALREADY_ACTIVE,
                VoiceAutoplayLogic.GateSummaryAdoption
                    .BLOCKED_TOMBSTONE -> {
                    if (Prefs.pendingGateSummaryRequestId(
                            appContext) == requestId) {
                        Prefs.setPendingGateSummaryRequestId(
                            appContext, null)
                    }
                    false
                }
                VoiceAutoplayLogic.GateSummaryAdoption
                    .DEFERRED_HOLD,
                VoiceAutoplayLogic.GateSummaryAdoption
                    .NO_REQUEST -> false
            }
        }
        if (adopted) {
            lastPlayResult = "復帰要約を採用"
            recordDiagnostic("復帰要約を採用して再生へ")
            // 作成進捗（作成中…）をすぐ見せる。
            showSummaryWaitNotification()
            onQueuePromptChanged()
            handler.post { pollNow() }
        } else if (prompted) {
            lastPlayResult = "復帰要約は確認待ち"
            recordDiagnostic(
                "復帰要約を自動採用せずキュー確認へ回した")
            handler.post { pollNow() }
        } else if (trailingBlocked) {
            // 診断は疑いを初めて記録した時だけ（GET 同期の
            // たびに同じ行を増やさない）。通常キューは止めて
            // いないので再ポーリングも要らない。
            lastPlayResult = "要約の後続分は通常再生へ"
            recordDiagnostic(
                "前の要約の後続らしい依頼を要約として採用せず" +
                    "通常再生へ任せた")
        }
        return adopted
    }

    private companion object {
        const val TAG = "VoiceAutoplay"
        const val POLL_INTERVAL_MS = 15_000L
        // v4.0.5: drain で処理できるクリップが無い間の予備取得間隔と、
        // drain 終了後の再開確認間隔。予備の読み取りを増やさない。
        const val DRAIN_RECHECK_INTERVAL_MS = 60_000L
        const val DRAIN_REARM_INTERVAL_MS = 5 * 60_000L
        // v4.0.5 P2-6: drain 側の通常・ドライブ話の再生上限/周期。
        // 主側の優先クリップ（挨拶・要約・ドライブ開始）を予備の
        // バックログの後ろへ回しすぎない。
        const val DRAIN_NORMAL_PLAYS_PER_CYCLE = 3
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 15_000
        const val MAX_LIST_BYTES = 1024 * 1024
        const val MAX_CLIP_BYTES = 32L * 1024 * 1024
        const val DEFAULT_DURATION_MS = 60_000L
        const val PLAYBACK_TIMEOUT_MARGIN_MS = 30_000L
        const val MAX_PLAYBACK_TIMEOUT_MS = 15 * 60_000L
        const val TARGET_DEBOUNCE_MS = 1_500L
        const val GREETING_CALL_HOLD_MS = 30 * 60_000L
        const val GREETING_VOLUME_HOLD_MS = 10 * 60_000L
        // 要約状態GETの間隔定数は VoiceAutoplayLogic 側
        // （summaryStatusIntervalMs の判定と一体、v4.0.65）。
        // 要約リクエスト送信失敗時の再送間隔（従来どおり15秒）。
        const val SUMMARY_SEND_RETRY_INTERVAL_MS = 15_000L
        // sub 5394: 復帰要約のGET定期同期の間隔。
        const val PLAYABLE_STATE_GET_INTERVAL_MS = 60_000L
        // sub 5394: GETが鍵で弾かれた宛先への再試行間隔。
        const val PLAYABLE_STATE_GET_FORBIDDEN_MS =
            6 * 60 * 60_000L
        // 要約パート生成待ち中の取り直し間隔 (sub 4030)。
        const val SUMMARY_WAIT_POLL_MS = 3_000L
        const val MAX_PROMPT_ASSET_BYTES = 512L * 1024
        const val MAX_ANNOUNCE_BYTES = 512L * 1024
        const val QUEUE_PROMPT_CHANNEL_ID = "earphone_queue_prompt"
        const val QUEUE_PROMPT_NOTIFICATION_ID = 3434
        const val PLAYBACK_CHANNEL_ID = "voice_playback"
        const val PLAYBACK_NOTIFICATION_ID = 3435
        const val SCREEN_OFF_POLL_REQUEST_CODE = 5142
    }
}

/**
 * sub 5404: 要約進捗を Android 16（API 36）の ProgressStyle で
 * 出す。パートごとに1セグメント。従来の setProgress バーは
 * 呼び出し側で残してあり、ここでは上乗せだけする。総数
 * 未確定・API 36 未満では何もしない。失敗しても通知自体は
 * 従来表示で出るよう握りつぶす。
 */
internal fun applySummaryProgressStyle(
    builder: Notification.Builder,
    progress: VoiceAutoplayLogic.SummaryProgress?
) {
    if (!VoiceAutoplayLogic.shouldUseSummaryProgressStyle(
            Build.VERSION.SDK_INT, progress) || progress == null) {
        return
    }
    try {
        val spec = VoiceAutoplayLogic.summaryProgressStyleSpec(
            progress)
        val style = Notification.ProgressStyle()
            .setProgressSegments(
                (1..spec.totalParts).map {
                    Notification.ProgressStyle.Segment(1)
                })
            .setProgress(spec.currentPart)
            .setStyledByProgress(true)
        builder.setStyle(style)
    } catch (_: Exception) {
        // ProgressStyle が使えなくても従来バーで出す。
    }
}
