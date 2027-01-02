package mascot.overlay

/**
 * v4.0.0 (sub 3679): ドライブモード段1の純粋ロジック。
 *
 * 範囲判断（段0実機下調べの結果が無い現状で安全に出せる段1）:
 * - 自動ONが既定 (sub 5561、本人希望)。手動ON/OFFもでき、手動オフは次回接続まで尊重する。
 *   自動ON時もインカム接続＋走行確定（位置権限がある場合）が揃うまで
 *   開始しない。位置権限が無くても手動ONでは動く。
 * - 「何を話すか」は生成側（固定声クリップ＝話のパック）、
 *   「いつ話すか・いつ黙るか」は端末側のこのゲートが決める。
 *   ドライブ用クリップは種類（category）・期限（expires_at）・
 *   おでかけIDを持ち、期限切れ・別のおでかけ・ドライブOFFの分は
 *   再生せず捨てる。キュー確認（全部流す／要約）の対象には入れない。
 * - 口数はノルマではなく上限。最低間隔と直近10分の総発話上限を
 *   端末側で守り、話題が無ければ黙る。生成遅延・通信断でも
 *   端末TTSへはフォールバックしない。
 * - 通話中・マナー等・声オフは既存の decide() が保留する。
 *   ここでは追加で、ナビ案内直後・深夜・イヤホン未接続・
 *   高速での長話を止める。駐車時の実証用 sample だけは
 *   間隔・総量・深夜の上限を免除する（通話・ナビ等は免除しない）。
 */
internal object DriveModeLogic {

    enum class Preset(val key: String, val label: String) {
        QUIET("quiet", "静か"),
        NORMAL("normal", "ふつう"),
        TALKATIVE("talkative", "おしゃべり");

        companion object {
            fun fromKey(key: String?): Preset =
                entries.firstOrNull { it.key == key } ?: NORMAL
        }
    }

    /**
     * 話しかける間隔の選択肢（秒、2027-01-02 本人「アプリで設定
     * できるといいねそれぞれ」）。v4.0.66 で「未選択」と
     * 「明示選択」を分離した。未選択（null）は上書きなしで、
     * ドライブは口数プリセット（静か10分・ふつう5分・
     * おしゃべり2.5分・もっと10秒）、散歩・日常は従来の頻度
     * （散歩2分・日常外出5分・日常在宅10分）が有効になる。
     * 明示選択した時だけその値で上書きし、生成側へも
     * talk_intervals で渡す。未選択は null で送る。
     * DEFAULT_* はおまかせ表示と生成側の従来頻度の参照用で、
     * 未選択時に選択済みとして扱ってはいけない。
     */
    // 統一設定（2027-01-02 本人「頻度や文量の調整は統一でも
    // いいかも日常のも。旅行モード（ドライブと統一）」）。
    // 1つの間隔をドライブ／旅行／散歩／日常外出／日常在宅の
    // 全部へ使う。おまかせ（未選択）だけモード既定に戻る。
    val TALK_INTERVAL_CHOICES_SEC =
        listOf(12, 30, 60, 120, 300, 600, 1800)
    val DRIVE_INTERVAL_CHOICES_SEC = TALK_INTERVAL_CHOICES_SEC
    val WALK_INTERVAL_CHOICES_SEC = TALK_INTERVAL_CHOICES_SEC
    val EVERYDAY_OUTING_INTERVAL_CHOICES_SEC =
        TALK_INTERVAL_CHOICES_SEC
    val EVERYDAY_HOME_INTERVAL_CHOICES_SEC =
        TALK_INTERVAL_CHOICES_SEC
    const val DEFAULT_DRIVE_INTERVAL_SEC = 12
    const val DEFAULT_WALK_INTERVAL_SEC = 120
    const val DEFAULT_EVERYDAY_OUTING_INTERVAL_SEC = 300
    const val DEFAULT_EVERYDAY_HOME_INTERVAL_SEC = 600

    /**
     * 明示選択された間隔だけを返す。未選択（null）と選択肢外の
     * 保存値（古い値・壊れた値）はどちらも null＝上書きなし
     * （プリセット／従来頻度が有効）として扱う。
     */
    fun explicitIntervalSec(
        value: Int?, choices: List<Int>
    ): Int? = value?.takeIf { it in choices }

