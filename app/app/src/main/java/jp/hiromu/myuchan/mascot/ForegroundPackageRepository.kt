package jp.hiromu.myuchan.mascot

/**
 * v3.9.22: 前面アプリのパッケージ名の受け渡し口（subtask 1051、
 * Codex先生の前面抑制の設計回答）。
 *
 * 前面判定の基本経路は MascotService の UsageStatsManager ポーリング
 * だが、約900ms周期のため切り替え直後に遅れが出る。ユーザーが有効に
 * した既存のユーザー補助サービス（ScreenAvoidanceService）が窓の
 * 切り替えイベントで得たフォーカス窓のパッケージ名を、即時経路として
 * ここへ渡す。本文や画面内容は一切読まない／保存しない（パッケージ
 * 名だけ）。データは端末内のメモリ上だけにあり、永続化も外部送信も
 * しない。
 *
 * スレッド: 書き込みはユーザー補助サービスのスレッド、読み取りは
 * MascotService のメインスレッドから行われるため、内部状態は
 * synchronized で保護する。リスナー通知はロックの外で行う
 * （ImeWindowRepository と同じ作り）。
 */
object ForegroundPackageRepository {

    private val lock = Any()
    private var foregroundPackage: String? = null

    /**
     * v3.9.22 レビュー修正（subtask 1076）: 最後に前面パッケージが
     * 変わった時刻（壁時計ミリ秒）。MascotService の前面判定が
     * 「判定元と時刻」を持つための材料で、使用状況イベントの
     * イベント時刻と比べて古い判定で新しい判定を上書きしない
     * ために使う。
     */
    private var updatedAtMs = 0L

    /** 前面パッケージが変わったときの通知先（MascotService が登録する）。 */
    @Volatile
    private var listener: (() -> Unit)? = null

    fun setListener(newListener: (() -> Unit)?) {
        listener = newListener
    }

    /** 前面パッケージを差し替える。前回と同じなら通知しない。 */
    fun update(newPackage: String?) {
        val changed = synchronized(lock) {
            if (foregroundPackage == newPackage) {
                false
            } else {
                foregroundPackage = newPackage
                updatedAtMs = System.currentTimeMillis()
                true
            }
        }
        if (changed) listener?.invoke()
    }

    /** 最後に前面パッケージが変わった時刻（壁時計ミリ秒）。未更新なら 0。 */
    fun updatedAtMs(): Long = synchronized(lock) { updatedAtMs }

    /** 前面パッケージを空にする（ユーザー補助サービスの停止時）。 */
    fun clear() = update(null)

    /** 現在の前面パッケージのスナップショット。 */
    fun snapshot(): String? = synchronized(lock) { foregroundPackage }
}
