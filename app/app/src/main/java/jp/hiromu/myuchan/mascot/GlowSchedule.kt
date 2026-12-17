package jp.hiromu.myuchan.mascot

/**
 * v3.9.28 (subtask 1303): グロー下段3色（ブラウザ作業中＝青・作業中＝緑・
 * 未読＝紫）の交互表示スケジュール。状態の集合（GlowSet）と表示
 * スケジュールを分離する（Codex先生の設計相談
 * codex_consult_glow_rotation_20261123.md、本人の確定設計）。
 * Android 非依存の純粋ロジックにしてあり、切り出しハーネス
 * （harness3928）でそのまま JVM 検証する。
 *
 * v3.9.33 (subtask 1363): 下段は4色へ。対応待ち（黄）を上段から
 * 下段の回転へ移した。v3.9.28 では上段（承認待ち・対応待ち）が
 * 点いている間は回転を止める設計だったため、作業中（緑）と
 * 対応待ち（黄）が同時に立つと黄だけが光り続け、緑は対応待ちが
 * 解けるまで一度も出なかった（作業中が対応待ちを上書きするのと
 * は逆向きだが、交互に光らない点は同じ）。対応待ちも回転に加え、
 * 緑と黄が約2秒ずつ交互に光るようにする。承認待ち（赤）だけが
 * 上段に残り、赤が点いている間は従来どおり回転を止める。
 *
 * 仕様（確定済み）:
 * - 提示順は固定（青→緑→紫→黄）。到着順で並べ替えない。
 *   既存3色の相対順は変えず、黄を末尾に追加した（黄が無い
 *   集合のサイクルは v3.9.28 と同一になる）。
 * - 未読（紫）がある時は紫を1つおきに入れて出現頻度を2倍にする
 *   （3色なら 青→紫→緑→紫→青→…。本人の設計）。4色でも同じ
 *   組み立て（紫以外の色の後ろに紫を1つずつ挟む）を保つ。
 * - 新しい状態が来たら到着直後に即1回表示してから、固定順の回転へ戻る。
 * - 表示中の色が消えたら、残り時間を待たず即座に次の色へ進む。
 * - 状態の追加・消滅があってもサイクルを最初から回し直さない
 *   （表示中の色は維持し、位置だけ新しいサイクルへ付け替える）。
 * - 上段（承認待ち）が点いている間は回転を止める（suspend）。
 *   上段が消えたら、保持した位置の次の色から再開する（resume）。
 *   停止中に新しい状態が来ていた場合は、まずその色を1回表示する。
 * - 1色だけの時は回転しない（点けっぱなし）。
 * - ブラウザ完了（水色）はこのスケジュールの対象外（回転に含めない、
 *   割り込み・優先表示も付けない。本人の決定）。
 */
class GlowSchedule {
    companion object {
        // MascotService の EFFECT_* と同じ値を使うこと
        // （対応: NONE=0 / WORKING=1 / BROWSER=2 / WAITING=5 / UNREAD=6）。
        const val KIND_NONE = 0
        const val KIND_WORKING = 1
        const val KIND_BROWSER = 2
        const val KIND_WAITING = 5
        const val KIND_UNREAD = 6

        /** 固定の提示順（青→緑→紫→黄）。黄は v3.9.33 (subtask 1363)
         *  で末尾へ追加。既存3色の相対順は変えない。 */
        val ORDER = listOf(KIND_BROWSER, KIND_WORKING, KIND_UNREAD, KIND_WAITING)
    }

    /** 現在表示すべき下段の色（無い時は KIND_NONE）。 */
    var current: Int = KIND_NONE
        private set

    /** 現在のサイクル（スロット列。紫は複数回現れ得る）。 */
    var cycle: List<Int> = emptyList()
        private set

    /** cycle 内の現在位置。 */
    private var index = 0

    /** 前回 updateSet で受けた状態集合。 */
    private var lastSet: Set<Int> = emptySet()

    /** 上段表示中などで回転が止められているか。 */
    private var suspended = false