    /** 明示選択を端末ゲートの上書き ms へ。未選択は 0。 */
    fun intervalOverrideMs(selectedSec: Int?): Long =
        (selectedSec ?: 0) * 1000L

    /**
     * 1回の文量の選択肢（2027-01-02 本人「それぞれのモードの
     * おしゃべり量を頻度だけじゃなくて文量も決められるように」）。
     * 頻度（talk_intervals）と並ぶ talk_lengths で、kind ごとに
     * 明示選択した時だけ生成側の既定文量を上書きする。未選択
     * （null＝おまかせ）はモード既定（ドライブは口数依存、
     * 旅行中は一言、散歩は長め、日常は2〜3文）。
     * スケールは全モード共通の絶対値で生成側 TALK_LENGTHS と
     * 一致させる: short 1文40〜90字／normal 2〜3文110〜190字／
     * long 3〜4文190〜280字／xlong 5〜6文300〜430字。
     * kind は送信互換のため残すが、設定は1つに統一し全 kind
     * へ同じ値を送る（旅行もドライブと統一）。
     */
    val TALK_LENGTH_CHOICES = listOf(
        "short" to "短め\n1文",
        "normal" to "ふつう\n2〜3文",
        "long" to "長め\n3〜4文",
        "xlong" to "めちゃ長め\n5〜6文"
    )
    val TALK_LENGTH_KINDS = listOf(
        "drive", "travel", "walk", "everyday_outing", "everyday_home")

    /** 明示選択された文量だけを返す。未選択・不正値は null。 */
    fun explicitTalkLength(value: String?): String? =
        value?.takeIf { v -> TALK_LENGTH_CHOICES.any { it.first == v } }

    /** 最低間隔（ms）と直近10分の総発話上限（秒）。 */
    data class Limits(val minIntervalMs: Long, val totalCapSec10Min: Int)

    fun limits(preset: Preset, more: Boolean): Limits = when {
        // 「もっと」はおしゃべり内の追加スイッチ。他のプリセットで
        // 立っていても効かせない（設定画面でもおしゃべり時だけ出す）。
        preset == Preset.TALKATIVE && more -> Limits(10_000L, 480)
        preset == Preset.QUIET -> Limits(10 * 60_000L, 30)
        preset == Preset.NORMAL -> Limits(5 * 60_000L, 60)
        else -> Limits(150_000L, 90) // おしゃべり 2〜3分の中央
    }

    /**
     * 統一おしゃべり設定の上限（2027-01-02 レビュー指摘）。
     * 口数ボタンは撤去済みなので、保存済みプリセットで
     * 10分あたり総発話上限を決めない。おまかせは従来の
     * おしゃべり＋もっと相当（10秒・480秒）、明示間隔では
     * その間隔に見合う総量へ連動させる。
     */
    fun unifiedLimits(intervalOverrideMs: Long): Limits {
        if (intervalOverrideMs <= 0L) return Limits(10_000L, 480)
        val cap = when {
            intervalOverrideMs <= 30_000L -> 480
            intervalOverrideMs <= 60_000L -> 240
            intervalOverrideMs <= 120_000L -> 120
            intervalOverrideMs <= 300_000L -> 60
            else -> 30
        }
        return Limits(intervalOverrideMs, cap)
    }

    const val KIND_DRIVE_TALK = "drive_talk"

    /** 話の種類。生成側と共有する文字列。 */
    val CATEGORIES = setOf(
        "sample", "place", "spot", "weather", "rest", "chat"
    )

    fun isDriveClip(clip: VoiceClip): Boolean = clip.kind == KIND_DRIVE_TALK

    /**
     * おでかけ最初の1本（category=sample）は開始声かけを兼ねる
     * （sub 3702）。手動ON・自動開始のどちらでも、モードに入った
     * ことが音声で分かるよう、通常クリップや他のドライブの話より
     * 先に流す。文面は生成側が「ドライブモード開始」を明言する。
     */
    fun isStartClip(clip: VoiceClip): Boolean =
        isDriveClip(clip) && clip.driveCategory == "sample"

