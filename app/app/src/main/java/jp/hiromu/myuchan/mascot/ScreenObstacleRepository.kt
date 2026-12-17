package jp.hiromu.myuchan.mascot

import android.graphics.Rect

/**
* v3.7.0: 画面コンテンツ自動回避（仕様書 §53、Codex先生の第7弾レビューの
* 処方）の障害物矩形の受け渡し口。
*
* ScreenAvoidanceService（ユーザー補助）が他アプリの画面から抽出した
* 「操作要素（ボタン・入力欄）の矩形」を保持し、MascotService の小窓
* 配置計算（layoutAuxiliaryWindows）が排除矩形として参照する。
*
* 保持するのは矩形と種別
* （クリック可能／編集可能）だけ。テキスト内容・パスワード・通知本文は
* 一切収集・保存しない。データは端末内のメモリ上だけにあり、永続化も
* 外部送信もしない。サービスが止まる・設定が OFF になる・新しい走査で
* 空になる場合は即座にクリアされ、従来の v3.6.8 の配置へ戻る。
*
* スレッド: 走査はユーザー補助サービスのスレッド、配置計算は
* MascotService のメインスレッドから呼ばれるため、内部状態は
* synchronized で保護する。リスナー通知はロックの外で行う。
*/
object ScreenObstacleRepository {

/** 障害物の種別。テキスト等の内容は持たない。 */
enum class Kind { CLICKABLE, EDITABLE}

/** 障害物1件（画面座標の矩形＋種別）。 */
data class Obstacle(val rect: Rect, val kind: Kind)

private val lock = Any()
private var obstacles: List<Obstacle> = emptyList()

/** 走査世代。更新のたびに進む（変化検出とログ用）。 */
private var generation = 0

/** ユーザー補助サービスが接続中かどうか。 */
@Volatile
var serviceConnected: Boolean = false
private set

/** 障害物が変わったときの通知先（MascotService が登録する）。 */
@Volatile
private var listener: (() -> Unit)? = null

fun setListener(newListener: (() -> Unit)?) {
listener = newListener
}

fun onServiceConnected() {
serviceConnected = true
}

fun onServiceDisconnected() {
serviceConnected = false
clear()
}

/**
* 走査結果で障害物を差し替える。前回と矩形集合が同じなら通知しない
* （画面変化イベントのたびに再配置が走るのを防ぐ）。
*/
fun update(newObstacles: List<Obstacle>) {
val changed = synchronized(lock) {
val same = obstacles.size == newObstacles.size &&
obstacles.indices.all { i ->
obstacles[i].rect == newObstacles[i].rect &&
obstacles[i].kind == newObstacles[i].kind
}
if (same) {
false
} else {
// 呼び出し側が後から書き換えないよう防御的にコピーする
obstacles = newObstacles.map { Obstacle(Rect(it.rect), it.kind)}
generation++
true
}
}
if (changed) listener?.invoke()
}

/** 障害物を空にする（設定 OFF・サービス停止・走査対象外の画面）。 */
fun clear() {
val changed = synchronized(lock) {
if (obstacles.isEmpty()) {
false
} else {
obstacles = emptyList()
generation++
true
}
}
if (changed) listener?.invoke()
}

/** 現在の障害物のスナップショット（防御的コピー）。 */
fun snapshot(): List<Obstacle> = synchronized(lock) {
obstacles.map { Obstacle(Rect(it.rect), it.kind)}
}

/** 現在の走査世代（ログ用）。 */
fun currentGeneration(): Int = synchronized(lock) { generation}

/**
* 自動回避が実際に効く状態か。設定トグル ON かつユーザー補助
* サービス接続中のときだけ true。これが false の間、配置計算は
* v3.6.8 と完全に同じになる。
*/
fun isActive(): Boolean = serviceConnected
}