    /** 停止中に到着した新しい色（再開時にまず1回表示する）。 */
    private var pendingArrival: Int? = null

    /** 停止中に表示中の色が消えて、次の色へ繰り上がった状態か。 */
    private var currentReplacedWhileSuspended = false

    /** 回転が必要か（サイクルが2スロット以上）。 */
    fun isRotating(): Boolean = cycle.size >= 2

    /**
     * サイクルを組み立てる。紫がある時は、紫以外の色（提示順）の
     * 後ろに紫を1つずつ挟む（3色: 青・紫・緑・紫。紫だけなら紫1つ）。
     */
    private fun buildCycle(active: Set<Int>): List<Int> {
        if (KIND_UNREAD !in active) return ORDER.filter { it in active }
        val others = ORDER.filter { it != KIND_UNREAD && it in active }
        if (others.isEmpty()) return listOf(KIND_UNREAD)
        val out = ArrayList<Int>(others.size * 2)
        for (kind in others) {
            out.add(kind)
            out.add(KIND_UNREAD)
        }
        return out
    }

    /**
     * v3.9.33 レビュー修正（低1）: 旧サイクルのスロットを新サイクルへ
     * 付ける。色だけ（indexOf）で付け替えると、紫はサイクル内に複数
     * あるため先頭側の紫スロットへ付け替わってしまう。4色回転で緑の
     * 直後の紫を表示中に黄が消えると、新サイクルでは紫が先頭側（青の
     * 直後）へ付き、次に進むと緑がもう一度表示される（緑→紫→緑→紫→青。
     * 先生の JVM 再現）。紫スロットは「直前の紫以外の色」（＝その紫の
     * 前置き）で識別する。前置きの色が消えていた時は、提示順で前置きの
     * 次に残っている色の紫へ付ける（無ければ新サイクルの最初の紫）。
     */
    private fun mapSlotToNewCycle(oldCycle: List<Int>, oldSlot: Int, newCycle: List<Int>): Int {
        if (newCycle.isEmpty()) return 0
        val kind = oldCycle.getOrNull(oldSlot) ?: return 0
        if (kind != KIND_UNREAD) {
            val i = newCycle.indexOf(kind)
            return if (i >= 0) i else 0
        }
        // 紫：前置き（旧スロットの直前の紫以外の色）と同じ紫へ付ける。
        val prevOther = if (oldSlot > 0) oldCycle.getOrNull(oldSlot - 1) else null
        if (prevOther != null && prevOther != KIND_UNREAD) {
            val target = purpleSlotAfter(newCycle, prevOther)
            if (target >= 0) return target
            // 前置きが消えた時：提示順で前置きの次に残っている色の紫へ。
            val orderIdx = ORDER.indexOf(prevOther)
            if (orderIdx >= 0) {
                for (step in 1..ORDER.size) {
                    val next = ORDER[(orderIdx + step) % ORDER.size]
                    if (next == KIND_UNREAD) continue
                    val t = purpleSlotAfter(newCycle, next)
                    if (t >= 0) return t
                }
            }
        }
        return newCycle.indexOf(KIND_UNREAD).coerceAtLeast(0)
    }

    /** cycle 内で、other の直後に来る紫スロットの位置（無ければ -1）。 */
    private fun purpleSlotAfter(cycle: List<Int>, other: Int): Int {
        for (i in cycle.indices) {
            if (cycle[i] == KIND_UNREAD && i > 0 && cycle[i - 1] == other) return i
        }
        return -1
    }

