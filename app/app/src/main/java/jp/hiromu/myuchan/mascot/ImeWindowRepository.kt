package jp.hiromu.myuchan.mascot

import android.graphics.Rect

/**
 * v3.9.0: キーボード（IME）ウィンドウ矩形の受け渡し口（仕様書 §64、
 * Codex先生の四隅配置の設計回答）。
 *
 * 四隅配置では、キーボード表示中に下の隅を持ち上げるため、IMEの上端が
 * 必要になる。第一の取得経路は MascotService が画面全体の
 * WindowMetrics から読む WindowInsets.Type.ime()。有効な上端を
 * 得られない場合のフォールバック
 * として、ユーザーが有効にした既存のユーザー補助サービス
 * （ScreenAvoidanceService）が windows API（FLAG_RETRIEVE_INTERACTIVE_
 * WINDOWS）で TYPE_INPUT_METHOD ウィンドウの矩形を取得し、ここへ渡す。
 *
 * 保持するのは矩形だけ。入力内容・テキストは一切読まない／保存しない。
 * データは端末内のメモリ上だけにあり、永続化も外部送信もしない。
 * IMEが閉じたら即座にクリアされる。
 *
 * スレッド: 書き込みはユーザー補助サービスのスレッド、読み取りは
 * MascotService のメインスレッドから行われるため、内部状態は
 * synchronized で保護する。リスナー通知はロックの外で行う。
 */
object ImeWindowRepository {

    private val lock = Any()
    private var imeRect: Rect? = null

    /** IME矩形が変わったときの通知先（MascotService が登録する）。 */
    @Volatile
    private var listener: (() -> Unit)? = null

    fun setListener(newListener: (() -> Unit)?) {
        listener = newListener
    }

    /** IME矩形を差し替える。前回と同じなら通知しない。 */
    fun update(newRect: Rect?) {
        val changed = synchronized(lock) {
            val same = if (imeRect == null && newRect == null) {
                true
            } else if (imeRect == null || newRect == null) {
                false
            } else {
                imeRect == newRect
            }
            if (same) {
                false
            } else {
                imeRect = newRect?.let { Rect(it) }
                true
            }
        }
        if (changed) listener?.invoke()
    }

    /** IME矩形を空にする（IME非表示・サービス停止時）。 */
    fun clear() = update(null)

    /** 現在のIME矩形のスナップショット（防御的コピー）。 */
    fun snapshot(): Rect? = synchronized(lock) { imeRect?.let { Rect(it) } }
}