    /**
     * 次に流すドライブクリップを選ぶ。開始声かけ（sample）を
     * キュー順より優先し、それ以外はキュー順の先頭。
     * allowedIds は gate() が ALLOW を返したクリップのID集合。
     */
    fun selectNextDriveClip(
        clips: List<VoiceClip>,
        playedIds: Set<String>,
        failedIds: Set<String>,
        allowedIds: Set<String>
    ): VoiceClip? {
        val candidates = clips.filter { clip ->
            isDriveClip(clip) && clip.id !in playedIds &&
                clip.id !in failedIds && clip.id in allowedIds
        }
        return candidates.firstOrNull { isStartClip(it) }
            ?: candidates.firstOrNull()
    }

    // 深夜ゲートは撤廃（2026-12-29 本人「ドライブモード、深夜でもいいよー」、
    // 2026-12-31「すぐ外してー」）。23時〜6時も通常どおり話す。

    // インカム切断がこれだけ続いたらおでかけ終了（休憩の再接続は
    // 同じおでかけの続きとして扱い、30分を超えたら終わりにする）。
    const val DISCONNECT_END_MS = 30 * 60_000L
    // 切り忘れ対策の上限。これを超えたおでかけは自動で終わる。
    const val OUTING_MAX_MS = 12 * 60 * 60_000L
    // ナビ案内音声が止まってからこの間は再開しない (sub 5553:
    // 通知更新ではなく実際の案内音声で判定する。sub 5556:
    // 1.5秒だと案内フレーズ間の合間 (2〜3秒) で再開→次の
    // フレーズで即停止を繰り返して途切れ途切れになる実機
    // フィードバックを受け、合間より長い4秒へ。案内が本当に
    // 終われば4秒で再開するので、通知更新で判定していた頃の
    // 「ナビ使用中ほぼ常時止まる」には戻らない)。
    const val NAV_GUIDANCE_HOLD_MS = 4_000L
    // 案内が短い間隔で繰り返す区間 (曲がり角が連続する等) では
    // 再開待ちをさらに長くし、数秒だけ鳴って止まる断片化を防ぐ。
    const val NAV_GUIDANCE_HOLD_FREQUENT_MS = 7_000L
    // 前の案内が終わってからこの間隔未満で次の案内が始まったら
    // 「繰り返し区間」とみなす。
    const val NAV_GUIDANCE_FREQUENT_GAP_MS = 10_000L
    // 高速域では短い話だけ（この長さまで）。
    const val HIGH_SPEED_KMH = 90.0
    const val HIGH_SPEED_MAX_CLIP_MS = 12_000L
    // 走行確定: 20km/h以上が20秒続く、または開始地点から300m移動。
    const val CONFIRM_SPEED_KMH = 20.0
    const val CONFIRM_SPEED_HOLD_MS = 20_000L
    const val CONFIRM_DISTANCE_M = 300.0
    // おでかけの開始方法（sub 3718）。接続記録へ相乗りして
    // 自動日記のバイク判定と共有する。auto は自動開始設定ON＋
    // インカム接続＋走行確定で始まったおでかけだけを指し、
    // 日記では最優先のバイク信号になる。manual は手動ONで、
    // 走行確定しても単独ではバイク判定に使わない（車の可能性）。
    const val ORIGIN_AUTO = "auto"
    const val ORIGIN_MANUAL = "manual"
    const val CONFIRM_SPEED = "speed"
    const val CONFIRM_DISTANCE = "distance"
    const val END_MANUAL = "manual"
    const val END_DISCONNECT_TIMEOUT = "disconnect_timeout"
    const val END_CAP = "cap"

    /**
     * 走行確定した時の確定方法。advanceConfirm と同じ優先順位
     * （距離が先）で決める。確定していない時は呼ばない。
     */
    fun confirmMethod(distanceFromStartM: Double?): String =
        if (distanceFromStartM != null &&
            distanceFromStartM >= CONFIRM_DISTANCE_M
        ) {
            CONFIRM_DISTANCE
        } else {
            CONFIRM_SPEED
        }

