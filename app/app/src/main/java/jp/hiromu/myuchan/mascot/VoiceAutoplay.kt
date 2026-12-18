package jp.hiromu.myuchan.mascot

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
import android.media.MediaPlayer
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
 * 繋ぎ声→要約パートを通常クリップより優先して再生する。要約を
 * 全部聞き終えたら原文を片付け、失敗・15分タイムアウトでは
 * 原文を消さず保留へ戻して次回遷移で改めて聞く。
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
 * ただし WakeLock は取らないため、深い Doze 中は OS により遅延し得る。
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
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLE_HEADSET
    )

    // v3.9.81 (sub 3358): DT01除外を解除し、機器名では判定しない
    fun isEarphoneDevice(type: Int): Boolean = type in EARPHONE_TYPES

    fun hasEarphones(devices: List<DeviceSnapshot>): Boolean =
        devices.any { isEarphoneDevice(it.type) }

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

    fun isNormalClip(clip: VoiceClip): Boolean =
        !isGreetingClip(clip) && !isQueuePromptClip(clip) &&
            !isSummaryRelatedClip(clip) && !isDriveClip(clip)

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
        nowMs: Long
    ): OrphanSummaryAction {
        if (!isSummaryRelatedClip(clip)) return OrphanSummaryAction.KEEP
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
        excludeIds: Set<String> = emptySet()
    ): VoiceClip? = clips.withIndex()
        .filter { (_, clip) ->
            isSummaryClipForRequest(clip, requestId) &&
                clip.id !in playedIds && clip.id !in excludeIds &&
                !isClipHeldForEarphones(clip.id, earphoneHoldIds, hasEarphones)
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

    /**
     * 要約を全部聞き終えたか (sub 3652)。最終パート
     * （summary_part == summary_total）の再生完了、または
     * リクエストが done で未再生パートが残っていない場合に完了。
     * 再生済みパートは ack で一覧から消えるため、進捗は呼び出し側が
     * Prefs に記録した playedPart / total で渡す。done でも
     * 1パートも聞いていなければ原文を片付けない。
     */
    fun isSummaryComplete(
        playedPart: Int,
        total: Int,
        hasUnplayedSummaryPart: Boolean,
        status: String?
    ): Boolean =
        (total > 0 && playedPart >= total) ||
            (status == "done" && !hasUnplayedSummaryPart && playedPart > 0)

    /** 要約を諦めて原文を保留へ戻すべきか（失敗・タイムアウト）。 */
    fun shouldRevertSummary(
        status: String?,
        startedAtMs: Long,
        nowMs: Long
    ): Boolean =
        status == "failed" || isSummaryTimedOut(startedAtMs, nowMs)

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
        holdMs: Long = 180_000L
    ): Boolean =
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
        attemptCount: Int = 0
    ): Boolean {
        // 試行済み（早期中断でクールダウン中）は塞がない。再試行は
        // 10分後で、その間キュー確認・通常再生を止める理由が無い。
        if (!enabled || pendingDate != serviceDate ||
            completedDate == serviceDate || connectedAtMs <= 0L ||
            attemptCount > 0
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
        excludeIds: Set<String> = emptySet()
    ): VoiceClip? = clips.firstOrNull { clip ->
        isNormalClip(clip) && clip.id !in playedIds &&
            clip.id !in queueHeldIds && clip.id !in excludeIds &&
            !isClipHeldForEarphones(clip.id, earphoneHoldIds, hasEarphones)
    }

    // v4.0.7 (sub 3908): 確認の件数は主＋予備の和集合（各側上限50件）
    // なので最大100件。通知表示・専用通知・音声プロンプトで同じ
    // 実件数を使う（旧: 音声だけ50で丸めて61件表示と食い違った）。
    // 要約対象は text-log 側で追い出し分も含み得るため、この件数は
    // 「流せる音声の件数」を指す。
    const val QUEUE_PROMPT_MAX_COUNT = 100
    // 分離表示（2026-12-18 本人提案）: 通知○件＝主＋予備合算の
    // 確認対象総数、音声○件（上限50）＝生成キュー音声として案内
    // する上限50件分。表示・音声・生成依頼で同じ定義を使う。
    // 要約対象は通知総数を基準に text-log の追い出し分も含み得る。
    const val QUEUE_PROMPT_VOICE_CAP = 50
    fun queuePromptAssetCount(count: Int): Int =
        count.coerceIn(1, QUEUE_PROMPT_MAX_COUNT)
    fun queuePromptVoiceCount(count: Int): Int =
        count.coerceIn(0, QUEUE_PROMPT_VOICE_CAP)
    fun queuePromptDisplayText(count: Int): String =
        "通知${count}件・音声${queuePromptVoiceCount(count)}件（上限50）"

    fun queuePromptText(count: Int): String =
        "${queuePromptDisplayText(count)}溜まってるけど流す？答えは通知のボタンで選んでね"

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
        return clip.id in approvedIds || ageMs >= TIME_ANNOUNCE_LONG_WAIT_MS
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
        if (decision != Decision.PLAY || heldCount <= 0) return null
        if (queueDecision == "pending" || queueDecision == "summary") {
            return null
        }
        return if (hasEarphones) {
            QueuePromptTrigger.EARPHONE_CONNECTED
        } else {
            QueuePromptTrigger.SPEAKER_ON
        }
    }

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
        summaryTombstoneId: String? = null,
        failedClipIds: Set<String>,
        driveDiscardIds: Set<String>,
        pendingAckDeleteForDrain: Int,
        nowMs: Long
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
                            clip.summaryRequestId != summaryTombstoneId &&
                            orphanSummaryAction(
                                clip, activeSummaryRequestId, nowMs
                            ) == OrphanSummaryAction.ADOPT)
                isDriveClip(clip) -> clip.id !in driveDiscardIds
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
        PLAY, OFF, HOLD_CALL, HOLD_DND, HOLD_SILENT, HOLD_VOLUME_ZERO, HOLD_EARPHONES
    }

    /**
     * 再生してよいかの判定（sub 3384）。保留はすべて「鳴らさずキューに残す」。
     * 優先順: オフ＞通話＞（スピーカー経路だけ）おやすみ＞マナー＞音量0
     * ＞イヤホン待ち。
     * マナー・おやすみ・音量0 の保留はスピーカーで鳴る時だけに適用する
     * （くろこ先生レビュー指摘）。イヤホン接続中は、電車でマナーにして
     * イヤホンで聞く場面を止めないため、そのまま再生する。
     * 「イヤホンだけ」で未接続の間もスピーカーでは鳴らないので、
     * マナー等の保留理由ではなくイヤホン待ちとして扱う。
     * 通話中だけは経路に関係なく一律に保留する。
     * ringerSilent はマナー（バイブ）・サイレントの両方を含む。
     */
    fun decide(
        enabled: Boolean,
        earphonesOnly: Boolean,
        hasEarphones: Boolean,
        inCall: Boolean,
        dnd: Boolean,
        ringerSilent: Boolean,
        musicVolumeZero: Boolean
    ): Decision {
        // 実際にスピーカーから鳴る経路かどうか。イヤホン接続中は
        // スピーカー状態でもイヤホン経路になる。
        val speakerRoute = !hasEarphones && !earphonesOnly
        return when {
            !enabled -> Decision.OFF
            inCall -> Decision.HOLD_CALL
            speakerRoute && dnd -> Decision.HOLD_DND
            speakerRoute && ringerSilent -> Decision.HOLD_SILENT
            speakerRoute && musicVolumeZero -> Decision.HOLD_VOLUME_ZERO
            earphonesOnly && !hasEarphones -> Decision.HOLD_EARPHONES
            else -> Decision.PLAY
        }
    }

    /** 通知本文に出す保留理由の短い表示。保留でなければ null。 */
    fun decisionHoldReasonLabel(decision: Decision): String? = when (decision) {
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
        Decision.HOLD_CALL -> "通話中のため保留中"
        Decision.HOLD_DND -> "おやすみ（DND）のため保留中"
        Decision.HOLD_SILENT -> "マナーのため保留中"
        Decision.HOLD_VOLUME_ZERO -> "メディア音量0のため保留中"
        Decision.HOLD_EARPHONES -> "イヤホン未検知のため保留中"
    }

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
    return VoiceAutoplayLogic.decide(
        enabled = Prefs.isVoiceAutoplayEnabled(appContext),
        earphonesOnly = Prefs.isVoiceEarphonesOnly(appContext),
        hasEarphones = VoiceAutoplayLogic.hasEarphones(devices),
        inCall = manager != null && manager.mode != AudioManager.MODE_NORMAL,
        dnd = dnd,
        ringerSilent = manager != null &&
            manager.ringerMode != AudioManager.RINGER_MODE_NORMAL,
        musicVolumeZero = manager != null &&
            manager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    )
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
    @Volatile private var started = false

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
    @Volatile private var lastSummaryStatus: String? = null
    @Volatile private var lastSummaryStatusRequestId: String? = null
    @Volatile private var lastSummaryStatusAtMs: Long = 0L
    @Volatile private var lastSummarySendAttemptMs: Long = 0L

    // v4.0.0 (sub 3679): ドライブモード。状態の中継同期と位置・速度。
    @Volatile private var driveCleanupPending: Boolean = false
    @Volatile private var lastDriveSyncSignature: String? = null
    @Volatile private var lastDriveSyncAtMs: Long = 0L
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
    @Volatile private var pendingQueueTrigger:
        VoiceAutoplayLogic.QueuePromptTrigger? = null
    // sub 3657: イヤホン（対象を問わない）の接続検知時刻。
    // キュー流しディレイの起点。再接続で数え直し、切断で消す。
    @Volatile private var earphoneConnectedAtMs: Long = 0L
    @Volatile private var abortPending: Boolean = false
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
    @Volatile private var lastDrainPendingNormalIds: Set<String> =
        emptySet()
    // v4.0.5: 直近の drain 一覧に進行中要約の未再生パートが
    // あったか。要約完了判定が予備側パートを見落として原文を
    // 片付けないための防壁。
    @Volatile private var drainHasUnplayedSummaryPart: Boolean = false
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
    private val targetDebounceRunnable = Runnable { confirmTargetConnection() }
    // v3.9.108 (sub 3518): ラグ明けに15秒ポーリングを待たず挨拶を始める。
    private val greetingDelayRunnable = Runnable { pollNow() }
    // sub 3657: スマホを開いた時（画面オン／ロック解除）に
    // キュー確認通知を提示する。画面オフでは専用通知を引っ込め、
    // 開いた時に出し直す（無回答タイムアウトは初回提示から数える）。
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> cancelQueuePromptNotification()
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
        }
    }

    // v3.9.82 (sub 3364): 実機で流れない時の切り分け診断。
    // 取得・再生の直近結果を保持し、ポーリングのたびに設定画面へ残す。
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
        val time = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date())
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
            "取得: $lastFetchResult／再生: $lastPlayResult"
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
        val stopQueue: Boolean = false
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
    private var playbackClipId: String? = null
    private var playbackClip: VoiceClip? = null
    @Volatile private var playbackPaused: Boolean = false
    private var focusRequest: AudioFocusRequest? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            updateTargetConnection()
            updateAudibleState()
            // イヤホンが繋がったら15秒ポーリングを待たずに確認する。
            if (hasEarphones()) pollNow()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            updateTargetConnection()
            updateAudibleState()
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
            // 定期ポーリングは drain 取得の間引き対象。状態変化の
            // pollNow()（既定）では間引かない。
            pollNow(forceDrain = false)
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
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
            pendingQueueTrigger = VoiceAutoplayLogic.startQueuePromptTrigger(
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
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register audio device callback: ${e.javaClass.simpleName}")
        }
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    fun stop() {
        started = false
        stopDriveLocationUpdates()
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(targetDebounceRunnable)
        handler.removeCallbacks(greetingDelayRunnable)
        try {
            audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        try {
            appContext.unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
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
    }

    /**
     * 即時確認（ポーリング周期とは独立）。実行中なら何もしない。
     * forceDrain=true（状態変化による呼び出し）では drain 取得の
     * 間引きをせず、drain 終了後でも必要なら再開する。
     */
    fun pollNow(forceDrain: Boolean = true) {
        if (!started) return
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
        val config = configProvider()
        if (config == null) {
            // 中継設定（送り先と読み取り鍵）が無いと無言で止まっていた。
            recordDiagnostic("中継設定が無いため取得できない")
            return
        }
        if (!busy.compareAndSet(false, true)) {
            recordDiagnostic("前回の処理が終わっていない")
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
                    processQueue(config, isDrainPass = false)
                } catch (e: Exception) {
                    Log.w(TAG, "Voice autoplay failed: ${e.javaClass.simpleName}")
                    lastFetchResult = "例外 ${e.javaClass.simpleName}"
                    recordDiagnostic("処理で例外")
                } finally {
                    busy.set(false)
                }
            }
        } catch (_: Exception) {
            busy.set(false)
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
                if (checkSummaryRevert(config, now)) continue
            }
            val abortForThisPass = abortPending &&
                !isAbortHandledFor(config)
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
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                recordDiagnostic("取得に失敗")
                return PassResult.CONTINUE
            }
            if (isDrainPass) {
                val playedNow = Prefs.voicePlayedClipIds(appContext).toSet()
                lastDrainPendingNormalIds =
                    VoiceAutoplayLogic.pendingNormalClips(clips, playedNow)
                        .map { it.id }.toSet()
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
            for (clip in orphanSummary) {
                when (VoiceAutoplayLogic.orphanSummaryAction(
                    clip, activeSummaryId, now)) {
                    VoiceAutoplayLogic.OrphanSummaryAction.ADOPT -> {
                        val requestId = clip.summaryRequestId ?: continue
                        synchronized(promptLock) {
                            // 保留へ戻った要約だけ採用する。確認待ち・
                            // 再生承認済み・中止/完了済み（墓標）は
                            // 復活させない (sub 3663 レビュー指摘)。
                            if (Prefs.earphoneQueueDecision(appContext) ==
                                "hold" &&
                                Prefs.earphoneQueueHeldIds(appContext)
                                    .isNotEmpty() &&
                                Prefs.summaryTombstoneId(appContext) !=
                                requestId
                            ) {
                                Prefs.setSummaryRequest(
                                    appContext, requestId,
                                    Prefs.queuePromptSessionId(appContext),
                                    now)
                                // 既に中継にあるリクエストなので再送しない。
                                Prefs.setSummaryPendingSend(
                                    appContext, requestId, false)
                                Prefs.setEarphoneQueueDecision(
                                    appContext, date, "summary",
                                    Prefs.earphoneQueueHeldIds(appContext),
                                    lastAnswerAtMs = now)
                                adoptedSummary = true
                            }
                        }
                        if (adoptedSummary) {
                            lastPlayResult =
                                "遅れて届いた要約パート${clip.summaryPart}" +
                                "/${clip.summaryTotal}を採用"
                            recordDiagnostic("遅着要約を採用して再生へ")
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
            if (greeting != null && completedDate != date) {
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
                completedDate != date
            ) {
                val connectedAt = Prefs.earphoneStartConnectedAtMs(appContext)
                // connected（生成依頼）は現在の宛先へだけ送る（P2-1）。
                // デバウンス確定前に生成依頼を送らない。揺れで外れたら
                // 挨拶待ちを取り消して次回ラグからやり直せるようにする。
                if (!isDrainPass &&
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
                            Prefs.earphoneStartDelaySec(appContext) * 1000L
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
                    Prefs.setSummaryTombstone(
                        appContext, Prefs.summaryRequestId(appContext))
                    Prefs.clearSummaryRequest(appContext)
                }
                Prefs.setEarphoneQueueDecision(
                    appContext, date, "hold", held.toSet(),
                    lastAnswerAtMs = now
                )
                cancelQueuePromptNotification()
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
                    hasEarphones(), earphoneConnectedAtMs, now,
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

            // v4.0.5: 確認中セッションへ予備側の溜まった分も合流
            // させる（候補の実在に基づく合流なので drain pass でも
            // 安全）。確認の開始・回答・イベントは所有者だけ。
            if (isDrainPass &&
                Prefs.earphoneQueueDecision(appContext) == "pending"
            ) {
                val drainCandidates =
                    VoiceAutoplayLogic.pendingNormalClips(clips, playedIds)
                        .filter {
                            it.id !in Prefs.queueApprovedIds(appContext) &&
                                it.id !in
                                Prefs.earphoneQueueHeldIds(appContext)
                        }
                if (drainCandidates.isNotEmpty()) {
                    mergeIntoPendingQueuePrompt(
                        drainCandidates.map { it.id }, now)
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
                lastDrainPendingNormalIds.filter { it !in playedIds }
            }

            // 挨拶完了後の件数確認を1日1回だけ始める。
            // 要約待ちの間は確認を重ねない（原文は要約対象として保留中、
            // 新着は確認せず通常どおり流す、sub 3652）。
            if (!isDrainPass && greetingEnabled &&
                completedDate == date &&
                Prefs.earphoneQueuePromptDate(appContext) != date &&
                Prefs.earphoneQueueDecision(appContext) == "summary"
            ) {
                Prefs.markEarphoneQueueGreetingPromptDate(appContext, date)
                synchronized(audibleLock) { pendingQueueTrigger = null }
            } else if (!isDrainPass && greetingEnabled &&
                completedDate == date &&
                Prefs.earphoneQueuePromptDate(appContext) != date
            ) {
                val pendingNormal = VoiceAutoplayLogic.pendingNormalClips(clips, playedIds)
                val approved = Prefs.queueApprovedIds(appContext)
                val candidateIds = (pendingNormal.map { it.id } +
                    drainCandidateIds).distinct()
                    .filter { it !in approved }
                val candidates = candidateIds
                when {
                    candidates.isEmpty() ->
                        Prefs.markEarphoneQueuePromptDone(appContext, date, 0)
                    Prefs.earphoneQueueDecision(appContext) == "pending" -> {
                        // 既に確認中なら二重に聞かず、対象へ合流させる。
                        mergeIntoPendingQueuePrompt(candidates, now)
                        Prefs.markEarphoneQueueGreetingPromptDate(appContext, date)
                    }
                    candidates.all { it in Prefs.earphoneQueueHeldIds(appContext) } &&
                        Prefs.earphoneQueueDecision(appContext) == "hold" -> {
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
                // 要約待ちの間は遷移でも聞き直さない。新着通常クリップは
                // 保留対象外なのでそのまま再生できる（sub 3652）。
                synchronized(audibleLock) { pendingQueueTrigger = null }
            } else if (!isDrainPass && trigger != null &&
                decision == VoiceAutoplayLogic.Decision.PLAY
            ) {
                // v3.9.108 (sub 3518): 挨拶シーケンス中はキュー確認を
                // 始めない。トリガーは保持したまま、挨拶完了後の
                // GREETING確認へ一本化される。
                val greetingInProgress = greetingSequenceBlockingNow(now)
                if (!greetingInProgress) {
                    val pendingNormal =
                        VoiceAutoplayLogic.pendingNormalClips(clips, playedIds)
                    val pendingIds = (pendingNormal.map { it.id } +
                        drainCandidateIds).distinct()
                    when (VoiceAutoplayLogic.queuePromptDecision(
                        pendingIds,
                        Prefs.queueApprovedIds(appContext),
                        Prefs.earphoneQueueHeldIds(appContext),
                        Prefs.queuePromptLastAnswerAtMs(appContext),
                        now,
                        explicitSpeakerOn = trigger ==
                            VoiceAutoplayLogic.QueuePromptTrigger.SPEAKER_ON
                    )) {
                        VoiceAutoplayLogic.QueuePromptDecision.NO_BACKLOG,
                        VoiceAutoplayLogic.QueuePromptDecision.SUPPRESS_SAME_SET ->
                            synchronized(audibleLock) { pendingQueueTrigger = null }
                        VoiceAutoplayLogic.QueuePromptDecision.PROMPT -> {
                            val candidates = pendingIds.filter {
                                it !in Prefs.queueApprovedIds(appContext)
                            }
                            if (Prefs.earphoneQueueDecision(appContext) == "pending") {
                                mergeIntoPendingQueuePrompt(candidates, now)
                            } else {
                                startQueuePromptSession(
                                    trigger, candidates, now, date)
                            }
                            synchronized(audibleLock) { pendingQueueTrigger = null }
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
                "$promptSession:${Prefs.earphoneQueuePromptCount(appContext)}"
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
                if (canPlayQueuePrompt(promptTrigger)) {
                    val rawCount = Prefs.earphoneQueuePromptCount(appContext)
                    val count = VoiceAutoplayLogic.queuePromptAssetCount(rawCount)
                    // 100件超は合流で増え得る。丸めた資産は使わず、
                    // 実件数で生成を依頼して通知と音声を一致させる。
                    val asset = if (rawCount > VoiceAutoplayLogic.QUEUE_PROMPT_MAX_COUNT) {
                        null
                    } else {
                        downloadPromptAsset(config, count)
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
                        rawCount <= VoiceAutoplayLogic.QUEUE_PROMPT_MAX_COUNT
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
            if (greetingSequenceBlockingNow(System.currentTimeMillis())) {
                recordDiagnostic("イヤホン挨拶を優先して通常再生を保留中")
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }
            if (musicVolumeZero()) {
                // イヤホン経路でも音量0では聞こえない。再生済みにせず
                // 保留し、音量が戻った遷移で確認する（v3.9.94）。
                recordDiagnostic("メディア音量0のため保留中")
                if (isDrainPass) lastDrainBlockedOnly = playsThisPass == 0
                return if (isDrainPass) {
                    PassResult.CONTINUE
                } else {
                    PassResult.BLOCKED
                }
            }
            // 要約ブリーフィングは挨拶・確認プロンプトの次、通常より
            // 優先して再生する（sub 3652）。繋ぎ声→パート順。
            // 要約がまだ届いていない間は通常クリップを塞がない。
            // 要約パートの再生は、パートが載っている側の pass で行う。
            // 完了判定（状態取得・原文片付け）は所有者だけ（P1-2）。
            if (Prefs.earphoneQueueDecision(appContext) == "summary") {
                if (!isDrainPass &&
                    checkSummaryComplete(config, clips, playedIds, now)) {
                    continue
                }
                val summaryNext = VoiceAutoplayLogic.selectNextSummaryClip(
                    clips, playedIds,
                    Prefs.summaryRequestId(appContext),
                    Prefs.voiceEarphoneHoldClipIds(appContext),
                    hasEarphones(),
                    failedClipIds
                )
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
                    when (playAndSettle(config, summaryNext)) {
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
            val next = VoiceAutoplayLogic.selectNextNormalClip(
                clips, playedIds,
                Prefs.voiceEarphoneHoldClipIds(appContext),
                hasEarphones(),
                Prefs.earphoneQueueHeldIds(appContext),
                failedClipIds
            )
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
                    hasEarphones = hasEarphones(),
                    activeSummaryRequestId = activeSummaryId,
                    summaryAdoptable =
                        Prefs.earphoneQueueDecision(appContext) ==
                            "hold" &&
                            Prefs.earphoneQueueHeldIds(appContext)
                                .isNotEmpty(),
                    summaryTombstoneId =
                        Prefs.summaryTombstoneId(appContext),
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
     * 1本をダウンロードして再生し、再生済み・ack・イヤホン保留を畳む。
     * DONE=次へ進んでよい、SKIP_CLIP=このクリップだけ飛ばして
     * 後続を試してよい、STOP=条件が外れたので止める (sub 3611)。
     */
    private fun playAndSettle(
        config: RelayCredentials.Config,
        clip: VoiceClip
    ): PlaySettleResult {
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
        val announceOutcome = playTimeAnnouncementIfNeeded(config, clip)
        val outcome = announceOutcome ?: playBlocking(clip, file)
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
                    }
            )
    }

    private fun canPlayTargetClip(): Boolean =
        started && Prefs.isVoiceAutoplayEnabled(appContext) &&
            Prefs.isEarphoneStartEnabled(appContext) &&
            hasTargetEarphone() && !inCall() && !musicVolumeZero()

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
        // sub 3657: まだスマホを開いておらず通知を提示していない
        // 間は無回答タイムアウトを進めない（提示時点から10分）。
        val sessionId = Prefs.queuePromptSessionId(appContext)
        if (sessionId == null ||
            Prefs.queuePromptShownSessionId(appContext) != sessionId
        ) {
            return
        }
        // 挨拶シーケンス中は無回答タイムアウトを進めない (sub 3518)。
        if (greetingSequenceBlockingNow(now)) return
        val startedAt = Prefs.earphoneQueuePromptStartedAtMs(appContext)
        if (startedAt <= 0L || now - startedAt <= QUEUE_PROMPT_TIMEOUT_MS) return
        val promptDate = Prefs.earphoneQueuePromptDate(appContext) ?: date
        // 無回答の既定は保留。勝手に流したり破棄したりしない。
        Prefs.setEarphoneQueueDecision(
            appContext, promptDate, "hold", lastAnswerAtMs = now)
        cancelQueuePromptNotification()
        if (config != null && queuePromptTrigger() ==
            VoiceAutoplayLogic.QueuePromptTrigger.GREETING
        ) {
            sendEarphoneEvent(
                config, "queue_answer", promptDate, startedAt,
                pendingCount = Prefs.earphoneQueuePromptCount(appContext),
                answer = "hold", extraSeed = "timeout"
            )
        }
        recordDiagnostic("溜まった音声の確認は無回答のため保留")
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
     * 要約リクエストの状態を取得する（sub 3652）。
     * 旧Worker・通信失敗・想定外応答では null を返し、
     * タイムアウト判定のみで進める（壊れないための倒し方）。
     * 取得は SUMMARY_STATUS_INTERVAL_MS 間隔に抑える。
     */
    private fun fetchSummaryStatus(
        config: RelayCredentials.Config,
        requestId: String,
        now: Long
    ): String? {
        if (lastSummaryStatusRequestId == requestId &&
            now - lastSummaryStatusAtMs < SUMMARY_STATUS_INTERVAL_MS
        ) {
            return lastSummaryStatus
        }
        val status = try {
            val connection = openConnection(
                config, VoiceAutoplayLogic.summaryRequestPath(requestId)
            )
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    null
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
                    JSONObject(body).optString("status")
                        .trim().ifEmpty { null }
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }
        lastSummaryStatus = status
        lastSummaryStatusRequestId = requestId
        lastSummaryStatusAtMs = now
        return status
    }

    /** 送信未了の要約リクエストを再送する（sub 3652）。 */
    private fun retryPendingSummaryRequest(config: RelayCredentials.Config) {
        if (!Prefs.summaryPendingSend(appContext)) return
        // 送信失敗が続く時に再生ループを塞がないよう間隔を空ける。
        val now = System.currentTimeMillis()
        if (now - lastSummarySendAttemptMs < SUMMARY_STATUS_INTERVAL_MS) {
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
            Prefs.clearSummaryRequest(appContext)
            // heldIds はそのまま保持し、保留として残す。
            Prefs.setEarphoneQueueDecision(
                appContext, date, "hold", lastAnswerAtMs = now)
            lastSummaryStatus = null
            lastSummaryStatusRequestId = null
            cancelQueuePromptNotification()
            recordDiagnostic(reason)
        }
    }

    /** 15分タイムアウトだけの判定（取得・声オンオフと独立、sub 3652）。 */
    private fun checkSummaryTimeoutOnly(now: Long) {
        if (Prefs.earphoneQueueDecision(appContext) != "summary") return
        val total = Prefs.summaryTotal(appContext)
        if (total > 0 && Prefs.summaryPlayedPart(appContext) >= total) {
            return
        }
        val startedAt = Prefs.summaryStartedAtMs(appContext)
        if (Prefs.summaryRequestId(appContext) == null ||
            VoiceAutoplayLogic.isSummaryTimedOut(startedAt, now)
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
        now: Long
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
        // 保留へ戻さない（完了判定は再生側で行う）。
        val total = Prefs.summaryTotal(appContext)
        if (total > 0 && Prefs.summaryPlayedPart(appContext) >= total) {
            return false
        }
        // 送信未了の間は中継にリクエストが無いので状態は聞かない。
        val status = if (Prefs.summaryPendingSend(appContext)) {
            null
        } else {
            fetchSummaryStatus(config, requestId, now)
        }
        if (VoiceAutoplayLogic.shouldRevertSummary(
                status, Prefs.summaryStartedAtMs(appContext), now)
        ) {
            revertSummaryToHold(
                now,
                if (status == "failed") {
                    "要約生成に失敗したため原文を保留へ戻した"
                } else {
                    "要約が完了しないため原文を保留へ戻した"
                }
            )
            return true
        }
        return false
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
        // v4.0.5 P1-2: 予備側に未再生パートが残っている間は完了に
        // しない。主側一覧だけ見て原文を片付けると、予備側パートが
        // 孤児化して二度と再生されない。
        val hasUnplayed = VoiceAutoplayLogic.hasUnplayedSummaryPart(
            clips, playedIds, requestId) || drainHasUnplayedSummaryPart
        val playedPart = Prefs.summaryPlayedPart(appContext)
        val total = Prefs.summaryTotal(appContext)
        // 最終パート再生済みなら状態を聞かずに完了にする。
        // それ以外は done かつ未再生パートなしで完了するため状態を見る。
        val status = if (total > 0 && playedPart >= total) {
            null
        } else if (Prefs.summaryPendingSend(appContext)) {
            null
        } else {
            fetchSummaryStatus(config, requestId, now)
        }
        if (!VoiceAutoplayLogic.isSummaryComplete(
                playedPart, total, hasUnplayed, status)
        ) {
            return false
        }
        val heldIds = Prefs.earphoneQueueHeldIds(appContext)
        val date = Prefs.earphoneQueueDecisionDate(appContext)
            ?: VoiceAutoplayLogic.serviceDate(now)
        synchronized(promptLock) {
            if (Prefs.earphoneQueueDecision(appContext) != "summary" ||
                Prefs.summaryRequestId(appContext) != requestId
            ) {
                return false
            }
            Prefs.setSummaryTombstone(appContext, requestId)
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
        val heldIds = Prefs.earphoneQueueHeldIds(appContext)
        val now = System.currentTimeMillis()
        when (answer) {
            "play" -> {
                Prefs.addQueueApprovedIds(appContext, heldIds)
                Prefs.setEarphoneQueueDecision(
                    appContext, date, "play", emptySet(), lastAnswerAtMs = now
                )
            }
            "hold" -> Prefs.setEarphoneQueueDecision(
                appContext, date, "hold", lastAnswerAtMs = now)
            "summary" -> {
                // 原文 heldIds は保持したまま要約待ちにする。
                // リクエストIDを先に保存し、送信失敗時は再試行対象に残す。
                val requestId = UUID.randomUUID().toString()
                Prefs.setSummaryRequest(appContext, requestId, session, now)
                Prefs.setEarphoneQueueDecision(
                    appContext, date, "summary", heldIds,
                    lastAnswerAtMs = now
                )
                lastSummaryStatus = null
                lastSummaryStatusRequestId = null
                lastSummaryStatusAtMs = 0L
            }
            "discard" -> {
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
        recordDiagnostic("溜まった音声の確認に回答")
        val config = configProvider()
        if (answer == "discard" && config == null) {
            for (id in heldIds) addPendingDeleteBothSides(id)
        }
        if (config != null) {
            try {
                eventNetwork.execute {
                    if (answer == "summary") {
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
            val trigger = VoiceAutoplayLogic.audibleTrigger(
                prev, snapshot, inaudibleMs, earphoneAbsentMs)
            if (snapshot.decision != VoiceAutoplayLogic.Decision.PLAY) {
                if (prev.decision == VoiceAutoplayLogic.Decision.PLAY) {
                    inaudibleSinceMs = now
                    Prefs.clearQueueApprovedIds(appContext)
                }
                pendingQueueTrigger = null
            } else {
                inaudibleSinceMs = 0L
            }
            if (!snapshot.hasEarphones) {
                if (prev.hasEarphones) earphoneAbsentSinceMs = now
            } else {
                earphoneAbsentSinceMs = 0L
            }
            if (trigger != null) pendingQueueTrigger = trigger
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
        val held = Prefs.earphoneQueueHeldIds(appContext) + newIds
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
                !inCall() && !musicVolumeZero()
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
        var notified = false
        try {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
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
                return PendingIntent.getService(
                    appContext, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val publicVersion = Notification.Builder(appContext, QUEUE_PROMPT_CHANNEL_ID)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle("みゅーちゃん")
                .setContentText("確認があるよ")
                .build()
            val notification = Notification.Builder(appContext, QUEUE_PROMPT_CHANNEL_ID)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle("溜まった音声があるよ")
                .setContentText(
                    "${VoiceAutoplayLogic.queuePromptDisplayText(count)}溜まってるけど流す？要約もできるよ")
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
        } catch (_: Exception) {
        }
        // 初回提示の時点で無回答タイムアウトの起点を今に置く。
        // 実際に通知を出せた時だけ提示済みにする。
        if (notified) {
            Prefs.markQueuePromptShown(appContext, sessionId)
        }
        val key = "$sessionId:$count"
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

    /** 再生中の「中止」ボタン通知（v3.9.94）。本文は出さない。 */
    private fun showPlaybackNotification() {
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
            val abortIntent = PendingIntent.getService(
                appContext, 34344,
                Intent(appContext, MascotService::class.java).apply {
                    action = MascotService.ACTION_VOICE_ABORT
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(appContext, PLAYBACK_CHANNEL_ID)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle("みゅーちゃんの声を再生中")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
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
        if (clip != null &&
            (VoiceAutoplayLogic.isGreetingClip(clip) ||
                VoiceAutoplayLogic.isQueuePromptClip(clip))
        ) {
            return canPlayTargetClip()
        }
        if (clip != null && VoiceAutoplayLogic.isDriveClip(clip)) {
            return canPlayNow() && !musicVolumeZero() &&
                driveGate(clip, System.currentTimeMillis()) ==
                DriveModeLogic.Gate.ALLOW
        }
        return canPlayNow() && (clip == null ||
            !VoiceAutoplayLogic.isClipHeldForEarphones(
                clip.id,
                Prefs.voiceEarphoneHoldClipIds(appContext),
                hasEarphones()
            ))
    }

    /** 現在の端末状態で decide() を評価する（通知表示と共有）。 */
    private fun currentDecision(): VoiceAutoplayLogic.Decision =
        currentVoiceDecision(appContext)

    private fun hasEarphones(): Boolean =
        VoiceAutoplayLogic.hasEarphones(outputDevices())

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
            playbackClipId = clip.id
            playbackClip = clip
            playbackPaused = false
            playbackStartedAtMs = System.currentTimeMillis()
        }
        handler.post { startPlaybackOnMain(clip, file) }
        val timeoutMs = ((clip.durationMs.takeIf { it > 0 } ?: DEFAULT_DURATION_MS) +
            PLAYBACK_TIMEOUT_MARGIN_MS).coerceAtMost(MAX_PLAYBACK_TIMEOUT_MS)
        // 一時停止中は制限時間を延ばす（続きから再生するため）が、
        // フォーカスが戻らないまま busy を塞がないよう合計に上限を置く。
        var deadline = SystemClock.elapsedRealtime() + timeoutMs
        var pausedTotalMs = 0L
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
                // ドライブ再生中にナビ案内が始まったら即止める。
                // 止めた話は流し直さない（期限・鮮度優先、sub 3679）。
                val playingClip = synchronized(playbackLock) { playbackClip }
                if (playingClip != null &&
                    VoiceAutoplayLogic.isDriveClip(playingClip) &&
                    SpeechListener.lastNavigationUpdateAtMs >
                    playbackStartedAtMs
                ) {
                    finishPlayback(
                        PlayResult.INTERRUPTED, "ナビ案内を優先して停止",
                        markPlayedEligible = true
                    )
                    finished = true
                    break
                }
                if (playbackPaused) {
                    pausedTotalMs += 1_000L
                    deadline += 1_000L
                    if (pausedTotalMs >= MAX_PAUSE_TOTAL_MS) {
                        finishPlayback(
                            PlayResult.INTERRUPTED,
                            "音声フォーカスが戻らず一時停止が長すぎる",
                            markPlayedEligible = true
                        )
                        finished = true
                        break
                    }
                } else if (SystemClock.elapsedRealtime() >= deadline) {
                    break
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
                playbackUserAborted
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
        // 開始直前の再確認（ダウンロード中に外れた場合に鳴らさない）。
        if (!started || !Prefs.isVoiceAutoplayEnabled(appContext) || !canPlayClipNow(clip)) {
            finishPlayback(PlayResult.NOT_STARTED, "開始直前に条件が外れた")
            return
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
                when (change) {
                    // チャット送信音や通知音などの一時的な割り込みでは
                    // 止めず一時停止し、戻ったら続きから再生する。
                    // 以前は中断扱いで ack されず、次回ポーリングで
                    // 最初から流れて二重に聞こえた（sub 3377）。
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pausePlayback()
                    AudioManager.AUDIOFOCUS_GAIN -> resumePlayback()
                    AudioManager.AUDIOFOCUS_LOSS ->
                        finishPlayback(PlayResult.INTERRUPTED, "音声フォーカス喪失", markPlayedEligible = true)
                    // LOSS_TRANSIENT_CAN_DUCK は音量が下がるだけなので続ける。
                }
            }, handler)
            .build()
        val focusResult = try {
            audioManager?.requestAudioFocus(request)
        } catch (_: Exception) {
            null
        }
        if (focusResult != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            finishPlayback(PlayResult.NOT_STARTED, "音声フォーカスが取れなかった")
            return
        }
        synchronized(playbackLock) { focusRequest = request }
        try {
            val mediaPlayer = MediaPlayer()
            synchronized(playbackLock) { player = mediaPlayer }
            mediaPlayer.setAudioAttributes(attributes)
            // v3.9.109 (sub 3522): 設定の声の音量（既定80%）を
            // イヤホン／スピーカー共通で適用する。
            val gain = VoiceAutoplayLogic.voiceVolumeGain(
                Prefs.voiceVolumePercent(appContext)
            )
            mediaPlayer.setVolume(gain, gain)
            mediaPlayer.setDataSource(file.absolutePath)
            mediaPlayer.setOnCompletionListener { finishPlayback(PlayResult.COMPLETED, "最後まで再生") }
            mediaPlayer.setOnErrorListener { _, what, extra ->
                finishPlayback(PlayResult.ERROR, "再生エラー($what/$extra)", markPlayedEligible = true)
                true
            }
            mediaPlayer.prepare()
            // prepare の間にも条件が変わり得るため、start の直前にもう一度見る。
            if (!canPlayClipNow(clip)) {
                finishPlayback(PlayResult.NOT_STARTED, "開始直前に条件が外れた")
                return
            }
            mediaPlayer.start()
            showPlaybackNotification()
            if (clip.label.isNotBlank()) onPlaybackStarted(clip.label)
        } catch (e: Exception) {
            Log.w(TAG, "Voice playback failed: ${e.javaClass.simpleName}")
            finishPlayback(PlayResult.ERROR, "再生開始で例外 ${e.javaClass.simpleName}", markPlayedEligible = true)
        }
    }

    private fun pausePlayback() {
        var pausedNow = false
        synchronized(playbackLock) {
            val mediaPlayer = player ?: return
            try {
                if (mediaPlayer.isPlaying) {
                    mediaPlayer.pause()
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

    private fun resumePlayback() {
        // 再開時も開始時と同じ条件を確認する（イヤホン接続待ちの分を含む）。
        val clip = synchronized(playbackLock) { playbackClip }
        if (!started || !Prefs.isVoiceAutoplayEnabled(appContext) || !canPlayClipNow(clip)) {
            finishPlayback(PlayResult.INTERRUPTED, "再開時に条件が外れていた")
            return
        }
        synchronized(playbackLock) {
            if (!playbackPaused) return
            val mediaPlayer = player ?: return
            try {
                // 一時停止中に設定が変わっていたら再開時に反映する。
                val gain = VoiceAutoplayLogic.voiceVolumeGain(
                    Prefs.voiceVolumePercent(appContext)
                )
                mediaPlayer.setVolume(gain, gain)
                mediaPlayer.start()
                playbackPaused = false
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
        userAborted: Boolean = false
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
            playbackPaused = false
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
            try {
                audioManager?.abandonAudioFocusRequest(request)
            } catch (_: Exception) {
            }
        }
        cancelPlaybackNotification()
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
                lastNavUpdateMs = SpeechListener.lastNavigationUpdateAtMs,
                lastDriveEndedMs = Prefs.driveLastEndedMs(appContext),
                recentSpeech = Prefs.driveSpeechHistory(appContext),
                speedKmh = speed,
                quietUntilMs = Prefs.driveQuietUntilMs(appContext)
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
            (Prefs.isDriveAutoStart(appContext) &&
                intercomConnected == true)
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
        // 自動ON: インカム接続中＋走行確定でだけ開始する。
        if (Prefs.isDriveAutoStart(appContext) &&
            IntercomRecorder.state.connected == true &&
            Prefs.isVoiceAutoplayEnabled(appContext)
        ) {
            val outingId = UUID.randomUUID().toString()
            Prefs.startDriveOuting(
                appContext, outingId, nowMs, DriveModeLogic.ORIGIN_AUTO
            )
            Prefs.setDriveConfirmed(appContext, true)
            // sub 3718: 自動開始は開始と走行確定を同じ判定で出す。
            // 日記ではこの auto 確定区間が最優先のバイク信号になる。
            IntercomRecorder.appendDriveOuting(
                appContext, IntercomType.DRIVE_OUTING_STARTED,
                outingId, DriveModeLogic.ORIGIN_AUTO
            )
            IntercomRecorder.appendDriveOuting(
                appContext, IntercomType.DRIVE_OUTING_CONFIRMED,
                outingId, DriveModeLogic.ORIGIN_AUTO,
                confirmMethod = DriveModeLogic.confirmMethod(distanceM)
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
            Prefs.driveStartedAtMs(appContext)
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
        const val MAX_PAUSE_TOTAL_MS = 90_000L
        const val TARGET_DEBOUNCE_MS = 1_500L
        const val GREETING_CALL_HOLD_MS = 30 * 60_000L
        const val GREETING_VOLUME_HOLD_MS = 10 * 60_000L
        const val QUEUE_PROMPT_TIMEOUT_MS = 10 * 60_000L
        const val SUMMARY_STATUS_INTERVAL_MS = 15_000L
        const val MAX_PROMPT_ASSET_BYTES = 512L * 1024
        const val MAX_ANNOUNCE_BYTES = 512L * 1024
        const val QUEUE_PROMPT_CHANNEL_ID = "earphone_queue_prompt"
        const val QUEUE_PROMPT_NOTIFICATION_ID = 3434
        const val PLAYBACK_CHANNEL_ID = "voice_playback"
        const val PLAYBACK_NOTIFICATION_ID = 3435
    }
}