    /**
     * 状態集合の変化を取り込み、表示すべき色を返す。
     * 追加された色は即時表示（停止中は再開時まで保留）、表示中の色が
     * 消えたら次の色へ繰り上げ、それ以外は表示中の色を維持する。
     */
    fun updateSet(active: Set<Int>): Int {
        val added = active - lastSet
        val removed = lastSet - active
        if (added.isEmpty() && removed.isEmpty()) return current
        val oldCycle = cycle
        val oldIndex = index
        val oldCurrent = current
        cycle = buildCycle(active)
        // 保留中の到着色が消えていたら保留を取り消す。
        if (pendingArrival != null && pendingArrival !in active) {
            pendingArrival = null
        }
        // 表示中の色が消えていたら、次の色（旧サイクルを前へ辿って
        // 生き残った最初の色）へ繰り上げる。
        if (oldCurrent != KIND_NONE && oldCurrent !in active) {
            var survivorSlot = -1
            current = if (active.isEmpty()) {
                KIND_NONE
            } else {
                var survivor: Int? = null
                if (oldCycle.isNotEmpty()) {
                    for (step in 1..oldCycle.size) {
                        val slot = (oldIndex + step) % oldCycle.size
                        val cand = oldCycle[slot]
                        if (cand in active) {
                            survivor = cand
                            survivorSlot = slot
                            break
                        }
                    }
                }
                survivor ?: cycle.first()
            }
            // v3.9.33 レビュー修正（低1）: 繰り上がった色の位置も
            // スロットで追う（色だけの indexOf だと紫が先頭側へ付く）。
            index = if (current == KIND_NONE) 0 else mapSlotToNewCycle(oldCycle, survivorSlot, cycle)
            if (suspended) currentReplacedWhileSuspended = true
        } else if (current != KIND_NONE) {
            // 表示中の色は維持。位置だけ新しいサイクルへ付け替える。
            // v3.9.33 レビュー修正（低1）: 色だけ（indexOf）で付け替え
            // ると紫が先頭側のスロットへ付いてしまうため、スロット位置
            // で追う mapSlotToNewCycle を使う。
            index = mapSlotToNewCycle(oldCycle, oldIndex, cycle)
        }
        // 新しい色の到着は即時表示（停止中は再開時まで保留）。
        if (added.isNotEmpty()) {
            val target = ORDER.first { it in added }
            if (suspended) {
                pendingArrival = target
            } else {
                current = target
                index = cycle.indexOf(target)
            }
        }
        if (active.isEmpty()) {
            current = KIND_NONE
            index = 0
            pendingArrival = null
            currentReplacedWhileSuspended = false
        }
        lastSet = active
        return current
    }

    /** 次の色へ進む（サイクルが2スロット以上の時だけ）。 */
    fun advance(): Int {
        if (cycle.size >= 2) {
            if (index !in cycle.indices) index = cycle.indexOf(current).coerceAtLeast(0)
            index = (index + 1) % cycle.size
            current = cycle[index]
        }
        return current
    }

    /** 上段表示などで回転を止める。 */
    fun suspend() {
        suspended = true
    }

    /**
     * 回転を再開し、表示すべき色を返す。停止中に来た新しい色があれば
     * まずそれを表示し、停止中に表示色が繰り上がっていたらその色を
     * そのまま出し、それ以外は保持した位置の次の色から再開する。
     */
    fun resume(): Int {
        if (!suspended) return current
        suspended = false
        val pending = pendingArrival
        // v3.9.28 レビュー修正（P2-3）: 停止期間の印（停止中に表示色が
        // 繰り上がった）は、再開のどの分岐でもここで消費する。保留
        // 到着の分岐で消費し忘れると印が残り、次の停止・再開で前回の
        // 繰り上がり扱いになって同じ色を繰り返してしまう（先生の
        // JVM 検証で再現：青→停止中に緑へ繰り上がり＋紫が到着→再開で
        // 紫を表示した後、再び止めて再開すると本来は緑へ進むところで
        // 紫を繰り返した）。
        val replaced = currentReplacedWhileSuspended
        currentReplacedWhileSuspended = false
        when {
            pending != null && pending in cycle -> {
                pendingArrival = null
                current = pending
                index = cycle.indexOf(pending)
            }
            replaced -> {
                // 繰り上がった色をそのまま出す（位置は付け替え済み）。
            }
            else -> advance()
        }
        return current
    }
}