    /**
     * 自動終了の理由。shouldEndOuting と同じ優先順位（上限が先）。
     * 終了しない時は null。
     */
    fun endReason(
        startedAtMs: Long,
        intercomConnected: Boolean?,
        disconnectedSinceMs: Long,
        nowMs: Long
    ): String? = when {
        startedAtMs > 0L && nowMs - startedAtMs >= OUTING_MAX_MS ->
            END_CAP
        intercomConnected == false && disconnectedSinceMs > 0L &&
            nowMs - disconnectedSinceMs >= DISCONNECT_END_MS ->
            END_DISCONNECT_TIMEOUT
        else -> null
    }

    // 休憩提案の目安（生成側も同じ値を使う）。
    const val REST_SUGGEST_AFTER_MS = 75 * 60_000L

    enum class Gate {
        ALLOW,
        DISCARD_EXPIRED,
        DISCARD_INACTIVE,
        DISCARD_OTHER_OUTING,
        HOLD_NO_EARPHONES,
        HOLD_NAV,
        HOLD_INTERVAL,
        HOLD_TOTAL_CAP,
        HOLD_HIGH_SPEED_LONG,
        HOLD_TALK_OFF
    }

    data class GateInput(
        val clip: VoiceClip,
        val nowMs: Long,
        val hourJst: Int,
        val outingActive: Boolean,
        val outingId: String?,
        val preset: Preset,
        val more: Boolean,
        val hasEarphones: Boolean,
        /** ナビ案内音声を最後に観測した時刻（鳴っていれば現在時刻、不明・無しは0）。 */
        val lastNavUpdateMs: Long,
        /** 直近のドライブ発話の終了時刻（無ければ0）。 */
        val lastDriveEndedMs: Long,
        /** 直近10分のドライブ発話履歴（終了時刻, 秒）。 */
        val recentSpeech: List<Pair<Long, Int>>,
        /** 現在速度 km/h（位置権限なし・不明は null）。 */
        val speedKmh: Double?,
        /** 中止ボタンで静かにしている期限（無ければ0）。 */
        val quietUntilMs: Long = 0L,
        /** アプリ設定の話しかける間隔（ms、0ならプリセット既定）。 */
        val intervalOverrideMs: Long = 0L,
        /** おしゃべり全体のオンオフ（寝る時間用、既定オン）。 */
        val talkEnabled: Boolean = true
    )

    fun gate(input: GateInput): Gate {
        val clip = input.clip
        if (!input.talkEnabled) return Gate.HOLD_TALK_OFF
        if (!input.outingActive) return Gate.DISCARD_INACTIVE
        if (!clip.driveOutingId.isNullOrBlank() &&
            clip.driveOutingId != input.outingId
        ) {
            return Gate.DISCARD_OTHER_OUTING
        }
        // 期限の無いドライブクリップは生成側の付け忘れとして捨てる
        // （期限なしで溜まって後から古い話をしないため）。
        if (clip.expiresAtMs <= 0L || input.nowMs >= clip.expiresAtMs) {
            return Gate.DISCARD_EXPIRED
        }
        if (!input.hasEarphones) return Gate.HOLD_NO_EARPHONES
        if (input.lastNavUpdateMs > 0L &&
            input.nowMs - input.lastNavUpdateMs in 0 until NAV_GUIDANCE_HOLD_MS
        ) {
            return Gate.HOLD_NAV
        }
        val isSample = clip.driveCategory == "sample"
        val speed = input.speedKmh
        if (speed != null && speed >= HIGH_SPEED_KMH &&
            clip.durationMs > HIGH_SPEED_MAX_CLIP_MS
        ) {
            return Gate.HOLD_HIGH_SPEED_LONG
        }
        if (isSample) return Gate.ALLOW
        if (input.quietUntilMs > input.nowMs) return Gate.HOLD_INTERVAL
        // 口数プリセットはUI撤去済み。保存値が残っていても
        // 間隔・総量上限には使わず、統一設定だけで決める。
        val limits = unifiedLimits(input.intervalOverrideMs)
        val minIntervalMs = limits.minIntervalMs
        if (input.lastDriveEndedMs > 0L &&
            input.nowMs - input.lastDriveEndedMs < minIntervalMs
        ) {
            return Gate.HOLD_INTERVAL
        }
        val windowStart = input.nowMs - 10 * 60_000L
        val usedSec = input.recentSpeech
            .filter { it.first > windowStart }
            .sumOf { it.second }
        val clipSec = ((clip.durationMs + 999L) / 1000L).toInt()
            .coerceAtLeast(1)
        if (usedSec + clipSec > limits.totalCapSec10Min) {
            return Gate.HOLD_TOTAL_CAP
        }
        return Gate.ALLOW
    }

    /**
     * 自動開始してよいか (sub 5561)。インカムは選択機器
     * (DT01) の接続だけを指し、イヤホン接続では始まらない。
     * 手動オフ直後は suppressed で止め、切断を観測して
     * 解除されるまで (次回接続まで) 自動で戻らない。
     * 開始自体は接続＋走行確定が揃った時に呼ぶ側が行う。
     */
    fun shouldAutoStart(
        autoStartEnabled: Boolean,
        intercomConnected: Boolean?,
        suppressedUntilReconnect: Boolean,
        outingActive: Boolean
    ): Boolean = autoStartEnabled && intercomConnected == true &&
        !suppressedUntilReconnect && !outingActive

    /** おでかけを終わらせるべきか。 */
    fun shouldEndOuting(
        active: Boolean,
        startedAtMs: Long,
        intercomConnected: Boolean?,
        disconnectedSinceMs: Long,
        nowMs: Long
    ): Boolean {
        if (!active) return false
        if (startedAtMs > 0L && nowMs - startedAtMs >= OUTING_MAX_MS) {
            return true
        }
        return intercomConnected == false &&
            disconnectedSinceMs > 0L &&
            nowMs - disconnectedSinceMs >= DISCONNECT_END_MS
    }

    /**
     * 走行確定の判定を1サンプル進める。
     * 戻り値は (確定したか, 高速が続いている起点ms)。
     * 位置が取れない（speed/distance が null）時は確定させない。
     */
    fun advanceConfirm(
        fastSinceMs: Long,
        speedKmh: Double?,
        distanceFromStartM: Double?,
        nowMs: Long
    ): Pair<Boolean, Long> {
        if (distanceFromStartM != null &&
            distanceFromStartM >= CONFIRM_DISTANCE_M
        ) {
            return true to fastSinceMs
        }
        if (speedKmh == null || speedKmh < CONFIRM_SPEED_KMH) {
            return false to 0L
        }
        val since = if (fastSinceMs > 0L) fastSinceMs else nowMs
        return (nowMs - since >= CONFIRM_SPEED_HOLD_MS) to since
    }

    /** 休憩提案を出してよい頃か（生成側の目安と共有）。 */
    fun shouldSuggestRest(
        outingStartedMs: Long,
        lastRestSuggestedMs: Long,
        nowMs: Long
    ): Boolean {
        val base = maxOf(outingStartedMs, lastRestSuggestedMs)
        return base > 0L && nowMs - base >= REST_SUGGEST_AFTER_MS
    }

    /** 発話履歴の保存形式 "endedMs:sec,endedMs:sec"（直近だけ残す）。 */
    fun encodeSpeechHistory(history: List<Pair<Long, Int>>): String =
        history.takeLast(40).joinToString(",") { "${it.first}:${it.second}" }

    fun decodeSpeechHistory(raw: String?): List<Pair<Long, Int>> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(",").mapNotNull { entry ->
            val parts = entry.split(":")
            if (parts.size != 2) return@mapNotNull null
            val ended = parts[0].toLongOrNull() ?: return@mapNotNull null
            val sec = parts[1].toIntOrNull() ?: return@mapNotNull null
            if (ended <= 0L || sec <= 0) null else ended to sec
        }
    }

    /** 履歴へ1件足し、10分窓の外と古い分を落とす。 */
    fun appendSpeechHistory(
        history: List<Pair<Long, Int>>,
        endedMs: Long,
        durationMs: Long
    ): List<Pair<Long, Int>> {
        val sec = ((durationMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        val windowStart = endedMs - 10 * 60_000L
        return (history.filter { it.first > windowStart } + (endedMs to sec))
            .takeLast(40)
    }
}
