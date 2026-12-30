package mascot.overlay

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.CalendarContract
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt
import java.net.HttpURLConnection
import java.util.UUID
import org.json.JSONObject

/**
 * みゅーちゃん常駐サービス（v2.5）。
 *
 * 状態は4つ:
 * - 表示中（VISIBLE）: オーバーレイ表示あり。FGS必須通知のみ通知欄にあり、呼び戻し通知は無い。
 * - 退避中（HIDDEN）: ユーザーが明示的に消した状態。オーバーレイは消えているがサービスはFGSとして生存。
 *   呼び戻し通知（別ID）が通知欄に出て、タップ／「再表示」でいつでも戻れる。
 *   ★v2.1原則: 退避中は「明示的な呼び戻し」（呼び戻し通知のタップ/Action、設定画面の再表示）以外では
 *   絶対に再表示しない。通知が届いても呼び戻さない（呼び戻し通知の文面に内容を反映するだけ）。
 * - 抑制中（SUPPRESSED）: 対象アプリ（通知元アプリ）が前面にある間だけ一時的に隠した状態（v2.1新設）。
 *   退避とは別状態で、呼び戻し通知は出さない。対象アプリが前面でなくなれば自動で再表示する。
 *   退避中に抑制条件になっても、退避が優先され再表示はしない。
 * - 停止中（STOPPED）: サービス終了。通知から完全停止した場合は設定を開く停止通知を残す。
 *   ★v2.1原則: 停止中（resident_enabled=false）は通知が届いてもサービスを起動しない。
 *
 * Androidの制約上、Foreground Service には常駐通知が必須なので、
 * 「顕現中は通知から消える」は「呼び戻し通知（ID 1002）が消える」ことで満たし、
 * FGS必須通知（ID 1001）は最小プロファイル（IMPORTANCE_LOW・
 * VISIBILITY_PRIVATE、ロック画面向け別版は声の状態のみ）で残す。
 * 詳細は SPEC_v2_and_HANDOVER.md の状態遷移図を参照。
 *
 * 本体ジェスチャ（役割は v2.4 で入れ替え、発火方式は v2.4.1 で変更）:
 * - タップ: 対象アプリを開く（v2.2〜v2.3 の「パネル」と入れ替え）。単独タップの
 *   確定を待つため、発火はダブルタップ判定窓（300ms）だけ遅れる（v2.4 の即時発火
 *   から変更。詳細は仕様書 14章）
 * - ダブルタップ: 定型メッセージ選択パネルを開く。判定窓内に2回目のタップが来ると
 *   保留中のアプリ起動はキャンセルされ、パネルが開く（抑制中・対象アプリ前面時の
 *   ガードのみ残置）
 * - ドラッグ: 移動（位置は保存され再起動後も復元）。ドラッグ中は移動方向へ傾く
 * - ピンチイン/アウト: サイズ変更（64〜320dp、焦点基準で拡縮、確定時に保存）
 * - 長押し: 退避（通知に引っ込む）
 * - 押下中は潰れる（squash）アニメーション、離すと弾んで戻る
 *
 * 吹き出し（v2.2）: 本体とは【別ウィンドウ】に分離した（v2.6 で単一窓への同居に戻した。詳細は下記 v2.6 項）。
 * v2.1までは単一ウィンドウ（縦コンテナ: 吹き出し+本体）で、吹き出しの表示/消去のたびに
 * ウィンドウ全体のサイズが変わり、本体までスライドして見える問題があった（実機fb 2026-11-14）。
 * v2.2では吹き出し表示で本体ウィンドウの LayoutParams を一切変更しない。
 * 吹き出しタップ → 対象アプリを開く。×または時間経過で吹き出しだけが消える。
 *
 * アニメーション（v2.1、フレームワークAPIのみ）:
 * - 待機中: 呼吸（ゆっくりした拡縮＋上下動）を animWrap にループ
 * - 作業中: 対象アプリの状態通知（v2.4.2 以降は短文＋状態フレーズ文型で判定）が
 *   生きている間は、速い小刻みな上下動に切替。あわせて脈打つハート（v2.4.3）を表示する
 * - 反応中: 通常の通知が届いた直後、短いホップを1回再生してから待機/作業へ戻る
 *
 * v2.4:
 * - 機能1 定型文の自動送信: パネルで候補を選んだ時、設定ON＋ユーザー補助サービス有効なら
 *   AutoSendService が対象アプリを開いて入力・送信まで自動で行う。使えない場合は
 *   従来のクリップボード方式（CopyRelayActivity）へフォールバックする。
 * - 機能2 通知の自動消去: 消去そのものは SpeechListener が行い、本サービスは
 *   「顕現中かどうか」（shouldAutoDismiss）の判定材料を提供する。
 * - 機能3 ステータスチップ: v2.4 で新設（v2.4.2 で廃止。下記の v2.4.2 項を参照）。
 *
 * v2.4.1:
 * - タップ競合の解決方式を変更: 単タップのアプリ起動をダブルタップ判定窓（300ms）ぶん
 *   遅延させ、窓内に2回目のタップが来たら起動予約をキャンセルしてパネルを開く。
 *   v2.4 の「起動直後1200msはパネル抑制」は不要になり廃止した。
 *
 * v2.4.2:
 * - ステータス文字チップ（v2.4 機能3）を廃止。作業中の表現は「脈打つドット」のみにする
 *   （本人の決定 2026-11-14 19:59: 文字なし、作業中アニメ＋ドットで表す）。作業中モーション
 *   （WORKING の速い呼吸）は引き続きこの状態と連動する。
 * - 作業中状態は存在ベースで維持する（本人の希望 2026-11-14 20:00）: 判定の入口は
 *   通知イベントに加え、SpeechListener がアクティブ通知に処理中系が残っているかを
 *   確認する経路を用意した。解除条件は従来どおり「通常通知の到着」「対象通知の消滅
 *   （自己消去分は除く。ただし処理中系通知がまだ残っていれば解除しない）」
 *   「最後の状態更新から120秒」の3経路。
 * - 吹き出しの誤仕分け修正（最重要）: 状態判定を厳格化し、ステータス扱いは
 *   「短い文面（30字以内）かつ文面全体が既知の状態フレーズの文型に一致する場合」だけに
 *   限定した。長い本文はキーワードを含んでいても必ず吹き出しに出す（v2.4.1 実機で
 *   本文中の「作業中っぽさ」が誤判定された事象への対策）。
 *
 * v2.4.3:
 * - 作業中ドットの見た目だけを変更（本人の指摘 2026-11-14 20:16「色がダサい」→
 *   本人の指定 20:18）。緑の円から「ハート型」にし、色はピンク（ヘアピン寄り）と
 *   ラベンダー（毛色寄り）の2色を脈打ちに合わせてクロスフェードさせる。周囲には
 *   同色の淡いハロー（放射グラデーション）を敷き、ベタ貼り感を消した。脈打ちは
 *   約1秒周期の2拍子（ドキドキ）リズムに寄せた。作業中状態の判定・維持・解除や
 *   ウィンドウの配置など、描画以外の挙動は v2.4.2 から一切変更していない。
 *
 * v2.4.4:
 * - ハートの2色を淡いパステルに変更した（ピンク #FFB7CE ⇔ 薄い藤色 #D2C9F0。色定数のみ）。
 *
 * v2.4.5:
 * - ハートが実機の中間トーン壁紙で暗く沈んで見えた問題への対応（本人の指摘「より
 *   黒くなってる」）。縁取りの導出を「現在色の暗色化」から「白方向への混合」に変え、
 *   ハローも白寄りの明るい色から導くようにした。あわせてハート本体を約16.5dp から
 *   約20dp に拡大し、塗り色自体も一段明るくした。変更は WorkingHeartView の描画と
 *   関連定数だけで、描画以外の挙動は v2.4.4 から一切変更していない。
 *
 * v2.5:
 * - 本体の表示を静止画からアニメーション素材（透過WebP: 待機 mascot_idle /
 *   作業中 mascot_working）に差し替えた。API 28以上は ImageDecoder で
 *   AnimatedImageDrawable としてループ再生し、待機⇔作業中の切替は2枚の
 *   ImageView のクロスフェード（250ms）で行う。API 26〜27 では静止画
 *   （待機=フレーム0の PNG、作業中=WebP の先頭フレーム）にフォールバックし、
 *   従来のプログラム的モーション（呼吸・作業中の速い上下動）で補う。
 * - ウィンドウ構成を変更: 表示ウィンドウはタッチ透過（FLAG_NOT_TOUCHABLE）にし、
 *   ジェスチャは【判定専用ウィンドウ】（MascotTouchView、透明な View）に分離した。
 *   判定矩形は素材フレームの不透明ピクセル外接矩形（全フレーム和集合）を約13%
 *   内側へ寄せたもので、状態（待機/作業中）ごとに切り替える。表示の余白部分の
 *   タップは背後へ抜ける。
 * - アニメ素材が自走するため、API 28以上では待機呼吸・作業中ボブのプログラム
 *   アニメーションは止める（素材の動きと喧嘩させない）。押下 squash・ドラッグ傾斜・
 *   通知ホップの反応系は従来どおり（トランスフォームのみ）。
 * - ループ継ぎ目のフェードは未実装。理由: 素材は WebP 自体が無限ループであり、
 *   AnimatedImageDrawable にループ回数単位のコールバックが無い。タイマー同期は
 *   再生開始タイミングのずれでドリフトし、誤タイミングのフェードが逆に目立つため
 *   見送った（仕様書 v2.5 記録に明記）。
 * - 作業中ハート（v2.4.2 のドット → v2.4.3〜v2.4.5 のハート）は、本人の決定
 *   （2026-11-14 20:57「アニメーションで作業中ってわかるから」）により v2.5 で
 *   完全廃止した。WorkingHeartView・専用ウィンドウ・脈打ち・関連定数は全て削除。
 *   作業中状態の状態機械は、素材アニメーション切替の駆動のためだけに残している。
 *
 * v2.5.2:
 * - 素材を統一キャンバス版（780x779、待機198フレーム/作業中238フレーム、いずれも
 *   ピンポン再生）へ差し替えた。両素材でアスペクト・キャラ位置・倍率が同一のため、
 *   表示枠のアスペクトも 780:779 に統一し、FIT_CENTER 写像は両状態で恒等になった
 *   （v2.5.0 実機で報告された「作業中だけ小さく見える」問題への対応）。
 * - 幽霊化（全体が半透明）の第2次対策として、表示を単一レイヤー化した:
 *   2枚の ImageView のクロスフェードを廃止し、ImageView 1枚への Drawable
 *   即時差し替えに変更した。ImageView と全祖先の alpha は常に 1.0 で、
 *   状態切替は透明度に一切触れない（Codex 技術相談に基づく堅牢化）。
 *   v2.5.1 の pinMascotLayerStates はこの構成では不要となり廃止した。
 *   差し替え時には alpha 衛生として imageAlpha=255 / tint・colorFilter の
 *   クリア / Drawable alpha=255 を明示する。
 *
 * v2.5.3:
 * - 素材を色が正常な修正版へ差し替えた（v2.5.2 同梱の統一素材は素材加工側の
 *   アンプリマルチプライ除算ミスで RGB が全ゼロ＝真っ黒シルエットだった）。
 * - 状態切替に「重ねクロスフェード」を追加した（本人の希望）: 旧レイヤーは
 *   alpha 1.0 のまま下に残し、新レイヤーを上から 250ms でフェードインさせる。
 *   合成 alpha は全区間で 1.0 のため暗転・透けは原理的に起きない。単一レイヤー
 *   を暗転させる方式は本人の訂正で不採用。静止時は v2.5.2 の原則どおり
 *   表示側1枚だけが alpha=1 で、透明度が中間値に残る経路は作らない
 *   （中断安全性の詳細は applyMascotVisualState の doc と仕様書 §22）。
 *
 * v2.5.4:
 * - 幽霊化の切り分け専用版（通常動作は無変更）。診断アプリ OpacityProbe の
 *   実機確認でウィンドウ／素材／AnimatedImageDrawable 経路は無実と確定した
 *   ため、容疑を本体固有の3系統（(a) コンテナの出現／消滅フェード、
 *   (b) プログラムモーション、(c) 前面抑制の付け外しサイクル）に絞り、
 *   設定画面⑫に独立トグル3種（初期値 OFF）と「現在の透明度チェーン」
 *   読み出し表示を追加した（詳細は仕様書 §23）。
 *
 * v2.5.5:
 * - 幽霊化の切り分け第2弾（通常動作は無変更）。v2.5.4 の実機診断で、診断
 *   トグル全 ON＋透明度チェーン読み出しにより container / wrap / stack /
 *   表示レイヤーの alpha が全て 1.000、imageAlpha=255、Drawable alpha=255、
 *   表示ウィンドウ LayoutParams.alpha=1.000、アニメーター全停止であること
 *   を確認してもなお本体は半透明だった。View の alpha チェーンと (a)(b)(c)
 *   の3系統は無実と確定した。残る容疑は「窓の構造」: 本体は表示窓
 *   （FLAG_NOT_TOUCHABLE）＋判定窓＋吹き出し窓の複数窓構成で、OpacityProbe
 *   は単一のタッチ可能な窓だった。この差異だけが残っている。
 * - 設定⑫に診断トグルD「単一窓モード」（初期値 OFF）を追加した。ON の間は
 *   判定窓・吹き出し窓・パネル窓を画面に出さず、表示窓から
 *   FLAG_NOT_TOUCHABLE を外してドラッグだけ受け付け、表示内容も待機
 *   レイヤー1枚だけにする（＝OpacityProbe と同じ単一窓構成で再構築する）。
 *   OFF に戻すと従来の複数窓構成へ完全に復帰する。
 * - 透明度チェーン読み出しを拡張し、判定窓の LayoutParams（alpha / format /
 *   flags 主要ビット）と、表示窓の flags 主要ビット、各ビューの layerType と
 *   isHardwareAccelerated を列挙するようにした（詳細は仕様書 §24）。
 *
 * v2.6:
 * - 幽霊化の原因が確定した（本人の実機確認 2026-11-14 22:30）: v2.5.5 の診断
 *   トグルD「単一窓モード」を ON にしたところ、A〜C 全 OFF（フェード・
 *   モーション・抑制は有効なまま）でも本体が完全に不透明に表示された。
 *   原因は複数窓構成（表示窓 FLAG_NOT_TOUCHABLE＋判定専用窓＋吹き出し窓）に
 *   あると確定した（個別要因の分離は行わない）。恒常対策として、オーバーレイ
 *   窓を1つだけにする単一窓アーキテクチャへ移行した。
 * - 表示窓をタッチ可能にし（FLAG_NOT_TOUCHABLE を付けない）、その中に
 *   マスコット表示スタック（待機/作業中の2レイヤー、切替は重ねフェード
 *   250ms）・判定ビュー・吹き出しビューを同居させた。タッチ判定は表示窓側の
 *   判定ビューが従来どおり担い、当たり判定は「実体より約13%内側」の矩形を
 *   維持する。判定矩形の外側のタッチは単一窓の中で吸収され、背面へは抜けない
 *   （v2.5 までの「余白は背面へ抜ける」挙動からの仕様変更。透明余白がタッチを
 *   吸う範囲は表示枠の縁のみ）。
 * - 吹き出しは同窓のビューとし、表示時は窓を上方向（置けない場合は下方向）へ
 *   拡張して、論理座標（マスコットの画面上の左上）を固定したまま窓の実座標を
 *   補正する。本体の画面上の位置は吹き出しの表示・消去で一切動かない
 *   （v2.2 で別窓化した理由＝本体が一緒に動く問題を再発させない）。
 * - 定型文パネルは従来どおり別窓のまま（表示は一時的であり、定常表示の
 *   不透明さに影響しない）。
 * - 診断セクション（トグルA〜D・透明度チェーン読み出し）は役割を終えたため
 *   削除した。前面抑制・退避/呼び戻し・通知の自動消去・自動送信・作業中
 *   状態機械など、その他の既存機能は全て従来どおり。
 *
 * v2.6.1:
 * - 吹き出し表示時の本体移動（実機fb: 吹き出しが出ると本体が「ギューン！」と
 *   動く。最終的には元の場所に戻る）を修正した。原因は v2.6 の「窓を拡張し、
 *   論理座標を固定したまま窓の実座標を補正する」方式そのもの: 窓の位置・
 *   サイズ変更（updateViewLayout）は WindowManager 側で先に有効化される
 *   一方、アプリの描画バッファは旧ジオメトリのまま数フレーム提示されるため、
 *   その間だけ本体が拡張分ずれた位置に見え、新しいバッファが届くと元の
 *   場所へ戻る（「戻ってくる」動きになる）。
 * - 対策: 窓は生成時に「吹き出しの最大拡張分（左・上・下のリザーブ）を
 *   含んだ最大サイズ」で常時確保し、吹き出しの表示・消去では窓の位置・
 *   サイズを一切変更しない。吹き出しは窓内レイアウト（ビューの追加・除去と
 *   マージン設定）だけで出し入れし、本体スタックの窓内位置はリザーブで
 *   固定されるため、本体の画面上座標は遷移中も含めて1pxも動かない。
 *   リザーブはマスコットのサイズだけに依存し、位置（ドラッグ）では変わらない。
 * - 代償: 吹き出しが出ていない間も、窓の矩形（リザーブ部分を含む）はタッチを
 *   吸収する（単一窓では背面へ抜けない。v2.6 の余白仕様の延長）。
 * - その他は v2.6 から一切変更なし。
 *
 * v2.6.2:
 * - v2.6.1 の代償（リザーブ帯のタッチ吸収）が実機で「当たり判定がクッソでかい」
 *   と報告されたため、窓構成を見直した。本体窓は表示枠のみのサイズに戻し
 *   （リザーブ帯を廃止。当たり判定は従来どおり実体より約13%内側の矩形で
 *   ゲートし、タッチを吸う範囲は表示枠の中だけになる）、吹き出しは独立した
 *   別窓に戻した。
 * - 吹き出し窓は本体窓と重ならない位置（本体の上、置けない場合のみ下）に
 *   限定し、本体窓のジオメトリは吹き出しの表示・消去で一切変更しないため、
 *   本体は吹き出しの出入りで動かない（v2.6.1 の到達点は維持する）。
 * - 幽霊化の再発リスク: 原因は「複数窓構成」とまでしか分離できていないが、
 *   v2.6.1 で本体窓がタッチ可能になって以降、別窓の定型文パネルが出ても
 *   本体は不透明を維持していること、今回の吹き出し窓は本体窓と重ならない
 *   ことから、リスクは相対的に低いと判断した。実機での再発確認が最重要
 *   チェックになる（仕様書 §27）。
 * - その他は v2.6.1 から一切変更なし。
 *
 * v2.6.3:
 * - 吹き出しが本体から大きく離れた位置（画面下部）に単独で出る不具合の修正
 *   （2026-11-15 実機報告）。通常経路の配置計算（右端揃え・上優先・隙間6dp）
 *   自体は v2.6.2 で正しかったが、配置の基準である論理座標が画面回転等の
 *   表示変化で本体窓の実位置とずれても再検証される経路が無く、かつ吹き出し
 *   位置が現在の画面内へクランプされていなかったため、ずれた基準のまま
 *   離れた場所へ出ていた（診断の詳細は仕様書 §28）。
 * - 対策: (1) 吹き出し表示のたびに、本体窓の実際の画面上座標
 *   （getLocationOnScreen）で論理座標を再検証・修復する
 *   （reconcileLogicalPositionWithWindow）。構成変更時にも同じ修復を行う。
 *   (2) positionBubbleWindow の最終座標を現在の画面内へ必ずクランプする。
 * - その他は v2.6.2 から一切変更なし。
 *
 * v3.0:
 * - 採用アニメーション全27本を組み込んだ（待機9・作業中4・通常メッセージ3・
 *   通知種別11。全て統一キャンバス 780x779 の透過WebP、 drawable リソース
 *   anim_* として同梱）。表示状態は5つに拡張した: ブラウザ操作中 ＞ タグ付き
 *   通知種別 ＞ 作業中 ＞ 通常メッセージ ＞ 待機（優先順位は resolveAnimPool）。
 * - ローテーション（Codex 設計レビューの結論を反映）: 素材は無限ループにせず
 *   repeatCount=0 で1周だけ再生し、Animatable2 の onAnimationEnd で最新状態を
 *   再解決して、同じプール内なら次を単純ランダム（重複・連続可）で選ぶ。
 *   タイマー方式は使わない。状態が上がったら即時切替し、下位へ戻るときは
 *   素材を先頭フレームから再生する（切替のたびに新規デコードするため）。
 * - メモリ: Drawable は「表示中＋先読みした次候補＋フェード中の旧」の最大3個
 *   だけを保持し、他は都度バックグラウンドでデコードする。状態変更のたびに
 *   世代番号（animGen）を進め、古い世代のデコード結果・コールバックは破棄する。
 * - タグ検知: メッセージ文頭のタグを厳密マッチ（タグ直後が文字列終端・半角/
 *   全角スペース・改行のいずれかの場合のみ）で検知し、吹き出し表示文から
 *   タグ＋区切り1つを除去する。対応表は companion の TAG_TABLE を参照。
 *   種別アニメは、そのメッセージの吹き出しが表示されている間だけ出す。
 * - ブラウザ操作中: ブラウザ通知カード（タイトル/本文に「ブラウザ」を含む
 *   状態カード）はメッセージとして処理せず、ブラウザアニメへ切り替え、
 *   カードのアクション文をキャラの下の小窓（タッチ透過）に表示する。
 *   通常の「処理中」ステータスは従来どおりテキストなし。
 * - 2レイヤーの重ねクロスフェード（250ms、合成alpha 1.0維持）は v2.5.3 の
 *   方式をそのまま一般化した（レイヤーと状態の対応を固定せず、任意の素材を
 *   どちらのレイヤーにも載せられるようにした）。単一窓アーキテクチャ・
 *   吹き出し別窓・当たり判定などの既存構成は全て維持している。
 *
 * v3.1:
 * - 実機で全状態のアニメが1周で止まり、次へ進まない／ループしない不具合の
 *   修正。原因はローテーション進行が Animatable2 の onAnimationEnd 100%
 *   依存で、実機ではコールバックが発火しないことがあった点にある。
 * - 対策: 表示開始のたびに Handler ベースの見張りタイマー（素材の実尺
 *   ＋1500ms、世代トークン＋表示中 drawable の同一性でガード）を張り、
 *   発火したら onAnimFinished を呼んで進行させる。コールバックが正常に
 *   届く場合は進行のたびにタイマーが張り直されるため二重進行はしない。
 * - あわせて repeatCount=0 の設定とコールバック登録を、デコードスレッド
 *   からメインスレッド側（requestDecode の handler.post 内）へ移した。
 * - その他（プール構成・状態優先順位・クロスフェード・吹き出し等）は
 *   v3.0 から一切変更なし。素材ファイルも v3.0 と同一（素材側の作業
 *   ＝シームレスループ統一・尻尾の白残り除去は v3.2 へ分離。仕様書 §30）。
 *
 * v3.3:
 * - 状態遷移の保留方式化（本人の希望）: 表示プールが変わっても即時には
 *   切り替えず、目標プールを保留として記録だけし、表示中素材の再生終了
 *   時点（onAnimFinished）で切り替える。保留中に状態がさらに変われば
 *   最新の行き先で上書きし、現在のプールへ戻れば保留をクリアする。
 *   吹き出し自体の表示・テキスト更新は従来どおり即時。
 * - ドラッグ3フェーズの骨組み（本人の希望。保留方式の唯一の例外として
 *   即時切替）: 「掴む（仮素材=通常メッセージの気づき素材を1回）→
 *   移動中（仮素材ループ＋速度連動の傾き・バネ揺れをキャラ表示スタック
 *   へ適用）→終わり（傾きをバネで0へ戻し、ドラッグ前の状態へ即時復帰）」。
 *   専用素材は後日、定数（DRAG_GRAB_RES 等）の差し替えで投入する。
 * - 素材ファイルは v3.2 と同一。詳細は仕様書 §32。
 *
 * v3.5:
 * - 素材を一括更新した: 顔・耳まわりの白残り除去済み正規素材27本の反映、
 *   透過化バッチ第2弾13本の追加（作業中プールは9本体制へ拡張、訪問は
 *   r4/r5 の2本ローテーション、ブラウザはプール化して5本）、タイピング
 *   引き直しと tailsway リメイクを各枠の後継へ差し替え、あくびは r4 へ
 *   差し替え、ドラッグ専用素材（grab/move/release）を DRAG_*_RES へ投入
 *   （release はドラッグ終了時に1回再生してから復帰する経路を新設）。
 * - ブラウザステータス文の小窓は最大幅を狭め（280dp→176dp）、最大3行で
 *   短く折り返す。
 * - ブラウザ検知を厳格化した: 通常メッセージの本文に「ブラウザ」と
 *   入っているだけでは発動しない（タイトルに含む場合と、本文が短い
 *   状態文の形をしている場合だけをカードとみなす）。
 * - ドラッグ修正（調査 drag_issue_investigation.md の修正案1〜3）:
 *   判定矩形を不透明外接矩形まで拡大、長押しの退避実行を ACTION_UP まで
 *   遅延、定型文パネルの backdrop は ACTION_DOWN で閉じる。
 * - サイズ変更に「ダブルタップ後にそのまま上下スライド」を追加した。
 * - 定型文パネルに自由入力欄を追加した（送信経路は候補選択と同一）。
 * - 表示コーナー（ホームコーナー）の設定を追加した（既定は右下。
 *   初回配置と「位置を戻す」の行き先になる）。
 * - 暫定デバッグログ MascotTagDebug を削除した。
 * - #スポット のタグ除去が実機で効かなかった件は、到達テキストの実物が
 *   回収できず原因を特定できなかったため未変更（解析ロジック自体は
 *   単体テストで全照合形の合格を確認済み。仕様書 §34 参照）。
 *
 * v3.5.1:
 * - ダブルタップ後スライドのリサイズが実機で発動せず通常ドラッグに
 *   なっていた不具合の修正: 候補確定前にドラッグ開始判定（マンハッタン
 *   距離）が先行して立っていたため、候補が生きている間は方向（縦/横）が
 *   確定するまでドラッグ開始を抑止するようにした。リサイズ中は移動しない。
 * - ドラッグ中の表現を変更（本人の新仕様）: 専用素材（grab/move）へは
 *   切り替えず、再生中のアニメーションをそのまま続け、掴まれている間だけ
 *   小さな「ゆらゆら」の揺れ（バネ追随の回転±約2.2度＋微小な上下動）を
 *   付ける。手を離した瞬間だけ、保留方式の例外として即時に「終わり」素材
 *   （anim_drag_release。中盤に目を見開いた顔が入っている）へフェードで
 *   切り替えて1回再生し、元の状態プールへ戻る。
 * - 離したモーションの末尾で一瞬先頭フレームに戻って見えた不具合の修正:
 *   原因は、再生終了した旧素材をクロスフェード確定処理（pinSettledLayer）
 *   が「止まっている」と誤認して再開していたこと。再生終了した素材を
 *   finishedDrawable として記録し、確定処理では再開せず最終フレームを
 *   保持するようにした（ワンショット全般に効く）。
 * - 定型文パネルの自由入力を、オーバーレイ内 EditText から入力専用画面
 *   （FreeInputActivity）方式へ変更した（実機では入力欄が見えず
 *   キーボードも出なかったため）。パネル側は入力欄に見えるタップ可能な
 *   行だけを置き、送信経路は従来どおり（自動送信トグルに従う）。
 * - 設定画面（MainActivity）の見た目をモダン化した（項目・機能・文言の
 *   意味は不変）。詳細は仕様書 §35。
 *
 * v3.5.2 の変更（詳細は仕様書 §36）:
 * - 自動送信（AutoSendService）・定型文パネル・自由入力（FreeInputActivity）
 *   を機能ごと削除した。ユーザー補助が有効だと PayPay が利用制限される
 *   ことが実機で判明したため（2026-11-15 本人の決定）。CopyRelayActivity
 *   も送信経路の消滅に伴い削除した。
 * - ダブルタップの割当を「サイズの最小化/元のサイズへ復帰」トグルへ変更
 *   した（最小化は非表示ではなく、サイズ設定の下限まで縮小する。非表示
 *   は ACTION_HIDE の別機能のまま）。ダブルタップ後スライドのリサイズは
 *   仕様から削除した。
 *
 * v3.5.4 の変更（詳細は仕様書 §38）:
 * - #スポット に専用アニメ（anim_cat_spot。正規素材
 *   mascot_spot_transparent.webp、238フレーム ping-pong・83ms）を
 *   割り当てた。v3.0〜v3.5.3 は専用なし（通常メッセージプールへの
 *   フォールバック）だった。これで TAG_TABLE の全タグが専用アニメを
 *   持つ。他の種別のマッピング・状態優先度・タグ除去の動作は無変更。
 *   あわせて animDurationMs の 19,754ms 区分に anim_cat_spot を追加
 *   した（他素材と同じ実測値。未登録時の既定 19,800ms との差は46ms）。
 */
class MascotService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: FrameLayout? = null
    private var artworkContainer: FrameLayout? = null
    private var animWrap: FrameLayout? = null
    private val artworkEnvelope = RectF()
    private val transformedArtwork = RectF()
    private var overlayParams: WindowManager.LayoutParams? = null
    // subtask 1458: 直近に本体窓のルートビューへ設定したシステムジェスチャー
    // 除外矩形。内容が変わらない呼び出しでは setSystemGestureExclusionRects
    // を呼ばないための記録（layoutGestureView の同一矩形スキップと同じ考え方）。
    // 窓の除去（removeOverlayView）で null へ戻す。
    private var lastGestureExclusionRects: List<Rect>? = null
    // subtask 1740 (1604 指摘4): API 30+ のシステムジェスチャー帯
    // （画面座標の [left, top, right, bottom]）の直近の取得結果と、その
    // 取得時点の画面サイズ。ドラッグ中は applyWindowGeometry 経由で
    // 除外の再計算が毎フレーム走るため、maximumWindowMetrics の取得
    // （同期 IPC）を毎回は行わず、画面サイズが同じ間はこの記録を
    // 再利用する。readPlacementInsets の定期取得で取得済みの
    // インセットからも更新される。
    private var cachedGestureBands: IntArray? = null
    private var cachedGestureBandsScreen: Point? = null
    // subtask 1768（v3.9.37 統合、Codex先生の設計判断 (c)、2026-11-28）:
    // ジェスチャー除外の更新予約。検知側（readPlacementInsets の帯変化・
    // API 29 のインセット配信）と幾何側（applyWindowGeometry・
    // layoutGestureView）は setter を直接呼ばず、ここへ予約だけを入れる。
    // 消費はメインスレッドへ post した1回にまとめ、最新のインセットと
    // 最後に適用できた窓位置・寸法で updateSystemGestureExclusion を
    // 一度だけ呼ぶ。配置再評価の保留（imeReevalPending）とは独立に
    // 管理する（refreshImeDrivenLayout はドラッグ・スライド・ピンチ中
    // に消費を保留するため、連動させると「IME上端も本体位置も変わら
    // ない帯だけの変化」を取りこぼす）。
    private var gestureExclusionUpdatePending = false
    private var gestureExclusionApplyQueued = false
    /** API 29 でリスナーから配信された最新のインセット（窓内座標）。 */
    private var pendingDeliveredGestureInsets: WindowInsets? = null
    private val gestureExclusionApplyRunnable = Runnable {
        gestureExclusionApplyQueued = false
        if (!gestureExclusionUpdatePending) return@Runnable
        gestureExclusionUpdatePending = false
        val delivered = pendingDeliveredGestureInsets
        pendingDeliveredGestureInsets = null
        updateSystemGestureExclusion(delivered)
    }

    /** ジェスチャー除外の更新を予約する（実際の反映は post 先で一度だけ）。 */
    private fun requestGestureExclusionUpdate(deliveredInsets: WindowInsets? = null) {
        if (deliveredInsets != null) pendingDeliveredGestureInsets = deliveredInsets
        gestureExclusionUpdatePending = true
        if (!gestureExclusionApplyQueued) {
            gestureExclusionApplyQueued = true
            handler.post(gestureExclusionApplyRunnable)
        }
    }

    // subtask 1771 (Codex完成品レビュー指摘1): API 29 で窓の移動後に
    // 新しいインセット配信を予約するためのデバウンス。
    // applyWindowGeometry はドラッグ・スライドの毎フレーム呼ばれるため、
    // 位置・寸法の変化のたびに即座に requestApplyInsets を呼ぶと再配信が
    // 連発する。変化があるたびに張り直し、動きが止まってから一度だけ
    // 呼ぶ。配信は既存の OnApplyWindowInsetsListener 経由で予約の消費へ
    // 渡る。付け直し時は removeOverlayView で破棄する。
    private var gestureInsetsRedispatchAfterMoveQueued = false
    private val gestureInsetsRedispatchAfterMoveRunnable = Runnable {
        gestureInsetsRedispatchAfterMoveQueued = false
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.Q) return@Runnable
        val view = rootView ?: return@Runnable
        if (!isOverlayShown) return@Runnable
        view.requestApplyInsets()
    }

    /**
     * subtask 1771 (Codex完成品レビュー指摘1): API 29 で窓の実測位置・
     * 寸法が変わった後に、インセットの再配信を予約する。Android 10 の
     * 既定経路では窓の移動だけでは再配信されず、rootWindowInsets は
     * 移動前の窓座標で計算された古い帯のまま残る（左端→右端の移動では
     * 古い右帯が 0 のため、右端の除外が次の再配信ポーリングまで設定
     * されない）。動きが止まってから一度だけ requestApplyInsets を
     * 呼び、新しい配信を既存のリスナー経路へ渡す。API 30+ は
     * maximumWindowMetrics の画面座標の帯を使うため対象外。
     */
    private fun requestGestureInsetsRedispatchAfterMove() {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.Q) return
        if (gestureInsetsRedispatchAfterMoveQueued) {
            handler.removeCallbacks(gestureInsetsRedispatchAfterMoveRunnable)
        } else {
            gestureInsetsRedispatchAfterMoveQueued = true
        }
        handler.postDelayed(
            gestureInsetsRedispatchAfterMoveRunnable,
            GESTURE_INSETS_REDISPATCH_SETTLE_MS
        )
    }

    // --- v2.5: アニメーション表示（表示ウィンドウ側。タッチは受けない） ---
    /** squash（潰れ・掴み拡大）の適用先。2レイヤーを持つ枠。 */
    private var mascotStack: FrameLayout? = null

    // --- v3.0: アニメーションエンジン（プール＋ローテーション） ---
    /** 2レイヤー（重ねクロスフェード用）。v3.0 ではレイヤーと状態の対応は固定せず、
     *  どちらのレイヤーにも任意の素材を載せられる。layerViews[currentLayerIdx] が
     *  現在の表示レイヤー。 */
    private var layerViews: Array<ImageView?> = arrayOf(null, null)
    private val layerAssetIds = IntArray(2)
    private var artworkMirrored = false
    // Set before release playback and held across all segments of the destination slide.
    private var releaseFacingCorner: Int? = null
    private var artworkOffsetX = 0f
    private var artworkOffsetY = 0f
    /** 現在の表示レイヤーのインデックス（0/1）。切替のコミット時点で反転する。 */
    private var currentLayerIdx: Int = 0
    private val motionPack by lazy { MotionPackDownloader.get(this).pack }
    private val motionNames = java.util.concurrent.ConcurrentHashMap<Int, String>()

    private fun motionName(resId: Int): String =
        motionNames.computeIfAbsent(resId) { resources.getResourceEntryName(it) }

    private fun motionAvailable(resId: Int): Boolean {
        val name = motionName(resId)
        return !motionPack.isPackName(name) || motionPack.isAvailable(name)
    }

    private fun playableMotions(pool: List<Int>): List<Int> =
        availableMotions(pool, R.drawable.anim_idle_main, ::motionAvailable)

    // Keep an already selected idle fallback valid if a download finishes during decode.
    private fun matchesMotionPool(resId: Int, key: String, pool: List<Int>): Boolean =
        resId in pool || (resId == R.drawable.anim_idle_main && key == animPoolKey)

    /** 現在表示中の素材（drawable リソースID。0=未表示）。 */
    private var currentAssetRes: Int = 0
    /** v3.5.7: 重ねクロスフェードの最中に下へ敷かれている旧素材
     *  （drawable リソースID。フェード中でない間は 0）。小窓のアンカー
     *  （mascotVisualBoundsOnScreen）は、フェード中は新旧素材の描画矩形の
     *  和集合を使うため、crossfadeToDrawable が開始時に旧 currentAssetRes を
     *  ここへ移し、completeStateFade / pinCurrentAnimLayer が畳むときに
     *  0 へ戻す。 */
    private var fadingOutAssetRes: Int = 0
    /** 現在のプールのキー（"IDLE"/"WORKING"/"MESSAGE"/"BROWSER"/"CAT:<resId>"）。 */
    private var animPoolKey: String = ""
    /** 現在のプールの素材リスト（drawable リソースID）。 */
    private var animPool: List<Int> = emptyList()
    /** 小窓の配置に使う直近の通常プール。リリース再生の抽選では更新しない。 */
    private var auxAnimPool: List<Int> = emptyList()
    /** v3.3: 保留中の目標プール（保留方式）。状態フラグから解決した行き先が
     *  現在のプールと違う場合、refreshAnimState は即時に切り替えずここへ
     *  記録するだけにし、実際の切替は表示中素材の再生終了時点
     *  （onAnimFinished）で行う。保留中に状態がさらに変われば最新のもので
     *  上書きされ（中間状態はスキップされ得る）、状態が現在のプールへ
     *  戻ればクリアされる。null は保留なし。保持・消費は全てメイン
     *  スレッド側の状態管理（refreshAnimState / onAnimFinished /
     *  switchAnimPool）に閉じており、世代トークン等とは競合しない。 */
    private var pendingPoolKey: String? = null
    private var pendingPool: List<Int> = emptyList()
    /** 先読み済みの次候補 Drawable とその素材。保持する Drawable は
     *  「表示中＋次候補＋フェード中の旧」の最大3個まで（Codex レビュー結論）。 */
    private var pendingAssetRes: Int = 0
    private var pendingDrawable: android.graphics.drawable.Drawable? = null
    /** 状態変更の世代番号。デコード完了・コールバックはこの世代が一致する場合だけ
     *  採用し、古い世代の非同期結果は破棄する。 */
    private var animGen: Int = 0
    /** 素材デコード専用の単一スレッド。表示反映はメインスレッドへ集約する。 */
    private var decodeExecutor: java.util.concurrent.ExecutorService? = null
    /** v3.1: 再生見張りタイマーの世代トークン（単調増加）。タイマーを張り直す
     *  たびに進め、古いタイマーの発火を無効化する。 */
    private var animWatchdogToken: Int = 0
    /** v3.1: 現在張られている見張りタイマー（発火前に進行があれば張り直す）。 */
    private var animWatchdog: Runnable? = null
    /** v3.9.20 (subtask 945): 現在張られている見張りタイマーの対象素材。
     *  復帰時に「その再生に張られた見張り」だけを無効化するために
     *  同一性を保持する（Codex先生 再レビュー P2-2）。armAnimWatchdog で
     *  張るたびに更新し、disarmAnimWatchdog で解除する。 */
    private var animWatchdogTarget: android.graphics.drawable.Drawable? = null
    /** v3.5.1: 1周再生を終えた表示中 Drawable（同一性判定用）。ワンショット
     *  素材は再生終了後に最終フレームを保持するのが正しい姿で、pinSettledLayer
     *  が「止まっているから再開する」と誤認して start() すると先頭フレームへ
     *  戻ってしまう（v3.5 実機で離しモーション末尾に一瞬ループして見えた
     *  不具合の原因）。onAnimFinished で記録し、明示的な再生し直しの経路
     *  （同一素材の再選択・プール内リプレイ）でのみ解除する。 */
    private var finishedDrawable: android.graphics.drawable.Drawable? = null
    /** v3.9.29 レビュー修正 (subtask 1314): 打ち切ったリリース素材の集合
     *  （同一性判定用）。先行リリースを打ち切って stop() した素材は、
     *  自然終了したもの（finishedDrawable）とは別にここへ記録する。
     *  打ち切りで止めた素材は現行レイヤーに残ったままになるため、
     *  記録がないと pinSettledLayer が「止まっているから再開する」と
     *  誤認して先頭から再始動し、新リリースのフェードの下で巻き戻って
     *  見える（Codex先生レビュー P2）。同じく、失敗復帰で RELEASE を
     *  抜けた後に遅れて届く終了通知も、ここに残っている素材は
     *  onAnimFinished の手前で棄却する。レイヤーから外れた素材は
     *  pinSettledLayer で記録から外す（参照を溜めない）。明示的な
     *  再生し直し（ケース3・showAsset の同素材再開）では、その素材を
     *  記録から外す。 */
    private val abortedReleaseDrawables =
        mutableSetOf<android.graphics.drawable.Drawable>()

    /** v3.5.2: 離し素材（anim_drag_release）の先行デコード済み Drawable。
     *  v3.5.1 までは手を離した瞬間に switchAnimPool → showAsset が背景
     *  デコードを始めるため、デコード完了まで旧アニメーションが流れ続け、
     *  「離してから反応までラグがある」一因になっていた。ドラッグ開始時に
     *  先読みしておき、離した瞬間はデコード済みのものを即クロスフェード
     *  する。消費したら null に戻し、次のドラッグ開始で再び先読みする。 */
    private var releaseDrawableCache: android.graphics.drawable.Drawable? = null
    /** v3.9.34 (subtask 1461): releaseDrawableCache が保持する素材の
     *  リソースID。リリースプールが複数本になったため、キャッシュは
     *  保持している素材と同じ resId の要求にだけ使う（別素材への流用を
     *  防ぐ）。0 は「キャッシュなし」。 */
    private var releaseDrawableCacheRes: Int = 0
    /** v3.9.34 (subtask 1461): 現在の離し再生で選んだ素材のリソースID。
     *  再生のたびに DRAG_RELEASE_POOL から1本をランダムに選び、今回の
     *  再生の間はこれで固定する（先読み・ケース1/2/3・見張りの尺・
     *  描画矩形の参照先をすべてこの値に統一する）。 */
    private var releasePlayRes: Int = DRAG_RELEASE_RES
    /** v3.9.34 (subtask 1461): 先行デコード中（releaseDecodeInFlight）の
     *  素材のリソースID。prefetchReleaseDrawable が選んだ時点で記録し、
     *  到着側の待ち（releasePrefetchWaiters）が再生に使う素材をここから
     *  決める。次の先読みで上書きされる。 */
    private var releasePrefetchRes: Int = 0
    /** v3.9.34 レビュー第2回修正（指摘3）: ケース3で消費した先読みの
     *  選択（リソースID）。先読みが表示中と同じ素材を選び、ケース3が
     *  その抽選を使って表示中インスタンスを再始動した場合、その抽選は
     *  再生に使われている。先読みのデコード結果をそのままキャッシュへ
     *  残すと、次のドラッグ開始がキャッシュありで抽選を省略し、同じ
     *  素材が続けて選ばれてしまう。消費した選択をここへ記録し、
     *  prefetchReleaseDrawable の完了時に一致する結果はキャッシュへ
     *  入れない。0 は「消費なし」。
     *  v3.9.34 レビュー第3回修正（第2回指摘3の残存）: デコード完了前に
     *  再び離した場合の再利用も、playReleaseFromStart がこの記録と
     *  照合して防ぐ（ケース3・ケース2の両方で対象から外す）。 */
    private var releaseCase3ConsumedRes: Int = 0
    /** v3.5.2: 離し素材の先行デコード中か（多重起動防止）。 */
    private var releaseDecodeInFlight = false
    /** v3.5.5: 離しモーション再生の世代番号（playReleaseFromStart のたびに進める）。
     *  非同期デコードの完了が、後から始まった再生に割り込むのを防ぐ。 */
    private var releasePlayId = 0
    /** v3.5.5: 離しモーションの終了処理を一度だけ行うための記録（対象インスタンス）。
     *  終了コールバックと見張りタイマーの二重発火から RELEASE 復帰が
     *  二度走るのを防ぐ。再生のたびに playReleaseFromStart が解除する。 */
    private var releaseEndHandledFor: android.graphics.drawable.Drawable? = null
    /** v3.9.20 (subtask 945): 直近に復帰済み（終了受理または再生不能で
     *  復帰）の離し素材。復帰後も次の素材のデコードが終わるまで現行
     *  レイヤーに残るため、その間に遅れて届く終了通知や旧見張りの発火を
     *  「現在の表示素材の終了」と誤認しないよう、onAnimFinished の
     *  通常ローテーションの手前で棄却するために保持する（Codex先生
     *  再レビュー P2-2）。completeReleaseToStatePool で記録し、新しい
     *  離し再生の開始（playReleaseFromStart）で解除する。 */
    private var completedReleaseDrawable: android.graphics.drawable.Drawable? = null
    /** v3.9.20 (subtask 939): 現在の離し再生の世代番号（playReleaseFromStart が
     *  releasePlayId を進めた時点の値）。終了通知の受理条件の片方として、
     *  反映時の世代（releasePlayDrawableGen）と、コールバックが捕捉した
     *  世代の両方と照合する。 */
    private var releasePlayGeneration = 0
    /** v3.9.20 (subtask 939): 現在の離し再生の素材インスタンス（現行レイヤーへ
     *  反映済みのもの）。playReleaseFromStart の開始時点では旧素材が表示
     *  されたままで、その終了通知を新しいリリースの終了と取り違えない
     *  よう、終了の受理はこのインスタンスだけに限る。反映前（ケース2の
     *  デコード待ちの間）は null で、その間の終了通知は全て破棄される。 */
    private var releasePlayDrawable: android.graphics.drawable.Drawable? = null
    /** v3.9.20 (subtask 939): releasePlayDrawable を反映した時点の世代番号。
     *  受理には releasePlayGeneration との一致を要求する。 */
    private var releasePlayDrawableGen = 0
    /** v3.9.20 (subtask 939): 現在の離し再生を開始した単調時計時刻
     *  （uptimeMillis）。ケース3（同一インスタンスの stop()→start()）で、
     *  停止した前回再生の終了通知が非同期に混ざるのを、開始直後の窓では
     *  受理しないために使う（本物の終了は素材の実尺が経つまで来ない）。 */
    private var releasePlayStartedAtMs = 0L
    /** v3.9.20 (subtask 939): 現在の離し再生がケース3（表示中インスタンスの
     *  明示リスタート）かどうか。stop() 由来の古い終了通知のシールド対象を
     *  この経路だけに絞るための記録。 */
    private var releasePlaySameInstanceRestart = false
    /** v3.9.20 (subtask 939): 素材インスタンスごとに登録した終了コールバックの
     *  参照。再生開始時に現行世代で登録し直す際、旧コールバックを解除する
     *  ために保持する。 */
    private val animEndCallbacks =
        java.util.WeakHashMap<android.graphics.drawable.Drawable,
            Animatable2.AnimationCallback>()
    /** v3.9.20 (subtask 942): リリース終了通知の受理判定の結果。
     *  judgeReleaseEnd が返す。ACCEPT 以外は状態を変えずに破棄する。 */
    private enum class ReleaseEndVerdict { ACCEPT, DISCARD, DUPLICATE }
    /** 現在の表示素材が AnimatedImageDrawable として再生できているか。
     *  true の場合は素材が自走するのでプログラム呼吸は止める。false（API 26〜27 等）
     *  は静止画＋プログラムモーションのフォールバック。 */
    private var assetsAnimated: Boolean = false

    // --- v2.5.3 由来: 重ねクロスフェード管理（v3.0 でレイヤー番号ベースに一般化） ---
    /** 表示レイヤーとして確定しているレイヤーのインデックス。フェードの出発点。 */
    private var settledLayerIdx: Int = 0
    /** 進行中のフェードイン用アニメーター。中断時は真っ先にこれを cancel する。 */
    private var stateFadeAnimator: Animator? = null
    /** フェードの世代番号。古いフェードの完了・取消コールバックを無効化する。 */
    private var stateFadeGen = 0
    private var stateFadeInProgress = false
    /** フェードの目標レイヤー（フェード完了で settledLayerIdx になる）。 */
    private var stateFadeTargetLayer: Int = -1
    /** フェード時間＋100ms のフォールバック固定用。 */
    private var stateFadeFallback: Runnable? = null

    // --- v2.6: 判定ビュー（表示窓の中の子ビュー。当たり矩形の範囲だけを占める） ---
    private var touchView: MascotTouchView? = null

    // --- 単一窓の形状管理（v2.6 で導入、v2.6.2 で本体窓＝表示枠のみに変更） ---
    /**
     * マスコットの画面上の左上座標（px）。Prefs の保存位置と対応する論理座標で、
     * 通常表示枠の原点を表す。拡大中の窓原点と素材の描画補正は別に保持する。
     * v3.5.5: 初期化済みかどうかは座標の符号ではなく positionInitialized で
     * 管理する。旧実装は -1 を未初期化の印に流用していたため、ドラッグや
     * ピンチ焦点補正で座標が一時的に負になると「未初期化」と誤認され、
     * clamp・移動・保存がすべて黙って止まり、ジェスチャをまたいで
     * 二度と動かなくなる不具合があった（2026-11-15 実機報告の最有力原因。
     * gesture_review_20261115.md と Codex 読解の合意事項）。座標の代入は
     * 必ずクランプ済みの値だけに限る。
     */
    // v3.9.63 (sub 2206): 論理座標は元の隅に保持し、窓だけを画面外へずらす。
    private var edgePeekCorner = -1
    // v3.9.105 (sub 3487): 端隠れ中の上下ドラッグ判定（軸ラッチ）
    private var peekDragTotalDx = 0
    private var peekDragTotalDy = 0
    private var peekDragVertical: Boolean? = null
    // ドラッグ中はメモリ保持し、確定時にだけ保存する（-2 は未読込）
    private var peekYRatio = -2f
    private var dragStartedAtPeekCorner = -1
    private val isEdgePeeking: Boolean get() = edgePeekCorner >= 0
    private var lastCornerReleaseDiagnostic: String? = null
    private var lastPeekLayoutDiagnostic: String? = null
    private var lastBoundsDiagnostic: String = "bounds未取得"
    private val appliedPeekWindow = Rect()

    private var logicalX = -1
    private var logicalY = -1
    /** 実測枠は小窓を出せる状態かの判定と診断に使う。 */
    private var bodyWindowBounds: Rect? = null
    private val bodyScreenLocation = IntArray(2)
    private val bodyWindowLocation = IntArray(2)
    /** v3.5.5: 論理座標が有効な位置を保持しているか（showOverlay で Prefs から
     *  読み込めた場合と、moveOverlayTo で配置した場合に true になる）。 */
    private var positionInitialized = false
    /** マスコット表示枠の寸法（px）。layoutMascot がサイズ設定に合わせて更新する。 */
    private var baseWidthPx = 0
    private var baseHeightPx = 0
    /** 吹き出しの配置状態。NONE は非表示（吹き出し窓も出ていない）。 */
    private var bubblePlacement = BubblePlacement.NONE
    /** 表示中の吹き出しの実寸（px、measure 結果）。吹き出し窓の配置計算に使う。 */
    private var bubbleWidthPx = 0
    private var bubbleHeightPx = 0

    private enum class BubblePlacement { NONE, ABOVE, BELOW }

    /**
     * v3.2: 吹き出しの横方向の揃え方向。RIGHT は右端揃え（吹き出し右端＝
     * マスコット右端、従来方式）、LEFT は左端揃え（吹き出し左端＝マスコット
     * 左端、右へ伸ばす）。v3.5.7: layoutAuxiliaryWindows がレイアウトの
     * たびに描画矩形基準で決め直し、x 計算と出現アニメーションの
     * pivotX が従う。
     */
    private var bubbleHAlign = BubbleHAlign.RIGHT

    private enum class BubbleHAlign { RIGHT, LEFT }

    // --- 吹き出し（v2.2 で別ウィンドウ化 → v2.6 で単一窓へ同居 → v2.6.2 で別窓へ復帰） ---
    private var bubbleView: FrameLayout? = null
    private var bubbleText: TextView? = null
    /** v2.6.2: 吹き出し専用ウィンドウの LayoutParams（吹き出し表示中のみ存在する）。 */
    private var bubbleParams: WindowManager.LayoutParams? = null
    // v3.9.63 (sub 2206): A の操作帯は別窓。B の転送中だけ本文窓も一時透過にする。
    private var bubbleStrip: BubbleTouchLayout? = null
    private var bubbleExpandButton: TextView? = null
    private var bubbleSwipeActive = false
    private var bubbleForwardingTap: Any? = null
    private var bubbleForwardTimeout: Runnable? = null
    private var bubbleFallbackToastShown = false
    /** v2.6.2: 吹き出しビューが吹き出し窓として WindowManager に追加済みかどうか。 */
    private var bubbleAttached = false
    /** v3.5.7: 直近の layoutAuxiliaryWindows で、吹き出しの配置先が確保
     *  できず「保留」になったか。保留中は吹き出し窓を付けず、
     *  syncBubbleView は追加を見送る（自動消去タイマーは従来どおり
     *  進み、状態はタイマー側で片付く）。本体が動いて配置先が確保
     *  できるようになれば、次のレイアウトで自動的に付け直す。 */
    private var bubbleHeldByLayout = false
    /** subtask 1974: キーボード表示中に吹き出しを保留したか。IMEが
     *  開いている間の新規到着はキューに残したまま窓を出さず、表示中
     *  の吹き出しはタイマーを止めて閉じるまで待つ。閉じたら
     *  releaseBubbleHoldForIme で再表示する。配置保留
     *  （bubbleHeldByLayout）とは別で、こちらはIMEによる保留。 */
    private var bubbleHeldForIme = false
    /** v3.5.7: 吹き出しの fit-aware 測定で最後に確定した本文の行数。 */
    private var bubbleLines = 0

    // --- v3.0: 吹き出し連動のアニメーション状態 ---
    /** 吹き出しが表示中（アニメーション状態の対象）かどうか。吹き出しが消えたら
     *  false に戻り、下位の状態（作業中/待機）へ復帰する。 */
    private var bubbleAnimActive: Boolean = false
    /** 表示中の吹き出しのタグ種別アニメ素材（drawable リソースID）。
     *  null は「タグなし」＝通常メッセージプール。
     *  （v3.5.3 までは #スポットも「専用アニメなし」で null だった。
     *  v3.5.4 で専用アニメを割り当てたため、現在はタグなしの場合のみ。） */
    private var bubbleCategoryRes: Int? = null

    // --- v3.0: ブラウザ操作中状態 ---
    /** ブラウザ通知カードが生きている間 true。最優先の表示状態。 */
    private var browserActive: Boolean = false
    /** ブラウザカードのアクション文（キャラの下に表示する）。 */
    private var browserActionText: String = ""
    /** アクション文の小窓（吹き出しと同様の別窓・タッチ透過・本体と重ならない）。 */
    private var browserTextView: TextView? = null
    private var browserTextParams: WindowManager.LayoutParams? = null
    private var browserTextAttached: Boolean = false
    /** v3.9.15: ステータス小窓の消滅フェード中か（subtask 842）。
     * フェード中に新しい状態表示が来たら、syncBrowserTextWindow 側で
     * フェードを止めて不透明に戻す。世代は browserTextFadeGen で照合する。 */
    private var browserTextFadingOut: Boolean = false
    private var browserTextFadeGen: Int = 0
    private var browserTextWidthPx: Int = 0
    private var browserTextHeightPx: Int = 0
    /** v3.5.7: 直近の layoutAuxiliaryWindows で、ブラウザ文小窓の配置先が
     *  確保できず「保留」になったか（吹き出し側の bubbleHeldByLayout と対）。 */
    private var browserHeldByLayout = false

    // --- v2.4: 対象アプリの「作業中」状態の保持（機能2の自動消去後も消えないよう
    // アプリ側で持つ）。v2.4.2 で文面の保持はやめ、状態の有無だけを持つ形にした。
    // v2.5: この状態はアニメーション素材の切替（待機⇔作業中）を駆動するためだけに
    // 使う（作業中ハートは v2.5 で廃止。本人の決定 2026-11-14）。 ---
    private var workingActive: Boolean = false

    // --- v3.3: ドラッグ3フェーズ（掴む→移動中→終わり） ---
    // v3.5.1: 本人の新仕様でドラッグ表現を変更した。ドラッグ中は専用素材へ
    // 切り替えず、その時点で再生中のアニメーションをそのまま再生し続け、
    // 掴まれている間だけ小さな「ゆらゆら」の揺れを付ける。手を離した瞬間
    // だけ、例外として即時に「終わり」素材（目を見開いた顔が入っている
    // anim_drag_release）へフェードで切り替えて1回再生し、元の状態へ戻る。
    /** ドラッグのフェーズ。NONE はドラッグしていない状態。DRAGGING は
     *  指で掴んで移動中（アニメーションは通常プールのまま、揺れだけ付与）。
     *  RELEASE は離した直後のワンショット再生中。 */
    private enum class DragPhase { NONE, DRAGGING, RELEASE }

    /** v3.5.5: 判定ビュー（MascotTouchView）のジェスチャ排他状態。
     *  enum は inner class の内側に宣言できないためサービス側に置く。
     *  各状態の意味は MascotTouchView の state フィールドの説明を参照。 */
    private enum class GestureState {
        IDLE, TOUCHING, DRAGGING, RESIZE_ARMED, RESIZING, PINCHING, SETTLING
    }

    private var dragPhase = DragPhase.NONE
    /** v3.5.1: ゆらゆら揺れの位相（ラジアン）。掴まれている間だけ進む。 */
    private var dragSwayPhaseRad = 0f
    /** v3.5.1: ゆらゆらの上下ボブ量（px、平滑化済み）。 */
    private var dragSwayBobPx = 0f
    /** バネ演出の現在角（度）と角速度（度/秒）。適用先はキャラ表示
     *  スタック（mascotStack。2つのレイヤー ImageView のみを内包し、
     *  吹き出し窓・本体窓・判定ビューには一切付けない）。 */
    private var dragTiltDeg = 0f
    private var dragTiltVelDegSec = 0f
    /** バネ更新ループ（DRAG_TILT_TICK_MS 周期）が回っているか。 */
    private var dragTiltLoopActive = false
    /** バネ更新ループの前回実行時刻（uptimeMillis）。積分の dt 算出用。 */
    private var dragTiltLastTickMs = 0L
    private val dragTiltRunnable = object : Runnable {
        override fun run() = tickDragTilt()
    }

    // --- v3.5.9: 隅フリック ---
    /** 直近のドラッグ終了（ACTION_UP）時のリリース速度（px/s、画面座標で
     *  右・下が正）。v3.9.63 (sub 2206): finishMascotSwipe がセットし、
     *  onDragFinished が消費してクリアする。他の経路（キャンセル・
     *  ピンチ移行等）ではセットされないため、通常のドラッグ終了と混ざらない。 */
    private var lastDragVelocityX = 0f
    private var lastDragVelocityY = 0f
    private var lastDragVelocityValid = false
    /** v3.6.0: 隅フリックのスライド移動アニメーター。進行中のものがあれば
     *  保持し、掴み直し・退避・破棄のタイミングで取り消す。 */
    private var cornerSlideAnimator: ValueAnimator? = null

    // --- v3.9.0: 四隅配置（仕様書 §64） ---
    /** 現在の論理上の隅（Prefs.CORNER_*）。保存するのはこのIDだけで、
     *  実座標は cornerPoint() が画面・本体サイズ・キーボード状態から
     *  毎回計算する。-1 は未確定（showOverlay で決定する）。 */
    private var cornerId: Int = -1
    /** スライドの経由点キュー。開始時に現在の表示座標を始点として
     *  経路（slidePathPoints）へ組み立てる。対角フリックは経由点を
     *  持たず、1本の直線で両軸を補間する。 */
    private val slideSegments = java.util.ArrayDeque<Pair<Int, Int>>()
    /** v3.9.38 (subtask 1874): スライドの世代。新しいグライドの開始と
     *  取り消しのたびに進める。アニメーターのリスナーは開始時点の世代を
     *  保持し、世代が進んでいたら座標の書き戻しも到着処理も行わない
     *  （中断された旧アニメーションのコールバックから座標を書き戻さない
     *  ためのガード。Codex先生の診断 codex_move_diagnosis_20261129.md）。 */
    private var slideGeneration = 0L
    /** v3.9.38 (subtask 1874): 進行中グライドの経路（始点＋経由点＋終点）
     *  と、その累積距離。終点は開始時に画面内補正込みで確定する。
     *  グライドは区間ごとのアニメーターではなく、この経路全体を1本の
     *  アニメーターと共通の経過時間で駆動する。 */
    private var slidePathPoints: List<Pair<Int, Int>> = emptyList()
    private var slidePathCumLengths = FloatArray(0)
    private var slidePathTotalLength = 0f
    /** 辺スライド全体の最終的な行き先の隅。-1 はスライド中でない。 */
    private var slideFinalCorner: Int = -1
    /** v3.9.6: このスライドが一時的な移動で、到着しても隅IDと
     *  保存値を書き換えないことを表す（subtask 621）。
     *  v3.9.42 (subtask 1962): IME避難の撤去により、現在
     *  temporary=true を渡す呼び出し元は無い。 */
    private var slideTemporary = false
    /** スライド（グライド全体）の時間とイージング。v3.9.8 からは距離
     *  から決める（slideDurationMs）ため、ここは直近グライドの記録として
     *  保持する。v3.9.38 からは区間ごとではなく経路全体の値。 */
    private var slideAnimDurationMs: Long = FLICK_SLIDE_DURATION_MS
    private var slideAnimInterpolator: android.animation.TimeInterpolator =
        DecelerateInterpolator()

    /** v3.9.8: 進行中のスライドで実際に区間アニメーションが走ったか。
     *  移動中に保留したプール切替の消費は、実移動があった到着でのみ
     *  行う（無移動の内部呼び出しでは発火させない）。
     *  v3.9.17: 到着後モーション（到着プール）は廃止した（subtask 922）。
     *  到着時の処理は保留プール切替の消費が基本。
     *  v3.9.42 (subtask 1962): IME避難・復帰の到着だけ離しモーションを
     *  1回再生する例外は、避難の撤去とともに廃止した。 */
    private var slideMoved = false
    /** 最新の IME・安全領域を、窓の配置に反映するまで保持する印。 */
    private var imeReevalPending = false
    /** subtask 1751: 到着時に目標が動いていたためスライドを継続した
     *  回数。slideToCorner の開始ごとに 0 へ戻し、上限を超えたら
     *  即時確定へ倒す（目標が揺れ続ける異常事態の暴走防止）。 */
    private var slideArrivalContinuationCount = 0
    // --- v3.9.22: 到着リリースの保留（subtask 1050、ハイブリッド案） ---
    /**
     * 到着リリースの再生要求（最新1件だけ保持）。フラグではなく
     * 「どの到着に対する要求か」を識別子で持つ（Codex先生の設計、
     * codex_v3922_design_consult_20261122.md）。先行リリースの再生中や
     * 遅延終了の適用で到着時に即時再生できない場合に登録し、到着処理
     * の末尾と先行再生の復帰時（completeReleaseToStatePool）に、同じ
     * 条件で消費する。
     */
    private data class ArrivalReleaseRequest(
        val arrivalId: Long,
        val targetCorner: Int
    )
    private var pendingArrivalRelease: ArrivalReleaseRequest? = null
    // v3.9.42 (subtask 1962): 到着識別子を進めていたのは IME避難・
    // 復帰の「移動のまとまり」だけだったため、避難の撤去とともに採番
    // （arrivalReleaseSeq）と IME移動の識別子（imeMoveArrivalId）・
    // スライドへの引き継ぎ（slideArrivalId）を廃止した。保留の消費基盤
    // （pendingArrivalRelease 等）はドラッグ経路の復帰処理でも使う
    // 共通基盤のため残す。
    /** 再生中のリリースが属する到着識別子（ドラッグ由来は0）。 */
    private var currentReleaseArrivalId = 0L
    /** 再生済みの到着識別子（同じ到着の再計算で二重に流さない）。 */
    private var lastPlayedArrivalId = 0L
    /** finishSlideToCorner の到着処理中か。復帰経路での消費は到着側の
     *  末尾へ譲る（到着処理の途中で割り込ませない）ための印。 */
    private var arrivalFinishInProgress = false
    /** v3.9.8: スライド中に届いた素材再生終了の遅延保持（本人の補足
     *  2026-11-20 22:07「それまで継続してたアニメーションを、切り替えも
     *  再生し直しもせず流し続ける」）。到着後に finishSlideToCorner が処理する。 */
    private var deferredFinishedDrawable: android.graphics.drawable.Drawable? = null
    /** v3.9.20 (subtask 939): 遅延した再生終了が捕捉していた離し再生の
     *  世代番号（終了コールバック経由の値。見張りタイマー経由は -1）。
     *  到着後の onAnimFinished へそのまま渡し、世代照合を遅延越しでも
     *  成立させる。 */
    private var deferredFinishedPlayGen: Int = -1
    /** v3.9.20 (subtask 942): 遅延した再生終了を最初に受け取った時刻
     *  （uptimeMillis）。ケース3の古い終了通知へのシールドは、処理した
     *  時刻ではなく受け取った時刻で判定するため（Codex先生レビュー
     *  P2）、世代番号と一緒に保持し、到着後の onAnimFinished へ渡す。
     *  見張りタイマー経由など受取時刻が無い場合は -1（処理時刻で代用）。 */
    private var deferredFinishedReceivedAtMs: Long = -1L
    /** v3.9.20 (subtask 948): リリースの復帰判定（ensureReleaseNotStuck）を
     *  次の到着まで保留している印。cancelCornerSlide(preserveRelease = true)
     *  で立て、finishSlideToCorner の末尾（保留分の判定地点）で下ろす。
     *  復帰が確定した場合（completeReleaseToStatePool）も下ろす。
     *  詳細は cancelCornerSlide 側のコメント参照。 */
    private var releaseRecoveryDeferred = false
    /** v3.9.8: スライド中に要求されたクロスフェードの遅延保持（同上）。
     *  デコード完了が移動中に届いても表示は切り替えず、到着後に適用する。 */
    private var deferredCrossfade: DeferredCrossfade? = null
    private data class DeferredCrossfade(
        val drawable: android.graphics.drawable.Drawable,
        val resId: Int,
        val animate: Boolean,
        val fadeMs: Long,
        /** v3.9.20 (subtask 939): 保留時点の状態世代（animGen）。到着後の
         *  適用直前に現行の世代と照合し、古い要求は適用しない。 */
        val gen: Int
    )
    private enum class SlideAxis { HORIZONTAL, VERTICAL, DIAGONAL }
    private var slideAxis: SlideAxis? = null
    private var dragAxis: SlideAxis? = null
    /** v3.9.16 (subtask 898): ドラッグ開始からの累積移動量。dragAxis は
     *  この累積から決める（初回デルタでの軸固定は廃止）。 */
    private var dragTotalDx: Int = 0
    private var dragTotalDy: Int = 0
    /** 画面座標でのIME上端。表示されていない、または取得できなければ null。 */
    private var imeTopPx: Int? = null
    private data class SafeAreas(val body: Rect, val auxiliary: Rect, val peek: Rect = body)
    private var lastInsetSafeAreas: SafeAreas? = null
    private var bottomGestureInsetPx = 0
    // 他アプリのIME開閉は本体窓に通知されない場合がある。画面全体の
    // インセットを独立した周期で読み、本体窓の移動による通知には依存しない。
    private val placementInsetsPoll = object : Runnable {
        override fun run() {
            if (!screenInteractive) return
            val view = rootView ?: return
            if (!isOverlayShown) return
            if (view.display?.state == Display.STATE_ON) {
                readPlacementInsets()
                refreshImeDrivenLayout("display-insets")
            }
            handler.postDelayed(this, IME_POLL_INTERVAL_MS)
        }
    }
    // subtask 1743 (1741 レビュー指摘2): API 29 では、窓が静止して
    // ジェスチャー帯だけが変わると（ナビゲーション方式の切替等）、
    // AOSP の既定モードでは ViewRootImpl.notifyInsetsChanged が
    // 再配信を予約せずに戻るため、showOverlay で付けた
    // OnApplyWindowInsetsListener が呼ばれず、除外矩形が古いまま
    // 残り得る。定期取得（placementInsetsPoll）は API 30+ 限定で
    // API 29 では動かない。そこで API 29 のときだけ、低頻度で
    // 本体窓へ requestApplyInsets を掛け、インセットの再配信自体を
    // 起こす。再計算は配信を受けたリスナー側の予約の消費
    // （updateSystemGestureExclusion）が担い、内容が同じなら
    // setSystemGestureExclusionRects は呼ばれない。
    // 間隔は、ナビゲーション方式の切替が稀な設定変更であり、
    // 切替後に設定画面を出てマスコットへ触るまでの間に追いつけば
    // 足りることから 2 秒とした（250ms の配置ポーリングより十分
    // 軽く、定常時のコストは再配信＋矩形比較だけ）。
    private val gestureInsetsRedispatchPoll = object : Runnable {
        override fun run() {
            if (!screenInteractive) return
            val view = rootView ?: return
            if (!isOverlayShown) return
            if (view.display?.state == Display.STATE_ON) {
                view.requestApplyInsets()
            }
            handler.postDelayed(this, GESTURE_INSETS_REDISPATCH_INTERVAL_MS)
        }
    }
    private val imeRepositoryListener: () -> Unit = {
        handler.post {
            if (isOverlayShown) {
                readPlacementInsets()
                refreshImeDrivenLayout("a11y")
            }
        }
    }

    // --- v3.6.1: 上部滞在時の半透明化（仕様書 §45） ---
    /** 半透明化のアルファ遷移アニメーター。適用先はキャラ表示スタック
     *  （mascotStack）の alpha のみで、レイヤー ImageView の alpha 類
     *  （重ねクロスフェードの合成）や本体窓・コンテナの alpha
     *  （出現・消滅フェード）には触らない。ViewPropertyAnimator ではなく
     *  専用の ValueAnimator で駆動するのは、掴み・離しのスケール演出
     *  （mascotStack.animate()）の cancel で巻き込まれないようにするため。 */
    private var topFadeAnimator: ValueAnimator? = null
    /** 直近に updateTopFade が要求した目標アルファ。目標が変わらない
     *  呼び出し（ドラッグ中の全 MOVE 等）は何もしないための記録。 */
    private var topFadeTarget = 1f
    // --- v3.9.42: IME表示中のフェードアウト（subtask 1962） ---
    /** IME フェードのアニメーター。本体（mascotStack）と小窓
     *  （吹き出し・ブラウザ文）の alpha を同じアニメーターで連動させる。
     *  updateTopFade とは同時に走らせない（updateImeFade 参照）。 */
    private var imeFadeAnimator: ValueAnimator? = null
    /** 直近に updateImeFade が要求した目標アルファ（0f = IME表示中）。 */
    private var imeFadeTarget = 1f
    /** ピンチ・スライドリサイズの操作中フラグ（判定ビューのコールバックで
     *  維持する）。操作中はドラッグと同じく不透明を保つための条件。 */
    private var pinchOrResizeActive = false

    private val handler = Handler(Looper.getMainLooper())

    // v3.9.95 (sub 3446): 他アプリのライブ通知が出ている間は常駐通知の
    // 昇格要求だけを外し、ステータスバーのチップを譲る。通知本文・
    // ボタン（隠す／再表示・声切替・完全停止）はそのまま残す。
    // 戻すほうだけ2秒遅らせ、削除と再投稿の繰り返しでちらつかせない。
    private var otherLiveUpdateActive = false
    @Volatile private var serviceDestroyed = false
    // sub 5401: startForeground が実際に通ったか。失敗したまま
    // 通知ボタンを押されると約10秒後に落ちるため、入口で見る。
    @Volatile private var foregroundStarted = false
    private val liveChipRestoreDelay = LiveChipLogic.RestoreDelay()
    private var liveChipDiagnosticNotification: Notification? = null
    private val restoreLiveChip = Runnable {
        if (otherLiveUpdateActive &&
            liveChipRestoreDelay.canRestore(SystemClock.uptimeMillis())
        ) {
            otherLiveUpdateActive = false
            // 常駐無効の間に発火したら状態だけ戻し、通知は再投稿しない
            // （譲りっぱなしで残さない。レビュー指摘）。
            if (Prefs.isResidentEnabled(this)) {
                if (LIVE_NOTIFICATION_PROMOTION_ENABLED) updateForegroundNotification()
                else refreshLiveChipDiagnostic()
            }
        }
    }
    /** v3.8: 吹き出しのフェードアウト完了ガード用世代（旧 speechGeneration の
     *  役割を維持。表示時間の管理は吹き出しキュー側のタイマーへ移した）。 */
    private var speechGeneration = 0

    // --- v3.8: 吹き出しのキュー管理（仕様書 §57、bubble_display_spec_20261118） ---
    /**
     * v3.8: 吹き出しに載せる1件のメッセージ。remainingMs は「あと何ms
     * 表示したら次へ進むか」で、タイマーが張られていない間（見返し中・
     * 展開中・割り込み待ち）の正本になる。タイマー作動中は
     * bubbleTimerDeadlineMs（uptimeMillis 基準）が正本で、張り替えの
     * たびに remainingMs へ書き戻すため、配置変更や見返しで残り時間が
     * リセットされることはない。
     */
    private class BubbleMessage(
        val id: Long,
        val text: String,
        val categoryRes: Int?,
        var remainingMs: Long,
        // v3.8.2: 承認待ちの開始・終了タグの本文か（仕様書 §59、
        // レビュー第2回 P2）。未解決の承認がある間、未読の通常
        // メッセージへの自動進行は止めるが、承認通知自体への進行と、
        // 割り込まれた表示済みメッセージへの復帰は妨げない。
        val approvalNotice: Boolean = false,
        // v3.8.4: 承認開始タグの本文の場合、その要求ID（仕様書
        // §61、レビュー第4回 P2）。承認終了時に、同じ要求IDの
        // 未表示の開始通知を取り下げるための照合用。終了タグの
        // 本文や通常メッセージでは null。
        // v3.9.22 レビュー7回目修正（subtask 1111、P2-1・989）:
        // ブラウザ対応必須では、要求のキーがタスクID判明で繰り
        // 上がった時にひもづけも移すため var にする（移し先は
        // relinkBrowserActionStartTexts）。
        var approvalStartRequestId: String? = null,
        // v3.9.22 レビュー修正（subtask 1076）: 開始IDの種別。
        // true はブラウザ対応必須の開始文、false は承認の開始文。
        // 承認とブラウザ対応必須で同じ要求IDが来ても、取り下げと
        // 飛び越し判定が種別まで含めて照合できるようにするため。
        val browserActionStart: Boolean = false,
        // v3.9.76 (sub 3295): このメッセージを出した通知の
        // contentIntent（通知タップ時の飛び先）。吹き出しタップ／
        // 本体ダブルタップでそのチャットを開くために1件ごとに
        // 保持する。セッション終了で bubbleMessages ごと破棄
        // されるため際限なく溜まらない。通知由来でない吹き出し
        // （インカムの見送り等）では null
        val contentIntent: PendingIntent? = null
    ) {
        /** v3.8.2: 一度でも表示対象になったか（割り込みからの復帰先と
         *  未読メッセージを区別するための記録。§59）。 */
        var displayed: Boolean = false

        /** v3.8.5: 実際に画面へ表示されたか（窓が付いた状態で表示
         *  同期が反映され、利用者の目に触れたか。仕様書 §62、
         *  レビュー第5回 P2）。displayed（表示対象への選択）とは
         *  区別する。配置保留で窓が付いていない間は、表示対象に
         *  選ばれても立たない。承認開始通知の取り下げ判定は
         *  こちらを使う（未表示の開始通知は現在位置にあっても
         *  取り下げる）。 */
        var shown: Boolean = false
    }

    /** 現在の吹き出しセッションの全メッセージ（到着順）。空ならセッションなし。 */
    private val bubbleMessages = ArrayList<BubbleMessage>()
    /** 表示中のメッセージのインデックス。セッションなしでは -1。 */
    private var bubbleIndex = -1
    /**
     * v3.8.1: 見返し中（過去メッセージの閲覧中）か（仕様書 §58、
     * Codexレビュー第1回 P1-1）。自動進行は「未読進行」と「見返し」を
     * 別の状態として持つ。false の間は、表示中メッセージの後ろに
     * 未読が積まれていても表示中メッセージの残り時間で次へ進む。
     * true の間は自動で進まない。前後ボタンで末尾以外へ移動したら
     * true、末尾へ戻ったら false。自動進行・×での前進では false。
     */
    private var bubbleBrowsing = false
    /**
     * v3.8.1: 直近の表示同期でビューへ反映したメッセージID（仕様書
     * §58、P1-3）。スクロール位置を先頭へ戻すのは表示メッセージが
     * 替わったときだけにし、同じメッセージの再同期では読んでいる
     * 位置を維持するための照合用。
     */
    private var bubbleSyncedMessageId = -1L
    /**
     * v3.8.6: ビュー（bubbleText）へ実際に書き込まれた本文の
     * メッセージID（仕様書 §63、Codexレビュー第6回 P2）。表示同期が
     * 本文を書き込む時点で記録する。再付着で shown を立てるのは、
     * このIDと現在の表示対象のIDが一致するときだけにし、不一致の
     * 間は再付着と計時を表示同期まで待たせる（ビューに残る旧本文を、
     * まだ本文が反映されていない別メッセージの表示と誤認しない
     * ため。bubbleSyncedMessageId はスクロール照合用に別途残す）。
     */
    private var bubbleViewTextMessageId = -1L
    /** メッセージIDの採番（タイマーの照合用。単調増加）。 */
    private var bubbleNextMessageId = 1L
    /** 吹き出しが全文展開中か。展開中は自動消去を止め、ステータス小窓を隠す。 */
    private var bubbleExpanded = false
    /**
     * v3.9.77 (sub 3306): 本文単タップの動作（展開）を、ダブルタップ
     * 判定のために短時間だけ遅らせる予約。窓内に2回目の本文タップが
     * 来たら予約を取り消して展開を経ずにチャットを開く。対象
     * メッセージIDと対で持ち、表示が替わっていたら発火しない。
     * v3.9.79 (sub 3333): 単タップは展開／折りたたみだけにし、短文
     * では何もしない仕様へ変更したため、予約は折りたたみと短文
     * （無動作だがダブルタップ判定の窓として保持）にも使う。
     */
    private var pendingBubbleSingleTap: Runnable? = null
    private var pendingBubbleSingleTapMessageId = -1L
    /**
     * v3.9.79 (sub 3333 レビュー): 判定窓内に2回目のタッチが始まった
     * 時点で単タップ予約をこちらへ移す。2回目の押しが長くても
     * （タップ上限400ms未満なら）ダブルタップとして扱え、予約が
     * 指の下で発火して展開／折りたたみすることもない。タップに
     * ならずに離れたら候補を捨てて自動進行タイマーを再開する。
     */
    private var bubbleDoubleTapCandidateMessageId = -1L
    /**
     * v3.9.97 (sub 3472): 本体と吹き出しをまたいだ2回タップの共有記録。
     * 吹き出し表示中は本体の上部が吹き出し窓に覆われ、1回目と2回目で
     * 触れる面が替わることがある。面ごとに別々に数えると、どちらも
     * 1回目扱いになって何度叩いても開かなかった。吹き出し表示中の
     * 単タップだけをここへ記録し、窓内の反対面タップを2回目として扱う。
     */
    private var lastCrossSurfaceTapUpTime = 0L
    private var lastCrossSurfaceTapSource = ""
    private var lastCrossSurfaceTapMessageId = -1L
    // 本体→吹き出しは2回目のDOWN時点で候補を捕まえる（UP-UP判定に
    // すると押している時間の分だけ窓が厳しくなるため）
    private var crossDoubleTapCandidate = false
    /** 表示中メッセージの自動進行タイマー（メッセージIDと対で管理する）。 */
    private var bubbleTimer: Runnable? = null
    /** タイマーの満了時刻（SystemClock.uptimeMillis 基準）。未作動では 0。 */
    private var bubbleTimerDeadlineMs = 0L
    /** タイマーが対象にしているメッセージID。-1 は未作動。 */
    private var bubbleTimerMessageId = -1L
    /** 吹き出しカード内のスクロール領域（展開時の全文スクロール用）。 */
    private var bubbleScrollView: ScrollView? = null
    /** 吹き出しカード下部の見返し操作行（件数＋前後ボタン）。 */
    private var bubbleNavRow: View? = null
    private var bubbleCountText: TextView? = null
    private var bubblePrevButton: TextView? = null
    private var bubbleNextButton: TextView? = null
    /** 出現アニメーションが未実施のセッション開始直後か（syncBubbleView が消費する）。 */
    private var bubbleAppearPending = false
    /** v3.8: セッション終了のフェードアウトが進行中か。フェード中に
     * 新着が来たら旧セッションは畳んで新規セッションとして扱う
     * （タイマーが止まった旧メッセージが表示に残り続けないため）。 */
    private var bubbleFadingOut = false
    /** v3.9.9: メッセージ切替のクロスフェード遷移が進行中か
     * （subtask 773）。フェードアウト完了までは本文を差し替えない。 */
    private var bubbleTransitioning = false
    /** v3.9.9: 遷移の世代（subtask 773）。同期や終了処理が進めるたびに
     * 加算し、古い遷移の終了コールバックを無効化する。 */
    private var bubbleTransitionGen = 0
    /** v3.9.9: フェードアウト完了後の同期で、内容を差し替えてから
     * フェードインさせる予約（subtask 773）。 */
    private var bubbleFadeInPending = false

    // --- v3.8: 許可・承認待ち状態（仕様書 §57） ---
    /**
     * 承認待ち中の要求IDの集合。開始タグ（#承認待ち ID）で追加され、
     * 終了タグ（#承認終了 ID）でだけ解除される。吹き出しの消去や
     * 状態タイマー（120秒）の満了では解除しない（Codex処方）。
     * 1件でも残っていれば承認待ちエフェクトを表示し続ける。
     */
    private val approvalRequestIds = LinkedHashSet<String>()

    // --- v3.9.22: ブラウザ対応必須（subtask 988・989） ---
    /**
     * ブラウザ対応必須の要求（要求ID→要求）。承認待ちとは別に管理し、
     * 表示の判定（グロー・本体プール・完了ホップの抑止・吹き出しの
     * 自動進行抑制）だけを承認と共通化する（Codex先生の設計、
     * codex_browser_action_design_20261122.md）。解除は、同じタスクの
     * 完了・失敗・再開の信号、専用の終了タグ、設定画面からの手動
     * 解除だけ。通常メッセージの到着やチャットを開く操作では解除
     * しない（clearAllApprovalRequests には混ぜない。混ぜると通常
     * 返信のたびに誤って解除される）。
     */
    private data class BrowserActionRequest(
        val requestId: String,
        val taskId: String?,
        /**
         * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）: 開始
         * 通知の投稿時刻（壁時計ミリ秒）。復元時の解除は、この時刻
         * より後に投稿された解除通知だけが効く（解除より後に始まった
         * 要求を消さない）。ライブ登録でも開始通知の投稿時刻で埋める
         * （subtask 1092 でライブ経路にも投稿時刻を通した）。0 は不明
         * （その場合は時刻ガードを掛けない）。
         */
        val startedAtMs: Long = 0L,
        /**
         * v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
         * この回の開始を届けた通知のキー（StatusBarNotification.key）。
         * AOSP では同じ通知の更新でも新しい postTime が付くため、
         * 投稿時刻の新旧では回の同一性を決められない。同じキーの
         * 再配信は同じ回の更新として扱い、開始時刻を進めない。
         * null はキーが分からない経路（その場合も開始時刻は
         * 進めない側に倒す）。
         */
        val startNotificationKey: String? = null
    )

    /**
     * v3.9.22 再レビュー修正（subtask 1079、P2・989）: 要求のキーは
     * タスクIDと要求IDの組にする。従来は要求ID単独がキーだったため、
     * 同じ要求IDを持つ別タスクの要求が登録時に上書きされ、先に登録
     * したタスクの未解決の要求まで一緒に消えていた。設定画面の解除
     * 一覧（pendingBrowserActionIds）と吹き出し開始文のひもづけ
     * （approvalStartRequestId）にも同じキー文字列を渡す。
     */
    private val browserActionRequests = LinkedHashMap<String, BrowserActionRequest>()

    /** v3.9.22 再レビュー修正: タスクIDと要求IDから複合キーを作る。 */
    private fun browserActionKeyOf(requestId: String, taskId: String?): String =
        if (taskId.isNullOrBlank()) requestId else "task:$taskId req:$requestId"

    /**
     * v3.9.22 再レビュー修正（subtask 1079、P2・988）: 解決済みの
     * ブラウザ対応必須の墓標（要求ID・タスクID・解決時刻）。リスナー
     * 再接続時の復元では、通知欄に残っている開始通知の投稿時刻と
     * 照合し、解決時刻より前に投稿された開始は復活させない（手動
     * 解除のように、対応する解決通知が通知欄に残らない解除でも
     * 復活しないための記録）。
     */
    private data class ResolvedBrowserAction(
        val requestId: String,
        val taskId: String?,
        val resolvedAtMs: Long,
        // v3.9.22 レビュー7回目修正（subtask 1111、P1-1・988/989）:
        // 解決した回を開始した通知のキーと、その回の元の開始時刻。
        // 復元では開始通知の投稿時刻は「最後の更新時刻」になって
        // いて元の開始時刻と食い違うため、解決時刻との単純な大小
        // 比較では「更新された開始」を新しい回と誤認して復活させて
        // いた。キーで同じ回と確定できる場合は、投稿時刻ではなく
        // この識別情報で解決済みと判定する（元の開始時刻は記録用）。
        // v3.9.22 レビュー8回目修正（subtask 1118、P1-2・988/989）:
        // キーは1件でなく、解決済みの回すべてのキーの集合で持つ。
        // 従来は最新の回のキーだけだったため、2回目の解決で1回目
        // のキーが上書きされ、通知欄に残った1回目の開始（更新で
        // 投稿時刻が新しくなっている）がキー照合を通り抜けて復活
        // した。集約の単位（要求ID・タスクIDごとに最新1件）と
        // 解決時刻の持ち方は変えず、識別情報だけを回ごとに残す。
        val resolvedStartKeys: Set<String> = emptySet(),
        val roundStartedAtMs: Long = 0L,
        // v3.9.22 レビュー10回目修正（subtask 1128、P2-2・988/989）:
        // 墓標のキー集合（上限16）から押し出されたキーのうち、
        // 削除が観測されていない（通知欄に残っている）ものの別途
        // 保持。復元照合（isBrowserActionAlreadyResolved）でのみ
        // 使う。押し出しで一律に捨てると、17件すべてが通知欄に
        // 残るケースでは最古のキーが落ち、最初の開始が新しい
        // 更新時刻で復元されて復活した（先生の再現）。
        val retainedStartKeys: Set<String> = emptySet()
    )
    private val resolvedBrowserActions = ArrayList<ResolvedBrowserAction>()

    /**
     * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）: 墓標の
     * 時刻は「処理した現在時刻」ではなく、解除の根拠になった通知の
     * 投稿時刻で持つ（手動解除だけは操作時刻）。従来は再接続の走査
     * 時刻が入っていたため、古い完了で新しい要求を消した直後に、
     * その新しい開始通知まで「解決済み」として弾いてしまっていた。
     */
    private fun recordResolvedBrowserAction(
        requestId: String, taskId: String?,
        resolvedAtMs: Long = System.currentTimeMillis(),
        startNotificationKey: String? = null,
        roundStartedAtMs: Long = 0L
    ) {
        // v3.9.22 レビュー6回目修正（subtask 1103、P2・988/989）:
        // 同じ解決の再処理では墓標を増やさない。復元の走査では、
        // 別の回として残したエントリに対して同じ完了が何度も照合
        // され、そのたびに同じ（要求ID・タスクID・解決時刻）の
        // 墓標が積まれていた。上限（MAX_RESOLVED_BROWSER_ACTIONS）
        // で古い墓標から押し出されるため、別の解決済み要求の墓標
        // まで消えて、古い開始通知から復活する実例があった
        // （同じ完了を128回処理した後の復活を先生が再現）。
        // v3.9.22 レビュー7回目修正（subtask 1111、P2-2・988/989）:
        // 完全一致の重複排除だけでは、投稿時刻だけが違う同じ完了の
        // 再処理で墓標が増え続けた（別の回として残したエントリへの
        // 照合が、解決時刻を変えながら繰り返される経路）。墓標は
        // （要求ID・タスクID）の組ごとに「有効と判定した最新の
        // 解決時刻」を1件だけ保持する形へ集約する。新しい解決が
        // 来たら時刻と識別情報を更新し、同値の再記録では識別情報
        // の欠けだけを補い、古い解決の再記録は最新の墓標を壊さ
        // ない。識別情報は新しい記録を優先しつつ、欠けた項目は
        // 既存の値で補う（後続の解決記録が、前の回の開始通知を
        // キーで弾く照合を壊さないため）。
        // v3.9.22 レビュー8回目修正（subtask 1118、P1-2・988/989）:
        // 識別情報（解決済みの回を開始した通知のキー）は集合で
        // 合算する。解決時刻の新旧によらずキーは足す（古い解決の
        // 再記録でも、その回が解決済みなのは事実であり、復元で
        // 弾く根拠になる）。時刻と「最新の回の開始時刻」は従来
        // どおり最新の解決を優先し、古い再記録では壊さない。
        val index = resolvedBrowserActions.indexOfFirst {
            it.requestId == requestId && it.taskId == taskId
        }
        if (index >= 0) {
            val existing = resolvedBrowserActions[index]
            var mergedKeys = existing.resolvedStartKeys
            // v3.9.22 レビュー10回目修正（subtask 1128、P2-2・
            // 988/989）: 別途保持（retainedStartKeys）も同じ単位で
            // 合算する。今回のキーが別途保持側にあれば主集合へ
            // 戻す（最新の回のキーは主集合で照合する）。
            var mergedRetained = existing.retainedStartKeys
            if (startNotificationKey != null &&
                startNotificationKey !in mergedKeys
            ) {
                val grown = LinkedHashSet(mergedKeys)
                grown.add(startNotificationKey)
                val retained = LinkedHashSet(mergedRetained)
                retained.remove(startNotificationKey)
                while (grown.size > MAX_RESOLVED_ROUND_KEYS) {
                    // v3.9.22 レビュー9回目修正（subtask 1124、P2-2・
                    // 988/989）: 押し出しは、再取得されないと確認
                    // できたキー（削除が観測されたキー）から先に
                    // 行う。通知欄に残っているキーまで一律に古い順
                    // で落とすと、残っている古い開始がキー照合を
                    // 抜けて復活する（異なるキーで17回解決した
                    // 再現）。削除済みのキーは復元走査に現れない
                    // ため、落としても復活の根拠にはならない。
                    val evict = grown.firstOrNull {
                        it in removedBrowserActionPosts
                    } ?: grown.first()
                    grown.remove(evict)
                    // v3.9.22 レビュー10回目修正（subtask 1128、
                    // P2-2・988/989）: 削除が観測されていないキー
                    // （通知欄に残っているはずのキー）は捨てず、
                    // 復元照合用の別途保持へ移す。17件すべてが
                    // 通知欄に残るケースでは削除済みの候補が1件も
                    // 無く、従来どおり最古のキーが落ちて復活して
                    // いた。別途保持にも上限を設け、押し出しは
                    // 主集合と同じく削除済みのキーから先に行う。
                    if (evict !in removedBrowserActionPosts) {
                        retained.add(evict)
                        while (retained.size >
                            MAX_RETAINED_RESOLVED_ROUND_KEYS
                        ) {
                            val drop = retained.firstOrNull {
                                it in removedBrowserActionPosts
                            } ?: retained.first()
                            retained.remove(drop)
                        }
                    }
                }
                mergedKeys = grown
                mergedRetained = retained
            }
            when {
                resolvedAtMs > existing.resolvedAtMs -> {
                    resolvedBrowserActions[index] = ResolvedBrowserAction(
                        requestId, taskId, resolvedAtMs,
                        mergedKeys,
                        if (roundStartedAtMs > 0L) roundStartedAtMs
                        else existing.roundStartedAtMs,
                        mergedRetained
                    )
                }
                resolvedAtMs == existing.resolvedAtMs -> {
                    resolvedBrowserActions[index] = ResolvedBrowserAction(
                        requestId, taskId, resolvedAtMs,
                        mergedKeys,
                        if (existing.roundStartedAtMs > 0L) {
                            existing.roundStartedAtMs
                        } else {
                            roundStartedAtMs
                        },
                        mergedRetained
                    )
                }
                else -> {
                    // 古い解決の再記録: 時刻は最新の墓標を保持する。
                    // 識別情報（キー）だけは合算する
                    if (mergedKeys != existing.resolvedStartKeys ||
                        mergedRetained != existing.retainedStartKeys
                    ) {
                        resolvedBrowserActions[index] =
                            ResolvedBrowserAction(
                                requestId, taskId, existing.resolvedAtMs,
                                mergedKeys, existing.roundStartedAtMs,
                                mergedRetained
                            )
                    }
                }
            }
            return
        }
        resolvedBrowserActions.add(
            ResolvedBrowserAction(
                requestId, taskId, resolvedAtMs,
                if (startNotificationKey != null) {
                    setOf(startNotificationKey)
                } else {
                    emptySet()
                },
                roundStartedAtMs
            )
        )
        while (resolvedBrowserActions.size > MAX_RESOLVED_BROWSER_ACTIONS) {
            resolvedBrowserActions.removeAt(0)
        }
    }

    /**
     * v3.9.22 再レビュー修正: 復元対象の開始通知が、既に解決済みの
     * 要求のものか。タスクIDは、どちらかが不明なら要求IDだけで
     * 照合する。投稿時刻が不明（0）の場合は、墓標があれば解決済み
     * として扱う（復活させない側に倒す）。
     */
    private fun isBrowserActionAlreadyResolved(
        requestId: String, taskId: String?, postTimeMs: Long,
        notificationKey: String? = null
    ): Boolean {
        // v3.9.22 レビュー8回目修正（subtask 1118、P1-1・988/989）:
        // 削除→再投稿の照合を、解決済み判定より先に行う。開始通知
        // が一度削除されてから同じ枠へ再投稿された開始は、キーが
        // 墓標と一致しても新しい回として扱う。削除の記録は解除
        // 後も保持され、再投稿が登録された時点で消費されるため、
        // ここで記録が残っているのは「削除されたが、まだ再投稿
        // として登録されていない」開始だけである（登録済みの回
        // の開始を新しい回と誤認することはない）。
        // v3.9.22 レビュー9回目修正（subtask 1124、P1・988/989）:
        // ただし照合はキーだけでなく「削除された版の投稿時刻」と
        // 組み合わせる。記録があるだけで素通りさせると、削除前に
        // 取得した古い版の復元まで再投稿とみなされ、再投稿が無い
        // のに解決済みの要求が復活する（開始K/100→解決200→削除
        // →古いK/100の復元、という再現）。素通りさせるのは、復元
        // 対象が削除された版より新しい投稿の時だけ。古い版は記録
        // を消費せず、この後の墓標の判定へ進む。
        val removedPostTime = notificationKey?.let {
            removedBrowserActionPosts[it]
        }
        if (removedPostTime != null && postTimeMs > removedPostTime) {
            return false
        }
        return resolvedBrowserActions.any {
            it.requestId == requestId &&
                (it.taskId == null || taskId == null || it.taskId == taskId) &&
                (
                    // v3.9.22 レビュー7回目修正（subtask 1111、P1-1・
                    // 988/989）: 復元対象の開始通知のキーが、解決した
                    // 回を開始した通知のキーと一致するなら、その開始
                    // は解決済みの回そのもの。投稿時刻は最後の更新
                    // 時刻（例: 開始100→更新300）であって新しい回の
                    // 開始ではないため、解決時刻との比較はしない。
                    // 通知の更新時刻を開始時刻として扱わないための
                    // 照合がこちら（元の開始時刻は墓標側に保持）。
                    // v3.9.22 レビュー8回目修正（subtask 1118、P1-2・
                    // 988/989）: 照合先は最新の回のキーだけでなく、
                    // 解決済みの回すべてのキーの集合。2回目の解決で
                    // 1回目のキーが上書きされ、1回目の開始が復活
                    // する経路を塞ぐ。
                    // v3.9.22 レビュー10回目修正（subtask 1128、
                    // P2-2・988/989）: 主集合（上限16）から押し出
                    // されて別途保持へ移ったキーも照合先に含める。
                    // 通知欄に残る解決済みキーは、主集合に収まら
                    // なくても復元では解決済みの回として弾く。
                    (notificationKey != null &&
                        (notificationKey in it.resolvedStartKeys ||
                            notificationKey in it.retainedStartKeys)) ||
                        postTimeMs <= 0L || it.resolvedAtMs >= postTimeMs
                    )
        }
    }

    /** v3.9.22: 承認待ちとブラウザ対応必須の合算判定（表示系の共通判定）。
     *  subtask 1961 (v3.9.43): 中継（リレー）由来の承認信号も同じ赤に
     *  含める。再起動でローカルの ID 集合が消えても、中継の状態が
     *  残る限り赤が復元される。 */
    private fun hasUrgentAttention(): Boolean =
        approvalRequestIds.isNotEmpty() || browserActionRequests.isNotEmpty() ||
            relayApprovalIds.isNotEmpty()

    /** v3.9.34 (subtask 1394): 対応待ちの合算判定（表示系の共通判定）。
     *  lowerGlowSet の EFFECT_WAITING と同じ立ち条件：文面ベース
     *  （タイムアウト付き）かタグ経路（ID集合）のどちらかが立つ。 */
    private fun isWaitingActive(): Boolean =
        waitingResponseActive || waitingTagIds.isNotEmpty()

    /** v3.9.22: 要求IDが承認・ブラウザ対応必須のどちらかで未解決か。 */
    private fun isUrgentRequestActive(id: String): Boolean =
        id in approvalRequestIds || id in browserActionRequests ||
            browserActionRequests.values.any { it.requestId == id }

    /** v3.9.22: 設定画面の解除一覧（companion）へブラウザ対応必須の複合キーを同期する。 */
    private fun syncPendingBrowserActionIds() {
        pendingBrowserActionIds = browserActionRequests.keys.toList()
    }

    /**
     * v3.9.22 再レビュー修正: 登録済みの要求に対応する複合キーを返す
     * （吹き出し開始文のひもづけ用）。同じ要求IDでタスクIDが食い違う
     * 別タスクの要求は対象にしない。見つからなければ組み立てたキー。
     */
    private fun browserActionStoredKey(requestId: String, taskId: String?): String {
        val match = browserActionRequests.entries.firstOrNull {
            it.value.requestId == requestId &&
                (taskId == null || it.value.taskId == null ||
                    it.value.taskId == taskId)
        }
        return match?.key ?: browserActionKeyOf(requestId, taskId)
    }

    /**
     * v3.9.22 レビュー7回目修正（subtask 1111、P1-2・988/989）:
     * 「現在の回を開始した通知が一度削除された」キーの記録。
     * 同じ通知枠（キー）が別の回に再利用された場合、キーと投稿
     * 時刻だけでは「同じ通知の更新」と区別できない（先生の見立て
     * どおり）。OS レベルで区別できる手掛かりは、開始通知が一度
     * 削除されてから再投稿されたという事実だけなので、
     * SpeechListener の削除通知で印を付け、次の登録でそのキーに
     * 印があれば新しい回として扱う。印は登録で消費し、要求が
     * 解除された時点でも掃除する。
     * v3.9.22 レビュー8回目修正（subtask 1118、P1-1・988/989）:
     * 記録の対象と寿命を作り替えた（旧 repostedBrowserActionKeys）。
     * 1111 の作りでは、(a) 削除が解決より前に観測された場合は
     * 解決処理が印を消し、(b) 削除が解決より後に観測された場合は
     * 要求が既に無く印が付かず、どちらの順序でも「新しい開始を
     * 再接続時に初めて取得する」ケースで復元が墓標のキー一致で
     * 新しい回を捨てていた。記録は解決済みの回を開始した通知の
     * 削除も対象にし、解除では掃除せず、再投稿が登録された
     * 時点でのみ消費する。
     * v3.9.22 レビュー9回目修正（subtask 1124、P1・988/989）:
     * 記録はキーの集合から「キー→削除された版の投稿時刻
     * （sbn.postTime）」の対応へ作り替えた。キーの有無だけで
     * 照合すると、削除前に取得した古い版の復元が記録を消費し、
     * 再投稿が無いのに解決済みの要求が復活したり、本物の再投稿
     * が同じ回の更新に化けて前回の完了で消されたりする。消費と
     * 素通りは「削除された版より新しい投稿を受理した時」だけに
     * 限る（isRemovedBrowserActionRepost 参照）。変数名も
     * removedBrowserActionPosts へ改めた。
     */
    private val removedBrowserActionPosts = LinkedHashMap<String, Long>()

    /**
     * v3.9.22 レビュー9回目修正（subtask 1124、P1・988/989）:
     * 届いた投稿が「削除された版より新しい再投稿」と確定できる
     * か。削除の記録があり、投稿時刻が削除された版の投稿時刻
     * より新しい場合だけ真になる。削除の記録の消費は、呼び出し
     * 側でこの判定が真の時だけ行う（古い版の復元・再配信では
     * 消費せず、本物の再投稿を見分ける根拠として残す）。
     */
    private fun isRemovedBrowserActionRepost(
        notificationKey: String?, postTimeMs: Long
    ): Boolean {
        if (notificationKey == null) return false
        val removedPostTime = removedBrowserActionPosts[notificationKey]
            ?: return false
        return postTimeMs > removedPostTime
    }

    /**
     * v3.9.22 レビュー7回目修正（subtask 1111、P1-2・988/989）:
     * 開始通知が削除されたことを記録する（SpeechListener から）。
     * 現在の回を開始した通知の削除だけを対象にする（無関係な
     * 通知の削除で、次の開始を新しい回と誤認しないため）。
     * v3.9.22 レビュー8回目修正（subtask 1118、P1-1・988/989）:
     * 解決済みの回を開始した通知（墓標にキーが残っているもの）の
     * 削除も対象に加えた。削除が解決の前後どちらで観測されても、
     * 後から復元で届く再投稿を新しい回と判定できるようにする
     * ため（1111 では解決後の削除は記録されなかった）。
     * v3.9.22 レビュー9回目修正（subtask 1124、P1・988/989）:
     * 削除された版の投稿時刻（removedPostTimeMs）も一緒に記録
     * する。同じキーの削除が重なった場合は新しい方の時刻を
     * 残す（時刻不明の再記録で、判明済みの時刻を潰さない）。
     */
    private fun noteBrowserActionNotificationRemoved(
        notificationKey: String?, removedPostTimeMs: Long = 0L
    ) {
        if (notificationKey.isNullOrBlank()) return
        val relevant = browserActionRequests.values.any {
            it.startNotificationKey == notificationKey
        } || resolvedBrowserActions.any {
            notificationKey in it.resolvedStartKeys ||
                // v3.9.22 レビュー10回目修正（subtask 1128、P2-2・
                // 988/989）: 別途保持へ移ったキーの削除も記録する。
                // 記録があれば、削除より新しい本物の再投稿は復元
                // 照合の冒頭で墓標判定を素通りできる（主集合の
                // キーと同じ扱い）。
                notificationKey in it.retainedStartKeys
        }
        if (!relevant) return
        removedBrowserActionPosts[notificationKey] = maxOf(
            removedBrowserActionPosts[notificationKey] ?: 0L,
            removedPostTimeMs
        )
        while (removedBrowserActionPosts.size >
            MAX_REMOVED_BROWSER_ACTION_KEYS
        ) {
            removedBrowserActionPosts.remove(
                removedBrowserActionPosts.keys.first()
            )
        }
    }

    /**
     * v3.9.22 レビュー7回目修正（subtask 1111、P2-1・988/989）:
     * 要求のキーがタスクID判明で繰り上がった時に、吹き出しキュー
     * に残っている開始文のひもづけも同じキーへ移す。従来は登録側
     * のキーだけが移り、タスク不明の間に積まれた開始文は要求ID
     * 単独でひもづいたまま残っていた。そのため取り下げが要求ID
     * 単独でも行われ、別タスクの同ID要求の新しい回への移行時に、
     * ひもづけの移っていない別タスクの未表示文まで消えていた。
     * ひもづけを移した上で、取り下げは旧回のキーだけに絞る。
     */
    private fun relinkBrowserActionStartTexts(oldKey: String, newKey: String) {
        if (oldKey == newKey) return
        for (message in bubbleMessages) {
            if (message.browserActionStart &&
                message.approvalStartRequestId == oldKey
            ) {
                message.approvalStartRequestId = newKey
            }
        }
    }

    /**
     * v3.9.22: ブラウザ対応必須の要求を登録する。戻り値は登録結果
     * （BrowserActionRegisterResult。同旨の再通知では到着演出を
     * 繰り返さないため、呼び出し側は NEW／NEW_ROUND のときだけ
     * 吹き出しへ割り込ませる）。
     * v3.9.22 レビュー修正（subtask 1076）: 再通知でタスクIDが
     * 読めなかった場合でも、判明済みのタスクIDを失わない。
     * v3.9.22 再レビュー修正（subtask 1079）: タスクIDが後から判明
     * した場合はキーを複合キーへ繰り上げる。別タスクの同ID要求は
     * 別エントリとして共存させる。
     * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）: 開始
     * 通知の投稿時刻（startedAtMs）も保持する。復元時の解除は
     * 開始時刻より後の解除通知だけが効く（下の各 resolve 系参照）。
     * v3.9.22 レビュー6回目修正（subtask 1103、P1/P2・988/989）:
     * 開始を届けた通知のキー（notificationKey）も保持し、回の
     * 同一性は通知キーで判定する（投稿時刻の新旧では決めない）。
     * 別の回と確定した場合は、旧回の未表示の開始文を取り下げて
     * NEW_ROUND を返す。
     */
    /**
     * v3.9.22 レビュー6回目修正（subtask 1103、P2・988/989）:
     * registerBrowserActionRequest の結果。NEW は新規登録、
     * SAME_ROUND は同じ回の再通知（開始時刻は進めない）、
     * NEW_ROUND は別の通知の開始が届いて新しい回へ進めた場合。
     * 呼び出し側は NEW と NEW_ROUND のときだけ開始文を吹き出しへ
     * 積む（NEW_ROUND では旧回の未表示文は登録側で取り下げ済み）。
     * v3.9.22 レビュー11回目修正（subtask 1136、P2・988/989）:
     * REJECTED は、解決済みの旧通知からの開始や削除済みの版など、
     * 受理判定で棄却した場合。SAME_ROUND と区別するのは、棄却時に
     * 呼び出し側が表示処理（退避中の呼び戻し通知のプレビュー更新
     * を含む）へ進まないようにするため。従来は棄却も SAME_ROUND
     * で返っていたため、ライブ側の処理が続き、退避中なら古い
     * 開始文で呼び戻し通知の文面が書き換わっていた。
     */
    private enum class BrowserActionRegisterResult {
        NEW, SAME_ROUND, NEW_ROUND, REJECTED
    }

    /**
     * v3.9.22 レビュー7回目修正（subtask 1111、P2-1・988/989）:
     * registerBrowserActionRequest の戻り値。登録結果に加えて、
     * 登録の過程で吹き出しキューが変わったか（旧回の未表示文の
     * 取り下げ）を持つ。本文の追加が無い経路（復元・本文なしの
     * 開始タグ）でも、呼び出し側が表示同期できるようにするため。
     */
    private data class BrowserActionRegisterOutcome(
        val result: BrowserActionRegisterResult,
        val queueChanged: Boolean
    )

    private fun registerBrowserActionRequest(
        requestId: String, taskId: String?, startedAtMs: Long = 0L,
        notificationKey: String? = null
    ): BrowserActionRegisterOutcome {
        if (requestId.isBlank()) {
            return BrowserActionRegisterOutcome(
                BrowserActionRegisterResult.SAME_ROUND, false
            )
        }
        // v3.9.22 レビュー10回目修正（subtask 1128、P1・988/989）:
        // 削除された版と同時刻以前の投稿は、解決記録の有無にかか
        // わらず登録前に棄却する。削除された K1/350 の記録がある
        // 状態で別キー K2/300 が新しい回として登録された後に、
        // 削除前に取得した K1/350 が遅れて復元されると、削除時刻
        // の照合（再投稿と認めるのは削除された版より新しい投稿
        // だけ）と墓標の照合（未解決のため該当なし）をどちらも
        // 通り抜け、別キー＋新しい投稿時刻の条件で NEW_ROUND に
        // なり K2 を上書きしていた（その後の K2 への完了330でも、
        // 開始時刻350の方が新しいため要求が残った）。削除された
        // 版と同時刻以前の投稿は「遅れて届いた開始イベント」で
        // しかあり得ないため、ここで止める。この判定は登録だけ
        // を止め、すでに保持している要求の解除には使わない。
        // 削除された版の投稿時刻が不明（0）の記録と、投稿時刻が
        // 不明な投稿は時刻で判定できないため対象にしない（従来
        // の照合に委ねる）。
        // v3.9.22 レビュー11回目修正（subtask 1136、P2・988/989）:
        // 棄却は SAME_ROUND ではなく REJECTED で返す。呼び出し側が
        // 棄却と判別でき、表示処理へ進まないようにするため。
        if (notificationKey != null && startedAtMs > 0L) {
            val removedPostTime =
                removedBrowserActionPosts[notificationKey]
            if (removedPostTime != null && removedPostTime > 0L &&
                startedAtMs <= removedPostTime
            ) {
                return BrowserActionRegisterOutcome(
                    BrowserActionRegisterResult.REJECTED, false
                )
            }
        }
        // v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）: 開始
        // 時刻は判明している中で最も古いものを保持する。再通知で新しい
        // 時刻に上書きすると、古い解除通知との時系列照合が崩れるため。
        // v3.9.22 レビュー4回目修正（subtask 1092、P1・988/989）:
        // 登録済みの開始時刻は巻き戻さない。ライブ経路にも開始通知の
        // 投稿時刻を通したため、登録時刻とのずれを古い投稿時刻で補正
        // する必要は無くなった（同じ開始通知の再登録は同じ投稿時刻で
        // 届く）。再接続の走査で古い開始通知が後から届いた場合は、
        // それは既に過ぎた回の開始であり、現在の回の開始時刻を古い値
        // へ戻すと、その間に投稿された古い解除通知まで新しい要求に
        // 効いてしまう（開始300登録済み＋古い開始100・古い完了200の
        // 再接続で要求が消えた実例）。開始時刻が不明（0）の場合だけ、
        // 今回判明した値で埋める。再接続時は、開始と解除を投稿時刻の
        // 時系列で突き合わせた結果が現在の状態に反映される。
        val effectiveStartMs =
            if (startedAtMs > 0L) startedAtMs else System.currentTimeMillis()
        val match = browserActionRequests.entries.firstOrNull {
            it.value.requestId == requestId &&
                (it.value.taskId == taskId || it.value.taskId == null ||
                    taskId == null)
        }
        if (match != null) {
            val knownTaskId = taskId ?: match.value.taskId
            val stored = match.value
            // v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
            // 回の同一性は投稿時刻の新旧では決めない。AOSP では同じ
            // 通知の更新でも新しい postTime が付くため、1097 の
            // 「新しい投稿時刻＝別の回」は、開始100 → 同じ通知の
            // 更新300 → 完了200（復元）の順で完了200を古い回のもの
            // と見なして解除が効かなくなった（先生が切り出しで再現）。
            // 投稿時刻はイベントの順序にだけ使い、回の識別には通知
            // キー（同じ通知の更新かどうか）を使う:
            // - 同じキー: 同じ回の更新。開始時刻は進めない
            // - 別のキー＋登録済みより新しい投稿時刻: 別の通知として
            //   届いた新しい回（1097 の合格ケースはこちらで維持する）
            // - キーがどちらか不明: 確定できないため、同じ回の更新側
            //   に倒して開始時刻を進めない（解除漏れ＝グロー残りが
            //   最悪の失敗のため。先生の処方どおり、発行側の明示ID
            //   ＝タグの要求IDと、確認できた解決の境界を優先する）
            val differentNotification = notificationKey != null &&
                stored.startNotificationKey != null &&
                notificationKey != stored.startNotificationKey
            // v3.9.22 レビュー7回目修正（subtask 1111、P1-2・
            // 988/989）: 同じキーでも、その開始通知が一度削除されて
            // から再投稿された場合は別の回として扱う。キーと投稿
            // 時刻だけでは「同じ通知の更新」と「同じ枠の再利用」を
            // 区別できないため、削除→再投稿という OS レベルの事実
            // を回の区切りに使う（noteBrowserActionNotificationRemoved
            // の記録）。記録はここで消費する。
            // v3.9.22 レビュー8回目修正（subtask 1118、P1-1・
            // 988/989）: 記録は removedBrowserActionKeys（解除後も
            // 保持される）へ移行した。消費の位置は従来どおり登録時。
            // v3.9.22 レビュー9回目修正（subtask 1124、P1・
            // 988/989）: 再投稿の確定と記録の消費は、削除された版
            // より新しい投稿の時だけ（記録は removedBrowserAction
            // Posts へ改名し、版の投稿時刻つきになった）。削除前
            // に取得した古い版の復元・再配信では消費しない。消費
            // してしまうと、続いて届く本物の再投稿が同じ回の更新
            // に化け、遅れて届いた前回の完了で新しい要求まで消さ
            // れてしまう（先生の再現ケース(2)）。
            val reposted = isRemovedBrowserActionRepost(
                notificationKey, startedAtMs
            )
            if (reposted && notificationKey != null) {
                removedBrowserActionPosts.remove(notificationKey)
            }
            // v3.9.22 レビュー11回目修正（subtask 1136、P1・
            // 988/989）: 別のキーで届いた開始が解決済みの回の開始
            // 通知そのものなら棄却する。新しい回 K2/300 が登録
            // されている状態で、解決済みの旧通知 K1 のライブ更新が
            // 350 で届くと、従来は別キー＋新しい投稿時刻の条件で
            // NEW_ROUND になり K2 を上書きしていた。復元経路では
            // 墓標の照合（isBrowserActionAlreadyResolved）で弾か
            // れる開始が、ライブ経路では照合を通らずに登録されて
            // いた（受理判定の非対称）。判定は復元と共通の関数に
            // 寄せ、削除後に確認できた正当な再投稿（reposted）は
            // 対象にしない。現在登録されている回自身の更新は、
            // キーが一致するため、この分岐には入らない。
            if (differentNotification && !reposted &&
                isBrowserActionAlreadyResolved(
                    requestId, taskId, startedAtMs, notificationKey
                )
            ) {
                return BrowserActionRegisterOutcome(
                    BrowserActionRegisterResult.REJECTED, false
                )
            }
            val newRound = (differentNotification || reposted) &&
                startedAtMs > stored.startedAtMs
            if (newRound) {
                // v3.9.22 レビュー6回目修正（subtask 1103、P2・
                // 988/989）: 別の回と確定したら、旧回の未表示の開始文
                // を取り下げる。従来は開始時刻を進める分岐が false を
                // 返し、呼び出し側が再通知として扱ったため、新しい
                // 開始文が積まれず旧回の未表示文が残り続けていた。
                // v3.9.22 レビュー7回目修正（subtask 1111、P2-1・
                // 988/989）: 取り下げは旧回のキーだけに絞る。タスク
                // 確定時に吹き出しのひもづけも移すようになったため
                // （下の SAME_ROUND 側の relinkBrowserActionStartTexts）、
                // 要求ID単独の形で取り下げると、ひもづけの移って
                // いない別タスクの未表示文まで消えてしまう。新しい
                // 開始文は、呼び出し側が NEW_ROUND を見て積む。
                val queueChanged = withdrawUndisplayedApprovalStart(
                    match.key, browserAction = true
                )
                browserActionRequests.remove(match.key)
                browserActionRequests[
                    browserActionKeyOf(requestId, knownTaskId)
                ] = BrowserActionRequest(
                    requestId, knownTaskId, startedAtMs, notificationKey
                )
                syncPendingBrowserActionIds()
                refreshEffect()
                refreshAnimState()
                return BrowserActionRegisterOutcome(
                    BrowserActionRegisterResult.NEW_ROUND, queueChanged
                )
            }
            // 同じ回: 開始時刻は進めない（不明な場合だけ今回の値で
            // 埋める）。開始通知キーが未記録なら今回のキーを採用し、
            // 以後の同一性判定に使えるようにする。
            val knownStartMs =
                if (stored.startedAtMs > 0L) stored.startedAtMs
                else effectiveStartMs
            val knownNotificationKey =
                stored.startNotificationKey ?: notificationKey
            val newKey = browserActionKeyOf(requestId, knownTaskId)
            if (newKey != match.key ||
                knownStartMs != stored.startedAtMs ||
                knownNotificationKey != stored.startNotificationKey
            ) {
                browserActionRequests.remove(match.key)
                browserActionRequests[newKey] =
                    BrowserActionRequest(
                        requestId, knownTaskId, knownStartMs,
                        knownNotificationKey
                    )
                syncPendingBrowserActionIds()
                // v3.9.22 レビュー7回目修正（subtask 1111、P2-1・
                // 988/989）: キーの繰り上げに合わせて、吹き出しに
                // 積まれた開始文のひもづけも旧キーから新キーへ移す。
                relinkBrowserActionStartTexts(match.key, newKey)
            }
            return BrowserActionRegisterOutcome(
                BrowserActionRegisterResult.SAME_ROUND, false
            )
        }
        // v3.9.22 レビュー11回目修正（subtask 1136、P1・988/989）:
        // 新規登録の前に、復元経路と同じ受理判定（解決済み照合）を
        // 通す。開始 K1/100 → 解決200 の後、削除を挟まない同じ
        // 通知の更新 K1/300 がライブで届くと、従来は照合を通らず
        // 「NEW」として登録され、解決済みの要求が復活してグロー
        // が再点灯していた。登録中の回の更新は上の一致処理で扱わ
        // れるため、ここへ来る開始は未登録のものだけであり、解決
        // 済みの旧通知からの開始は棄却する。削除後に確認できた
        // 正当な再投稿は、照合側の削除→再投稿の素通りで受理され
        // る（isBrowserActionAlreadyResolved の冒頭の判定）。
        if (isBrowserActionAlreadyResolved(
                requestId, taskId, startedAtMs, notificationKey
            )
        ) {
            return BrowserActionRegisterOutcome(
                BrowserActionRegisterResult.REJECTED, false
            )
        }
        // 新規登録: このキーに対する削除の記録は、今回の登録が
        // 「削除された版より新しい投稿」の受理である時だけ消費
        // する（v3.9.22 レビュー9回目修正、subtask 1124、P1・
        // 988/989）。古い版の復元で登録された場合は記録を残し、
        // 後から届く本物の再投稿を見分けられるようにする。通常の
        // 新しい回の登録は投稿時刻が削除された版より新しいため、
        // 従来どおり消費され、次の投稿へは持ち越されない。
        if (notificationKey != null &&
            isRemovedBrowserActionRepost(
                notificationKey, effectiveStartMs
            )
        ) {
            removedBrowserActionPosts.remove(notificationKey)
        }
        browserActionRequests[browserActionKeyOf(requestId, taskId)] =
            BrowserActionRequest(
                requestId, taskId, effectiveStartMs, notificationKey
            )
        syncPendingBrowserActionIds()
        refreshEffect()
        refreshAnimState()
        return BrowserActionRegisterOutcome(
            BrowserActionRegisterResult.NEW, false
        )
    }

    /**
     * v3.9.22 再レビュー修正: 複合キーで1件解除する。未表示の開始文の
     * 取り下げも同じキーで照合する。解除したら墓標を残す。
     * 戻り値は吹き出しキューが変わったか。
     * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
     * resolvedAtMs は解除の根拠になった通知の投稿時刻（手動解除は
     * 操作時刻）。墓標にはこの時刻が入り、開始通知の投稿時刻との
     * 照合（isBrowserActionAlreadyResolved）で、解除より後に始まった
     * 要求の復元を弾かなくなる。
     */
    private fun resolveBrowserActionEntry(
        key: String, resolvedAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        val removed = browserActionRequests.remove(key) ?: return false
        // v3.9.22 レビュー7回目修正（subtask 1111、P1-1・988/989）:
        // 墓標には、解決した回を開始した通知のキーと元の開始時刻も
        // 持たせる。復元で開始通知を読み直す時、その投稿時刻は最後
        // の更新時刻であり、解決時刻より新しく見えることがある。
        // キーで同じ回と突き合わせるための情報がこちら。
        recordResolvedBrowserAction(
            removed.requestId, removed.taskId, resolvedAtMs,
            removed.startNotificationKey, removed.startedAtMs
        )
        // v3.9.22 レビュー8回目修正（subtask 1118、P1-1・988/989）:
        // 削除の記録（removedBrowserActionPosts）はここでは掃除
        // しない。1111 では解除時に印を消していたため、削除が
        // 解決より前に観測されていたケースで、その後の再投稿を
        // 復元で初めて取得した時に「削除→再投稿」の根拠が消えて
        // いて、新しい回を墓標で捨てていた。記録は再投稿の登録
        // で消費される（registerBrowserActionRequest 参照）。
        syncPendingBrowserActionIds()
        // v3.9.22 レビュー7回目修正（subtask 1111、P2-1・988/989）:
        // 取り下げはこの回のキーだけに絞る。キーの繰り上げ時に吹き
        // 出しのひもづけも移すようになったため（relinkBrowserAction
        // StartTexts）、要求ID単独の形での取り下げは不要であり、
        // 残すと別タスクの同ID要求の未表示文まで消えてしまう。
        val queueChanged = withdrawUndisplayedApprovalStart(
            key, browserAction = true
        )
        refreshEffect()
        refreshAnimState()
        if (!hasUrgentAttention()) refreshBubbleTimer()
        // v3.9.22 再レビュー修正（subtask 1079、P2・1050）: 最後の
        // 承認系要求が解けた時点で到着リリースの保留を再評価する
        reevaluatePendingArrivalReleaseOnUrgentCleared()
        return queueChanged
    }

    /**
     * v3.9.22: 要求IDでブラウザ対応必須を解除する（同じ要求IDの
     * エントリをすべて解除する。設定画面の旧経路など、複合キーが
     * 手元に無い場合の受け皿）。
     */
    private fun resolveBrowserActionRequest(requestId: String): Boolean {
        val keys = browserActionRequests.entries
            .filter { it.value.requestId == requestId }
            .map { it.key }
        var queueChanged = false
        for (key in keys) {
            if (resolveBrowserActionEntry(key)) queueChanged = true
        }
        return queueChanged
    }

    /**
     * v3.9.22 レビュー修正（subtask 1076）: 終了タグからの解除。
     * タグにタスクIDがあり、登録済みのタスクIDと食い違う場合は
     * 解除しない（要求IDだけの一致で別タスクの要求を消さない）。
     * v3.9.22 再レビュー修正（subtask 1079）: 同じ要求IDのエントリが
     * 複数ある場合は、タスクIDが一致するもの（またはタスクID不明の
     * もの）だけを対象にする。
     * v3.9.22 再々レビュー修正（subtask 1084、P2・989）: タグに
     * タスクIDが無い場合、従来はその要求IDのエントリをすべて解除
     * していたため、別タスクの同ID要求（T2/R1）まで消えていた。
     * タスクIDなしで解除できるのは候補が一意の時だけに絞り、複数
     * ある場合はタスクID付きの終了タグで特定させる。
     * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
     * resolvedAtMs（ライブ経路では現在時刻、復元経路では終了タグ
     * 通知の投稿時刻）より後に始まった要求は解除しない。
     */
    private fun resolveBrowserActionRequestForEndTag(
        requestId: String, tagTaskId: String?,
        resolvedAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        val candidates = browserActionRequests.entries
            .filter { it.value.requestId == requestId }
        if (candidates.isEmpty()) return false
        if (tagTaskId == null && candidates.size > 1) {
            Log.d(
                "BrowserAction",
                "end tag without task id is ambiguous:" +
                    " id=$requestId count=${candidates.size}"
            )
            return false
        }
        val matched = if (tagTaskId == null) {
            candidates
        } else {
            candidates.filter {
                it.value.taskId == null || it.value.taskId == tagTaskId
            }
        }
        if (matched.isEmpty()) {
            Log.d(
                "BrowserAction",
                "end tag task mismatch: tag=$tagTaskId id=$requestId"
            )
            return false
        }
        val targets = matched.filter {
            it.value.startedAtMs <= 0L || it.value.startedAtMs <= resolvedAtMs
        }
        // v3.9.22 レビュー5回目修正（subtask 1097、P1-1・988/989）:
        // 別の回として残すエントリについても、この終了タグは前の回への
        // 解決として墓標に残す（resolveBrowserActionRequestsForTask と
        // 同じ扱い。前の回の開始が復元で復活しないように）。
        if (resolvedAtMs > 0L) {
            matched.filter { it.value.startedAtMs > resolvedAtMs }
                .forEach {
                    recordResolvedBrowserAction(
                        it.value.requestId, it.value.taskId, resolvedAtMs
                    )
                }
        }
        var queueChanged = false
        for ((key, _) in targets) {
            if (resolveBrowserActionEntry(key, resolvedAtMs)) queueChanged = true
        }
        return queueChanged
    }

    /**
     * v3.9.22: 同じタスクのブラウザ対応必須をすべて解除する（完了・
     * 失敗・再開の信号から）。戻り値は吹き出しキューが変わったか
     * （呼び出し側が表示中の吹き出しを一度だけ同期するため）。
     * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
     * resolvedAtMs（ライブ経路では現在時刻、復元経路では解決通知の
     * 投稿時刻）より後に始まった要求は解除しない。再接続の走査で
     * 「古い完了通知 → 新しい対応必須の開始」の順に残っている場合、
     * 古い完了が新しい要求を消してしまう経路の封鎖。
     */
    private fun resolveBrowserActionRequestsForTask(
        taskId: String, resolvedAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        val keys = browserActionRequests.entries
            .filter {
                it.value.taskId == taskId &&
                    (it.value.startedAtMs <= 0L ||
                        it.value.startedAtMs <= resolvedAtMs)
            }
            .map { it.key }
        // v3.9.22 レビュー5回目修正（subtask 1097、P1-1・988/989）:
        // 開始時刻が解決より新しいエントリは別の回として残すが、この
        // 解決自体は前の回への解決として墓標に残す。残さないと、前の
        // 回の開始通知が後からの復元（isBrowserActionAlreadyResolved
        // の照合）で復活してしまう。
        if (resolvedAtMs > 0L) {
            browserActionRequests.entries
                .filter {
                    it.value.taskId == taskId &&
                        it.value.startedAtMs > resolvedAtMs
                }
                .forEach {
                    recordResolvedBrowserAction(
                        it.value.requestId, it.value.taskId, resolvedAtMs
                    )
                }
        }
        var queueChanged = false
        for (key in keys) {
            if (resolveBrowserActionEntry(key, resolvedAtMs)) queueChanged = true
        }
        return queueChanged
    }

    // --- v3.9.14: 承認待ちの時間切れ解除を廃止（subtask 801、2026-11-21 本人希望） ---
    // v3.9.6（subtask 650）で入れていた開始から120秒の安全側解除は廃止した。
    // 承認待ちのグローは、承認が確認されるまで光り続ける。開始時刻の記録も
    // 安全側解除の予約も、もう持たない。解除は次の3経路だけ:
    // (1) #承認終了タグ（同じ要求ID）(2) 承認待ちの後の通常メッセージ到着
    // (3) 吹き出し／ステータスタップでチャットを開く（確認しに行く操作）。
    // v3.8 の本来の設計（終了タグでだけ解除）へ戻す形になる。

    // --- v3.9.6: 対応待ち（オレンジグロー）の状態 ---
    /** 文面ベースの補助検知（待ち開始の定型文との全文一致、
     *  isWaitingStartText）が成立したら立つ。120秒の期限方式で
     *  管理し、優先順位は最下位（承認＞ブラウザ＞作業中＞対応待ち）。
     *  v3.9.27: 作業中／ブラウザの失効は約30秒（STATUS_EXPIRY_MS）へ
     *  短縮したが、文面ベース対応待ちの期限はこちらで従来どおり。 */
    private var waitingResponseActive = false
    private var waitingDeadlineElapsedMs = 0L

    // --- v3.9.27: 対応待ちタグ経路の状態（subtask 1260） ---
    /** 「#対応待ち <ID>」で登録された ID の集合。文面ベース検知
     *  （waitingResponseActive、120秒タイムアウト）とは独立に保持し、
     *  解除は「#対応待ち終了 <同じID>」だけ。吹き出しの消去や通常
     *  通知の受信では解除しない。残っている ID が1つでもあれば
     *  対応待ちグロー（黄）を出す（優先順位は従来どおり）。 */
    private val waitingTagIds = LinkedHashSet<String>()

    /** v3.9.27 レビュー修正（subtask 1264、P2-3）: 設定画面の
     *  手動解除一覧（pendingWaitingTagIds）へ現在の集合を同期する。 */
    private fun syncPendingWaitingTagIds() {
        pendingWaitingTagIds = waitingTagIds.toList()
    }

    // --- v3.9.6: ブラウザ完了の既読化（subtask 666） ---
    /** 完了表示中でまだ既読になっていないブラウザタスクのキー。 */
    private val pendingBrowserCompletionKeys = LinkedHashSet<String>()
    /** 完了ステータス文（件数まとめ表示用）。空なら完了表示は出ていない。 */
    private var browserCompletionStatusText = ""
    private val browserCompletionReadRunnable = Runnable { markBrowserCompletionsRead() }

    // --- v3.9.22: ステータス小窓の短時間表示（subtask 996） ---
    /**
     * アクション文の小窓を出してよい期限（elapsedRealtime 基準）。
     * 小窓は常駐させず、意味のある状態変化（ブラウザ開始・アクション
     * 文の変化）のときだけ短く出す。同じ文面の再配信・存在確認・
     * 再配置では延長しない。期限が来たら表示要否を再評価し、小窓だけ
     * 消す（ブラウザ作業中そのものは続き、青グローが残る）。完了
     * ステータスの表示・既読化は従来どおり独立の寿命
     * （browserCompletionReadRunnable）で、ここには混ぜない。
     */
    private var browserPeekDeadlineElapsedMs = 0L
    private val browserPeekRunnable = Runnable { syncBrowserTextWindow() }

    // --- v3.9.6: ダウンロード完了の二重表示抑止（subtask 278） ---
    private var lastDownloadName: String? = null
    private var lastDownloadAtMs = 0L

    // --- v3.9.6: 吹き出しの尾（subtask 622） ---
    // v3.9.19: 尾は独立ビュー（ダイヤ）を廃止し、吹き出し窓の背景
    // Drawable が角丸四角と一筆で描く（subtask 928）。
    private var bubbleOutlineDrawable: BubbleOutlineDrawable? = null
    /** v3.9.16: 吹き出しカード本体（尾の帯分の上マージン調整用。subtask 915）。 */
    private var bubbleCardView: View? = null
    // subtask 1909: 1907 で持っていた「尾が先端を倒す向き」の
    // 状態（bubbleTailLeanSign）は廃止した。付け根のずらしを
    // 画面中央からの距離の連続関数にしたため、符号の切替自体が
    // 無くなり、状態を持たなくて済む（尾レビュー指摘2）

    // --- v3.8: 状態エフェクト（仕様書 §57） ---
    /** v3.9.6: 状態エフェクトのグロー描画ビュー（本体窓の子。キャラの
     *  アルファ形状に追随して輪郭を光らせる。旧 EffectMarkView を置換）。 */
    private var glowView: MascotGlowLayout? = null
    /** 現在表示中のエフェクト種別（EFFECT_*）。 */
    private var effectKind = EFFECT_NONE
    /** エフェクトの明滅・脈動アニメーター（種別ごとに張り替える）。 */
    private var effectAnimator: ValueAnimator? = null
    // --- v3.9.25 (subtask 1214): グローの移り変わりのフェード ---
    /** 遷移アニメーター（種別の切替時だけ 300ms 走る）。 */
    private var glowTransitionAnimator: ValueAnimator? = null
    /** 遷移の進み具合（0=旧表示そのまま、1=新表示そのまま）。遷移中でなければ 1。 */
    private var glowTransitionFraction = 1f
    /** 遷移の起点として最後に実際に描いた色・alpha（ARGB の色と 0〜255）。 */
    private var glowFromColor = 0
    private var glowFromAlpha = 0
    /** 最後に実際に描いた色・alpha。次回切替時の起点スナップショットになる。 */
    private var glowCurrentColor = 0
    private var glowCurrentAlpha = 0
    private var glowHasRendered = false
    /** 直近の renderGlow の phase（遷移アニメーター側の再描画で使う）。 */
    private var glowLastPhase = 0f
    private var browserCompletionPlaying = false
    // --- sub 5392: うたた寝グロー ---
    /** 最後に通知が来た壁時計時刻（ms）。0 は未記録（通常の明るさ）。
     *  onCreate で Prefs から復元し、通知到着のたびに更新・永続化する。
     *  暗転の倍率は UtataneGlowLogic が経過時間から決める。 */
    private var lastNotificationAtMs = 0L

    // --- v3.9.28 (subtask 1303): グロー下段4色の交互表示 ---
    /** 下段（青・緑・紫・黄）の回転スケジュール（状態集合と分離した純粋ロジック）。
     *  黄は v3.9.33 (subtask 1363) で上段から下段へ移った。 */
    private val glowSchedule = GlowSchedule()
    /** 回転タイマーの予約が入っているか。 */
    private var glowRotationPending = false
    /** v3.9.28 レビュー修正（P2-1）: 直近に表示した下段の色。
     *  表示色が変わった時だけ2秒枠を始め直すための照合用。 */
    private var lastLowerGlowKind = EFFECT_NONE
    /** 1色あたり約2秒で次の色へ進める回転タイマー。 */
    private val glowRotationRunnable = object : Runnable {
        override fun run() {
            glowRotationPending = false
            if (glowView == null) return
            glowSchedule.advance()
            refreshEffect()
        }
    }

    // --- subtask 1961 (v3.9.43): グロー信号の中継（リレー）読み取り ---
    /** 中継から読んだ信号の ID 集合（kind 別）。ローカルの通知
     *  由来の集合（approvalRequestIds／browserActionRequests／
     *  waitingTagIds）と OR でグローへ反映する。再起動後も中継の
     *  状態が残るため、赤・黄が復元される。解除は書き込み側
     *  （エージェント側の POST active=false）が行い、アプリ側は
     *  中継の応答をそのまま正として置き換える。 */
    private val relayApprovalIds = LinkedHashSet<String>()
    private val relayWaitingIds = LinkedHashSet<String>()
    @Volatile private var glowRelayConfig: RelayCredentials.Config? = null
    // sub3770: 本予備自動切替。glowRelayConfig は現在の宛先、
    // primaryGlowRelayConfig は保存済み設定（主＋予備）。
    // 判定条件は RelayFallbackLogic の冒頭コメントが正。
    @Volatile private var primaryGlowRelayConfig:
        RelayCredentials.Config? = null
    private val relayFallback = RelayFallbackLogic.StateMachine()
    // probe の間隔と切替判定は壁時計ではなく単調時計で数える
    // （v4.0.5 P3。時刻変更で票・probe 間隔が狂わないように）。
    @Volatile private var lastPrimaryProbeElapsedMs = 0L
    @Volatile private var primaryProbeRunning = false
    // 設定変更・切替のたびに進める世代。非同期 probe の古い結果で
    // 新しい設定の宛先を上書きしない（v4.0.5 P3）。
    @Volatile private var relayConfigGeneration = 0L
    /** 読み取りの実行中フラグ（ポーリングの重なり防止）。 */
    private var relayFetchRunning = false
    /** 10秒ポーリング＋起動時照合。取得自体は別スレッドで行い、
     *  結果だけメインスレッドへ戻す（NetworkOnMainThread 回避）。 */
    private val glowRelayPollRunnable = object : Runnable {
        override fun run() {
            if (!screenInteractive || glowRelayConfig == null) return
            fetchGlowRelayState()
            maybeProbePrimaryRelay()
            if (IntercomPrefs.isEnabled(this@MascotService)) IntercomRecorder.prepare(this@MascotService)
            handler.postDelayed(this, GLOW_RELAY_POLL_INTERVAL_MS)
        }
    }

    // --- v3.9.15: 未読メッセージの知らせ（subtask 843、2026-11-21 本人希望） ---
    /** 未読の吹き出しメッセージの件数。吹き出しセッションが終わっても
     *  残り、チャットを開く操作（タップで開く／対象アプリを直接開く）で
     *  だけ 0 になる。吹き出しで読んだだけでは既読にしない（仕様は
     *  noteUnreadMessage／clearUnreadMessages 参照）。プロセス再作成
     *  後も Prefs に残す。 */
    private var unreadMessageCount = 0
    /** 未読がある間の注意引きホップの繰り返し予約。 */
    private val unreadHopRunnable = object : Runnable {
        override fun run() {
            if (unreadMessageCount <= 0) return
            playUnreadHop()
            handler.postDelayed(this, UNREAD_HOP_INTERVAL_MS)
        }
    }

    // 状態の期限は画面のポーリングから独立して管理する。
    private var workingDeadlineElapsedMs = 0L
    private var browserDeadlineElapsedMs = 0L
    private val stateExpiryRunnable = Runnable {
        reconcileStateTimeouts()
        scheduleNextStateExpiry()
    }

    // --- v2.3: 本体の出現・消滅トランジション（フェード）の世代管理と進行フラグ ---
    private var overlayTransitionGen = 0
    private var overlayFadingOut = false

    // --- v3.6.4: 復帰後の小窓再配置の保証（仕様書 §48） ---
    /** 再配置要求の世代。要求のたびに進み、古い世代の実行・保険は無効化される。 */
    private var auxRelayoutGen = 0
    /** 実行済みの世代（pre-draw と保険の両経路が同じ要求を二重実行しないため）。 */
    private var auxRelayoutExecutedGen = 0
    /** レイアウト確定待ちの pre-draw リスナー（解除用に保持する）。 */
    private var auxRelayoutListener: ViewTreeObserver.OnPreDrawListener? = null

    // --- v3.6.6: 隅フリック到達後の小窓最終再配置（仕様書 §50） ---
    /** 隅フリック用の再配置世代（復帰経路用の auxRelayoutGen とは独立に
     *  管理する。新しいスライドの開始・取消し・本体の除去で無効化される）。 */
    private var cornerAuxRelayoutGen = 0
    /** 実行済みの世代（同じ要求が二重実行されないため）。 */
    private var cornerAuxRelayoutExecutedGen = 0

    // --- v3.6.7: 診断ログ（仕様書 §51）。v3.6.8: 可視化は撤去しログのみ残置（§52） ---
    /** 直近の配置計算で得た検証用矩形（visualRect）。実座標ログ用。 */
    private var lastVisualRect: Rect? = null

    // --- v3.6.8: 小窓の配置方向の保持（ヒステリシス用、仕様書 §52） ---
    /** v3.8: 配置計算の通し番号（配置ID）。配置決定と適用後の実座標
     *  ログに同じIDを付け、計算と実表示の対応を追えるようにする
     *  （仕様書 §57、Codex処方項目1）。 */
    private var auxLayoutSeq = 0

    // --- v3.7.0: 画面コンテンツ自動回避（仕様書 §53） ---
    /**
     * 障害物矩形の変化通知を受けるリスナー。障害物が変わったら、
     * 小窓が表示対象のときだけ再配置する（小窓が無いときは方向保持の
     * リセット等が走らないよう、従来経路に任せる）。通知は走査側
     * スレッドから来るため、必ずメインスレッドへ post する。
     */
    private val obstacleListener: () -> Unit = {
        handler.post {
            if (bubbleView != null || browserTextView != null) {
                layoutAuxiliaryWindows("screen-obstacles")
            }
        }
    }

    // --- v2.1: 抑制（対象アプリ前面） ---
    @Volatile
    private var suppressed = false
    private var currentForegroundPkg: String? = null
    // --- v3.9.22: 前面判定の3値化（subtask 1051） ---
    /** 前面判定の結果。イベント未取得は「判定不能」として扱い、
     *  対象アプリ確認後の一時的な判定不能では非表示を維持する。 */
    private enum class FgVerdict { UNKNOWN, TARGET, OTHER }
    private var fgVerdict = FgVerdict.UNKNOWN
    /**
     * v3.9.22 レビュー修正（subtask 1076、Codex先生レビュー P1・1051）:
     * 前面判定の出所と基準時刻。ユーザー補助の即時経路は受信時刻、
     * 使用状況イベントはイベント時刻を基準時刻にし、古い判定で
     * 新しい判定を上書きしない（ユーザー補助が対象アプリを確認して
     * 隠した後に、直前の別アプリの古い ACTIVITY_RESUMED で抑制が
     * 解除される経路の封鎖）。
     */
    private enum class FgSource { NONE, USAGE_STATS, ACCESSIBILITY }
    private var fgVerdictSource = FgSource.NONE
    private var fgVerdictAtMs = 0L
    /** 起動直後、最初の前面判定が済んだか。済むまで本体窓は出さない
     *  （使用状況アクセスがある場合だけ onCreate で false にする）。 */
    private var fgInitialCheckDone = true
    /**
     * ユーザー補助サービスからの前面パッケージ通知（即時経路）。
     * ポーリングより先に届いたら、その時点で判定へ反映する。
     * キーボード（IME）のパッケージは前面の変化として扱わない
     * （キーボードが重なる間は直前のアプリを維持する）。
     */
    private val fgPackageListener: () -> Unit = {
        handler.post {
            val pkg = ForegroundPackageRepository.snapshot()
                ?: return@post
            if (pkg == currentImePackage()) return@post
            // v3.9.22 レビュー修正: 即時経路の判定は受信時刻を基準に
            // 記録し、以後のポーリングではこれより古い使用状況
            // イベントで上書きしない（subtask 1076）
            fgVerdict = verdictFor(pkg)
            fgVerdictSource = FgSource.ACCESSIBILITY
            fgVerdictAtMs = ForegroundPackageRepository.updatedAtMs()
                .takeIf { it > 0 } ?: System.currentTimeMillis()
            if (pkg != currentForegroundPkg) {
                currentForegroundPkg = pkg
                onForegroundChanged(pkg)
            }
            completeInitialForegroundCheck()
        }
    }
    /**
     * v3.9.81 (sub 3357): チャット起動の前面化待ち。
     * ダブルタップで起動要求を出した後、対象アプリが前面になった
     * ことを確認してから通常抑制・既読化・承認解除を行う。
     * 一定時間前面化しなければ表示を維持したまま起動未確認として
     * 診断に残し、吹き出しの自動進行タイマーを再開する
     * （開けなかったのに吹き出しごと消えるのを防ぐ）。
     */
    private var pendingLaunchWatchActive = false
    private var pendingLaunchApprovalReason: String? = null
    private var pendingLaunchDiagnosticBase: String? = null
    // v3.9.87 (sub 3412): 起動要求から前面化確認までの時間と、
    // 起動待ち中の再ダブルタップを無言で捨てないための開始時刻
    private var pendingLaunchStartedElapsedMs = 0L
    private var lastDoubleTapIntervalMs = -1L
    // 期限を過ぎて遅れて前面化した場合に承認解除だけ取り残さない
    // ための猶予保持（レビュー指摘）。猶予内に対象アプリが前面に
    // なれば confirmPendingLaunch が承認解除と診断上書きを行う
    private var lateLaunchApprovalReason: String? = null
    private var lateLaunchDiagnosticBase: String? = null
    private val lateLaunchExpiry = Runnable {
        lateLaunchApprovalReason = null
        lateLaunchDiagnosticBase = null
    }
    // v3.9.98 (sub 3474): contentIntent の send() が正常終了しても
    // 実際には前面化しない場合（消去済み通知の飛び先等）、従来は
    // 4秒待って表示維持になり、開くには連打が要った。前面化が
    // 確認できないまま2.2秒過ぎたら、代替起動（対象アプリを
    // 開く）を1回だけ自動で試す。
    private var pendingLaunchAutoFallback = false
    private var pendingLaunchStartFgPkg: String? = null
    private val launchAutoFallback = Runnable {
        if (!pendingLaunchWatchActive || !pendingLaunchAutoFallback) return@Runnable
        if (isTargetForegroundConfirmed()) { confirmPendingLaunch(); return@Runnable }
        // レビューP1/P2: 画面OFF・前面アプリが起動時から変わった
        // （ユーザーが別へ移った／遅れて開きかけ）場合は代替起動しない
        if (!screenInteractive ||
            (pendingLaunchStartFgPkg != null &&
                currentForegroundPkg != pendingLaunchStartFgPkg)
        ) {
            recordLaunchDiagnostic("自動代替起動を見送り（画面OFFまたは前面変化）")
            return@Runnable
        }
        val base = pendingLaunchDiagnosticBase ?: "起動"
        val approvalReason = pendingLaunchApprovalReason ?: "launch-auto-fallback"
        // 代替起動が失敗しても遅延前面化で承認解除できるよう猶予を移す
        lateLaunchApprovalReason = approvalReason
        lateLaunchDiagnosticBase = base
        handler.removeCallbacks(lateLaunchExpiry)
        handler.postDelayed(lateLaunchExpiry, LATE_LAUNCH_GRACE_MS)
        pendingLaunchWatchActive = false
        pendingLaunchAutoFallback = false
        pendingLaunchApprovalReason = null
        pendingLaunchDiagnosticBase = null
        handler.removeCallbacks(launchWatchTimeout)
        openTargetApp("自動代替起動", approvalReason,
            "$base、前面化未確認のため自動代替起動")
        if (!pendingLaunchWatchActive) refreshBubbleTimer()
    }
    private val launchWatchTimeout = Runnable {
        if (!pendingLaunchWatchActive) return@Runnable
        val base = pendingLaunchDiagnosticBase ?: "起動"
        val approvalReason = pendingLaunchApprovalReason
        pendingLaunchWatchActive = false
        pendingLaunchAutoFallback = false
        pendingLaunchApprovalReason = null
        pendingLaunchDiagnosticBase = null
        if (isTargetForegroundConfirmed()) {
            // 前面化イベントを取りこぼしても判定が確定していれば
            // 確定扱いに倒す（レビュー指摘）
            if (approvalReason != null) clearAllApprovalRequests(approvalReason)
            clearUnreadMessages()
            recordLaunchDiagnostic("$base、結果 期限時点で前面確定、前面化まで ${android.os.SystemClock.elapsedRealtime() - pendingLaunchStartedElapsedMs}ms")
            suppressOverlay()
            return@Runnable
        }
        lateLaunchApprovalReason = approvalReason
        lateLaunchDiagnosticBase = base
        handler.removeCallbacks(lateLaunchExpiry)
        handler.postDelayed(lateLaunchExpiry, LATE_LAUNCH_GRACE_MS)
        recordLaunchDiagnostic("$base、結果 ${LAUNCH_WATCH_TIMEOUT_MS / 1000}秒未確認で表示維持、経過 ${android.os.SystemClock.elapsedRealtime() - pendingLaunchStartedElapsedMs}ms")
        refreshBubbleTimer()
    }
    private var lastPollEventTs = 0L
    private var firstPoll = true
    /** v3.9.19: リスナー健全性チェックの前回実行時刻（単調時計。subtask 936）。 */
    private var lastListenerHealthCheckElapsedMs = 0L
    private val fgPollRunnable = object : Runnable {
        override fun run() {
            if (!screenInteractive) return
            pollForeground()
            handler.postDelayed(this, FG_POLL_INTERVAL_MS)
        }
    }

    // --- v2.1: アニメーション状態 ---
    // v3.0: 旧 MascotMode（IDLE/WORKING の2値）は廃止し、表示状態はプールキー
    // （animPoolKey）で表す。作業中プールかどうかは isWorkingPool() で判定する。
    private var breathingAnimator: AnimatorSet? = null
    // v3.3: 旧 tiltAnimator（animWrap への ObjectAnimator 傾け）は、ドラッグ
    // 演出をバネ方式（tickDragTilt、適用先はキャラ表示スタック）へ置き換えた
    // ため削除した。
    /** 反応ホップのアニメーター（停止できるようフィールド化）。 */
    private var hopAnimator: ValueAnimator? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Volatile private var screenInteractive = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
          try {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> pauseScreenPolling()
                Intent.ACTION_SCREEN_ON -> {
                    if (stopConfirmation?.let { SystemClock.elapsedRealtime() >= it.expiresAt } == true) {
                        clearStopConfirmation()
                    }
                    reconcileStateTimeouts()
                    WalkOutingController.restore(this@MascotService)
                    if (rootView != null && isOverlayShown) {
                        readPlacementInsets()
                        layoutAuxiliaryWindows("screen-on")
                        refreshImeDrivenLayout("screen-on")
                    }
                    resumeScreenPolling()
                }
            }
          } catch (e: Exception) {
            Prefs.recordVoiceException(
                this@MascotService, "screenStateReceiver", e)
          }
        }
    }
    private var screenStateReceiverRegistered = false

    private fun pauseScreenPolling() {
        screenInteractive = false
        handler.removeCallbacks(fgPollRunnable)
        handler.removeCallbacks(glowRelayPollRunnable)
        handler.removeCallbacks(placementInsetsPoll)
        handler.removeCallbacks(gestureInsetsRedispatchPoll)
    }

    private fun resumeScreenPolling() {
        screenInteractive = true
        handler.removeCallbacks(fgPollRunnable)
        handler.post(fgPollRunnable)
        scheduleGlowRelayPolling()
        if (isOverlayShown) {
            startPlacementInsetsPolling()
            startGestureInsetsRedispatchPolling()
        }
    }

    private fun scheduleGlowRelayPolling() {
        handler.removeCallbacks(glowRelayPollRunnable)
        if (screenInteractive && glowRelayConfig != null) handler.post(glowRelayPollRunnable)
    }

    private lateinit var intercomMonitor: IntercomMonitor

    // v3.9.80 (sub 3352): 音声クリップ自動再生（v3.9.85 sub 3384 でスピーカー対応）。
    // ポーリングは画面ON/OFFに依らず VoiceAutoplay 側で回す。
    private var voiceAutoplay: VoiceAutoplay? = null

    private fun showVoiceClipBubble(label: String) {
        // v3.9.88 (sub 3415): 音声クリップのラベルは読み上げ文で、
        // 要約・言い換え・記号除去版のことが多い。v3.9.86 では
        // セッションが無い時だけページにしていたが、クリップが
        // 通知より先に届くとラベルページが先に立ち、後から通知
        // ページが足されて二重になった（文面が一致せず正規化
        // 重複排除もすり抜ける）。ラベルは原則ページにしない。
        // 声だけの知らせでも吹き出しは出さず、診断だけ残す。
        recordBubblePageDiagnostic("voice-label", "not-paged", label.length)
    }
    private var intercomUpdateRegistered = false
    private var lastIntercomConnectionSeq = 0L
    private val intercomUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                if (intent?.action == IntercomRecorder.ACTION_CHANGED) {
                    updateForegroundNotification()
                    showIntercomGoodbye()
                }
            } catch (e: Exception) {
                Prefs.recordVoiceException(
                    this@MascotService, "intercomUpdateReceiver", e)
            }
        }
    }

    private fun showIntercomGoodbye() {
        val state = IntercomRecorder.state
        val connection = state.liveConnection ?: return
        if (connection.seq <= lastIntercomConnectionSeq) return
        lastIntercomConnectionSeq = connection.seq
        if (state.connected != true || !IntercomPrefs.isEnabled(this) ||
            !IntercomPrefs.saysGoodbye(this) || Prefs.isHidden(this) || suppressed || !isOverlayShown
        ) return
        if (!IntercomPrefs.reserveGoodbye(this, connection.stamp)) return
        val text = "いってらっしゃい、ひろむ。ちゃんと帰ってきてね♡"
        if (enqueueBubbleMessage(text, categoryRes = null, interrupt = false, origin = "intercom")) {
            syncBubbleView()
            refreshBubbleTimer()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // sub 4045: 最小通知で即前景化してから残りを初期化する。
        // 初期化途中の例外で前景化期限を逃して落とされないため。
        // 未捕捉例外と前回終了理由も診断へ残す（本文なし）。
        try {
            Prefs.installUncaughtExceptionRecorder(this)
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                this, "installUncaughtRecorder", e)
        }
        recordLastExitInfo()
        // sub 5437: 再起動後も降車表示の期限で消えるよう予約を張り直す。
        try {
            Prefs.transitInfo(this, System.currentTimeMillis())?.let {
                scheduleTransitExpiry(it.expiresAtMs)
            }
        } catch (e: Exception) {
            Prefs.recordVoiceException(this, "transitRestore", e)
        }
        // sub 5439: 次の予定の残り分表示の定期組み立て直しを開始。
        handler.post(nextEventTickRunnable)
        try {
            createChannels()
        } catch (e: Exception) {
            Prefs.recordVoiceException(this, "createChannels", e)
        }
        startForegroundWithNotification()
        try {
            MotionPackDownloader.get(this).start()
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                this, "motionPackDownloaderStart", e)
        }
        isRunning = true
        WalkOutingController.restore(this)
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenStateReceiver, filter)
            }
            screenStateReceiverRegistered = true
        } catch (e: RuntimeException) {
            Log.w("MascotService", "Unable to monitor screen state", e)
        }
        lastIntercomConnectionSeq = IntercomRecorder.state.liveConnection?.seq ?: 0L
        intercomMonitor = IntercomMonitor(this, handler)
        intercomMonitor.start()
        try {
            val intercomFilter = IntentFilter(IntercomRecorder.ACTION_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(intercomUpdateReceiver, intercomFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(intercomUpdateReceiver, intercomFilter)
            }
            intercomUpdateRegistered = true
        } catch (e: Exception) {
            Prefs.recordVoiceException(
                this, "registerIntercomReceiver", e)
        }
        createChannels()
        getSystemService(NotificationManager::class.java)?.cancel(NOTIF_STOPPED_ID)
        // v3.9.15: 未読件数を復元する（subtask 843）。showOverlay 内の
        // refreshEffect が未読グローを再解決し、ホップも再開する。
        unreadMessageCount = Prefs.unreadMessageCount(this)
        if (unreadMessageCount > 0) armUnreadHop()
        // sub 5392: うたた寝グロー用に最後の通知時刻を復元する。
        // 未記録（0）のままなら通常の明るさで始める。
        lastNotificationAtMs = Prefs.lastNotificationAtMs(this)
        // v3.9.95 (sub 3446): 先に接続していたリスナーの他アプリ
        // ライブ通知の状態を、初回の常駐通知へ反映する。
        if (Build.VERSION.SDK_INT >= 36) {
            otherLiveUpdateActive = SpeechListener.otherLiveUpdateCounts()?.active == true
            liveChipService = this
        }
        // 状態に応じたFGS通知で即座にフォアグラウンド化する（遅らせない）
        startForegroundWithNotification()
        if (Prefs.isHidden(this)) {
            showRecallNotification()
            fgInitialCheckDone = true
        } else {
            // v3.9.22 レビュー修正（subtask 1076）: 使用状況アクセスの
            // 有無に依らず、まずユーザー補助のスナップショットを先に
            // 適用してから表示可否を決める。接続時に取得した
            // フォーカス中の窓で初期判定が効くため、対象アプリを
            // 開いたままサービスだけが再起動した場合でも、次の窓
            // イベントまで表示が残る経路が塞がる。
            val snapshotPkg = ForegroundPackageRepository.snapshot()
            if (snapshotPkg != null && snapshotPkg != currentImePackage()) {
                fgVerdict = verdictFor(snapshotPkg)
                fgVerdictSource = FgSource.ACCESSIBILITY
                fgVerdictAtMs = ForegroundPackageRepository.updatedAtMs()
                    .takeIf { it > 0 } ?: System.currentTimeMillis()
                currentForegroundPkg = snapshotPkg
                fgInitialCheckDone = true
                if (fgVerdict == FgVerdict.TARGET) {
                    suppressed = true
                    isSuppressed = true
                    updateForegroundNotification()
                    clearUnreadMessages()
                } else {
                    showOverlay()
                    cancelRecallNotification()
                }
            } else if (hasUsageAccess()) {
                // v3.9.22 (subtask 1051): 最初の前面判定が済むまで窓表示を
                // 待たせる。対象アプリを開いたままサービスだけが再起動した
                // 場合に、判定前に一瞬見えてしまう経路を塞ぐため。判定は
                // 直後に始まるポーリングの初回実行（と、使える場合は
                // ユーザー補助の窓通知）で行い、済んだら
                // completeInitialForegroundCheck が表示を判断する。
                fgInitialCheckDone = false
            } else {
                fgInitialCheckDone = true
                showOverlay()
                cancelRecallNotification()
            }
        }
        lastPollEventTs = System.currentTimeMillis()
        firstPoll = true
        primaryGlowRelayConfig =
            RelayCredentials.read(this, RelayCredentials.Purpose.GLOW)
        glowRelayConfig = primaryGlowRelayConfig
        RelayCredentials.activeGlowConfig = glowRelayConfig
        // 起動直後は予備の残り確認から始める（前回予備で終わった
        // 声・生成側だけ先に戻った声を孤児にしない）。
        relayFallback.reset()
        if (primaryGlowRelayConfig?.standbyConfig() != null) {
            relayFallback.beginDrain()
        }
        RelayCredentials.drainGlowConfig =
            if (relayFallback.drainStandby) {
                primaryGlowRelayConfig?.standbyConfig()
            } else {
                null
            }
        // v3.9.80 (sub 3352): 音声自動再生を開始する。宛先と鍵は
        // グロー中継設定を共用し、設定変更時は pollNow で追随する。
        voiceAutoplay = VoiceAutoplay(
            this, handler, { glowRelayConfig },
            onPlaybackStarted = { label -> showVoiceClipBubble(label) },
            // v3.9.101 (sub 3480): 溜まった音声の確認を常駐
            // （ライブ）通知にも出し、そこから選べるようにする。
            onQueuePromptChanged = {
                handler.post { updateForegroundNotification() }
            },
            drainConfigProvider = { RelayCredentials.drainGlowConfig },
            onDrainEmpty = {
                relayFallback.onStandbyDrained()
                RelayCredentials.drainGlowConfig = null
            },
            standbyConfigProvider = {
                primaryGlowRelayConfig?.standbyConfig()
            },
            requestDrainRearm = {
                // drain 終了後に予備側クリップが処理可能になった
                // 時の再開（v4.0.5 P1-3）。予備中・手動固定・
                // 予備なしでは再開しない。
                val primary = primaryGlowRelayConfig
                val standby = primary?.standbyConfig()
                if (primary == null || standby == null ||
                    relayFallback.mode !=
                    RelayFallbackLogic.Mode.PRIMARY
                ) {
                    null
                } else {
                    relayFallback.beginDrain()
                    RelayCredentials.drainGlowConfig = standby
                    standby
                }
            },
            onPollTick = {
                // 声オフ・条件待ち・画面OFFでも予備中の主復帰
                // probe を駆動する（v4.0.5 P2-2）。
                handler.post { maybeProbePrimaryRelay() }
            },
            onRelayFetchResult = { config, httpCode ->
                handler.post { onRelayFetchResult(config, httpCode) }
            }
        ).also { it.start() }
        if (getSystemService(PowerManager::class.java)?.isInteractive == true) {
            resumeScreenPolling()
        }
        // v3.9.19: 通知リスナーの健全性チェック（subtask 936、933 の
        // 再調査 §3／§6.1 の是正）。アプリ更新や OS 側の切断で
        // リスナーが無言で外れていると通知が1件も届かず、グロー
        // 全種と吹き出しが止まる。起動時点で未接続なら再バインドを
        // 要求する。以後の定期確認は pollForeground に相乗りする。
        SpeechListener.ensureListenerConnection(this)
        // v3.9.22 再々レビュー修正（subtask 1084、P2・988）: リスナーが
        // 先に接続していた場合、接続時の復元走査はサービス未起動で
        // すべて落ちる（notify 系は isRunning で早期リターンする）。
        // サービスが後から起動した場合はこちらから再走査を促し、
        // どちらが後でも有効な通知を一度は照合できるようにする。
        SpeechListener.rescanBrowserActionRequests()
        // v3.7.0: 障害物矩形の変化で小窓を再配置する（仕様書 §53）
        ScreenObstacleRepository.setListener(obstacleListener)
        // v3.9.0: IME矩形（ユーザー補助経由のフォールバック）の変化でも
        // 再配置する（仕様書 §64）
        ImeWindowRepository.setListener(imeRepositoryListener)
        // v3.9.22 (subtask 1051): 前面パッケージの即時経路
        ForegroundPackageRepository.setListener(fgPackageListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // START_STICKY による再作成。ユーザーが明示停止していたら復活しない。
            if (!Prefs.isResidentEnabled(this)) {
                stopSelf()
                return START_NOT_STICKY
            }
            return START_STICKY
        }
        // sub 5401（くろこ先生 #2956 罠1）: getForegroundService の
        // 通知ボタンは、前景化できていない状態で受けると約10秒後に
        // 「前景にならなかった」で落ちる。操作の前に前景化を試す。
        if (VoiceAutoplayLogic.shouldEnsureForegroundBeforeButtonAction(
                intent.action in FOREGROUND_BUTTON_ACTIONS,
                foregroundStarted)
        ) {
            startForegroundWithNotification("button")
        }
        when (intent.action) {
            ACTION_SHOW_SPEECH -> {
                // sub 5392: 通知到着でうたた寝の暗転を解く（飛び起きる）。
                noteNotificationArrival()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val body = intent.getStringExtra(EXTRA_BODY).orEmpty()
                // v3.7.2: 分類結果は SpeechListener から extra で受け取る。
                // 付いていない経路（テスト表示等）ではここで分類する。
                val kind = if (intent.hasExtra(EXTRA_KIND)) {
                    intent.getIntExtra(EXTRA_KIND, KIND_NORMAL)
                } else {
                    classifyNotification(title, body)
                }
                // sub 5437: 通常メッセージの乗り換え・降車案内だけから
                // 降りる駅＋時刻を拾いライブ表示へ（承認系等では拾わない）。
                if (kind == KIND_NORMAL) {
                    TransitChipLogic.parse(
                        body, System.currentTimeMillis()
                    )?.let { info ->
                        Prefs.setTransitInfo(this, info)
                        scheduleTransitExpiry(info.expiresAtMs)
                        updateForegroundNotification()
                    }
                }
                handleSpeech(
                    title, body, kind,
                    intent.getStringExtra(EXTRA_TASK_ID),
                    // v3.9.22 レビュー4回目修正（subtask 1092、P1・988）:
                    // ライブ経路でも開始通知の投稿時刻を渡す。登録時の
                    // 開始時刻が常に通知の投稿時刻になり、再接続の走査
                    // と同じ時系列で照合できる（登録時刻で埋めると、
                    // 復元時に古い投稿時刻で補正する経路が残り、開始
                    // 時刻の巻き戻しが起きていた）。
                    intent.getLongExtra(EXTRA_POST_TIME, 0L),
                    // v3.9.22 レビュー6回目修正（subtask 1103、P1・
                    // 988/989）: 開始を届けた通知のキーも渡す（回の
                    // 同一性判定用）
                    intent.getStringExtra(EXTRA_NOTIFICATION_KEY),
                    // v3.9.27 レビュー修正（subtask 1264、P2-2）:
                    // 分類専用の文面（承認バナーの検知だけに使う）
                    intent.getStringExtra(EXTRA_CLASSIFY_BODY),
                    // v3.9.76 (sub 3295): 通知タップ時の飛び先
                    contentIntentExtra(intent)
                )
            }
            ACTION_CLEAR_LOCAL_WAITING -> {
                // v3.9.27 レビュー修正（subtask 1264、P2-3）: 設定
                // 画面からの対応待ちタグの手動解除（非常口）。通常の
                // 解除は同じ ID の終了タグだけ。自動失効・タイム
                // アウトでの解除は入れない（本人の確定仕様: 終了
                // タグが届くまで光り続ける）。
                val waitingId = intent.getStringExtra(EXTRA_WAITING_ID)
                if (waitingId != null && waitingTagIds.remove(waitingId)) {
                    syncPendingWaitingTagIds()
                    refreshEffect()
                    refreshAnimState()
                }
            }
            ACTION_NOTIFICATION_REMOVED -> {
                // 対象アプリの通知が消えたら作業中表示を解除する（処理完了の目安）。
                // ★v2.4: 機能2で自分が消した通知は SpeechListener 側で消費され、
                // ここには届かない。届くのは外部要因の消滅だけ。
                // ★v2.4.2: SpeechListener 側で「処理中系の通知がまだアクティブに
                // 残っている」場合はここへ転送されず、代わりに ACTION_WORKING_ALIVE が来る。
                // ★v3.0: ブラウザカードも残っていないことが SpeechListener 側で
                // 確認済みの経路なので、ブラウザ状態もあわせて解除する。
                // ★v3.6.4: 削除の種別ごとに独立解除する方式へ移行したため、
                // この一括解除は「削除された通知を分類できなかった場合」の
                // フォールバック専用になった（SpeechListener 側のコメント参照）。
                // ★v3.8: 一括解除は共通処理へ集約した（仕様書 §57）。
                clearAllStatesForRemoval()
            }
            ACTION_WORKING_REMOVED -> {
                // v3.6.4: ステータス通知が消え、他のステータス通知も残って
                // いないことを SpeechListener が確認済み。作業中状態だけを
                // 解除し、ブラウザ状態には触らない（種別ごとの独立解除）。
                clearWorkingStatus()
            }
            ACTION_BROWSER_REMOVED -> {
                // v3.6.4: ブラウザカードが消え、他のブラウザカードも残って
                // いないことを SpeechListener が確認済み。ブラウザ状態だけを
                // 解除する。作業中状態が生きていれば、表示は作業中へ戻る。
                clearBrowserStatus()
            }
            ACTION_BROWSER_COMPLETED -> {
                // sub 5392: 完了通知も通知到着としてうたた寝を解く。
                noteNotificationArrival()
                // v3.9.22 (subtask 989): 完了したタスクのブラウザ対応
                // 必須は、完了演出の可否を判定する前に解除する（別の
                // 要対応が残る間は色が優先され、ホップは出ない）。
                // v3.9.22 レビュー修正（subtask 1076）: 一括解除で未表示の
                // 開始文を取り下げたら、表示中の吹き出しを一度だけ同期する。
                // v3.9.22 レビュー4回目修正（subtask 1092、P2・989）:
                // 解除の照合には完了通知の投稿時刻を使う。処理時刻（現在
                // 時刻）で照合すると、完了通知の投稿後に始まった新しい
                // 要求まで、サービス側の処理が遅れた分だけ巻き込んで
                // 解除し得た。投稿時刻が無い経路（旧呼び出し）は従来
                // どおり現在時刻で照合する。
                val completedTaskKey = intent.getStringExtra(EXTRA_TASK_KEY)
                val completedTaskId = completedTaskKey
                    ?.takeIf { it.startsWith("task:") }
                    ?.substringAfterLast(':')
                val completedAtMs = intent.getLongExtra(EXTRA_POST_TIME, 0L)
                    .takeIf { it > 0L } ?: System.currentTimeMillis()
                if (completedTaskId != null &&
                    resolveBrowserActionRequestsForTask(
                        completedTaskId, completedAtMs
                    ) &&
                    isOverlayShown
                ) {
                    syncBubbleView()
                }
                // 別のブラウザカードが残っていれば、その作業を表示し続ける。
                if (intent.hasExtra(EXTRA_BROWSER_TEXT)) {
                    val remaining = intent.getStringExtra(EXTRA_BROWSER_TEXT).orEmpty()
                    if (remaining.isEmpty()) clearBrowserStatus() else updateBrowserStatus(remaining)
                }
                // v3.9.6: 既読化（subtask 666）。既読済みタスクは再表示
                // しない。未読なら完了ステータスを出し、表示時間を満了
                // したら一括で既読にする（既読は SharedPrefs に永続化）。
                val taskKey = intent.getStringExtra(EXTRA_TASK_KEY)
                val alreadyRead = taskKey != null &&
                    Prefs.readBrowserTaskIds(this).contains(taskKey)
                if (!alreadyRead && (taskKey == null || pendingBrowserCompletionKeys.add(taskKey))) {
                    showBrowserCompletionStatus()
                    playBrowserCompletion()
                }
            }
            ACTION_BROWSER_ACTION_RESOLVED -> {
                // v3.9.22 (subtask 989): 同じタスクの失敗・再開の信号。
                // そのタスクのブラウザ対応必須だけを解除する。
                // v3.9.22 レビュー修正（subtask 1076）: 一括解除で未表示の
                // 開始文を取り下げたら、表示中の吹き出しを一度だけ同期する。
                // v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
                // 解決通知の投稿時刻が渡ってくる。その時刻より後に
                // 始まった要求は解除しない（古い完了通知が新しい要求を
                // 消さない）。subtask 1092 でライブ経路でも投稿時刻を
                // 渡すようにした。時刻なしの経路だけ現在時刻で解除する。
                val resolvedTaskId = intent.getStringExtra(EXTRA_TASK_KEY)
                    ?.takeIf { it.startsWith("task:") }
                    ?.substringAfterLast(':')
                val resolvedAtMs = intent.getLongExtra(EXTRA_POST_TIME, 0L)
                    .takeIf { it > 0L } ?: System.currentTimeMillis()
                if (resolvedTaskId != null &&
                    resolveBrowserActionRequestsForTask(
                        resolvedTaskId, resolvedAtMs
                    ) &&
                    isOverlayShown
                ) {
                    syncBubbleView()
                }
            }
            ACTION_BROWSER_ACTION_RESTORED -> {
                // v3.9.22 レビュー修正（subtask 1076）: リスナー再接続時に
                // 残っていた対応必須通知からの復元。登録だけ行い、到着
                // 演出（吹き出し割り込み・ホップ）は出さない。
                // v3.9.22 再レビュー修正（subtask 1079、P2・988）: 解決
                // 済みの墓標と投稿時刻で照合し、解決済みの要求は復活
                // させない（手動解除など、解決通知が通知欄に残らない
                // 解除も含む）。
                // v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
                // 開始通知の投稿時刻を要求の開始時刻として登録する。
                // 解除側の時系列照合（解除より後に始まった要求は消さ
                // ない）の基準になる。
                val restoredId = intent.getStringExtra(EXTRA_REQUEST_ID)
                if (restoredId != null) {
                    val restoredTaskId = intent.getStringExtra(EXTRA_TASK_ID)
                    val postTime = intent.getLongExtra(EXTRA_POST_TIME, 0L)
                    // v3.9.22 レビュー7回目修正（subtask 1111、P1-1・
                    // 988/989）: 照合には復元元の通知のキーも渡す。墓標
                    // に残した「解決した回を開始した通知のキー」と一致
                    // すれば、その開始は更新時刻が解決時刻より新しく
                    // 見えても解決済みの回そのものとして弾く。
                    val restoredKey =
                        intent.getStringExtra(EXTRA_NOTIFICATION_KEY)
                    // v3.9.22 レビュー12回目修正（subtask 1142、P1・
                    // 988/989）: 復元側の事前照合（isBrowserAction
                    // AlreadyResolved）を外し、受理判定を登録処理へ
                    // 一本化した。事前照合は「登録済みの要求があるか」
                    // を見ないため、旧回を解決→削除→同じキーで
                    // タスクIDなしの新しい回を登録済み、という状態で
                    // タスクIDつきの同じ通知を復元すると、墓標のキー
                    // 一致で登録処理へ届かず、タスクIDが補完されない
                    // まま、そのタスクの完了でも解除されなかった。
                    // 登録処理は、登録中の回への再通知ならタスクIDの
                    // 補完まで行い、未登録で解決済みの開始は内部の
                    // 照合で棄却する（1136 でライブ経路と共通化済み）。
                    // v3.9.22 レビュー6回目修正（subtask 1103、
                    // P1・988/989）: 復元元の通知のキーも渡す
                    // （回の同一性判定用）
                    // v3.9.22 レビュー7回目修正（subtask 1111、
                    // P2-1・988/989）: 登録で旧回の未表示文が取り
                    // 下げられた場合は、本文の追加が無くても表示中
                    // の吹き出しを一度同期する。
                    val outcome = registerBrowserActionRequest(
                        restoredId, restoredTaskId, postTime, restoredKey
                    )
                    if (outcome.result ==
                        BrowserActionRegisterResult.REJECTED
                    ) {
                        Log.d(
                            "BrowserAction",
                            "skip restore of resolved request" +
                                " id=$restoredId task=$restoredTaskId"
                        )
                    }
                    if (outcome.queueChanged && isOverlayShown) {
                        syncBubbleView()
                    }
                }
            }
            ACTION_BROWSER_ACTION_KEY_REMOVED -> {
                // v3.9.22 レビュー7回目修正（subtask 1111、P1-2・
                // 988/989）: 開始通知の削除を記録する。同じキーの
                // 再投稿が来たら、新しい回として扱うための印になる
                // （noteBrowserActionNotificationRemoved 参照）。
                // v3.9.22 レビュー8回目修正（subtask 1118、P1-1）:
                // 記録は解決済みの回を開始した通知の削除も対象に
                // なり、解除後も保持される（同関数のコメント参照）。
                // v3.9.22 レビュー9回目修正（subtask 1124、P1）:
                // 削除された版の投稿時刻も渡す（古い版の復元と
                // 本物の再投稿を時刻で見分けるため）。
                noteBrowserActionNotificationRemoved(
                    intent.getStringExtra(EXTRA_NOTIFICATION_KEY),
                    intent.getLongExtra(EXTRA_POST_TIME, 0L)
                )
            }
            ACTION_BROWSER_ACTION_END_TAG -> {
                // v3.9.22 レビュー修正（subtask 1076）: リスナー再接続時に
                // 残っていた明示的な終了タグとの照合。タスクIDも照合する。
                // v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
                // 終了タグ通知の投稿時刻も渡し、その時刻より後に始まった
                // 要求は解除しない。
                val endId = intent.getStringExtra(EXTRA_REQUEST_ID)
                if (endId != null) {
                    val endResolvedAtMs =
                        intent.getLongExtra(EXTRA_POST_TIME, 0L)
                            .takeIf { it > 0L } ?: System.currentTimeMillis()
                    val queueChanged = resolveBrowserActionRequestForEndTag(
                        endId, intent.getStringExtra(EXTRA_TASK_ID),
                        endResolvedAtMs
                    )
                    if (queueChanged && isOverlayShown) syncBubbleView()
                }
            }
            ACTION_CLEAR_LOCAL_APPROVAL -> {
                // v3.9.22: 設定画面からの手動解除は、ブラウザ対応必須の
                // 要求も対象にする（終了信号が得られない場合の受け皿）
                // v3.9.22 レビュー修正（subtask 1076）: 解除対象の種別を
                // extra で受け取り、承認とブラウザ対応必須で同じ要求IDが
                // 来ても混線しない。種別なし（旧経路）は従来どおり
                // 承認を先に引く。
                val id = intent.getStringExtra(EXTRA_APPROVAL_ID)
                val clearKind = intent.getIntExtra(
                    EXTRA_CLEAR_KIND, CLEAR_KIND_UNSPECIFIED
                )
                if (id != null) {
                    val tryApproval = clearKind != CLEAR_KIND_BROWSER_ACTION
                    val tryBrowser = clearKind != CLEAR_KIND_APPROVAL
                    var handled = false
                    if (tryApproval && id in approvalRequestIds) {
                        val queueChanged = resolveApprovalRequest(id)
                        if (queueChanged && isOverlayShown) syncBubbleView()
                        handled = true
                    }
                    if (!handled && tryBrowser) {
                        // v3.9.22 再レビュー修正（subtask 1079）: 設定の
                        // 解除一覧からは複合キーが渡ってくるため、まず
                        // キーで引き、無ければ要求IDで引く（旧経路）。
                        val queueChanged = if (id in browserActionRequests) {
                            resolveBrowserActionEntry(id)
                        } else {
                            resolveBrowserActionRequest(id)
                        }
                        if (queueChanged && isOverlayShown) syncBubbleView()
                    }
                }
            }
            ACTION_WORKING_ALIVE -> {
                // v2.4.2: SpeechListener がアクティブ通知の中に処理中系の通知を
                // 確認した（存在ベースの維持）。作業中状態を最新化し、解除タイマーを
                // 張り直す。作業中表示が長作業の途中で消えないようにするための経路。
                updateWorkingStatus()
            }
            ACTION_BROWSER_ALIVE -> {
                // v3.0: SpeechListener がアクティブ通知の中にブラウザカードを
                // 確認した（存在ベースの維持）。ブラウザ状態とアクション文を
                // 最新化し、解除タイマーを張り直す。
                updateBrowserStatus(intent.getStringExtra(EXTRA_BROWSER_TEXT).orEmpty())
            }
            ACTION_UPDATE_SIZE -> applyMascotSize()
            ACTION_REFRESH_INTERCOM -> {
                intercomMonitor.refresh()
                updateForegroundNotification()
            }
            ACTION_REFRESH_GLOW_RELAY -> {
                val previous = primaryGlowRelayConfig
                val saved = RelayCredentials.read(this, RelayCredentials.Purpose.GLOW)
                if (saved?.url?.toExternalForm() != previous?.url?.toExternalForm() ||
                    saved?.key != previous?.key ||
                    saved?.standbyUrl?.toExternalForm() !=
                        previous?.standbyUrl?.toExternalForm() ||
                    saved?.autoFailover != previous?.autoFailover
                ) {
                    // 設定が変わったら主からやり直し、予備の残り
                    // 確認も最初から行う。
                    relayConfigGeneration++
                    primaryGlowRelayConfig = saved
                    relayFallback.reset()
                    if (saved?.standbyConfig() != null) {
                        relayFallback.beginDrain()
                    }
                    glowRelayConfig = saved
                    RelayCredentials.activeGlowConfig = saved
                    RelayCredentials.drainGlowConfig =
                        if (relayFallback.drainStandby) {
                            saved?.standbyConfig()
                        } else {
                            null
                        }
                    applyGlowRelayState(emptySet<String>() to emptySet())
                    scheduleGlowRelayPolling()
                }
                voiceAutoplay?.pollNow()
            }
            ACTION_REFRESH_VOICE_AUTOPLAY -> {
                // sub 4060: ドライブ開始・自動開始オン・設定画面表示
                // など、設定変更の通知で前面サービスの種別も付け直す。
                // 通知の差し替えだけでは location 種別は後付けできない。
                startForegroundWithNotification("settings-refresh")
                voiceAutoplay?.settingsChanged()
                updateForegroundNotification()
            }
            // v3.9.82 (sub 3362): 常駐通知の声ボタン。
            // v3.9.85 (sub 3384): スピーカー→イヤホンだけ→オフ の3状態循環。
            ACTION_TOGGLE_VOICE -> {
                val current = VoiceAutoplayLogic.voiceMode(
                    Prefs.isVoiceAutoplayEnabled(this),
                    Prefs.isVoiceEarphonesOnly(this)
                )
                val (enabled, earphonesOnly) = VoiceAutoplayLogic.voiceModePrefs(
                    VoiceAutoplayLogic.nextVoiceMode(current)
                )
                Prefs.setVoiceAutoplayEnabled(this, enabled)
                Prefs.setVoiceEarphonesOnly(this, earphonesOnly)
                voiceAutoplay?.settingsChanged()
                updateForegroundNotification()
            }
            ACTION_VOICE_ABORT -> voiceAutoplay?.handleAbort()
            // sub 5394: 要約を終わる（再開しない。通常キューへ戻る）。
            ACTION_VOICE_END_SUMMARY -> {
                voiceAutoplay?.handleEndSummary()
                updateForegroundNotification()
            }
            // sub 5142: 画面スリープ中の起床アラーム保険。
            // 常駐を止めた後に残ったアラームで復活しない。
            ACTION_VOICE_POLL_WAKEUP -> {
                if (Prefs.isResidentEnabled(this)) {
                    voiceAutoplay?.onPollWakeupAlarm()
                } else {
                    stopSelf()
                }
            }
            ACTION_VOICE_PAUSE_TOGGLE -> {
                // 設定画面からは希望値付き、通知ボタンは反転。
                if (intent.hasExtra(EXTRA_VOICE_PAUSED)) {
                    voiceAutoplay?.setManualPaused(
                        intent.getBooleanExtra(
                            EXTRA_VOICE_PAUSED, false))
                } else {
                    voiceAutoplay?.handleManualPauseToggle()
                }
                updateForegroundNotification()
            }
            ACTION_EARPHONE_QUEUE_PLAY,
            ACTION_EARPHONE_QUEUE_HOLD,
            ACTION_EARPHONE_QUEUE_SUMMARY,
            ACTION_EARPHONE_QUEUE_DISCARD -> {
                val answer = when (intent.action) {
                    ACTION_EARPHONE_QUEUE_PLAY -> "play"
                    ACTION_EARPHONE_QUEUE_HOLD -> "hold"
                    ACTION_EARPHONE_QUEUE_SUMMARY -> "summary"
                    else -> "discard"
                }
                voiceAutoplay?.handleQueuePromptAnswer(
                    answer,
                    intent.getStringExtra(EXTRA_EARPHONE_SERVICE_DATE)
                )
            }
            ACTION_REFRESH_TOP_FADE -> updateTopFade()
            // v3.9.63 (sub 2206): 表示中の吹き出しにも選択を反映する。
            ACTION_REFRESH_BUBBLE_TOUCH -> {
                updateBubbleTouchMode()
                syncBubbleStrip()
            }
            ACTION_REFRESH_AVOIDANCE -> {
                // v3.7.0: 設定画面で「画面のボタン等を避ける」トグルが
                // 変わった（仕様書 §53）。OFF なら障害物を即座に捨て、
                // ON/OFF どちらの場合も現在の設定で小窓を再配置する。
                if (!Prefs.isScreenAvoidanceEnabled(this)) {
                    ScreenObstacleRepository.clear()
                }
                layoutAuxiliaryWindows("avoidance-toggle")
            }
            ACTION_HIDE -> hideOverlayInternal()
            ACTION_SHOW -> showOverlayInternal()
            ACTION_TOGGLE -> {
                if (Prefs.isHidden(this)) showOverlayInternal() else hideOverlayInternal()
            }
            ACTION_STOP -> requestStopConfirmation(
                intent.getIntExtra(EXTRA_NOTIFICATION_ID, NOTIF_FGS_ID)
            )
            ACTION_CONFIRM_STOP, ACTION_CANCEL_STOP -> {
                val confirmation = stopConfirmation
                if (confirmation != null && intent.data?.lastPathSegment == confirmation.token) {
                    val confirmed = intent.action == ACTION_CONFIRM_STOP &&
                        SystemClock.elapsedRealtime() < confirmation.expiresAt
                    clearStopConfirmation(restore = !confirmed)
                    if (confirmed) stopCompletely()
                }
            }
            ACTION_RESET_POSITION -> {
                val home = Prefs.homeCorner(this)
                // v3.9.63 (sub 2206): 設定からの位置リセットでも端から出す。
                edgePeekCorner = -1
                Prefs.setEdgePeekCorner(this, -1)
                if (rootView != null && positionInitialized) {
                    slideToCorner(home)
                } else {
                    cornerId = home
                    Prefs.setCornerId(this, home)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceDestroyed = true
        // v3.9.95 (sub 3446): 終了したサービスへチップ復帰を届けない。
        if (liveChipService === this) liveChipService = null
        handler.removeCallbacks(restoreLiveChip)
        handler.removeCallbacks(transitExpiryRunnable)
        handler.removeCallbacks(nextEventTickRunnable)
        // v3.7.0: 障害物リスナーを解除する（仕様書 §53）
        ScreenObstacleRepository.setListener(null)
        // v3.9.0: IME矩形リスナーも解除する（仕様書 §64）
        ImeWindowRepository.setListener(null)
        // v3.9.22 (subtask 1051): 前面パッケージの即時経路も解除する
        ForegroundPackageRepository.setListener(null)
        handler.removeCallbacks(launchWatchTimeout)
        handler.removeCallbacks(launchAutoFallback)
        handler.removeCallbacks(lateLaunchExpiry)
        if (screenStateReceiverRegistered) {
            try {
                unregisterReceiver(screenStateReceiver)
            } catch (_: Exception) {
            }
            screenStateReceiverRegistered = false
        }
        DeviceTts.shutdown(this)
        voiceAutoplay?.stop()
        voiceAutoplay = null
        // v4.0.5 P2-4: 停止時に保持中の宛先を消す。設定を消した
        // 後も古い宛先へ鍵と通知本文が送られないようにする。
        RelayCredentials.activeGlowConfig = null
        RelayCredentials.drainGlowConfig = null
        intercomMonitor.stop()
        if (intercomUpdateRegistered) {
            unregisterReceiver(intercomUpdateReceiver)
            intercomUpdateRegistered = false
        }
        // v3.6.0: 隅フリックのスライド移動が残っていたら止める
        cancelCornerSlide()
        // v3.6.1: 半透明化の遷移も止める
        cancelTopFade()
        pauseScreenPolling()
        // v3.9.15: 未読ホップの繰り返しも止める（subtask 843）
        handler.removeCallbacks(unreadHopRunnable)
        // v3.8: 吹き出しタイマーも止める（セッション状態は removeBubbleView が畳む）
        disarmBubbleTimer()
        handler.removeCallbacks(stateExpiryRunnable)
        clearStopConfirmation(restore = false)
        handler.removeCallbacks(browserCompletionReadRunnable)
        // v3.9.22 (subtask 996): 小窓の短時間表示の予約も止める
        handler.removeCallbacks(browserPeekRunnable)
        pendingApprovalIds = emptyList()
        pendingBrowserActionIds = emptyList()
        // v3.0: 素材デコード用スレッドを畳む（保留中のデコード結果は世代管理で
        // 破棄されるため、ここでは新規投入を止めるだけでよい）
        animGen++
        decodeExecutor?.shutdownNow()
        decodeExecutor = null
        stopBreathing()
        removeOverlayView()
        isRunning = false
        isSuppressed = false
        isOverlayShown = false
        super.onDestroy()
    }

    /** 回転・表示サイズ変更では、確定済みの隅を新しい画面で再配置する。
     *  v3.9.6: 小窓の矩形もこのタイミングで再計算して配置し直す
     *  （subtask 281。一番上での被りの原因だった古い矩形の残留対策）。 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (rootView == null) return
        cancelCornerSlide()
        lastInsetSafeAreas = null
        bottomGestureInsetPx = 0
        readPlacementInsets()
        val displayCorner = currentCorner()
        // subtask 1751: 回転直後は論理座標が旧画面の範囲のまま残って
        // いることがある。その座標から補間を始めると、最初のフレーム
        // のクランプで新画面の端まで跳んで見えるため、新画面の範囲内
        // へクランプした現在位置を始点として確定してからスライドを
        // 始める（Codex先生レビュー subtask 1750 の指摘3）。
        if (positionInitialized) moveOverlayTo(logicalX, logicalY)
        // subtask 1622: 回転後の元の隅への置き直しも、スワイプ時と同じ
        // スライド経路で滑らかに戻す（従来は moveOverlayTo の瞬間移動
        // だった）。表示中の窓の再配置なので即時配置ではなく
        // slideToCorner を使う。時間は v3.9.6 の体感（180〜340ms）。
        // subtask 1751: 消滅フェード中はスライドを開始しない（従来の
        // 開始条件は rootView の有無だけだった）。
        if (!overlayFadingOut) {
            slideToCorner(displayCorner, horizontalFirst = false)
        }
        layoutAuxiliaryWindows("config-changed")
    }

    /** v3.9.76 (sub 3295): Intent extra から通知の飛び先を取り出す。 */
    private fun contentIntentExtra(intent: Intent): PendingIntent? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(
                    EXTRA_CONTENT_INTENT, PendingIntent::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_CONTENT_INTENT)
            }
        } catch (_: Exception) {
            null
        }

    // ---------- 吹き出しの入口（v2.1で退避・抑制・停止の扱いを変更） ----------

    /**
     * 通知テキストの処理。
     * - 停止中: ここには来ない（showSpeech 側で resident_enabled を見て抑止）。
     * - 退避中: 再表示しない。呼び戻し通知の文面に内容を反映するだけ。
     * - 抑制中: ユーザーは対象アプリを直接見ているので吹き出しは出さない。状態だけ更新。
     * - 表示中: 通常の通知は吹き出し表示。状態系の通知（純粋な処理中通知）は吹き出しに出さず、
     *   作業中アニメーションへの切替だけに使う（v2.5。v2.4 の文字チップ、v2.4.2〜v2.4.5 の
     *   ドット/ハートはいずれも廃止済み）。
     * 状態の更新・解除は updateWorkingStatus / clearWorkingStatus が担い、
     * 素材アニメーションの切替（WORKING）はその状態に連動する。
     * ★v2.4.2: 状態判定は companion の isStatusNotification（厳格化版）に一元化した。
     *
     * ★v3.0 の追加:
     * - ブラウザ通知カード（isBrowserNotification）は最優先で判定し、メッセージ
     *   として処理しない。ブラウザ状態（アニメ＋アクション文の小窓）だけを更新する。
     * - 通常メッセージは文頭タグを厳密マッチで解析する（parseLeadingTag）。
     *   タグが付いたメッセージは、吹き出し表示中だけ種別アニメに切り替わり、
     *   吹き出しの表示文からはタグが除去される。吹き出しが消えれば下位状態へ戻る。
     *   状態の優先順位そのものは resolveAnimPool が一元的に決める。
     *
     * ★v3.7.2 の追加（仕様書 §55）:
     * - 分類は SpeechListener が投稿時に行い、結果（KIND_*）が Intent の
     *   extra で渡ってくる。ここでは分類値で分岐する（判定の一元化）。
     * - KIND_UNKNOWN_TASK（タスクカードらしい語を含むがブラウザ／
     *   ステータスの分類に一致しない通知）は、既存の作業中／ブラウザ
     *   状態を変更せず、吹き出しにも呼び戻しプレビューにも出さない。
     *   Completed／Failed のカードが来ても作業中状態を ON にはしない。
     */
    private fun handleSpeech(
        title: String, body: String, kind: Int, taskId: String? = null,
        notificationPostTimeMs: Long = 0L,
        // v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
        // 開始を届けた通知のキー（回の同一性判定用）
        notificationKey: String? = null,
        // v3.9.27 レビュー修正（subtask 1264、P2-2）: 分類専用の
        // 文面。承認バナーの検知にだけ使い、表示本文は body のまま
        classifyBody: String? = null,
        // v3.9.76 (sub 3295): 通知タップ時の飛び先
        contentIntent: PendingIntent? = null
    ) {
        if (kind == KIND_UNKNOWN_TASK || kind == KIND_BROWSER_COMPLETED) return
        // v3.9.22 (subtask 989): 失敗カードは表示・状態に触れない
        // （解除は SpeechListener 経由の専用シグナルが担う）
        if (kind == KIND_BROWSER_FAILED) return
        // v3.9.22 (subtask 988): ブラウザ対応必須の文型検知は専用処理
        // （通常メッセージ経路の承認一括解除や状態解除に巻き込まない）
        if (kind == KIND_BROWSER_ACTION) {
            handleBrowserActionNotice(
                title, body, taskId, notificationPostTimeMs, notificationKey,
                contentIntent
            )
            return
        }
        val isBrowser = kind == KIND_BROWSER
        val isStatus = kind == KIND_WORKING
        val hidden = Prefs.isHidden(this)
        // v3.9.22 レビュー12回目修正（subtask 1142、P2・988/989）:
        // 「対応待ち」タイマーの更新は、ブラウザ対応必須の開始タグ
        // では受理判定の後へ置く。先に更新すると、棄却される開始
        // でもタイマーが動いてしまうため、開始タグの場合だけ先行
        // 更新を止め、タグ処理の中で受理後に更新する。判定に使う
        // タグ解析はここで先に行う（解析自体は純粋で、後段の解析
        // 結果とそのまま共有する）。
        // v3.9.28 再々レビュー修正（継続P2）: 文面ベースの対応待ち
        // 補助検知は「待ち開始を表す短文の全文一致」だけに絞る
        // （isWaitingStartText）。従来の「『対応待ち』を含めば立て、
        // 否定・解消の語幹で除外する」方式は、否定文・説明文の
        // 除外漏れと、依頼文の誤除外が解消しなかった（先生のJVM
        // 検証）。判定はここで1回だけ行い、通常経路とブラウザ
        // 対応必須の開始分岐で共用する。対象文面は実効テキスト
        // （本文があれば本文、無ければタイトル）で、長さ上限は
        // 全文一致の対象が短文の定型だけのため不要になった。
        // 対応待ちの確実な経路はタグ方式（subtask 1260）。
        val waitingStartMatched = isWaitingStartText(
            if (body.isNotBlank()) body else title
        )
        val parsedSpecialEarly =
            if (!isBrowser && !isStatus) {
                // v3.9.27 レビュー修正（subtask 1264、P2-2）: 分類
                // 専用の文面がある場合は、承認バナーの検知をそちら
                // で先に行う。検知した場合の表示本文は元の本文
                // （parseNotificationSpecial の差し替えと同じ形で
                // ここでも元の本文全体にする）。
                val fromClassify = classifyBody?.let {
                    parseApprovalNotice(it.trim())
                }
                if (fromClassify != null) {
                    val source = (if (body.isNotBlank()) body else title).trim()
                    if (source.isNotEmpty() &&
                        source != fromClassify.displayText
                    ) {
                        fromClassify.copy(displayText = source)
                    } else {
                        fromClassify
                    }
                } else {
                    parseNotificationSpecial(title, body)
                }
            } else {
                null
            }
        // v3.9.6: 文面ベースで対応待ち状態を立てる（補助検知）。
        // v3.9.27 (subtask 1260): 対応待ちタグ（開始・終了）は文面
        // ベースの検知から外す。開始はタグ経路の集合で保持され、
        // 終了タグの文面にも「対応待ち」が含まれるため、ここで
        // 文面ベースを立てると終了した直後に120秒だけ黄が残る。
        // タグの受理は後段の特殊タグ処理で行う。
        // v3.9.28 再々レビュー修正（継続P2）: 立てるのは、実効
        // テキストが待ち開始の定型文と全文一致した場合だけ
        // （waitingStartMatched、冒頭で判定済み）。否定文・説明文
        // ・報告文では一切立てない（タグ方式が本命経路である
        // ことは変えない）。
        if (waitingStartMatched &&
            parsedSpecialEarly?.kind != SPECIAL_BROWSER_ACTION_START &&
            parsedSpecialEarly?.kind != SPECIAL_WAITING_START &&
            parsedSpecialEarly?.kind != SPECIAL_WAITING_END
        ) {
            noteWaitingResponse()
        }
        // 表示中に出す通常メッセージは、先にタグ解析して吹き出し連動の状態
        // （bubbleAnimActive / bubbleCategoryRes）を同期的に確定させる。
        // こうすると後段の clearWorkingStatus 等による状態再解決が、吹き出し状態を
        // 含めた最終形へ直接落ち着く（プールの往復切替を防ぐ）。
        // v3.8: 吹き出しの実体はキュー（bubbleMessages）になったため、
        // 確定は enqueueBubbleMessage が担う。セッション開始・割り込みの
        // ときだけ連動状態が動き、キュー待ちの追加では動かない。
        var bubbleText: String? = null
        var bubbleCategory: Int? = null
        var bubbleInterrupt = false
        // v3.8.2: 承認タグの本文は承認通知として印を付ける（仕様書
        // §59、レビュー第2回 P2 の自動進行抑制の判定用）
        var bubbleApprovalNotice = false
        // v3.8.4: 承認開始タグの本文なら、その要求IDをメッセージへ
        // 紐づける（仕様書 §61、レビュー第4回 P2）
        var bubbleApprovalStartId: String? = null
        // v3.9.22 レビュー修正（subtask 1076）: 開始IDの種別
        // （true はブラウザ対応必須の開始文）
        var bubbleBrowserActionStart = false
        // v3.8.5: 承認終了時の取り下げでキューが変わったか（仕様書
        // §62、レビュー第5回 P3）。本文なしの終了では後段の表示
        // 同期が走らないため、キューが変わっていたら表示同期を
        // かけるための印。
        var bubbleQueueChanged = false
        var previewOverride: String? = null
        // v3.8: 特殊タグ（承認待ちの開始・終了／ダウンロード完了）は
        // 作業中・ブラウザ状態を解除しない制御系・専用カテゴリ（仕様書 §57）
        var special: SpecialTag? = null
        if (!isBrowser && !isStatus) {
            val effText = if (body.isNotBlank()) body else title
            // v3.9.22 レビュー12回目修正（subtask 1142、P2）:
            // 解析は冒頭で済ませてある（「対応待ち」タイマーの
            // 先行更新を止める判定に使ったものと共有する）
            special = parsedSpecialEarly
            val sp = special
            if (sp != null) {
                when (sp.kind) {
                    SPECIAL_APPROVAL_START -> {
                        // 承認待ちの開始: 要求IDを登録し、エフェクトを更新する。
                        // 吹き出しの消去や状態タイマーでは解除しない。
                        // v3.8.1: 本体の固有モーション（承認プール）へも
                        // 即時に反映する。本文なしの開始でも切り替わる
                        // よう、吹き出しの有無に依らず再解決する（§58、P2-2）。
                        approvalRequestIds.add(sp.payload)
                        pendingApprovalIds = approvalRequestIds.toList()
                        // v3.9.14: 開始時刻の記録と120秒の安全側解除は廃止
                        // （subtask 801）。承認が確認されるまで光り続ける。
                        refreshEffect()
                        refreshAnimState()
                        previewOverride = sp.displayText.ifBlank { "承認待ちが発生しました" }
                        if (!hidden && !suppressed && sp.displayText.isNotBlank()) {
                            // 本文があれば現在の表示へ割り込んで知らせる
                            bubbleText = sp.displayText
                            bubbleInterrupt = true
                            bubbleApprovalNotice = true
                            // v3.8.4: 要求IDを紐づける（§61）
                            bubbleApprovalStartId = sp.payload
                        }
                    }
                    SPECIAL_APPROVAL_NOTICE -> {
                        // v3.9.15: 承認通知バナーの文面による承認待ちの開始
                        // （subtask 895）。タグ方式と同じ集合へ合成IDで
                        // 登録する。同じIDの再登録は集合の性質上無変化。
                        // 解除はタグ方式と同じ経路のうち、通常メッセージ
                        // 到着（v3.9.6(b)）とチャットを開く操作（タップ）
                        // が効く。終了タグは合成IDでは来ない。
                        // 表示は通知文面そのものを承認通知として吹き出し
                        // へ出す（承認通知として印を付け、自動進行の抑制
                        // 対象にする。未読カウントは v3.9.16（subtask 900）
                        // から数えない。承認の専用グロー／プールを未読
                        // グロー＋8秒ホップで邪魔しないため）。
                        approvalRequestIds.add(sp.payload)
                        pendingApprovalIds = approvalRequestIds.toList()
                        refreshEffect()
                        refreshAnimState()
                        previewOverride = sp.displayText.ifBlank { "承認待ちが発生しました" }
                        if (!hidden && !suppressed && sp.displayText.isNotBlank()) {
                            bubbleText = sp.displayText
                            bubbleInterrupt = true
                            bubbleApprovalNotice = true
                            bubbleApprovalStartId = sp.payload
                        }
                    }
                    SPECIAL_BROWSER_ACTION_START -> {
                        // v3.9.22 (subtask 988): ブラウザ対応必須の開始。
                        // 登録は承認とは別の集合へ。表示は承認開始と同じ
                        // （割り込み吹き出し＋要求IDのひもづけ）。
                        // v3.9.22 レビュー4回目修正（subtask 1092、P1）:
                        // 開始通知の投稿時刻を開始時刻として登録する。
                        // v3.9.22 レビュー6回目修正（subtask 1103、P2・
                        // 988/989）: 戻り値は登録結果。別の回と確定した
                        // （NEW_ROUND）場合も、旧回の未表示文は登録側で
                        // 取り下げ済みなので、NEW と同じく新しい開始文
                        // を積む
                        val registerOutcome = registerBrowserActionRequest(
                            sp.payload, sp.taskId, notificationPostTimeMs,
                            notificationKey
                        )
                        // v3.9.22 レビュー12回目修正（subtask 1142、
                        // P2・988/989）: 棄却された開始では、その場で
                        // 処理を打ち切る。1136 ではプレビューを立て
                        // ないようにしたが、末尾まで進むと退避中の
                        // 分岐が「プレビューなし＝元のタイトル・本文」
                        // で呼び戻し通知を出すため、古い開始文がその
                        // まま載っていた。あわせて「対応待ち」タイ
                        // マーの更新は受理後に置く（冒頭の先行更新は
                        // 開始タグでは止めてある）。
                        if (registerOutcome.result ==
                            BrowserActionRegisterResult.REJECTED
                        ) {
                            return
                        }
                        // v3.9.28 再々レビュー修正（継続P2）: ここの
                        // 受理後の更新も、通常経路と判定を共用する
                        // （冒頭の waitingStartMatched）。受理された
                        // 開始タグの実効テキストが待ち開始の定型文と
                        // 全文一致した場合だけ立てる。否定文・説明文
                        // では立てない。
                        if (waitingStartMatched) {
                            noteWaitingResponse()
                        }
                        val isNew = registerOutcome.result ==
                            BrowserActionRegisterResult.NEW ||
                            registerOutcome.result ==
                            BrowserActionRegisterResult.NEW_ROUND
                        // v3.9.22 レビュー7回目修正（subtask 1111、
                        // P2-1・988/989）: 本文なしの開始タグでも、
                        // 登録で旧回の未表示文が取り下げられたら表示
                        // 同期の対象にする（末尾のキュー変更同期へ合流）
                        bubbleQueueChanged = registerOutcome.queueChanged ||
                            bubbleQueueChanged
                        // v3.9.22 レビュー11回目修正（subtask 1136、
                        // P2・988/989）: 棄却された開始ではプレビュー
                        // を立てない。従来は棄却でも previewOverride が
                        // 立ち、退避中なら古い開始文で呼び戻し通知の
                        // 文面が書き換わっていた（1142 で棄却時は
                        // 上の return で打ち切る形へ置き換えた）。
                        previewOverride = sp.displayText.ifBlank {
                            "ブラウザ操作の対応が必要です"
                        }
                        if (isNew && !hidden && !suppressed &&
                            sp.displayText.isNotBlank()
                        ) {
                            bubbleText = sp.displayText
                            bubbleInterrupt = true
                            bubbleApprovalNotice = true
                            // v3.9.22 再レビュー修正（subtask 1079）:
                            // 取り下げの照合キーと揃えるため、要求ID単独
                            // ではなく複合キーでひもづける
                            bubbleApprovalStartId =
                                browserActionStoredKey(sp.payload, sp.taskId)
                            bubbleBrowserActionStart = true
                        }
                    }
                    SPECIAL_BROWSER_ACTION_END -> {
                        // v3.9.22 (subtask 989): ブラウザ対応必須の終了。
                        // 同じ要求IDの分だけ解除する。
                        // v3.9.22 レビュー修正（subtask 1076）: タグに
                        // タスクIDがあれば登録済みのタスクIDとも照合する。
                        // v3.9.22 レビュー5回目修正（subtask 1097、
                        // P1-2・989）: ライブの終了タグも通知の投稿時刻
                        // で照合する。従来は投稿時刻を渡しておらず処理
                        // 時刻（現在時刻）で照合していたため、終了タグの
                        // 投稿後に始まった新しい要求まで解除し、墓標にも
                        // 処理時刻が入って新しい開始の復元を妨げていた。
                        // 復元経路（ACTION_BROWSER_ACTION_END_TAG）と
                        // 同じ「根拠通知の投稿時刻」基準に統一する。
                        // 投稿時刻が無い経路だけ現在時刻で照合する。
                        val endResolvedAtMs =
                            if (notificationPostTimeMs > 0L) {
                                notificationPostTimeMs
                            } else {
                                System.currentTimeMillis()
                            }
                        bubbleQueueChanged = resolveBrowserActionRequestForEndTag(
                            sp.payload, sp.taskId, endResolvedAtMs
                        ) || bubbleQueueChanged
                        previewOverride = sp.displayText.ifBlank {
                            "ブラウザ操作の対応が終わりました"
                        }
                        if (!hidden && !suppressed && sp.displayText.isNotBlank()) {
                            bubbleText = sp.displayText
                            bubbleApprovalNotice = true
                        }
                    }
                    SPECIAL_APPROVAL_END -> {
                        // 承認待ちの終了: 同じ要求IDの分だけ解除する
                        // v3.8.1: 最後の要求が終われば、その時点で有効な
                        // 下位の状態（ブラウザ・作業中など）へ戻す（§58、P2-2）
                        // v3.8.4: 同じ要求IDの未表示の開始通知を取り
                        // 下げる（仕様書 §61、レビュー第4回 P2）。
                        // 解決済みの開始通知が、未解決の要求の通知
                        // より先に表示されることを防ぐ。取り下げは
                        // 後段の終了本文の追加より前に行う。
                        // v3.8.5: 判定は「実際に表示されたか（shown）」
                        // で行う（§62、レビュー第5回 P2）。キューが
                        // 変わったら、後段で表示同期をかける（§62、P3）。
                        bubbleQueueChanged = resolveApprovalRequest(sp.payload)
                        previewOverride = sp.displayText.ifBlank { "承認待ちが終わりました" }
                        if (!hidden && !suppressed && sp.displayText.isNotBlank()) {
                            bubbleText = sp.displayText
                            bubbleApprovalNotice = true
                        }
                    }
                    SPECIAL_WAITING_START -> {
                        // v3.9.27 (subtask 1260): 対応待ちタグの開始。
                        // ID を集合へ登録する。解除は同じ ID の終了
                        // タグだけ（タイムアウト・吹き出し消去・通常
                        // 通知では解除しない）。表示は承認開始と同じ
                        // 形で、タグを除いた本文があれば割り込んで
                        // 吹き出しへ出す。
                        waitingTagIds.add(sp.payload)
                        syncPendingWaitingTagIds()
                        refreshEffect()
                        refreshAnimState()
                        previewOverride = sp.displayText.ifBlank { "対応待ちが発生しました" }
                        if (!hidden && !suppressed && sp.displayText.isNotBlank()) {
                            bubbleText = sp.displayText
                            bubbleInterrupt = true
                        }
                    }
                    SPECIAL_WAITING_END -> {
                        // v3.9.27 (subtask 1260): 対応待ちタグの終了。
                        // 同じ ID の分だけ解除する。他の ID が残って
                        // いればグローは維持される（resolveEffectKind
                        // が集合の残りで判定する）。
                        waitingTagIds.remove(sp.payload)
                        syncPendingWaitingTagIds()
                        refreshEffect()
                        refreshAnimState()
                        previewOverride = sp.displayText.ifBlank { "対応待ちが終わりました" }
                        if (!hidden && !suppressed && sp.displayText.isNotBlank()) {
                            bubbleText = sp.displayText
                        }
                    }
                    SPECIAL_DOWNLOAD -> {
                        // ダウンロード完了: 専用カテゴリ（配達アニメ）で出す
                        // v3.9.6: 同一ファイル名＋10分以内の重複は二重表示
                        // しない（subtask 278）
                        val nowMs = System.currentTimeMillis()
                        val dupDownload = sp.payload.isNotEmpty() &&
                            sp.payload == lastDownloadName &&
                            nowMs - lastDownloadAtMs < DOWNLOAD_DEDUPE_WINDOW_MS
                        if (sp.payload.isNotEmpty()) {
                            lastDownloadName = sp.payload
                            lastDownloadAtMs = nowMs
                        }
                        previewOverride = sp.displayText
                        if (!dupDownload && !hidden && !suppressed &&
                            sp.displayText.isNotBlank()
                        ) {
                            bubbleText = sp.displayText
                            bubbleCategory = R.drawable.anim_cat_delivery
                        }
                    }
                }
            } else {
                // v3.9.6 (b)／v3.9.14 維持: 承認待ちの後に通常メッセージが
                // 届いたら、終了タグが届いていない承認待ちも解除する
                // （会話が承認の先へ進んだ＝確認済みとみなす）。
                // 120秒の時間切れ解除は v3.9.14 で廃止済み。
                clearAllApprovalRequests("normal-message")
                val parsed = parseLeadingTag(effText)
                val displayText = parsed?.strippedText ?: effText
                if (parsed != null) previewOverride = displayText
                if (!hidden && !suppressed && displayText.isNotBlank()) {
                    bubbleText = displayText
                    bubbleCategory = parsed?.categoryRes
                }
            }
        }
        var bubbleBecameCurrent = false
        val queuedText = bubbleText
        if (queuedText != null) {
            bubbleBecameCurrent = enqueueBubbleMessage(
                queuedText, bubbleCategory, bubbleInterrupt,
                bubbleApprovalNotice, bubbleApprovalStartId,
                bubbleBrowserActionStart, contentIntent,
                origin = "notification"
            )
            // v3.9.15: 吹き出しへ入ったメッセージは未読として数える
            // （subtask 843。吹き出しで読んだだけでは既読にしない）。
            // 抑制中はそもそも bubbleText が立たないため数えない。
            // v3.9.16: 承認（開始・通知・終了）とダウンロード完了は
            // 未読に数えない（subtask 900）。承認の専用グロー／
            // プールとダウンロードの配達アニメを、未読グロー＋
            // 8秒ホップで邪魔しない・残さないため。通常のチャット
            // メッセージ（special == null）だけを数える。
            if (special == null) noteUnreadMessage()
        }
        when {
            isBrowser -> updateBrowserStatus(browserActionText(title, body))
            isStatus -> updateWorkingStatus()
            special != null -> {
                // 制御系・専用カテゴリは作業中／ブラウザ状態に触らない
            }
            else -> {
                // v3.9.27 (subtask 1259): 通常通知の到着では作業中／
                // ブラウザ状態を解除しない。従来は通常（完了系）通知の
                // 到着を両状態の解除条件の1つにしていたため、作業中
                // カードが通知欄に残っていても、通常メッセージが届いた
                // 瞬間に作業中（緑）のグローが落ちて未読（紫）へ切り
                // 替わっていた（Codex先生の相談、2026-11-23）。
                // 両状態の解除は、定期確認（生存確認）の失効（最後の
                // 確認から約30秒のタイマー満了）に一本化する。カード
                // の削除検知でも即時解除しない（同 subtask の設計の
                // 微修正、2026-11-23 本人指摘：処理中通知は生成の
                // たびに出て消える断続的なもので、裏で作業が続いて
                // いても通知が無い時間帯がある。削除は「状態の更新が
                // 止まった」として扱い、作業が本当に終われば失効で
                // 自然に消える。SpeechListener の削除分岐のコメント
                // 参照）。
                // 通常通知本来の処理（未読カウントの増加・吹き出し
                // 表示・SpeechListener 側の自動消去）は従来どおり。
            }
        }
        when {
            hidden -> {
                // 退避は絶対に解除しない。呼び戻し通知に最新内容を載せる。
                // タグ付きの場合はタグを除いた文面を載せる。
                // v3.9.15: 退避中に表示可能なメッセージが届いたら未読として
                // 数える（subtask 843。呼び戻し通知のプレビューだけでは
                // 既読にしない）。ブラウザ／ステータス通知では
                // previewOverride が立たないため数えない。
                // v3.9.16: 承認（開始・通知・終了）とダウンロード完了は
                // 未読に数えない（subtask 900）。通常メッセージ
                // （special == null）だけを数える。
                if (previewOverride != null && special == null) noteUnreadMessage()
                showRecallNotification(
                    if (previewOverride != null) previewText("", previewOverride)
                    else previewText(title, body)
                )
            }
            suppressed -> {
                // 対象アプリ前面。吹き出しは出さない（アプリ内で直接読める）。
            }
            else -> {
                // v3.8.5: 本文なしの承認終了で取り下げだけが起きた
                // 場合も表示同期をかける（仕様書 §62、レビュー
                // 第5回 P3）。表示同期は、表示中メッセージが同じ
                // ならスクロール位置を保ち、展開状態もそのまま
                // 反映するため、件数・前後ボタンだけが最新化される。
                if (queuedText != null || bubbleQueueChanged) {
                    // 吹き出し連動の状態（種別/通常メッセージ）へ確実に遷移させる
                    refreshAnimState()
                    syncBubbleView()
                    // v3.8: リアクションのホップは「いま表示が切り替わった」
                    // メッセージだけ（キュー待ちの追加では跳ねない）
                    if (bubbleBecameCurrent) playReactHop()
                }
                // 状態系・ブラウザ系の通知は吹き出しに出さない（アニメ切替だけに使う）
            }
        }
    }

    /**
     * v3.9.22: ブラウザ対応必須の文型検知（タグなし）の処理（subtask 988）。
     * 要求IDは、タスクIDが分かればタスク単位で、無ければ文面から決定的に
     * 作る（同じ通知の再配信で同じIDになり、到着演出を繰り返さない）。
     * 承認待ちと違い、通常メッセージ扱いの副作用（承認の一括解除・
     * 作業中／ブラウザ状態の解除・未読カウント）は一切起こさない。
     */
    private fun handleBrowserActionNotice(
        title: String, body: String, taskId: String?,
        notificationPostTimeMs: Long = 0L,
        // v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
        // 開始を届けた通知のキー（回の同一性判定用）
        notificationKey: String? = null,
        // v3.9.76 (sub 3295): 通知タップ時の飛び先
        contentIntent: PendingIntent? = null
    ) {
        val text = if (body.isNotBlank()) body else title
        val requestId = when {
            taskId != null -> "task:$taskId"
            else -> "text:${text.hashCode()}"
        }
        // v3.9.22 レビュー4回目修正（subtask 1092、P1）: 開始通知の
        // 投稿時刻を開始時刻として登録する（タグ経路と同じ扱い）。
        // v3.9.22 レビュー6回目修正（subtask 1103、P2・988/989）:
        // 別の回と確定した（NEW_ROUND）場合も新しい開始文を積む
        // （旧回の未表示文は登録側で取り下げ済み）
        val registerOutcome = registerBrowserActionRequest(
            requestId, taskId, notificationPostTimeMs, notificationKey
        )
        // v3.9.22 レビュー11回目修正（subtask 1136、P2・988/989）:
        // 棄却された開始では表示処理へ一切進まない。従来は棄却も
        // SAME_ROUND で返っていたため、退避中なら古い開始文で
        // 呼び戻し通知のプレビューが更新されていた。
        if (registerOutcome.result ==
            BrowserActionRegisterResult.REJECTED
        ) {
            return
        }
        val isNew = registerOutcome.result ==
            BrowserActionRegisterResult.NEW ||
            registerOutcome.result ==
            BrowserActionRegisterResult.NEW_ROUND
        when {
            Prefs.isHidden(this) -> {
                // 退避中は呼び戻し通知に内容だけ反映する（未読には数えない）
                showRecallNotification(previewText("", text))
            }
            suppressed -> {
                // 対象アプリ前面。状態の登録だけ（表示は復帰時に解決される）
            }
            isNew -> {
                val becameCurrent = enqueueBubbleMessage(
                    text, null, interrupt = true,
                    approvalNotice = true,
                    // v3.9.22 再レビュー修正（subtask 1079）: 取り下げの
                    // 照合と揃えるため複合キーでひもづける
                    approvalStartRequestId =
                        browserActionStoredKey(requestId, taskId),
                    browserActionStart = true,
                    contentIntent = contentIntent,
                    origin = "browser-action"
                )
                refreshAnimState()
                syncBubbleView()
                if (becameCurrent) playReactHop()
            }
            else -> {
                // 同じ要求の再通知: 演出は繰り返さない
                // v3.9.22 レビュー7回目修正（subtask 1111、P2-1・
                // 988/989）: 登録でキューが変わっていた場合だけ同期
                // する（現行の SAME_ROUND では立たないが、登録側の
                // 取り下げ結果を取りこぼさないための受け皿）
                if (registerOutcome.queueChanged) syncBubbleView()
            }
        }
    }

    // v3.8.1: 特殊タグの解析（旧・ここの private parseSpecialTag）は、
    // 分類（classifyNotification）と共有するため companion へ移した
    // （SpecialTag ／ companion の parseSpecialTag。仕様書 §58、P1-2）。

    /**
     * 作業中状態を最新化する: 作業中アニメーションへ切り替え、
     * 解除タイマー（最後の更新から約30秒、STATUS_EXPIRY_MS）を張り直す。
     * 機能2で元の通知が消去されても、この保持状態は影響を受けない。
     * v2.4.2: 通知イベントのほか、SpeechListener の存在確認（ACTION_WORKING_ALIVE）
     * からも呼ばれる。作業が長引いても表示が途切れないよう、確認のたびに
     * タイマーが張り直される。
     * v2.5: 状態の使い道はアニメーション切替の駆動のみ（ハート表示は廃止）。
     * 単調時計の期限を延長し、状態のうち次に切れる期限を予約する。
     */
    private fun updateWorkingStatus() {
        workingActive = true
        refreshAnimState()
        refreshEffect()
        armWorkingTimeout()
    }

    private fun armWorkingTimeout() {
        workingDeadlineElapsedMs = SystemClock.elapsedRealtime() + STATUS_EXPIRY_MS
        scheduleNextStateExpiry()
    }

    /**
     * 作業中状態を解除する: 待機アニメーションへ戻す。
     * v3.9.27 (subtask 1259) で解除経路を生存確認の失効に一本化した:
     * 「通常通知の到着」経路に続いて「対象通知の消滅」経路も廃止し、
     * 実質の呼び出し元は失効（満了ランナブルと期限照合
     * reconcileStateTimeouts）だけになった。ACTION_WORKING_REMOVED
     * と一括解除（ACTION_NOTIFICATION_REMOVED）の受け口は互換の
     * ために残すが、SpeechListener は v3.9.27 から送信しない
     * （削除は「状態の更新が止まった」として扱う。本人指摘
     * 2026-11-23、handleSpeech 側のコメント参照）。
     * v3.0: 解除はフラグを落とすだけで、実際の表示は refreshAnimState が
     * 優先順位（ブラウザ・吹き出し状態が残っていればそちら）で決める。
     * 承認待ち（approvalRequestIds）はここでは解除しない（仕様書 §57）。
     */
    private fun clearWorkingStatus() {
        if (!workingActive) return
        workingDeadlineElapsedMs = 0
        workingActive = false
        scheduleNextStateExpiry()
        refreshAnimState()
        refreshEffect()
    }

    /**
     * v3.8: 分類できない通知削除へのフォールバック専用の一括解除
     * （仕様書 §57、処方項目6の「削除は共通処理に集約」）。
     * 両方の期限を取り消し、フラグ・小窓・表示をまとめて畳む。個別の解除は
     * ACTION_WORKING_REMOVED / ACTION_BROWSER_REMOVED が担う。
     * 承認待ちはここでも解除しない。
     */
    private fun clearAllStatesForRemoval() {
        if (!workingActive && !browserActive) return
        workingDeadlineElapsedMs = 0
        browserDeadlineElapsedMs = 0
        scheduleNextStateExpiry()
        val wasBrowser = browserActive
        workingActive = false
        browserActive = false
        browserActionText = ""
        refreshAnimState()
        refreshEffect()
        if (wasBrowser) syncBrowserTextWindow()
    }

    /**
     * v3.8: 状態タイマーの期限照合（仕様書 §57）。前面ポーリングと
     * オーバーレイ再表示のたびに単調時計の期限を確認し、過ぎていれば
     * 解除する。Handler の遅延実行が止まる状況（深いスリープ等）でも、
     * 復帰後の最初の照合で満了が確定する。
     */
    private fun reconcileStateTimeouts() {
        val now = SystemClock.elapsedRealtime()
        if (workingActive && workingDeadlineElapsedMs > 0 &&
            now >= workingDeadlineElapsedMs
        ) {
            clearWorkingStatus()
        }
        if (browserActive && browserDeadlineElapsedMs > 0 &&
            now >= browserDeadlineElapsedMs
        ) {
            clearBrowserStatus()
        }
        if (waitingResponseActive && now >= waitingDeadlineElapsedMs) {
            waitingResponseActive = false
            waitingDeadlineElapsedMs = 0L
            scheduleNextStateExpiry()
            refreshEffect()
            refreshAnimState()
        }
    }

    private fun scheduleNextStateExpiry() {
        handler.removeCallbacks(stateExpiryRunnable)
        val next = minOf(
            workingDeadlineElapsedMs.takeIf { it > 0 } ?: Long.MAX_VALUE,
            browserDeadlineElapsedMs.takeIf { it > 0 } ?: Long.MAX_VALUE,
            waitingDeadlineElapsedMs.takeIf { it > 0 } ?: Long.MAX_VALUE
        )
        if (next != Long.MAX_VALUE) {
            val delay = (next - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            handler.postDelayed(stateExpiryRunnable, delay)
        }
    }

    // ---------- v3.9.14: 承認待ちの時間切れ解除を廃止（subtask 801） ----------
    //
    // v3.9.6（subtask 650）では、終了タグが届かなかった場合の安全側として
    // (a) 開始から120秒の経過 (b) 承認待ちの後に通常メッセージが届く
    // (c) 吹き出しタップでチャットを開く、の3つで解除していた。
    // 2026-11-21 の本人希望「承認待ちのグローは承認が確認されるまで
    // 光り続ける（時間で消えないようにする）」により、(a) の時間切れ解除は
    // 廃止した。scheduleApprovalSafetyClear／runApprovalSafetyClear／
    // APPROVAL_SAFETY_TIMEOUT_MS／approvalStartElapsedMs は削除済み。
    // (b)(c) は時間ではなく出来事による解除なので残す。(b) は会話が承認の
    // 先へ進んだこと、(c) は本人がチャットを開いて確認しに行ったことを
    // 意味するため、どちらも「承認が確認される」経路に当たる。
    // 描画側に時間減衰はない。承認アニメーターは INFINITE 繰り返しで、
    // グローの明滅は alpha 95〜150 の波のまま
    // 薄れたり消えたりしない（v3.9.13 の穏やかな色・濃さは維持）。
    // 残る注意点: #承認終了タグが失われ、かつ通常メッセージも届かず、
    // チャットも開かれない場合は、グローは残り続ける（仕様として割り切る。
    // 終了タグが届けばその時点で解除される）。
    //
    // 限界の割り切り: Museアプリを開いている間は通知自体が出ず、
    // 開始・終了タグがどちらも届かないことがある。その間の承認待ちは
    // 検知できない（仕様として割り切る。離席中のケースに効く仕組み）。

    /** 終了タグと設定画面から、指定された要求だけを解除する。 */
    private fun resolveApprovalRequest(id: String): Boolean {
        approvalRequestIds.remove(id)
        pendingApprovalIds = approvalRequestIds.toList()
        val queueChanged = withdrawUndisplayedApprovalStart(id)
        refreshEffect()
        refreshAnimState()
        // v3.9.22: ブラウザ対応必須が残っている間は自動進行の抑制が
        // 続くため、合算で空になったときだけタイマーを張り直す
        if (!hasUrgentAttention()) refreshBubbleTimer()
        // v3.9.22 再レビュー修正（subtask 1079、P2・1050）: 最後の
        // 承認系要求が解けた時点で到着リリースの保留を再評価する
        reevaluatePendingArrivalReleaseOnUrgentCleared()
        return queueChanged
    }

    /** (b)(c) 用の一括解除。通常メッセージの到着と、チャットを開く操作から呼ぶ。 */
    private fun clearAllApprovalRequests(reason: String) {
        if (approvalRequestIds.isEmpty()) return
        val ids = approvalRequestIds.toList()
        approvalRequestIds.clear()
        pendingApprovalIds = emptyList()
        for (id in ids) withdrawUndisplayedApprovalStart(id)
        Log.d("ApprovalSafety", "clear all ($reason): $ids")
        refreshEffect()
        refreshAnimState()
        refreshBubbleTimer()
        // v3.9.22 再レビュー修正（subtask 1079、P2・1050）: 最後の
        // 承認系要求が解けた時点で到着リリースの保留を再評価する
        reevaluatePendingArrivalReleaseOnUrgentCleared()
    }

    // ---------- v3.9.6: 対応待ち（subtask 690 のオレンジ） ----------

    /** 文面ベースの補助検知が成立したら対応待ち状態を立てる。 */
    private fun noteWaitingResponse() {
        waitingResponseActive = true
        waitingDeadlineElapsedMs =
            SystemClock.elapsedRealtime() + STATUS_TIMEOUT_MS
        scheduleNextStateExpiry()
        refreshEffect()
        // v3.9.34 レビュー修正 (subtask 1515、指摘1): 開始時にも
        // モーションを再評価し、対応待ちプールへの行き先をその場で
        // 保留へ反映する（失効側と対称にする）。
        refreshAnimState()
    }

    // ---------- v3.8: 状態エフェクト（仕様書 §57） ----------

    /** v3.8: エフェクト種別を現在の状態から解決する。 */
    // v3.9.24 までの優先順位: 承認系＞ブラウザ完了＞ブラウザ作業中＞
    // 作業中＞対応待ち＞未読（最優先の1色だけ表示）。
    // v3.9.28 (subtask 1303): 2段構成へ変更（本人の発案＋Codex先生の
    // 設計相談 codex_consult_glow_rotation_20261123.md、本人の確定設計）。
    // 上段＝承認系（赤）・対応待ち（黄）は固定優先で従来どおり奪い合い
    // させない。下段＝ブラウザ作業中（青）・作業中（緑）・未読（紫）は
    // 重なったら GlowSchedule で交互表示（回転）する。ブラウザ完了
    // （水色）は回転に含めず、割り込み・優先表示も付けない（本人の
    // 決定）。当初は上段の下（対応待ちの下）に置いていたが、
    // v3.9.28 レビュー修正（P2-2）で最下位へ降格した: 水色が下段を
    // 割り込んで回転タイマーを止めるのは「割り込み・優先表示を
    // 付けない」決定と食い違うため、水色は上段も下段も何も表示
    // していない時だけ表示対象にする。
    // v3.9.33 (subtask 1363): 対応待ち（黄）を上段から下段の回転へ
    // 移した。v3.9.28 の構成では、作業中（緑）と対応待ち（黄）が
    // 同時に立つと黄だけが光り続け、緑は対応待ちが解けるまで一度も
    // 出なかった（作業中が黄を上書きするのとは逆向きだが、交互に
    // 光らない点は同じ）。以後は上段＝承認系（赤）だけが固定優先で
    // 回転を止め、下段＝青・緑・紫・黄が重なったら交互表示する。
    // 黄の提示順は末尾（青→緑→紫→黄）で、既存3色の相対順は変えない。
    private fun resolveEffectKind(): Int {
        val upper = when {
            hasUrgentAttention() -> EFFECT_APPROVAL
            else -> EFFECT_NONE
        }
        if (upper != EFFECT_NONE) {
            // 上段（承認待ち）が点いている間は下段の回転とタイマーを完全に止める。
            // v3.9.28 再レビュー修正（新規P2）: 集合の取り込みより
            // 先に suspend する。先に updateSet すると、窓が隠れて
            // いる間などに増えた新色が「表示済み」の現在色へ進んで
            // しまい、上段が解けた時にその色の初回表示が飛ぶ（青の
            // 表示中に窓が隠れ、その間に対応待ちと作業中が加わった
            // ケースで、黄色が解けると緑から始めるはずが青へ進んだ。
            // 先生の JVM 再現）。停止中に取り込めば新色は保留され、
            // 再開時にまず1回表示される。
            glowSchedule.suspend()
            glowSchedule.updateSet(lowerGlowSet())
            stopGlowRotationTimer()
            return upper
        }
        // 状態集合の変化をスケジュールへ取り込む（追加の即時表示、
        // 消滅時の繰り上げは GlowSchedule 側で判定する）。
        glowSchedule.updateSet(lowerGlowSet())
        // 上段が消えたら、保持した回転位置の次の色から再開する
        // （resume は停止中だった時だけ位置を進める）。
        val kind = glowSchedule.resume()
        // v3.9.28 レビュー修正（P2-1）: 表示色が変わった時だけ、その
        // 色の2秒枠を始め直す。新色の即時表示や表示中の色の消滅で
        // 色が変わっても前の色のタイマーが残ると、新しい色が枠の
        // 残り時間（最悪100ms程度）で切り替わってしまう。同じ色の
        // 再評価では期限を延ばさない（slotRestart=false で既存の
        // 予約を維持する）。
        val slotRestart = kind != lastLowerGlowKind
        lastLowerGlowKind = kind
        syncGlowRotationTimer(kind, slotRestart)
        if (kind != EFFECT_NONE) return kind
        // v3.9.28 レビュー修正（P2-2）: 水色は最下位。上段も下段も
        // 表示していない時だけ表示対象にする（下段表示中は巡回を
        // 続け、水色でタイマーを止めない）。
        if (browserCompletionPlaying) return EFFECT_BROWSER_COMPLETED
        return kind
    }

    /**
     * v3.9.28: 下段（回転対象）の状態集合を返す。EFFECT_* の値は
     * GlowSchedule の KIND_* と一致させてある（BROWSER=2／WORKING=1／
     * WAITING=5／UNREAD=6）。
     * v3.9.33 (subtask 1363): 対応待ち（黄）を下段へ移した。
     * v3.9.27 (subtask 1260) の立ち条件はそのまま: 文面ベース
     * （タイムアウト付き）とタグ経路（ID集合）のどちらかが立って
     * いれば対応待ち。承認待ち（赤）だけが上段に残る。
     */
    private fun lowerGlowSet(): Set<Int> {
        val set = HashSet<Int>(4)
        if (browserActive) set.add(EFFECT_BROWSER)
        if (workingActive) set.add(EFFECT_WORKING)
        if (waitingResponseActive || waitingTagIds.isNotEmpty() ||
            relayWaitingIds.isNotEmpty()
        ) set.add(EFFECT_WAITING)
        if (unreadMessageCount > 0) set.add(EFFECT_UNREAD)
        return set
    }

    /**
     * v3.9.28: 回転タイマーを表示種別に合わせて張る／止める。
     * v3.9.28 レビュー修正（P2-1）: restartSlot=true（表示色が変わった）
     * の時は既存の予約を取り消して2秒枠を始め直す。false（同じ色の
     * 再評価）の時は既存の予約を維持し、期限を延ばさない。
     */
    private fun syncGlowRotationTimer(kind: Int, restartSlot: Boolean = false) {
        if (kind != EFFECT_NONE && glowSchedule.isRotating()) {
            if (restartSlot) {
                handler.removeCallbacks(glowRotationRunnable)
                glowRotationPending = true
                handler.postDelayed(glowRotationRunnable, GLOW_ROTATION_MS)
            } else if (!glowRotationPending) {
                glowRotationPending = true
                handler.postDelayed(glowRotationRunnable, GLOW_ROTATION_MS)
            }
        } else {
            stopGlowRotationTimer()
        }
    }

    /** v3.9.28: 回転タイマーを止める（予約が無ければ何もしない）。 */
    private fun stopGlowRotationTimer() {
        if (glowRotationPending) {
            handler.removeCallbacks(glowRotationRunnable)
            glowRotationPending = false
        }
    }

    // ---------- subtask 1961 (v3.9.43): グロー信号の中継読み取り ----------

    /** 中継の状態を取得する（別スレッド）。結果はメインスレッドで
     *  反映する。取得に失敗した回は何も変えない（直前の状態を維持し、
     *  中継の一時的な到達不能で赤・黄が落ちるのを防ぐ）。 */
    private fun fetchGlowRelayState() {
        val config = glowRelayConfig ?: return
        if (relayFetchRunning) return
        relayFetchRunning = true
        Thread {
            val (fetched, cycleCode) = fetchGlowRelayStateOnce(config)
            handler.post {
                relayFetchRunning = false
                if (config !== glowRelayConfig) {
                    if (screenInteractive) fetchGlowRelayState()
                } else {
                    if (screenInteractive && fetched != null) {
                        applyGlowRelayState(fetched)
                    }
                    // 切替判定は画面ON/OFFに依らず記録する。
                    onRelayFetchResult(config, cycleCode)
                }
            }
        }.apply {
            name = "glow-relay-fetch"
            isDaemon = true
            start()
        }
    }

    /**
     * 主への要求1周期（信号ポーリング／声一覧取得）の結果を
     * 切替判定へ流す（sub3770）。予備中は声取得のたびに復帰
     * probe の期限も見るので、画面OFFでも主へ戻れる。
     */
    private fun onRelayFetchResult(
        config: RelayCredentials.Config,
        httpCode: Int?
    ) {
        val primary = primaryGlowRelayConfig ?: return
        if (relayFallback.mode == RelayFallbackLogic.Mode.STANDBY) {
            maybeProbePrimaryRelay()
            return
        }
        if (config.url.toExternalForm() !=
            primary.url.toExternalForm()) return
        val standby = primary.standbyConfig() ?: return
        if (!relayFallback.onPrimaryResult(
                httpCode, android.os.SystemClock.elapsedRealtime())) return
        relayConfigGeneration++
        glowRelayConfig = standby
        RelayCredentials.activeGlowConfig = standby
        RelayCredentials.drainGlowConfig = null
        lastPrimaryProbeElapsedMs =
            android.os.SystemClock.elapsedRealtime()
        Log.w("MascotService", "Glow relay switched to standby")
        applyGlowRelayState(emptySet<String>() to emptySet())
        scheduleGlowRelayPolling()
        voiceAutoplay?.pollNow()
    }

    /** 予備中、主へ5分ごとに1回だけ復帰判定を試す。 */
    private fun maybeProbePrimaryRelay() {
        if (relayFallback.mode != RelayFallbackLogic.Mode.STANDBY) return
        val primary = primaryGlowRelayConfig ?: return
        if (primary.standbyConfig() == null) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (primaryProbeRunning ||
            nowMs - lastPrimaryProbeElapsedMs <
                GLOW_RELAY_PRIMARY_PROBE_INTERVAL_MS) return
        primaryProbeRunning = true
        lastPrimaryProbeElapsedMs = nowMs
        val generation = relayConfigGeneration
        Thread {
            var code: Int? = null
            try {
                val connection =
                    primary.url.openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.instanceFollowRedirects = false
                    connection.setRequestProperty(
                        "X-Relay-Read-Key", primary.key)
                    connection.setRequestProperty(
                        "User-Agent", GLOW_RELAY_USER_AGENT)
                    connection.connectTimeout =
                        GLOW_RELAY_CONNECT_TIMEOUT_MS
                    connection.readTimeout = GLOW_RELAY_READ_TIMEOUT_MS
                    code = connection.responseCode
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                code = null
            }
            handler.post {
                primaryProbeRunning = false
                // 設定変更・切替をまたいだ古い probe 結果は捨てる。
                if (generation != relayConfigGeneration) return@post
                if (!relayFallback.onPrimaryProbe(
                        code, android.os.SystemClock.elapsedRealtime())) {
                    return@post
                }
                relayConfigGeneration++
                // 主へ戻る。予備の残りは drain で捌き切るまで
                // 声取得が「予備→主」の順で両方行く。
                glowRelayConfig = primary
                RelayCredentials.activeGlowConfig = primary
                RelayCredentials.drainGlowConfig =
                    primary.standbyConfig()
                Log.w("MascotService", "Glow relay returned to primary")
                scheduleGlowRelayPolling()
                voiceAutoplay?.pollNow()
            }
        }.apply {
            name = "glow-relay-probe"
            isDaemon = true
            start()
        }
    }

    /** GET /state を最大 GLOW_RELAY_MAX_ATTEMPTS 回試す。成功時は
     *  kind 別の ID 集合、失敗時は null。あわせて1周期分の結果
     *  コード（成功200／最後の失敗コード／接続失敗 null）を
     *  自動切替判定用に返す。試行ごとは数えない。 */
    private fun fetchGlowRelayStateOnce(config: RelayCredentials.Config):
        Pair<Pair<Set<String>, Set<String>>?, Int?> {
        var attempt = 0
        var lastError: Exception? = null
        var cycleCode: Int? = null
        while (screenInteractive && config === glowRelayConfig && attempt < GLOW_RELAY_MAX_ATTEMPTS) {
            attempt++
            // 試行ごとに結果コードを数え直す。前回試行の 401 が
            // 今回の接続失敗を上書きして票が消えるのを防ぐ
            // （v4.0.5 P2-5）。
            cycleCode = null
            try {
                val connection = config.url.openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "GET"
                    connection.instanceFollowRedirects = false
                    connection.setRequestProperty("X-Relay-Read-Key", config.key)
                    // subtask 1961 第3工程の実測: 既定の UA だと
                    // Cloudflare のエッジに弾かれることがあるため、
                    // 明示の UA を付ける。
                    connection.setRequestProperty(
                        "User-Agent", GLOW_RELAY_USER_AGENT
                    )
                    connection.connectTimeout = GLOW_RELAY_CONNECT_TIMEOUT_MS
                    connection.readTimeout = GLOW_RELAY_READ_TIMEOUT_MS
                    cycleCode = connection.responseCode
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                        throw java.io.IOException(
                            "relay GET failed: ${connection.responseCode}"
                        )
                    }
                    val body = connection.inputStream.bufferedReader()
                        .use { it.readText() }
                    return parseGlowRelaySignals(body) to cycleCode
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < GLOW_RELAY_MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(GLOW_RELAY_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        if (lastError != null) {
            Log.w("MascotService", "Glow relay fetch failed: ${lastError.javaClass.simpleName}")
        }
        // 画面OFFで試行自体が無かった周期は票にしないよう、
        // 成功扱い（200）で返して連続失敗を切る。
        return null to if (attempt == 0) 200 else cycleCode
    }

    /** 中継の応答 JSON を kind 別の ID 集合へ分ける。
     *  応答の形: {"signals":[{"id","kind","updated_at","seq"}],
     *  "server_time":"..."}。kind が "approval" のものを承認集合へ、
     *  "waiting" のものを対応待ち集合へ入れる。未知の kind・id の
     *  無い行は無視する（書き込み側の将来の種別追加で落ちないよう）。 */
    private fun parseGlowRelaySignals(body: String):
        Pair<Set<String>, Set<String>> {
        val approval = LinkedHashSet<String>()
        val waiting = LinkedHashSet<String>()
        val signals = JSONObject(body).optJSONArray("signals")
            ?: return approval to waiting
        for (i in 0 until signals.length()) {
            val signal = signals.optJSONObject(i) ?: continue
            val id = signal.optString("id").trim()
            if (id.isEmpty()) continue
            when (signal.optString("kind")) {
                GLOW_RELAY_KIND_APPROVAL -> approval.add(id)
                GLOW_RELAY_KIND_WAITING -> waiting.add(id)
                else -> {
                    // 未知の kind は無視する。
                }
            }
        }
        return approval to waiting
    }

    /** 中継の状態をローカルへ反映する（中継を正として置き換える）。
     *  変わった時だけ refreshEffect でグローを再解決する。再起動直後
     *  の初回取得でもここを通るため、赤・黄が復元される。glowView が
     *  まだ無い時（showOverlay 前）は refreshEffect が何もせず、
     *  showOverlay 内の refreshEffect で再解決される。 */
    private fun applyGlowRelayState(
        fetched: Pair<Set<String>, Set<String>>
    ) {
        val (approval, waiting) = fetched
        if (approval == relayApprovalIds && waiting == relayWaitingIds) return
        relayApprovalIds.clear()
        relayApprovalIds.addAll(approval)
        relayWaitingIds.clear()
        relayWaitingIds.addAll(waiting)
        refreshEffect()
    }

    /** 最優先の状態だけを、描画済みの本体に適用する。 */
    private fun refreshEffect() {
        if (browserCompletionPlaying && hasUrgentAttention()) {
            cancelReactHop()
            startBreathing()
        }
        if (glowView == null) return
        val kind = resolveEffectKind()
        // v3.9.26 (subtask 1222、レビューP2): 種別が同じなら遷移を
        // やり直さない。EFFECT_NONE も例外にしない（旧実装は NONE
        // だけ早期リターンを外していたため、消灯のフェードアウト
        // 中に NONE→NONE の再評価が届くと、残っていた旧色から
        // 300ms のフェードを最初から始め直し、消灯がいつまでも
        // 終わらなかった。JVM 切り出し検証でも、消灯開始から
        // 300ms 時点で alpha が 10 残ることが確認されている）。
        // 例外は「NONE で残像（alpha>0）があるのに遷移が走って
        // いない」場合だけで、その時は下でフェードアウトを始める。
        if (kind == effectKind &&
            (kind != EFFECT_NONE || glowTransitionAnimator != null || glowCurrentAlpha <= 0)
        ) return
        effectAnimator?.cancel()
        effectAnimator = null
        // v3.9.25 (subtask 1214): パッと切り替えずフェードで移り変わる。
        // 起点は「いま実際に描いている色・alpha」（遷移の途中で再び
        // 切り替わった場合はその時点の混色が起点になり、滑らかさが
        // 保たれる）。消灯（→NONE）もフェードアウト、点灯（NONE→）も
        // フェードインにする。承認待ちの持続仕様は種別解決側の話で、
        // ここは見た目の遷移だけを担うため壊れない。
        glowTransitionAnimator?.cancel()
        glowTransitionAnimator = null
        glowFromColor = glowCurrentColor
        glowFromAlpha = if (glowHasRendered) glowCurrentAlpha else 0
        glowTransitionFraction = 0f
        effectKind = kind
        glowTransitionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = GLOW_TRANSITION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                glowTransitionFraction = it.animatedValue as Float
                renderGlow(glowLastPhase)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (glowTransitionAnimator !== animation) return
                    glowTransitionAnimator = null
                    glowTransitionFraction = 1f
                    renderGlow(glowLastPhase)
                }

                override fun onAnimationCancel(animation: Animator) {
                    if (glowTransitionAnimator === animation) {
                        glowTransitionAnimator = null
                    }
                }
            })
        }.also { it.start() }
        renderGlow(0f)
        val duration = when (kind) {
            EFFECT_APPROVAL -> 2600L
            EFFECT_BROWSER -> 1700L
            EFFECT_WAITING -> 2200L
            EFFECT_WORKING -> 1900L
            EFFECT_UNREAD -> 2400L
            else -> return
        }
        effectAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { renderGlow(it.animatedValue as Float) }
        }.also { it.start() }
    }

    /** 2色の ARGB を t（0〜1）で線形補間する（v3.9.25、遷移の混色用）。 */
    private fun blendGlowColor(from: Int, to: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val a = (from ushr shift) and 0xFF
            val b = (to ushr shift) and 0xFF
            return (a + (b - a) * t).toInt().coerceIn(0, 255)
        }
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /**
     * sub 5392: 通知が来たことを記録し、うたた寝の暗転を解く。
     * 経過時間が 0 に戻るため、次の renderGlow から通常の明るさに
     * なる（飛び起きる）。アニメーターが止まっている場合に備えて
     * その場でも1回描き直す。声は足さない（光のみ）。
     */
    private fun noteNotificationArrival() {
        lastNotificationAtMs = System.currentTimeMillis()
        Prefs.setLastNotificationAtMs(this, lastNotificationAtMs)
        if (glowView != null && effectKind != EFFECT_NONE) {
            renderGlow(glowLastPhase)
        }
    }

    private fun renderGlow(phase: Float) {
        val view = glowView ?: return
        glowLastPhase = phase
        // v3.9.23 (subtask 1192): 全種別の色を鮮やかな原色寄りへ変える。
        // v3.9.22 の alpha 110〜160＋半径 6dp でも実機（暗めの茶色
        // 背景・未読の紫）で「まだまだグローが弱く見える」「そもそも
        // なんのグローかもわからん」と本人が判定したため。弱いグロー
        // では色の違いで状態を判別できないので、色・alpha・半径・
        // 描画密度をまとめて、色がはっきり判別できる水準まで上げる。
        val targetColor = when (effectKind) {
            EFFECT_BROWSER -> 0xFF2979FF.toInt()
            // v3.9.24: 作業中は本人の希望で鮮やかな緑へ（旧: 赤 F44336。
            // 赤は承認系へ移した）。強さ（alpha・半径・重ね描画）は不変。
            EFFECT_WORKING -> 0xFF00E676.toInt()
            // v3.9.22 (subtask 987): 承認系（承認待ち＋ブラウザ対応必須）
            // はオレンジ、対応待ちは黄色へ入れ替えた（進捗ボードの色
            // 対応に揃える。旧: 承認=黄 F2C94C／対応待ち=オレンジ F0A35E）。
            // v3.9.24: 本人の希望で承認系は赤へ（旧: オレンジ FF6D00）。
            // ブラウザ対応必須も hasUrgentAttention 経由で同じ
            // EFFECT_APPROVAL を使うため、自動で赤に追随する。
            EFFECT_APPROVAL -> 0xFFF44336.toInt()
            EFFECT_WAITING -> 0xFFFFC400.toInt()
            EFFECT_BROWSER_COMPLETED -> 0xFF00BCD4.toInt()
            // v3.9.15: 未読の知らせはみゅーちゃん色の紫（subtask 843）。
            // 既存の青・赤・黄・オレンジ・水色と被らない色にする。
            // v3.9.22 (subtask 987): 明るい背景で埋もれる対策として、
            // まず色を濃くする（CE93D8→AB47BC。ぼかし半径の拡大は
            // しない）。alpha 帯も下記で引き上げる。
            // v3.9.23 (subtask 1192): 鮮やかなバイオレットへ
            // （AB47BC→AA00FF）。青（2979FF）とは色相を離してある。
            EFFECT_UNREAD -> 0xFFAA00FF.toInt()
            // v3.9.25: EFFECT_NONE は即消去せず、遷移側で旧色から
            // フェードアウトさせる（targetAlpha=0 として扱う）。
            else -> glowFromColor
        }
        // v3.9.34 (subtask 1441): 脈打ちの最小値だけ 205→100 へ下げる
        // （最大 255 は維持）。振幅 50→155 で、豆粒サイズでも脈打ちが
        // 判別できるようにする。周期・色・半径は不変。
        val wave = 0.5 - 0.5 * kotlin.math.cos(phase * 2.0 * Math.PI)
        val targetAlpha = when (effectKind) {
            // v3.9.25: 消灯先は alpha 0（遷移で旧色のまま薄くなる）。
            EFFECT_NONE -> 0
            // v3.9.22 追補（本人の追加指示「他の色ももうやっちゃって」）:
            // subtask 987 で未読の紫だけ先に上げた視認性の水準（alpha
            // 110〜160 帯＋半径 6dp）へ、残りの全種別も揃える。色その
            // ものは紫以外変えない。
            // v3.9.23 (subtask 1192): alpha 帯を 205〜255 へ大幅に
            // 引き上げる（下限でも色が判別できる濃さ、ピークは
            // 不透明）。あわせて MascotGlowLayout 側でハローを3回
            // 重ねて密度を上げ、半径も 12dp へ広げる。
            EFFECT_APPROVAL -> (100 + 155 * wave).toInt()
            // subtask 953: 未読（紫）も承認と同じ濃さの帯へ引き上げる。
            // 紫 CE93D8 は全種で最も淡く彩度が低く、
            // 従来の 65〜95 帯では RenderEffect 側の減衰（ぼかした
            // シルエットの alpha との積＋本体に覆われる分）と重なって
            // 実機で「光っていない」ように見えた（2026-11-22 実機報告と
            // スクショの画素計測：輪郭外側の色ズレがオレンジ実測の
            // 約1/4以下）。未読は期限なしで残り続ける唯一の種別なので、
            // 本人が確実に見られた承認と同じ 95〜150 帯＋半径 6dp に揃える。
            // v3.9.22 (subtask 987): 色を濃くした上で alpha 帯も
            // 110〜160 へ引き上げる（半径は 6dp のまま）。
            // v3.9.23 (subtask 1192): 他種別と同様に 205〜255 帯へ。
            EFFECT_UNREAD -> (100 + 155 * wave).toInt()
            // v3.9.22 レビュー修正（subtask 1076、P3）: ブラウザ完了
            // グローだけは両端を透明へ補間する。phase はホップ側で
            // sin 波形（0→1→0）に変換済みのため、160 * phase で
            // 開始 0 から立ち上がり、中央で 160 のピーク、終了は
            // 0 へ落ちる。ピークは他の種別と同じ 110〜160 帯の
            // 上限に収まる（旧: 110 + 50 * phase では両端が 110 で
            // 残り、開始・終了で不連続に出入りしていた）。
            // v3.9.23 (subtask 1192): ピークを 255 へ引き上げる
            // （255 * phase。両端 0 の補間は維持）。
            EFFECT_BROWSER_COMPLETED -> (255 * phase).toInt()
            // v3.9.22 追補: ブラウザ（青）・作業中（赤）・対応待ち
            // （黄）も未読と同じ 110〜160 帯へ（旧: 65〜95 帯）。
            // v3.9.23 (subtask 1192): 全種別 205〜255 帯へ。
            else -> (100 + 155 * wave).toInt()
        }
        // sub 5392: うたた寝グロー。通知が約2時間来ていない間は
        // 目標 alpha だけをゆっくり落としてうとうとさせる。色は
        // 変えないため色相・色の意味（青・緑・赤・黄・紫）は不変。
        // 暗転するのは青（ブラウザ）と緑（作業中）だけ（#2888）。
        // 承認待ち（赤）は「確認されるまで光り続ける」既存仕様
        // （2026-11-21 本人希望）のため対象外で、対応待ち（黄）・
        // 未読（紫）・ブラウザ完了（水色）も対象外。判定は
        // UtataneGlowLogic.isExempt に集約する。状態が無い時は targetAlpha が
        // 0 のままなので、新しい点灯状態は作らない。脈動
        // アニメーターが毎フレーム renderGlow を呼ぶため、経過時間
        // に応じて滑らかに暗くなり、通知到着で即座に戻る。
        val dimmedTargetAlpha = UtataneGlowLogic.dimAlpha(
            targetAlpha,
            if (lastNotificationAtMs > 0L) {
                System.currentTimeMillis() - lastNotificationAtMs
            } else {
                0L
            },
            exempt = UtataneGlowLogic.isExempt(effectKind)
        )
        // v3.9.22 追補: 半径も全種別 6dp へ統一（旧: 承認・完了・
        // 未読だけ 6dp、他は 5dp）。
        // v3.9.23 (subtask 1192): 半径を 12dp へ広げ、キャラの
        // 周りに出る色の面積自体も大きくする（色判別のため）。
        // v3.9.48 (subtask 2072): 半径を固定 12dp からマスコットの
        // 現在サイズ比例へ（グロー案1、本人が 2026-12-01 に承認）。
        // 基準は標準サイズ 180dp で 12dp。小さいサイズでは半径も
        // 縮み、大きいサイズでは広がる。色・alpha 帯は不変。
        // v3.9.49 (subtask 2135): 参照元を touchView.currentSizeDp へ
        // 差し替える（あいすたんレビュー sub 2130 の指摘1）。ピンチ／
        // スライドのリサイズ中は Prefs へ保存される前でも layoutMascot
        // 経由で currentSizeDp が更新されるため、半径がリサイズへ
        // 追従する（旧実装では指を離した瞬間に半径が跳んでいた）。
        // あわせて毎フレームの SharedPreferences 読みも無くなる。
        // touchView がまだ無い初期だけ従来どおり Prefs から取る。
        val currentSizeDp = touchView?.currentSizeDp ?: Prefs.effectiveSizeDp(this)
        val radiusDp = currentSizeDp * 12f / 180f
        // v3.9.25 (subtask 1214): 遷移中は起点（旧色・旧alpha）から
        // 目標（新色・新alpha）へ色と alpha を同時に補間する。
        // 遷移が終わっていれば目標そのまま（従来と同一の値）。
        val t = glowTransitionFraction.coerceIn(0f, 1f)
        val color: Int
        val alpha: Int
        if (t >= 1f) {
            color = targetColor
            // sub 5392: 遷移完了後はうたた寝で暗転した目標 alpha。
            alpha = dimmedTargetAlpha
        } else {
            // 点灯直後（起点 alpha 0）は起点の色が未定（黒）なので、
            // 目標色を起点色にして色相を保ったまま alpha だけ上げる。
            val fromColor = if (glowFromAlpha == 0) targetColor else glowFromColor
            color = blendGlowColor(fromColor, targetColor, t)
            alpha = (glowFromAlpha + (dimmedTargetAlpha - glowFromAlpha) * t)
                .toInt().coerceIn(0, 255)
        }
        glowCurrentColor = color
        glowCurrentAlpha = alpha
        glowHasRendered = true
        if (effectKind == EFFECT_NONE && alpha <= 0) {
            view.setGlow(0, 0f, 0)
            glowCurrentColor = 0
            glowCurrentAlpha = 0
            return
        }
        view.setGlow(
            color,
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, radiusDp, resources.displayMetrics
            ),
            alpha
        )
    }

    /** v3.9.25: グローの遷移状態を畳む（本体窓の付け直し・失敗時の後片付け用）。 */
    private fun resetGlowTransition() {
        // v3.9.28: 回転タイマーも一緒に止める（窓の付け直し後に
        // 古い予約が発火して表示の無いままスケジュールが進むのを防ぐ）。
        stopGlowRotationTimer()
        glowTransitionAnimator?.cancel()
        glowTransitionAnimator = null
        glowTransitionFraction = 1f
        glowFromColor = 0
        glowFromAlpha = 0
        glowCurrentColor = 0
        glowCurrentAlpha = 0
        glowHasRendered = false
        glowLastPhase = 0f
    }

    // --- v3.9.15: 未読メッセージの知らせ（subtask 843） ---
    /**
     * 未読メッセージを1件数える。吹き出しへ入った通常のチャット
     * メッセージと、退避中に届いた通常の表示可能なメッセージが
     * 対象（呼び出しは handleSpeech 側）。
     * 抑制中（対象アプリ前面＝アプリ内で直接読める）の到着はそもそも
     * 数えない。v3.9.16（subtask 900）から、承認（開始・通知・終了）
     * とダウンロード完了は未読に数えない。承認の専用グロー／プールと
     * ダウンロードの配達アニメを、未読グロー＋8秒ホップで邪魔しない・
     * 残さないため。グローとホップを開始する。
     */
    private fun noteUnreadMessage() {
        unreadMessageCount++
        Prefs.setUnreadMessageCount(this, unreadMessageCount)
        refreshEffect()
        armUnreadHop()
    }

    /**
     * 未読をすべて既読にする。チャットを開く操作からのみ呼ぶ
     * （openTargetApp／onForegroundChanged の対象アプリ前面化）。
     * 吹き出しで読んだだけ・吹き出しセッションの終了では呼ばない。
     */
    private fun clearUnreadMessages() {
        if (unreadMessageCount <= 0) return
        unreadMessageCount = 0
        Prefs.setUnreadMessageCount(this, 0)
        handler.removeCallbacks(unreadHopRunnable)
        refreshEffect()
    }

    /** 未読ホップの繰り返しを張り直す（重複予約しないよう一度外す）。 */
    private fun armUnreadHop() {
        handler.removeCallbacks(unreadHopRunnable)
        handler.postDelayed(unreadHopRunnable, UNREAD_HOP_INTERVAL_MS)
    }

    /**
     * 未読がある間の注意引きの跳ね。到着時の反応ホップ（playReactHop）
     * と同じ跳ねを繰り返す。オーバーレイ非表示・抑制中・退避中・消滅
     * フェード中・ドラッグ中・吹き出し展開中／見返し中はその回を飛ばす
     * （Runnable 自体は未読がある間は回り続け、条件が整えば次の回で
     * 跳ねが復帰する）。グロー側は refreshEffect の再解決で追随する。
     */
    private fun playUnreadHop() {
        if (!isOverlayShown || suppressed || Prefs.isHidden(this)) return
        if (overlayFadingOut) return
        if (dragPhase != DragPhase.NONE) return
        if (bubbleExpanded || bubbleBrowsing) return
        playReactHop()
    }

    /**
     * v3.0: ブラウザ操作中状態を最新化する: ブラウザアニメへ切り替え（最優先）、
     * アクション文の小窓を更新し、解除タイマー（最後の更新から約30秒、STATUS_EXPIRY_MS）を張り直す。
     * 通知イベントのほか、SpeechListener の存在確認（ACTION_BROWSER_ALIVE）からも
     * 呼ばれる。作業中状態とは独立に保持され、ブラウザ終了後はその時点で生きている
     * 下位状態（作業中など）へ戻る。
     * v3.8: タイマーは作業中状態と同じ世代＋期限方式で管理する（仕様書 §57）。
     */
    private fun updateBrowserStatus(actionText: String) {
        // v3.9.22 (subtask 996): 小窓の短時間表示は、ブラウザ開始と
        // アクション文の変化という「意味のある状態変化」でだけ始める
        val wasActive = browserActive
        val textChanged = actionText.isNotBlank() && actionText != browserActionText
        browserActive = true
        if (actionText.isNotBlank()) browserActionText = actionText
        if (!wasActive || textChanged) armBrowserPeek()
        refreshAnimState()
        refreshEffect()
        syncBrowserTextWindow()
        armBrowserTimeout()
    }

    /** v3.9.22: ステータス小窓の短時間表示を開始する（subtask 996）。 */
    private fun armBrowserPeek() {
        // v3.9.22 レビュー修正（subtask 1076）: 前面抑制中は一時表示の
        // 予約（期限の再設定）を作らない。抑制中は suppressOverlay が
        // 期限をゼロにしているが、抑制中の状態変化でここが呼ばれて
        // 期限が張り直されると、復帰直後に小窓が出てしまう。作業状態
        // と完了履歴の更新自体は呼び出し側で続けており、復帰時は
        // 有効なグローだけが描かれる。
        if (suppressed) return
        val duration = bubbleDurationMsFor(browserActionText)
            .coerceAtMost(BROWSER_PEEK_MAX_MS)
        browserPeekDeadlineElapsedMs =
            SystemClock.elapsedRealtime() + duration
        handler.removeCallbacks(browserPeekRunnable)
        handler.postDelayed(browserPeekRunnable, duration)
    }

    private fun armBrowserTimeout() {
        browserDeadlineElapsedMs = SystemClock.elapsedRealtime() + STATUS_EXPIRY_MS
        scheduleNextStateExpiry()
    }

    /**
     * v3.0: ブラウザ操作中状態を解除する。
     * v3.9.27 (subtask 1259) で解除経路を生存確認の失効に一本化した
     * （作業中状態と同じ考え方。「通常通知の到着」「対象通知の
     * 消滅」の両経路を廃止。ACTION_BROWSER_REMOVED の受け口は
     * 互換のために残すが SpeechListener は送信しない）。
     * あわせて、ブラウザタスクの完了信号で残りが無くなった場合の
     * 解除（ACTION_BROWSER_COMPLETED 経路）は、通知の削除ではなく
     * 明示的な完了の知らせなので従来どおり即時解除する。
     * 承認待ちはここでも解除しない（仕様書 §57）。
     */
    private fun clearBrowserStatus() {
        if (!browserActive) return
        browserDeadlineElapsedMs = 0
        browserActive = false
        browserActionText = ""
        // v3.9.22 (subtask 996): 短時間表示の予約も一緒に畳む
        handler.removeCallbacks(browserPeekRunnable)
        browserPeekDeadlineElapsedMs = 0
        scheduleNextStateExpiry()
        refreshAnimState()
        refreshEffect()
        syncBrowserTextWindow()
    }

    private fun previewText(title: String, body: String): String {
        val text = when {
            title.isNotBlank() && body.isNotBlank() -> "$title: $body"
            title.isNotBlank() -> title
            else -> body
        }
        return text.replace('\n', ' ').take(80)
    }

    // ---------- 状態遷移 ----------

    /** 表示中/抑制中 -> 退避中: オーバーレイを消し、呼び戻し通知を出す。サービスは生存し続ける。 */
    private fun hideOverlayInternal() {
        if (Prefs.isHidden(this)) return
        // v3.6.0: 退避したら隅フリックのスライド移動は止める
        cancelCornerSlide()
        // v3.9.22 (subtask 1050): 手動退避では到着リリースの保留も破棄する
        pendingArrivalRelease = null
        // v3.8: 吹き出しの自動進行も止める（セッションは removeBubbleView が畳む）
        disarmBubbleTimer()
        // v2.3: 即時除去ではなく、早めのフェードアウト（160ms）で消す
        removeOverlayViewAnimated()
        Prefs.setHidden(this, true)
        clearStopConfirmation()
        showRecallNotification()
        updateForegroundNotification()
    }

    /**
     * 退避中 -> 表示中（明示的な呼び戻し専用）。
     * 抑制条件（対象アプリが前面）の間は View を出さず、前面が変わったタイミングで自動表示する。
     * v2.3: 消滅フェード中の呼び戻しは、フェードを取り消してその場で復帰させる。
     */
    private fun showOverlayInternal() {
        Prefs.setHidden(this, false)
        clearStopConfirmation()
        // v3.8: 復帰時にも状態タイマーの期限を照合する（§57）
        reconcileStateTimeouts()
        if (!suppressed) {
            if (rootView == null) showOverlay()
            else if (overlayFadingOut) {
                restoreFadingOverlay()
                slideToCorner(currentCorner())
            }
            // v3.6.4: View が残ったままの復帰でも再配置を予約する
            else requestAuxRelayoutAfterRestore()
        }
        cancelRecallNotification()
        updateForegroundNotification()
    }

    /** 通知からの完全停止を確定し、設定を開ける停止通知を残す。 */
    private fun stopCompletely() {
        Prefs.setResidentEnabled(this, false)
        Prefs.setHidden(this, false)
        cancelRecallNotification()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        try {
            val notification = Notification.Builder(this, CHANNEL_FGS)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle("みゅーちゃんは止まっています")
                .setContentIntent(settingsPendingIntent())
                .setAutoCancel(true)
                .build()
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_STOPPED_ID, notification)
        } catch (e: RuntimeException) {
            Log.w("MascotService", "Unable to show stopped notification", e)
        }
        stopSelf()
    }

    private fun removeOverlayView() {
        overlayFadingOut = false
        isOverlayShown = false
        handler.removeCallbacks(placementInsetsPoll)
        handler.removeCallbacks(gestureInsetsRedispatchPoll)
        // v3.9.22 (subtask 1050): 窓の破棄では到着リリースの保留も破棄する
        pendingArrivalRelease = null
        // subtask 1753: IME・安全領域の再評価の保留も、窓の破棄で明示的
        // に片付ける（Codex先生レビュー subtask 1752 の要修正2。到着
        // リリースの保留と同じ扱い。復帰は新しい窓で始まるため、古い
        // 保留を持ち越さない）
        imeReevalPending = false
        cancelReactHop()
        // v3.6.4: 復帰後の再配置の予約が残っていたら取り消す
        cancelAuxRelayoutRequest()
        cancelCornerSlide()
        // v3.6.6: 隅フリック到達後の最終再配置の予約も無効化する（§50）
        cornerAuxRelayoutGen++
        // v2.2: 本体に張り付く吹き出し・パネルも必ず一緒に片付ける
        // v2.6: 判定ビューは本体窓の子ビューなので、rootView の除去で一緒に消える。
        // v2.6.2: 吹き出しは別窓に戻ったため、removeBubbleView が吹き出し窓の
        // 除去まで担う。ここでは参照と状態のリセットを確実に行う。
        // v2.5.3: 状態フェードが進行中なら先に畳む（コールバックが除去後に
        // 触らないよう、アニメーター取消しとフォールバック解除を最初に行う）
        stateFadeAnimator?.cancel()
        stateFadeAnimator = null
        stateFadeFallback?.let { handler.removeCallbacks(it) }
        stateFadeFallback = null
        stateFadeInProgress = false
        stateFadeTargetLayer = -1
        // v3.6.1: 半透明化の状態も畳む（次回表示は不透明・目標リセットで始まる）
        cancelTopFade()
        // v3.9.42 (subtask 1962): IME フェードの状態も畳む（次回表示は
        // 不透明・目標リセットで始まり、IME状態は再評価で読み直す）
        imeFadeAnimator?.cancel()
        imeFadeAnimator = null
        imeFadeTarget = 1f
        // v3.8: 状態エフェクトの印も畳む（アニメーター停止＋参照解除。§57）
        effectAnimator?.cancel()
        effectAnimator = null
        resetGlowTransition()
        glowView = null
        effectKind = EFFECT_NONE
        removeBubbleView()
        removeBrowserTextWindow()
        // v3.0: 保留中のデコード結果を無効化してから素材を止める
        animGen++
        stopMascotDrawables()
        // v3.3: プール保留とドラッグ状態（フェーズ・バネループ）もリセットする
        pendingPoolKey = null
        pendingPool = emptyList()
        dragPhase = DragPhase.NONE
        stopDragTiltLoop()
        // subtask 1581 工程3修正1 (P1-2): 窓の破棄では追加した拡大状態も
        // 消す。ビューと currentAssetRes は破棄されるが、フラグと幾何状態
        // だけが残ると、再表示後の最初のリリースで古い拡大枠が使われる。
        // 保留中のホップは cancelReactHop（直前）で一緒に消している。
        releaseExpandedActive = false
        releaseExpandedOriginX = 0
        releaseExpandedOriginY = 0
        releaseExpandedFrameW = 0
        releaseExpandedFrameH = 0
        // subtask 1621: リサイズマスクの復帰予約も一緒に取り消す
        cancelResizeAlphaMask()
        rootView?.let {
            it.animate().cancel()
            try {
                windowManager?.removeView(it)
            } catch (e: Exception) {
                // v3.6.4: 本体窓の除去失敗も記録する（§48）
                Log.w("MascotService", "removeView failed in removeOverlayView", e)
            }
        }
        rootView = null
        // subtask 1458: 除去したビューの除外矩形の記録を捨てる。
        // 次に作るビューは除外未設定のため、キャッシュが残ると
        // 設定がスキップされてしまう。
        lastGestureExclusionRects = null
        // subtask 1768: 旧ビューの除外更新の予約と配信インセットの
        // 保持も破棄する（imeReevalPending の片付けと同じ扱い）。
        handler.removeCallbacks(gestureExclusionApplyRunnable)
        gestureExclusionApplyQueued = false
        gestureExclusionUpdatePending = false
        pendingDeliveredGestureInsets = null
        // subtask 1771: 移動後の再配信予約も破棄する（除去したビューへ
        // requestApplyInsets が届かないようにする）。
        handler.removeCallbacks(gestureInsetsRedispatchAfterMoveRunnable)
        gestureInsetsRedispatchAfterMoveQueued = false
        bodyWindowBounds = null
        artworkContainer = null
        animWrap = null
        mascotStack = null
        layerViews = arrayOf(null, null)
        currentAssetRes = 0
        overlayParams = null
        appliedPeekWindow.setEmpty()
        touchView = null
    }

    // （v2.6: 判定ビューは表示窓の子ビューのため、専用ウィンドウの片付けは不要になった）

    /**
     * v2.3: 消滅トランジション付きでオーバーレイを片付ける（退避・抑制入り用）。
     * コンテナ（rootView）自体へフェードアウト＋わずかなスケールダウン（160ms）を掛け、
     * 終了後に実際に除去する。呼吸（animWrap）とは別階層なので競合しない。
     * 世代番号で照合し、途中で再表示された場合は除去を取り消す（restoreFadingOverlay）。
     * 終了コールバックが飛ばない環境向けにフォールバック除去も予約する。
     */
    private fun removeOverlayViewAnimated() {
        val view = rootView
        if (view == null) {
            removeOverlayView()
            return
        }
        if (overlayFadingOut) return // 既に消滅中なら二重に走らせない
        overlayFadingOut = true
        isOverlayShown = false
        handler.removeCallbacks(placementInsetsPoll)
        handler.removeCallbacks(gestureInsetsRedispatchPoll)
        val gen = ++overlayTransitionGen
        val wasCompleting = browserCompletionPlaying
        cancelReactHop()
        if (wasCompleting) refreshEffect()
        stopBreathing()
        // v3.9.15: 吹き出し・ステータス小窓も本体と一緒にフェードアウトさせる
        // （subtask 842。従来はここで即時除去していたが、吹き出しと小窓は
        // 本体とは別窓のため、本体だけフェードして小窓類がパッと消える
        // 見え方になっていた）。本体のフェード時間（FADE_OUT_MS = 160ms）に
        // 合わせて消すため、単独の消滅時（400ms）より短い時間を渡す。
        // 吹き出しが無い場合はセッション状態だけ畳む。
        // 判定ビューは消えゆく本体へのタッチを受けないよう無効化する
        // （ビュー自体はコンテナの子として残る）。
        if (bubbleView != null) hideSpeechBubble(FADE_OUT_MS) else removeBubbleView()
        hideBrowserTextWindowAnimated(FADE_OUT_MS)
        touchView?.isEnabled = false
        view.animate().cancel()
        // 開始値は animator 起動前に設定する
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        // v2.6.1: スケールの基準点は窓全体ではなく表示枠の底辺中央にする
        // （吹き出し非表示時の v2.6 の見え方と一致させる）。
        // v2.6.2: 基準点は表示枠そのものの底辺中央（数式は不変。
        // グロー余白の導入後はオフセット＝余白ぶんで、基準点は余白を
        // 含まない表示枠の底辺中央に一致する）。
        view.pivotX = extraLeftPx() + overlayWidthPx() / 2f
        view.pivotY = (extraTopPx() + overlayHeightPx()).toFloat()
        view.animate()
            .alpha(0f).scaleX(0.92f).scaleY(0.92f)
            .setDuration(FADE_OUT_MS)
            .withEndAction {
                if (gen == overlayTransitionGen && rootView === view) removeOverlayView()
            }
            .start()
        handler.postDelayed({
            if (gen == overlayTransitionGen && rootView === view) removeOverlayView()
        }, FADE_OUT_MS + 150L)
    }

    /**
     * v2.3: 消滅フェード中に再表示要求が来た場合: フェードを取り消し、
     * 不透明・等倍に戻して呼吸を再開する（View は作り直さない）。
     */
    private fun restoreFadingOverlay() {
        if (!overlayFadingOut) return
        overlayFadingOut = false
        overlayTransitionGen++
        val view = rootView ?: return
        view.animate().cancel()
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        isOverlayShown = true
        readPlacementInsets()
        startPlacementInsetsPolling()
        startGestureInsetsRedispatchPolling()
        // v2.5.2: 消滅フェードを跨いだ復帰でも、表示レイヤーの alpha 類が
        // 中間値で残らないよう現在の状態で表示を張り直す（幽霊化対策。
        // v2.5.1 の pinMascotLayerStates の後継処理）。復帰時はフェードしない。
        pinCurrentAnimLayer()
        // v3.9.15: 消滅フェード中に復帰が来たら、吹き出し・ステータス小窓の
        // フェードも止めて不透明に戻す（subtask 842）。吹き出し側は
        // syncBubbleView が世代を進めて止めるが、アニメーター自体はここで
        // 同期的に止める（投稿された同期が走る前にフェードが完了して
        // 除去されるのを防ぐため）。ステータス小窓はこの後の
        // syncBrowserTextWindow が表示／非表示を決め直す。
        if (bubbleFadingOut) {
            speechGeneration++
            bubbleFadingOut = false
            bubbleView?.animate()?.cancel()
            bubbleView?.alpha = 1f
            syncBubbleView()
        }
        if (browserTextFadingOut) {
            browserTextFadeGen++
            browserTextFadingOut = false
            browserTextView?.animate()?.cancel()
            browserTextView?.alpha = 1f
        }
        syncBrowserTextWindow()
        // v3.6.4: 即時同期は残しつつ、レイアウト確定後にも再配置する
        // （復帰直後は座標・寸法・インセットがまだ最終値でない可能性があるため）
        requestAuxRelayoutAfterRestore()
        startBreathing()
        // v2.6: 判定ビューはコンテナの子として残っているため、無効化を解除するだけ
        touchView?.isEnabled = true
        // 呼び戻し側が続けてスライドを始めた場合は、その到着時に再評価する。
        postImeLayoutReevaluation("fade-restore")
    }

    /**
     * v3.6.4: 復帰後に小窓（吹き出し・ステータス）の再配置を予約する
     * （仕様書 §48。Codex先生の設計レビュー第2弾・第3弾の推奨構成）。
     *
     * 【背景】v3.6.3 でも、本人の実機では「Muse を開いて閉じた後」に
     * ステータス小窓が本体へ被る事象が残った。切り分けの結論は、排除
     * 矩形そのものではなく「復帰時に再配置が呼ばれる保証がない」こと:
     * unsuppressOverlay には再配置を一切呼ばない復帰経路があり、
     * restoreFadingOverlay の即時同期も、復帰直後の座標・寸法・
     * インセットが最終値になる前の計算だった可能性がある。
     *
     * 【方式】二段構えにする。本関数は「要求」だけを行い、実際の
     * 再配置は本体 View のレイアウト確定後（次の pre-draw）に実行する。
     * - 世代カウンタ（auxRelayoutGen）で要求を管理し、新しい要求が
     *   来たら古い要求の実行・保険はすべて無効化される。
     * - pre-draw リスナーは1回だけ使って自ら解除する。再配置の実行
     *   （runAuxRelayout）が layoutAuxiliaryWindows を呼ぶため、
     *   リスナーを残したままだと再入する。実行済み世代の記録でも
     *   二重実行を防ぐ。
     * - pre-draw が飛ばない環境向けに、遅延実行の保険も同じ世代で
     *   予約する（出現トランジションのフォールバックと同じ考え方）。
     * 小窓が何も出ていない状態で実行されても layoutAuxiliaryWindows
     * 側が即座に返るため無害。
     */
    private fun requestAuxRelayoutAfterRestore() {
        val view = rootView ?: return
        val gen = ++auxRelayoutGen
        cancelAuxRelayoutListener()
        if (!view.isAttachedToWindow) {
            // 生成直後で未接続なら、接続後のキューで世代を照合して実行する
            view.post {
                if (gen == auxRelayoutGen && rootView === view) runAuxRelayout(gen)
            }
            return
        }
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                runAuxRelayout(gen)
                return true
            }
        }
        auxRelayoutListener = listener
        try {
            view.viewTreeObserver.addOnPreDrawListener(listener)
        } catch (e: Exception) {
            Log.w("AuxLayout", "failed to add pre-draw listener for aux relayout", e)
            auxRelayoutListener = null
            view.post {
                if (gen == auxRelayoutGen && rootView === view) runAuxRelayout(gen)
            }
            return
        }
        // 保険: pre-draw が配送されない環境でも、確定後に再配置する
        handler.postDelayed({
            if (gen == auxRelayoutGen && rootView === view) runAuxRelayout(gen)
        }, AUX_RELAYOUT_FALLBACK_MS)
    }

    /** 予約済みの pre-draw リスナーがあれば解除する。 */
    private fun cancelAuxRelayoutListener() {
        val listener = auxRelayoutListener ?: return
        auxRelayoutListener = null
        try {
            rootView?.viewTreeObserver?.removeOnPreDrawListener(listener)
        } catch (_: Exception) {
        }
    }

    /** 予約を取り消す（本体の除去・破棄時。古い世代の保険も無効化される）。 */
    private fun cancelAuxRelayoutRequest() {
        auxRelayoutGen++
        cancelAuxRelayoutListener()
    }

    /**
     * 再配置の実行本体。世代が古い／実行済みの場合は何もしない。
     * 先にリスナーを解除してから配置するため、配置中の描画要求で
     * 再入することはない。実行後に実座標の検証ログを出す。
     */
    private fun runAuxRelayout(gen: Int) {
        if (gen != auxRelayoutGen) return
        if (auxRelayoutExecutedGen == gen) return
        auxRelayoutExecutedGen = gen
        cancelAuxRelayoutListener()
        if (rootView == null) return
        layoutAuxiliaryWindows("restore")
        verifyAuxLayoutOnScreen()
    }

    /**
     * v3.6.6: 隅フリックのスライド到達後に、小窓の最終再配置を予約する
     * （仕様書 §50。Codex先生のレビュー処方）。
     *
     * 【背景】スライド中は毎フレーム applyWindowGeometry 経由で小窓も
     * 再配置されるが、到達フレームの小窓計算は本体窓のレイアウト確定
     * 前に行われるため、到達後にブラウザステータス小窓が本体へ重なった
     * まま残る事象が実機で確認された（2026-11-17）。到達確定
     * （moveOverlayTo）の直後に、次の描画タイミング（postOnAnimation）
     * で1回だけ再配置し直し、本体確定後の座標で小窓位置を保証する。
     *
     * 【方式】復帰経路用の requestAuxRelayoutAfterRestore とは世代
     * （cornerAuxRelayoutGen）を分けた独立の仕組みにする（あちらは
     * 復帰専用の pre-draw＋保険の二段構え、こちらはスライド到達専用の
     * 単発実行）。実行時点で、本体 View の同一性・接続状態・抑制中で
     * ないこと・非表示設定でないことを確認し、どれか欠ければ何も
     * しない。世代は新しいスライドの開始（cancelCornerSlide）と
     * 本体の除去（removeOverlayView）でも進み、古い予約は無効化される。
     * 小窓が何も出ていない状態で実行されても layoutAuxiliaryWindows
     * 側が即座に返るため無害。
     */
    private fun scheduleCornerAuxRelayout() {
        val view = rootView ?: return
        val gen = ++cornerAuxRelayoutGen
        val moveGen = slideGeneration
        view.postOnAnimation {
            if (gen != cornerAuxRelayoutGen || moveGen != slideGeneration) return@postOnAnimation
            if (cornerAuxRelayoutExecutedGen == gen) return@postOnAnimation
            cornerAuxRelayoutExecutedGen = gen
            if (rootView !== view) return@postOnAnimation
            if (!view.isAttachedToWindow) return@postOnAnimation
            if (suppressed) return@postOnAnimation
            if (Prefs.isHidden(this@MascotService)) return@postOnAnimation
            layoutAuxiliaryWindows("corner")
            logCornerAuxRelayoutResult()
        }
    }

    /**
     * v3.6.6: スライド到達後の最終再配置の結果を1回だけ記録する
     * （仕様書 §50）。採用された小窓矩形（各窓の LayoutParams から
     * 復元）と計算上の検証用矩形（visualRect。layoutAuxiliaryWindows
     * と同じ作り方）との交差有無を、論理座標とあわせて出す。
     * 毎フレームではなく、最終再配置の実行時に限る。
     */
    private fun logCornerAuxRelayoutResult() {
        val visual = auxVisualBoundsOnScreen()
        val m = dp(AUX_VISUAL_MARGIN_DP)
        val visualRect = Rect(
            Math.floor(visual.left.toDouble()).toInt() - m,
            Math.floor(visual.top.toDouble()).toInt() - m,
            Math.ceil(visual.right.toDouble()).toInt() + m,
            Math.ceil(visual.bottom.toDouble()).toInt() + m
        )
        fun rectOf(attached: Boolean, p: WindowManager.LayoutParams?): Rect? {
            if (!attached || p == null) return null
            return Rect(p.x, p.y, p.x + p.width, p.y + p.height)
        }
        val statusRect = rectOf(browserTextAttached, browserTextParams)
        val bubbleRect = rectOf(bubbleAttached, bubbleParams)
        val statusHit = statusRect != null && Rect.intersects(statusRect, visualRect)
        val bubbleHit = bubbleRect != null && Rect.intersects(bubbleRect, visualRect)
        Log.d(
            "AuxLayout",
            "corner relayout: logical=($logicalX,$logicalY) visualRect=$visualRect" +
                " status=$statusRect" + (if (statusHit) " INTERSECTS" else "") +
                " bubble=$bubbleRect" + (if (bubbleHit) " INTERSECTS" else "")
        )
    }

    /**
     * v3.6.4: 再配置後の実座標検証（仕様書 §48）。計算上の配置と実画面の
     * 表示が一致しているかをログで切り分けられるようにする。
     * - 本体窓の実位置（getLocationOnScreen）と計算上の左上
     *   （mascotScreenX/Y）の差
     * - 計算上の排除矩形（検証用 visualRect）と、表示中の小窓の実矩形
     *   （実位置＋実寸）の交差の有無
     * 「計算上は非交差・実画面では交差」なら座標変換・変形・ウィンドウ
     * 反映の問題と確定できる。交差を検出した場合は警告レベル、それ以外
     * はデバッグレベルの1行だけを出す（通常運用の邪魔にならない形）。
     * 呼び出しは復帰後の再配置（runAuxRelayout）時に限る。
     */
    private fun verifyAuxLayoutOnScreen() {
        val view = rootView ?: return
        if (!view.isAttachedToWindow) return
        val loc = IntArray(2)
        try {
            view.getLocationOnScreen(loc)
        } catch (e: Exception) {
            Log.w("AuxLayout", "verify: getLocationOnScreen failed for root view", e)
            return
        }
        val calcX = mascotScreenX()
        val calcY = mascotScreenY()
        // 計算上の検証用矩形（layoutAuxiliaryWindows と同じ作り方）
        val visual = auxVisualBoundsOnScreen()
        val m = dp(AUX_VISUAL_MARGIN_DP)
        val visualRect = Rect(
            Math.floor(visual.left.toDouble()).toInt() - m,
            Math.floor(visual.top.toDouble()).toInt() - m,
            Math.ceil(visual.right.toDouble()).toInt() + m,
            Math.ceil(visual.bottom.toDouble()).toInt() + m
        )
        val sb = StringBuilder()
        sb.append("verify: root actual=(").append(loc[0]).append(',').append(loc[1])
            .append(") calc=(").append(calcX).append(',').append(calcY)
            .append(") visualRect=").append(visualRect)
        var intersects = false
        fun checkWindow(name: String, window: View?, attached: Boolean) {
            if (window == null || !attached || !window.isAttachedToWindow) return
            val wloc = IntArray(2)
            try {
                window.getLocationOnScreen(wloc)
            } catch (_: Exception) {
                return
            }
            val r = Rect(wloc[0], wloc[1], wloc[0] + window.width, wloc[1] + window.height)
            val hit = Rect.intersects(r, visualRect)
            if (hit) intersects = true
            sb.append(' ').append(name).append('=').append(r)
                .append(if (hit) " INTERSECTS" else " ok")
        }
        checkWindow("status", browserTextView, browserTextAttached)
        checkWindow("bubble", bubbleView, bubbleAttached)
        if (intersects) {
            Log.w("AuxLayout", sb.toString())
        } else {
            Log.d("AuxLayout", sb.toString())
        }
    }

    /**
     * v2.3: 出現トランジション（showOverlay の初回配置後に呼ぶ）。
     * コンテナへフェードイン＋わずかなスケールアップ（180ms）を掛け、
     * 定常アニメ（呼吸）はトランジション完了後に開始して合流させる。
     */
    private fun playAppearTransition(container: FrameLayout) {
        val gen = ++overlayTransitionGen
        // v2.6.1: スケールの基準点は表示枠の底辺中央（removeOverlayViewAnimated
        // 側と同じ基準）。オフセットはグロー余白ぶん（導入前は 0）。
        container.pivotX = extraLeftPx() + overlayWidthPx() / 2f
        container.pivotY = (extraTopPx() + overlayHeightPx()).toFloat()
        container.animate().cancel()
        container.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(FADE_IN_MS)
            .withEndAction {
                if (gen == overlayTransitionGen && rootView === container) {
                    container.alpha = 1f
                    container.scaleX = 1f
                    container.scaleY = 1f
                    startBreathing()
                }
            }
            .start()
        // フォールバック: 終了コールバックが飛ばなくても不透明化と呼吸開始を保証する
        handler.postDelayed({
            if (gen == overlayTransitionGen && rootView === container) {
                container.alpha = 1f
                container.scaleX = 1f
                container.scaleY = 1f
                startBreathing()
            }
        }, FADE_IN_MS + 150L)
    }

    // ---------- 診断セクション（v2.5.4〜v2.5.5）は v2.6 で削除 ----------
    // 幽霊化の切り分けは完了し、原因（複数窓構成）が確定したため、診断トグル
    // A〜D と透明度チェーン読み出しは v2.6 で撤去した（経緯は仕様書 §23〜§25）。

    // ---------- v2.1: 対象アプリ前面の監視と抑制 ----------

    /** 使用状況へのアクセスが許可されているか。未許可なら抑制機能は完全にOFF。 */
    private fun hasUsageAccess(): Boolean {
        return try {
            val appOps = getSystemService(AppOpsManager::class.java) ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 前面アプリの変化を UsageStatsManager のイベントで検出する。
     * ポーリングは約900ms間隔で、変化があったときだけ表示切替を行う。
     * 使用状況アクセスが未許可の間は一切干渉しない。
     */
    private fun pollForeground() {
        // v3.9.19: 通知リスナーの健全性チェック（subtask 936）。
        // 前面ポーリングに相乗りし、実行は
        // LISTENER_HEALTH_CHECK_INTERVAL_MS（5分）に間引く。
        // 使用状況アクセスの有無に依らず確認するため、早期 return
        // より前に置く。未接続のまま放置されると通知が届かず
        // グロー全種が止まる（933 の再調査 §3）。
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastListenerHealthCheckElapsedMs >=
            LISTENER_HEALTH_CHECK_INTERVAL_MS
        ) {
            lastListenerHealthCheckElapsedMs = nowElapsed
            SpeechListener.ensureListenerConnection(this)
            // v4.0.11 (sub 4017): 他アプリのライブ通知の追跡も
            // 5分ごとに合わせ直す（取りこぼしからの自己回復。
            // 中継への通信は増えない端末内の走査だけ）。
            if (Build.VERSION.SDK_INT >= 36) SpeechListener.resyncLiveChips()
        }
        // v3.8: 状態タイマーの期限照合（§57）。イベントが来なくても、
        // 前面ポーリングのたびに単調時計の期限を確認し、過ぎていれば
        // 解除する（120秒タイマーの「期限そのもの」での満了保証）。
        reconcileStateTimeouts()
        if (hasUsageAccess()) {
            val usm = getSystemService(UsageStatsManager::class.java)
            if (usm != null) {
                val now = System.currentTimeMillis()
                // 初回は遡って「現在の前面」を拾い、以降は前回以降の
                // イベントだけを見る。
                // v3.9.22 (subtask 1051): 初回の遡りを5分から24時間へ
                // 広げる。対象アプリを開いたまま5分以上経ってサービス
                // だけが再起動すると、5分の窓では復帰イベントを拾えず
                // 次の画面切り替えまで表示が残る抜けがあった（先生の
                // 設計回答の「抜け1」）。24時間以内の最新の復帰が、
                // そのまま現在の前面とみなせる。
                val begin = if (firstPoll) {
                    now - FG_INITIAL_LOOKBACK_MS
                } else {
                    lastPollEventTs - 1000L
                }
                firstPoll = false
                lastPollEventTs = now
                try {
                    val events = usm.queryEvents(begin, now)
                    if (events != null) {
                        val event = UsageEvents.Event()
                        var latestFg: String? = null
                        var latestFgTs = 0L
                        while (events.hasNextEvent()) {
                            events.getNextEvent(event)
                            if (event.eventType ==
                                UsageEvents.Event.ACTIVITY_RESUMED
                            ) {
                                latestFg = event.packageName
                                latestFgTs = event.timeStamp
                            }
                        }
                        // v3.9.22: イベントが取れない回は「判定不能」
                        // として判定を据え置く（対象アプリ確認後の
                        // 一時的な判定不能では非表示を維持する）
                        // v3.9.22 レビュー修正（subtask 1076）: イベント
                        // 時刻が現在の判定の基準時刻より古い使用状況
                        // イベントでは判定を上書きしない。重なり窓で
                        // 直前の別アプリの再開イベントを再取得しても、
                        // ユーザー補助の即時判定（対象アプリ前面で
                        // 抑制中）を解除しないため。
                        if (latestFg != null) {
                            if (latestFgTs >= fgVerdictAtMs) {
                                fgVerdict = verdictFor(latestFg)
                                fgVerdictSource = FgSource.USAGE_STATS
                                fgVerdictAtMs = latestFgTs
                                if (latestFg != currentForegroundPkg) {
                                    currentForegroundPkg = latestFg
                                    onForegroundChanged(latestFg)
                                }
                            } else {
                                Log.d(
                                    "Foreground",
                                    "ignore stale usage event: " +
                                        "pkg=$latestFg ts=$latestFgTs " +
                                        "verdictAt=$fgVerdictAtMs " +
                                        "source=$fgVerdictSource"
                                )
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        // v3.9.22 (subtask 1051): 起動時の初回判定の完了処理
        completeInitialForegroundCheck()
    }

    /** v3.9.22: パッケージ名から前面判定（3値のうち対象か否か）を決める。 */
    private fun verdictFor(pkg: String): FgVerdict {
        val target = Prefs.targetPackage(this)
        return if (target != null && pkg == target && pkg != packageName) {
            FgVerdict.TARGET
        } else {
            FgVerdict.OTHER
        }
    }

    /** v3.9.22: 現在の入力メソッド（キーボード）のパッケージ名。 */
    private fun currentImePackage(): String? {
        return try {
            val flat = android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure.DEFAULT_INPUT_METHOD
            ) ?: return null
            android.content.ComponentName.unflattenFromString(flat)?.packageName
        } catch (_: Exception) {
            null
        }
    }

    /**
     * v3.9.22: 起動時の初回判定が済んだ時点で、表示するかどうかを
     * 一度だけ決める（subtask 1051）。対象アプリが前面と分かったら
     * 出さない（抑制は onForegroundChanged 側で入り済み）。判定不能の
     * まま終わった場合は表示側へ倒す（権限やイベントの都合で永遠に
     * 出なくなるのを避ける）。
     */
    private fun completeInitialForegroundCheck() {
        if (fgInitialCheckDone) return
        fgInitialCheckDone = true
        if (fgVerdict == FgVerdict.TARGET) return
        if (suppressed || rootView != null) return
        if (Prefs.isHidden(this) || !Prefs.isResidentEnabled(this)) return
        showOverlay()
        cancelRecallNotification()
    }

    private fun onForegroundChanged(fgPkg: String) {
        val target = Prefs.targetPackage(this)
        if (target != null && fgPkg == target && fgPkg != packageName) {
            // v3.9.81 (sub 3357): 起動要求の前面化を確認できたので、
            // 承認解除と診断確定をここで行う（通常抑制と既読化は
            // 従来どおりこの経路が担う）
            confirmPendingLaunch()
            suppressOverlay()
            // v3.9.15: 対象アプリを直接開いて読んだ場合も既読にする
            // （subtask 843。タップ経路以外でチャットを開いた場合）。
            clearUnreadMessages()
        } else {
            unsuppressOverlay()
        }
    }

    /** 対象アプリが前面になった: オーバーレイだけ一時的に隠す。退避ではないので呼び戻し通知は出さない。 */
    private fun suppressOverlay() {
        if (suppressed) return
        suppressed = true
        isSuppressed = true
        // v3.9.22 再々レビュー修正（subtask 1084、P3）: 完了ステータス
        // の表示用テキストと peek 期限の消去は、手動退避中の早期
        // リターンより前に行う。従来は消去が早期リターンの後ろに
        // あったため、完了小窓が出ている間に手動で隠し、対象アプリ
        // に入ってから「再表示」を選ぶと、抑制に入る経路では消去が
        // 走らず、既読化タイマーの満了前にアプリを離れた時点で古い
        // 完了文が表示され得た。既読化の履歴
        // （pendingBrowserCompletionKeys）とタイマーは従来どおり
        // 表示とは分けて進める。
        browserCompletionStatusText = ""
        handler.removeCallbacks(browserPeekRunnable)
        browserPeekDeadlineElapsedMs = 0
        if (Prefs.isHidden(this)) return // 退避中なら何もしない（再表示もしない）
        // v3.8: 抑制中は吹き出しタイマーを止める（残り時間はメッセージ側に
        // 保持されるが、抑制の片付けでセッション自体が畳まれる）
        disarmBubbleTimer()
        // v3.9.22 (subtask 1051): 前面が確定したら、本体・ステータス
        // 小窓・吹き出しの3窓を即時に取り外す（従来のフェードアウト
        // では、消え切るまでの間も本文の上に残っていた）。あわせて
        // 短時間表示の小窓予約と到着リリースの保留もその場で畳む
        // （本体・小窓・吹き出しの除去と完了ホップの取消しは
        // removeOverlayView が担う）。状態（承認・作業中など）は
        // 裏で更新し続け、復帰時はその時点で有効な状態だけを描く。
        pendingArrivalRelease = null
        removeOverlayView()
        updateForegroundNotification()
    }

    /** 対象アプリが前面でなくなった: 退避中でなければ自動で再表示する。 */
    private fun unsuppressOverlay() {
        if (!suppressed) return
        suppressed = false
        isSuppressed = false
        if (!Prefs.isResidentEnabled(this)) return
        if (Prefs.isHidden(this)) {
            // ユーザーが退避させたまま。絶対に再表示しない。
            updateForegroundNotification()
            return
        }
        if (rootView == null) {
            showOverlay() // v3.6.4: 生成経路では showOverlay 内で再配置を予約する
            // v3.9.22 (subtask 1051): 復帰時はその時点のIME状態を読んで、
            // 保存済みの隅から表示位置を一度だけ計算し直す。
            // v3.9.42 (subtask 1962): 避難・復帰は廃止し、IME表示中は
            // フェードで消す。
            refreshImeDrivenLayout("restore", force = true)
        } else if (overlayFadingOut) {
            restoreFadingOverlay() // v2.3: 消滅フェード中なら取り消して復帰
            refreshImeDrivenLayout("restore", force = true)
        } else {
            // v3.6.4: View が残ったままの復帰経路。従来はここで何もせず、
            // 小窓の再配置が呼ばれないままになる穴があった（仕様書 §48）。
            // レイアウト確定後の再配置を予約して3分岐すべてをカバーする。
            requestAuxRelayoutAfterRestore()
        }
        cancelRecallNotification()
        updateForegroundNotification()
    }

    // ---------- 通知 ----------

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        // FGS必須通知用: 最小プロファイル
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_FGS, "常駐表示", NotificationManager.IMPORTANCE_LOW)
                .apply {
                    description = "マスコット常駐のための必須通知"
                    setShowBadge(false)
                }
        )
        // 呼び戻し通知用: 退避中だけ表示され、気づける重要度にする
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RECALL, "呼び戻し", NotificationManager.IMPORTANCE_DEFAULT)
                .apply {
                    description = "引っ込んだマスコットを呼び戻すための通知"
                    setShowBadge(false)
                }
        )
    }

    private data class StopConfirmation(
        val notificationId: Int,
        val token: String,
        val expiresAt: Long
    )

    private var stopConfirmation: StopConfirmation? = null
    private val stopConfirmationTimeout = Runnable { clearStopConfirmation() }
    private var recallPreview: String? = null

    private fun settingsPendingIntent(openIntercom: Boolean = false): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        if (openIntercom) {
            intent.putExtra(EXTRA_OPEN_INTERCOM, true)
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(
            this, if (openIntercom) RC_OPEN_INTERCOM else RC_OPEN_SETTINGS, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun requestStopConfirmation(notificationId: Int) {
        if (!Prefs.isResidentEnabled(this) || stopConfirmation != null) return
        if (notificationId == NOTIF_RECALL_ID && !Prefs.isHidden(this)) return
        stopConfirmation = StopConfirmation(
            notificationId, UUID.randomUUID().toString(),
            SystemClock.elapsedRealtime() + STOP_CONFIRMATION_MS
        )
        handler.postDelayed(stopConfirmationTimeout, STOP_CONFIRMATION_MS)
        if (notificationId == NOTIF_RECALL_ID) updateRecallNotification()
        else updateForegroundNotification()
    }

    private fun clearStopConfirmation(restore: Boolean = true) {
        val confirmation = stopConfirmation ?: return
        stopConfirmation = null
        handler.removeCallbacks(stopConfirmationTimeout)
        if (restore) {
            if (confirmation.notificationId == NOTIF_FGS_ID) updateForegroundNotification()
            else if (Prefs.isHidden(this)) updateRecallNotification()
        }
    }

    private fun stopRequestPendingIntent(notificationId: Int): PendingIntent {
        val intent = Intent(this, MascotService::class.java)
            .setAction(ACTION_STOP)
            .putExtra(EXTRA_NOTIFICATION_ID, notificationId)
        return PendingIntent.getService(
            this, notificationId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /**
     * ロック画面向け別版（sub 3384、くろこ先生レビュー指摘）。
     * 声の状態と保留理由だけを書き、メッセージ本文・送り主・
     * インカム状態などの中身は一切出さない。
     */
    private fun lockScreenVoiceNotification(): Notification {
        val voiceMode = VoiceAutoplayLogic.voiceMode(
            Prefs.isVoiceAutoplayEnabled(this),
            Prefs.isVoiceEarphonesOnly(this)
        )
        val holdReason = VoiceAutoplayLogic.decisionHoldReasonLabel(
            currentVoiceDecision(this)
        )
        val manualPaused = Prefs.isVoiceManualPaused(this) &&
            Prefs.isVoiceAutoplayEnabled(this)
        // sub 5439: ロック画面では予定名を出さず残り分だけ。
        // 降車駅表示中は予定カウントダウン自体を出さない。
        val nowMs = System.currentTimeMillis()
        val eventLockText = nextEventDisplay(
            nowMs,
            transitActive = Prefs.transitInfo(this, nowMs) != null
        )?.lockText
        return Notification.Builder(this, CHANNEL_FGS)
            .setSmallIcon(R.drawable.mascot_still)
            .setContentTitle(
                if (manualPaused) "声:一時停止"
                else VoiceAutoplayLogic.voiceModeChipText(voiceMode))
            .setContentText(
                eventLockText
                    ?: if (manualPaused) "声：一時停止中"
                    else if (holdReason == null) "声：${VoiceAutoplayLogic.voiceModeLabel(voiceMode)}"
                    else "保留中：$holdReason"
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .build()
    }

    private fun stopConfirmationNotification(confirmation: StopConfirmation, channel: String): Notification {
        fun actionIntent(action: String): PendingIntent {
            val intent = Intent(this, MascotService::class.java).setAction(action)
                .setData(Uri.parse("mascot://stop/${confirmation.token}"))
            return PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        }

        val builder = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.mascot_still)
            .setContentTitle("止めますか？")
            .setContentIntent(settingsPendingIntent())
            .addAction(0, "止める", actionIntent(ACTION_CONFIRM_STOP))
            .addAction(0, "やめる", actionIntent(ACTION_CANCEL_STOP))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            // VISIBILITY_SECRET だとロック画面で昇格しない／見え方が
            // 変になる可能性があるため PRIVATE にし、ロック画面向けには
            // 声の状態だけの別版を付ける（sub 3384 レビュー指摘）。
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (channel == CHANNEL_FGS) {
            builder.setPublicVersion(lockScreenVoiceNotification())
        }
        return builder.build()
    }

    private fun buildForegroundNotification(): Notification {
        val confirmation = stopConfirmation
        if (confirmation?.notificationId == NOTIF_FGS_ID) {
            return stopConfirmationNotification(confirmation, CHANNEL_FGS)
        }
        val hidden = Prefs.isHidden(this)
        val intercomEnabled = IntercomPrefs.isEnabled(this)
        val intercomPermissionMissing = intercomEnabled && !IntercomPrefs.hasPermission(this)
        val link = IntercomRecorder.state
        val residentText = when {
            hidden -> "呼び戻し通知から再表示できます"
            suppressed -> "対象アプリを表示中なので隠れています"
            else -> "長押しで通知に引っ込めます"
        }
        val intercomText = when {
            !intercomEnabled -> null
            intercomPermissionMissing -> "インカムの記録が止まっています。触って許可を確認"
            IntercomPrefs.address(this) == null -> "インカム：機器を選んでください"
            link.connected == true -> {
                val since = link.connectedSince?.let { intercomShortTime.format(it) }
                if (since == null) "インカム：つながっています"
                else "インカム：つながっています（${since}から）"
            }
            link.connected == false -> "インカム：はずれています"
            else -> "インカム：接続状態を確認中です"
        }
        // v3.9.85 (sub 3384): 声の現在状態を本文にも出し、チップと揃える。
        // 保留中は理由（マナー・おやすみ・音量0・通話中・イヤホン待ち）
        // まで出す。メッセージ本文や送り主の中身は出さない。
        val voiceMode = VoiceAutoplayLogic.voiceMode(
            Prefs.isVoiceAutoplayEnabled(this),
            Prefs.isVoiceEarphonesOnly(this)
        )
        val holdReason = VoiceAutoplayLogic.decisionHoldReasonLabel(
            currentVoiceDecision(this)
        )
        val manualPaused = Prefs.isVoiceManualPaused(this) &&
            Prefs.isVoiceAutoplayEnabled(this)
        val voiceText = "声：${VoiceAutoplayLogic.voiceModeLabel(voiceMode)}" +
            (if (manualPaused) "（一時停止中。再開したら溜まった分を確認するよ）"
             else if (holdReason == null) ""
             else "（保留中：$holdReason）") +
            "（通知の「声切替」で スピーカー→イヤホンだけ→オフ、" +
            "「一時停止」で好きな時に止められます）"
        // v3.9.101 (sub 3480): スピーカー有効化などで溜まった音声の
        // 確認待ちになったら、件数をライブ通知本文にも出す。
        // 選択するまでは勝手に流し始めない（保留のまま）。
        // sub 3657: ライブ通知の選択ボタンも、スマホを開いて
        // 専用通知を提示した後だけ出す。スリープ中・ロック中は
        // 通常ボタン（隠す／声切替等）のままにする。
        val queuePromptSessionId = Prefs.queuePromptSessionId(this)
        // sub 4045: 専用通知の提示済みを条件にしない。通知無効
        // でもライブ通知側で選べるようにする。
        val queuePromptPending = VoiceAutoplayLogic
            .shouldShowQueuePromptButtons(
                Prefs.earphoneQueueDecision(this),
                queuePromptSessionId != null,
                isScreenOpenForQueuePrompt(),
                isGreetingSequenceBlockingForQueuePrompt())
        val queuePromptCount = if (queuePromptPending) {
            maxOf(
                Prefs.earphoneQueueHeldIds(this).size,
                Prefs.earphoneQueuePromptCount(this)
            )
        } else {
            0
        }
        // sub 5394: 原文0件でも復帰要約の確認待ちなら、文面と
        // ボタンを出す（出さないと要約が放置される）。
        val gateSummaryPending = queuePromptPending &&
            Prefs.pendingGateSummaryRequestId(this) != null
        val queueText = when {
            gateSummaryPending ->
                VoiceAutoplayLogic.gateSummaryPromptLiveText(
                    queuePromptCount)
            queuePromptPending && queuePromptCount > 0 ->
                VoiceAutoplayLogic.queuePromptDisplayText(queuePromptCount) +
                    "（「流す」「要約」「キュー削除」から選んでね。" +
                    VoiceAutoplayLogic.queuePromptGuidanceText(
                        queuePromptCount) + "）"
            else -> null
        }
        // sub 5394: 要約作成の進捗をライブ通知本文・チップ・
        // 進捗バーに出し、開かずに分かるようにする。総数が
        // 確定するまでは%を出さず「作成中…」と出す。
        val summaryProgress = if (
            VoiceAutoplayLogic.shouldShowEndSummaryButton(
                Prefs.earphoneQueueDecision(this),
                Prefs.summaryRequestId(this))) {
            VoiceAutoplayLogic.summaryProgressFromRecorded(
                Prefs.summaryGeneratedParts(this),
                Prefs.summaryTotal(this),
                Prefs.summaryPlayedPart(this))
        } else {
            null
        }
        val summaryText = summaryProgress?.displayText()
        // sub 4078: 位置なしで常駐している間は常駐通知にも
        // その文を出す（診断・ドライブ画面だけだと気づけない）。
        // sub 4163: 畳んだ通知でも見えるよう題にも「位置なし」を
        // 出す。ロック画面向け別版には入れない。
        val locationDiagnostic = Prefs.foregroundLocationDiagnostic(this)
        val locationText = VoiceAutoplayLogic
            .foregroundLocationNotificationText(locationDiagnostic)
        // sub 5437: 降車案内が有効な間は本文先頭に駅名＋時刻。
        // sub 5439: 降車駅が最優先で表示は1個だけ。降車駅が
        // 無い時だけ、次の予定の残り分（30分前から）を出す。
        val transitInfo = Prefs.transitInfo(
            this, System.currentTimeMillis())
        val transitText = transitInfo?.bodyText()
        val eventDisplay = nextEventDisplay(
            System.currentTimeMillis(),
            transitActive = transitInfo != null)
        val body = listOfNotNull(
            transitText ?: eventDisplay?.bodyText,
            residentText, locationText, voiceText, queueText,
            summaryText, intercomText
        ).joinToString("\n")
        val builder = Notification.Builder(this, CHANNEL_FGS)
            .setSmallIcon(R.drawable.mascot_still)
            .setContentTitle(
                VoiceAutoplayLogic.foregroundLocationNotificationTitle(
                    hidden, suppressed, locationDiagnostic)
            )
            .setContentText(
                if (intercomPermissionMissing) {
                    listOfNotNull(intercomText, locationText)
                        .joinToString("\n")
                } else {
                    body
                })
            .setContentIntent(settingsPendingIntent(openIntercom = intercomPermissionMissing))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            // VISIBILITY_SECRET だとロック画面で昇格しない／見え方が
            // 変になる可能性があるため PRIVATE にし、ロック画面向けには
            // 声の状態だけの別版を付ける（sub 3384 レビュー指摘）。
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(lockScreenVoiceNotification())
        // ライブ通知の昇格条件に合う BigTextStyle を常時使う（sub 3384）。
        // カスタムRemoteViews・colorized・グループ要約は使わない。
        // チャンネルは IMPORTANCE_LOW のまま（MIN だと昇格不可。
        // LOW のままで昇格するかは Android 17 実機の診断で見る）。
        builder.setStyle(Notification.BigTextStyle().bigText(body))
        // 昇格のオン／オフは LIVE_NOTIFICATION_PROMOTION_ENABLED の
        // 1か所だけで切る。新しいAPIは SDK_INT 36 以上の時だけ呼び、
        // それより古い端末では今の通常常駐通知に戻る（sub 3384）。
        // v3.9.95 (sub 3446): 他アプリのライブ通知へ譲っている間は
        // 昇格用の情報だけを付けない（通知欄には通常通知として残る）。
        if (LIVE_NOTIFICATION_PROMOTION_ENABLED && Build.VERSION.SDK_INT >= 36 &&
            !otherLiveUpdateActive
        ) {
            // Android 16+ のライブ通知（昇格通知）。昇格できなくても
            // 通常の常駐通知としてそのまま出る（フォールバック）。
            // setRequestPromotedOngoing / EXTRA_REQUEST_PROMOTED_ONGOING は
            // API 36.1 追加で compileSdk 36 の android.jar に無いため、
            // extra のキー文字列で同じ要求を出す。
            builder.setShortCriticalText(
                when {
                    manualPaused -> "声:一時停止"
                    gateSummaryPending -> "要約確認"
                    queuePromptPending && queuePromptCount > 0 ->
                        "音声${queuePromptCount}件"
                    summaryProgress != null ->
                        summaryProgress.chipText()
                    transitInfo != null ->
                        transitInfo.chipText()
                    eventDisplay != null ->
                        eventDisplay.chipText
                    else ->
                        VoiceAutoplayLogic.voiceModeChipText(voiceMode)
                }
            )
            builder.addExtras(Bundle().apply {
                putBoolean("android.requestPromotedOngoing", true)
            })
        }
        if (summaryProgress != null) {
            if (summaryProgress.totalParts > 0) {
                builder.setProgress(
                    summaryProgress.totalParts,
                    if (summaryProgress.phase ==
                        VoiceAutoplayLogic.SummaryProgressPhase
                            .PLAYING) {
                        summaryProgress.playedPart
                    } else {
                        summaryProgress.generatedParts
                    },
                    false)
            } else {
                builder.setProgress(0, 0, true)
            }
            // sub 5404: API 36 以上では ProgressStyle も足す
            // （従来バーは残す。総数未確定では出さない）。
            // BigTextStyle は ProgressStyle に置き換わるが、
            // 本文は contentText 側にも入っている。
            applySummaryProgressStyle(builder, summaryProgress)
        }
        if (VoiceAutoplayLogic.shouldShowQueuePromptActions(
                queuePromptPending, queuePromptCount,
                gateSummaryPending)) {
            // v3.9.101 (sub 3480): 確認待ちの間はライブ通知の
            // ボタンを差し替える。v3.9.116 (sub 3652) で
            // 流す／要約／キュー削除 に統一し、確認中だけ声切替を外す。
            // 回答・無回答保留で通常のボタンへ戻る。
            builder.addAction(
                0, "流す",
                queuePromptPendingIntent(
                    ACTION_EARPHONE_QUEUE_PLAY, RC_QUEUE_PLAY)
            )
            builder.addAction(
                0, "要約",
                queuePromptPendingIntent(
                    ACTION_EARPHONE_QUEUE_SUMMARY, RC_QUEUE_SUMMARY)
            )
            builder.addAction(
                0, "キュー削除",
                queuePromptPendingIntent(
                    ACTION_EARPHONE_QUEUE_DISCARD, RC_QUEUE_DISCARD)
            )
            return builder.build()
        }
        when {
            hidden -> {
                builder.addAction(0, "再表示", servicePendingIntent(ACTION_SHOW, RC_SHOW, foreground = true))
            }
            suppressed -> {
                // 抑制中は前面が変われば自動で戻る。「隠す」操作は退避として扱う。
                builder.addAction(0, "隠す", servicePendingIntent(ACTION_HIDE, RC_HIDE, foreground = false))
            }
            else -> {
                builder.addAction(0, "隠す", servicePendingIntent(ACTION_HIDE, RC_HIDE, foreground = false))
            }
        }
        // sub 4845: ボタンは 隠す/再表示・一時停止/再開・声切替
        // の3つ。完全停止は呼び戻し通知と設定の「止める」に残す
        // （通知ボタンは3つまでしか出ないため、好きな時に
        // 止められる一時停止を優先する）。
        builder.addAction(
            0,
            if (manualPaused) "再開" else "一時停止",
            // sub 5400: 再開ボタンは画面OFF・背面でも届くよう
            // 前景サービス起動にする。sub 5401: 反転でなく目標状態を
            // 入れ、一時停止と再開で requestCode を分ける。
            pauseButtonPendingIntent(manualPaused)
        )
        builder.addAction(
            0,
            "声切替",
            servicePendingIntent(ACTION_TOGGLE_VOICE, RC_TOGGLE_VOICE, foreground = true)
        )
        return builder.build()
    }

    /**
     * 前回プロセスの終了理由を診断へ残す (sub 4045)。
     * ApplicationExitInfo の reason/status/importance/時刻だけ。
     */
    private fun recordLastExitInfo() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val manager = getSystemService(ActivityManager::class.java)
                ?: return
            val info = manager.getHistoricalProcessExitReasons(
                packageName, 0, 1).firstOrNull() ?: return
            val reason = when (info.reason) {
                ApplicationExitInfo.REASON_CRASH -> "クラッシュ"
                ApplicationExitInfo.REASON_CRASH_NATIVE ->
                    "ネイティブクラッシュ"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "メモリ不足"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
                    "資源使い過ぎ"
                ApplicationExitInfo.REASON_USER_REQUESTED ->
                    "ユーザー操作"
                ApplicationExitInfo.REASON_USER_STOPPED ->
                    "ユーザー停止"
                ApplicationExitInfo.REASON_DEPENDENCY_DIED ->
                    "依存プロセス終了"
                ApplicationExitInfo.REASON_OTHER -> "その他"
                ApplicationExitInfo.REASON_FREEZER -> "フリーザ"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE ->
                    "初期化失敗"
                ApplicationExitInfo.REASON_PERMISSION_CHANGE ->
                    "権限変更"
                ApplicationExitInfo.REASON_SIGNALED -> "シグナル"
                else -> "理由${info.reason}"
            }
            val time = java.text.SimpleDateFormat(
                "M/d H:mm:ss", java.util.Locale.JAPAN
            ).format(java.util.Date(info.timestamp))
            Prefs.setLastExitDiagnostic(
                this,
                "$time $reason status=${info.status} " +
                    "importance=${info.importance}")
        } catch (e: Exception) {
            Prefs.recordVoiceException(this, "lastExitInfo", e)
        }
    }

    private fun startForegroundWithNotification(
        reason: String = "onCreate"
    ) {
        if (serviceDestroyed) return
        val notification = try {
            buildForegroundNotification()
        } catch (e: Exception) {
            // 組み立て失敗でも最小通知で前景化する (sub 4045)。
            Prefs.recordVoiceException(
                this, "buildForegroundNotification", e)
            Notification.Builder(this, CHANNEL_FGS)
                .setSmallIcon(R.drawable.mascot_still)
                .setContentTitle("みゅーちゃん常駐中")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build()
        }
        fun fgsTypeBits(names: Set<String>): Int {
            var bits = 0
            if ("specialUse" in names) {
                bits = bits or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            if ("mediaPlayback" in names) {
                bits = bits or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            if ("location" in names) {
                bits = bits or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            return bits
        }
        val driveActive = Prefs.isDriveActive(this)
        val driveAutoStart = Prefs.isDriveAutoStart(this)
        val hasLocationPermission = checkSelfPermission(
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(
                android.Manifest.permission.ACCESS_COARSE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val desiredNames = VoiceAutoplayLogic
            .foregroundServiceTypeNames(
                driveActive = driveActive,
                driveAutoStart = driveAutoStart,
                hasLocationPermission = hasLocationPermission,
                fallback = false)
        var appliedNames: Set<String> = emptySet()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // v3.9.80 (sub 3352): 音声自動再生のため mediaPlayback も
                // 宣言する（マニフェストの foregroundServiceType と一致）。
                // sub 4060: location は位置許可があり、ドライブ中
                // または自動開始オンの時だけ足す。自動開始は開始前の
                // 走行確定にも位置が要る。onCreate だけでなく設定変更・
                // 設定画面表示でも呼び直し、後付けできるようにする。
                startForeground(
                    NOTIF_FGS_ID, notification, fgsTypeBits(desiredNames))
            } else {
                startForeground(NOTIF_FGS_ID, notification)
            }
            appliedNames = desiredNames
        } catch (e: Exception) {
            Prefs.recordVoiceException(this, "startForeground", e)
            try {
                if (Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ) {
                    // sub 4051 P0-3: 予備は specialUse|mediaPlayback
                    // だけ。種別なしはマニフェスト全種別
                    // （location入り）になり同じ理由で再失敗する。
                    val fallbackNames = VoiceAutoplayLogic
                        .foregroundServiceTypeNames(
                            driveActive = driveActive,
                            driveAutoStart = driveAutoStart,
                            hasLocationPermission =
                                hasLocationPermission,
                            fallback = true)
                    startForeground(
                        NOTIF_FGS_ID, notification,
                        fgsTypeBits(fallbackNames))
                    appliedNames = fallbackNames
                } else {
                    startForeground(NOTIF_FGS_ID, notification)
                    appliedNames = desiredNames
                }
            } catch (fallbackError: Exception) {
                Prefs.recordVoiceException(
                    this, "startForegroundFallback", fallbackError)
            }
        }
        foregroundStarted = appliedNames.isNotEmpty()
        val warning = VoiceAutoplayLogic.foregroundLocationWarning(
            driveActive = driveActive,
            driveAutoStart = driveAutoStart,
            hasLocationPermission = hasLocationPermission,
            appliedTypeNames = appliedNames)
        val time = java.text.SimpleDateFormat(
            "M/d H:mm:ss", java.util.Locale.JAPAN
        ).format(java.util.Date())
        val diagnostic = when {
            warning != null ->
                "$warning（$time・$reason・" +
                    appliedNames.joinToString("|").ifEmpty { "種別なし" } +
                    "）"
            "location" in appliedNames ->
                "位置つきで常駐中（$time・$reason・" +
                    appliedNames.joinToString("|") + "）"
            else -> null
        }
        val previousDiagnostic =
            Prefs.foregroundLocationDiagnostic(this)
        Prefs.setForegroundLocationDiagnostic(this, diagnostic)
        recordLiveNotificationDiagnostic(notification)
        // sub 4078: 通知は種別を付ける前に組み立てているため、
        // 「位置なし」文の有無が変わったら通知を組み立て直して
        // 出し直す（付いた直後から見える／直ったら消える）。
        if (VoiceAutoplayLogic.foregroundLocationNotificationText(
                previousDiagnostic) !=
            VoiceAutoplayLogic.foregroundLocationNotificationText(
                diagnostic)
        ) {
            updateForegroundNotification()
        }
    }

    // sub 5437: 降車時刻＋猶予を過ぎたらライブ表示から消す。
    private val transitExpiryRunnable = Runnable {
        Prefs.transitInfo(this, System.currentTimeMillis())
        updateForegroundNotification()
    }

    private fun scheduleTransitExpiry(expiresAtMs: Long) {
        handler.removeCallbacks(transitExpiryRunnable)
        val delay = expiresAtMs - System.currentTimeMillis()
        if (delay > 0) handler.postDelayed(transitExpiryRunnable, delay)
    }

    // sub 5439: 次の予定の残り分。予定は端末内カレンダーから
    // 読むだけで外へ送らない。READ_CALENDAR が無ければ出さない。
    private val nextEventLock = Any()
    private var cachedNextEvent: NextEventChipLogic.NextEvent? = null
    private var nextEventQueriedAtMs = 0L
    private var lastNextEventDisplayKey: String? = null

    private fun nextEventDisplay(
        nowMs: Long, transitActive: Boolean
    ): NextEventChipLogic.Display? {
        val event = synchronized(nextEventLock) {
            val stale = nowMs - nextEventQueriedAtMs > 30_000L ||
                (cachedNextEvent?.startMs ?: Long.MAX_VALUE) <= nowMs
            if (stale) {
                cachedNextEvent = queryNextEvent(nowMs)
                nextEventQueriedAtMs = nowMs
            }
            cachedNextEvent
        }
        return NextEventChipLogic.display(event, nowMs, transitActive)
    }

    private fun queryNextEvent(
        nowMs: Long
    ): NextEventChipLogic.NextEvent? {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            val uri = CalendarContract.Instances.CONTENT_URI
                .buildUpon()
                .appendPath(nowMs.toString())
                .appendPath((nowMs + 24 * 60 * 60 * 1000L).toString())
                .build()
            val candidates = mutableListOf<NextEventChipLogic.Candidate>()
            contentResolver.query(
                uri,
                arrayOf(
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.ALL_DAY,
                    CalendarContract.Instances.SELF_ATTENDEE_STATUS
                ),
                null, null,
                CalendarContract.Instances.BEGIN + " ASC"
            )?.use { cursor ->
                while (cursor.moveToNext() && candidates.size < 50) {
                    candidates += NextEventChipLogic.Candidate(
                        title = cursor.getString(0),
                        startMs = cursor.getLong(1),
                        allDay = cursor.getInt(2) != 0,
                        declined = cursor.getInt(3) ==
                            CalendarContract.Attendees
                                .ATTENDEE_STATUS_DECLINED
                    )
                }
            }
            NextEventChipLogic.pickNext(candidates, nowMs)
        } catch (_: Exception) {
            null
        }
    }

    // 残り分が変わる境界・30分前になる時刻に組み立て直す。
    // 表示が変わった時だけ通知を出し直す（毎分の無駄な再投稿防止）。
    private val nextEventTickRunnable = object : Runnable {
        override fun run() {
            if (serviceDestroyed) return
            val nowMs = System.currentTimeMillis()
            synchronized(nextEventLock) {
                cachedNextEvent = queryNextEvent(nowMs)
                nextEventQueriedAtMs = nowMs
            }
            val display = nextEventDisplay(
                nowMs,
                transitActive = Prefs.transitInfo(
                    this@MascotService, nowMs) != null)
            val key = display?.let { it.chipText + "|" + it.bodyText }
            if (key != lastNextEventDisplayKey) {
                lastNextEventDisplayKey = key
                updateForegroundNotification()
            }
            val event = synchronized(nextEventLock) { cachedNextEvent }
            handler.postDelayed(
                this,
                NextEventChipLogic.nextTickDelayMs(event, nowMs))
        }
    }

    /** 状態変化に合わせてFGS通知の文言・ボタンを差し替える。 */
    private fun updateForegroundNotification() {
        // 完全停止・破棄後に遅れて届いた更新で常駐通知を復活させない。
        if (serviceDestroyed || !Prefs.isResidentEnabled(this)) return
        try {
            val notification = buildForegroundNotification()
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIF_FGS_ID, notification)
            recordLiveNotificationDiagnostic(notification)
        } catch (_: Exception) {
        }
    }

    /**
     * v3.9.95 (sub 3446): 他アプリのライブ通知の有無を受け取る。
     * 譲るほうは即時、戻すほうは2秒待つ（RestoreDelay）。
     * 呼び出しはメインスレッドへ寄せてある（companion 側で post）。
     */
    private fun applyOtherLiveUpdateActive(active: Boolean) {
        // v4.0.11 (sub 4017 レビュー): 常駐無効中でも譲り状態だけは
        // 更新する（通知の再投稿は updateForegroundNotification 側が
        // 常駐有効・破棄済みを見て止める）。状態を捨てると、常駐を
        // 入れ直した時に古い譲り状態が残ってチップが消えたまま／
        // 被ったままになる。
        handler.removeCallbacks(restoreLiveChip)
        liveChipRestoreDelay.onActiveChanged(active, SystemClock.uptimeMillis())
        when {
            active && !otherLiveUpdateActive -> {
                otherLiveUpdateActive = true
                if (LIVE_NOTIFICATION_PROMOTION_ENABLED) {
                    updateForegroundNotification()
                    return
                }
            }
            !active && otherLiveUpdateActive -> {
                liveChipRestoreDelay.deadline?.let {
                    handler.postAtTime(restoreLiveChip, it)
                }
            }
        }
        refreshLiveChipDiagnostic()
    }

    /** v3.9.95: 通知を再投稿せず、診断行だけを最新状態へ更新する。 */
    private fun refreshLiveChipDiagnostic() {
        liveChipDiagnosticNotification?.let { recordLiveNotificationDiagnosticNow(it) }
    }

    /**
     * v3.9.85 (sub 3384): ライブ通知が昇格できているかの診断を設定画面へ残す。
     * IMPORTANCE_LOW のままで昇格するかは Android 17 実機でここを見る。
     * 昇格したかどうかは FLAG_PROMOTED_ONGOING で確かめて診断行に出す
     * （くろこ先生レビュー指摘）。このフラグは投稿後にシステムが付ける
     * ため、投稿済み通知から読む。投稿直後は旧通知を読むことがあるので、
     * 少し待ってからもう一度読み直す。
     */
    private fun recordLiveNotificationDiagnostic(notification: Notification) {
        // v3.9.95 (sub 3446): 件数だけ変わった時にも、最後に組み立てた
        // 通知で診断を更新できるよう保持する。
        if (Build.VERSION.SDK_INT >= 36) liveChipDiagnosticNotification = notification
        recordLiveNotificationDiagnosticNow(notification)
        handler.postDelayed(
            {
                // 待機中に譲り状態が変わっていたら最新の通知で診断する。
                if (Build.VERSION.SDK_INT < 36) {
                    recordLiveNotificationDiagnosticNow(notification)
                } else if (liveChipService === this) {
                    refreshLiveChipDiagnostic()
                }
            }, 600L
        )
    }

    private fun recordLiveNotificationDiagnosticNow(notification: Notification) {
        try {
            val promotionText = when {
                !LIVE_NOTIFICATION_PROMOTION_ENABLED ->
                    "ライブ通知: 昇格オフ（定数で無効）のため通常通知"
                Build.VERSION.SDK_INT < 36 ->
                    "ライブ通知: Android ${Build.VERSION.SDK_INT} のため通常通知（昇格なし）"
                else -> {
                    val manager = getSystemService(NotificationManager::class.java)
                    val canPost = manager?.canPostPromotedNotifications()
                    val promotable = notification.hasPromotableCharacteristics()
                    val posted = manager?.activeNotifications
                        ?.firstOrNull { it.id == NOTIF_FGS_ID }?.notification
                    val promoted = posted?.let {
                        it.flags and Notification.FLAG_PROMOTED_ONGOING != 0
                    }
                    "ライブ通知: 昇格許可${if (canPost == true) "あり" else "なし"}・" +
                        "昇格条件${if (promotable) "満たす" else "満たさない"}・" +
                        "FLAG_PROMOTED_ONGOING${when (promoted) { true -> "あり（昇格している）"; false -> "なし（昇格していない）"; null -> "確認中" }}"
                }
            }
            // v3.9.95 (sub 3446): 他アプリ分は件数・判定方法・譲り状態
            // を出す。sub 4045: 譲り対象の発信元パッケージも出す
            // （本文・タイトルは出さない）。譲り中は昇格要求自体を
            // 外しているため「昇格条件満たさない」は譲りの結果で
            // あることも明記する。
            val text = if (Build.VERSION.SDK_INT >= 36) {
                val yielding = LIVE_NOTIFICATION_PROMOTION_ENABLED &&
                    otherLiveUpdateActive
                promotionText +
                    if (yielding) {
                        "（譲り中のため昇格要求なし）"
                    } else {
                        ""
                    } + "・" + LiveChipLogic.diagnosticSuffix(
                    SpeechListener.otherLiveUpdateCounts(), yielding,
                    SpeechListener.otherLiveUpdateDetails(),
                    java.text.SimpleDateFormat(
                        "M/d H:mm:ss", java.util.Locale.JAPAN
                    ).format(java.util.Date())
                )
            } else {
                promotionText
            }
            if (Prefs.edgePeekDiagnostic(this, Prefs.KEY_LIVE_NOTIFICATION_DIAGNOSTIC) != text) {
                Prefs.setEdgePeekDiagnostic(this, Prefs.KEY_LIVE_NOTIFICATION_DIAGNOSTIC, text)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 退避中だけ出す呼び戻し通知（ID 1002）。表示中・抑制中は必ず cancel される。
     * preview が渡された場合は、退避中に届いた通知の内容を文面へ反映する（再表示はしない）。
     */
    private fun showRecallNotification(preview: String? = null) {
        recallPreview = preview
        updateRecallNotification()
    }

    private fun updateRecallNotification() {
        val confirmation = stopConfirmation
        val notification = if (confirmation?.notificationId == NOTIF_RECALL_ID) {
            stopConfirmationNotification(confirmation, CHANNEL_RECALL)
        } else {
            buildRecallNotification()
        }
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_RECALL_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun buildRecallNotification(): Notification {
        val preview = recallPreview
        return Notification.Builder(this, CHANNEL_RECALL)
            .setSmallIcon(R.drawable.mascot_still)
            .setContentTitle("みゅーちゃんは待機中")
            .setContentText(
                if (preview.isNullOrBlank()) "タップでいつでも呼び戻せるよ"
                else "新しい通知: $preview"
            )
            .setContentIntent(servicePendingIntent(ACTION_SHOW, RC_SHOW, foreground = true))
            .addAction(0, "再表示", servicePendingIntent(ACTION_SHOW, RC_SHOW, foreground = true))
            .addAction(0, "設定", settingsPendingIntent())
            .addAction(0, "完全停止", stopRequestPendingIntent(NOTIF_RECALL_ID))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
    }

    private fun cancelRecallNotification() {
        recallPreview = null
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIF_RECALL_ID)
        } catch (_: Exception) {
        }
    }

    /**
     * サービス宛て PendingIntent。
     * foreground=true のものは getForegroundService を使い、
     * プロセスが落ちている状態からでも（ユーザー操作を起点に）FGSとして起こせるようにする。
     */
    private fun servicePendingIntent(action: String, requestCode: Int, foreground: Boolean): PendingIntent {
        val intent = Intent(this, MascotService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return if (foreground) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    /**
     * 一時停止／再開ボタン（sub 5401）。表示時点の目標状態を
     * EXTRA_VOICE_PAUSED に入れ、requestCode も分ける。古い表示の
     * 通知を押しても表示どおりに動く。
     */
    private fun pauseButtonPendingIntent(
        manualPaused: Boolean
    ): PendingIntent {
        val targetPaused =
            VoiceAutoplayLogic.pauseButtonTargetPaused(manualPaused)
        val intent = Intent(this, MascotService::class.java)
            .setAction(ACTION_VOICE_PAUSE_TOGGLE)
            .putExtra(EXTRA_VOICE_PAUSED, targetPaused)
        return PendingIntent.getForegroundService(
            this,
            VoiceAutoplayLogic.pauseButtonRequestCode(
                targetPaused, RC_PAUSE_VOICE, RC_RESUME_VOICE),
            intent,
            PendingIntent.FLAG_IMMUTABLE or
                PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /**
     * 溜まった音声の回答ボタン（v3.9.101、sub 3480）。
     * 現在の確認セッションを付けて、古い通知の回答を弾けるようにする。
     */
    /** 挨拶シーケンス中はライブ通知の選択ボタンも出さない。 */
    private fun isGreetingSequenceBlockingForQueuePrompt(): Boolean {
        val now = System.currentTimeMillis()
        val date = VoiceAutoplayLogic.serviceDate(now)
        return VoiceAutoplayLogic.isGreetingSequenceBlocking(
            Prefs.isEarphoneStartEnabled(this),
            Prefs.earphoneStartPendingDate(this),
            Prefs.earphoneStartCompletedDate(this),
            date,
            Prefs.earphoneStartConnectedAtMs(this), now,
            Prefs.earphoneStartDelaySec(this),
            attemptCount =
                if (Prefs.earphoneStartAttemptDate(this) == date) {
                    Prefs.earphoneStartAttemptCount(this)
                } else {
                    0
                }
        )
    }

    /** スマホを開いた状態か（画面オン＋ロック解除、sub 3657）。 */
    private fun isScreenOpenForQueuePrompt(): Boolean = try {
        val power = getSystemService(Context.POWER_SERVICE)
            as? android.os.PowerManager
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE)
            as? android.app.KeyguardManager
        VoiceAutoplayLogic.shouldPresentQueuePrompt(
            screenInteractive = power?.isInteractive ?: true,
            keyguardLocked = keyguard?.isKeyguardLocked ?: false
        )
    } catch (_: Exception) {
        true
    }

    private fun queuePromptPendingIntent(
        action: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(this, MascotService::class.java).apply {
            this.action = action
            putExtra(
                EXTRA_EARPHONE_SERVICE_DATE,
                Prefs.queuePromptSessionId(this@MascotService)
            )
        }
        // sub 5400: 確認ボタンも画面OFF・背面で届くよう前景起動。
        return PendingIntent.getForegroundService(
            this, requestCode, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    // ---------- オーバーレイ ----------

    private fun WindowManager.LayoutParams.useScreenCoordinates() {
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 安全領域の余白は配置側で反映する。WMによる窓ごとの余白加算を避ける。
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    /** View内のスケールや平行移動の影響を差し引き、窓の画面上の原点を得る。 */
    private fun observeBodyWindowBounds(view: View) {
        view.viewTreeObserver.addOnPreDrawListener {
            if (rootView === view && view.isAttachedToWindow &&
                view.width > 0 && view.height > 0
            ) {
                view.getLocationOnScreen(bodyScreenLocation)
                view.getLocationInWindow(bodyWindowLocation)
                containUpperBounce()
                // 窓実測からグロー余白を差し引き、描画側の表示枠を記録する。
                // 小窓のアンカーはリリース中も通常枠から計算する。
                val x = bodyScreenLocation[0] - bodyWindowLocation[0] + extraLeftPx()
                val y = bodyScreenLocation[1] - bodyWindowLocation[1] + extraTopPx()
                val frameW = view.width - extraLeftPx() - extraRightPx()
                val frameH = view.height - extraTopPx() - extraBottomPx()
                val bounds = bodyWindowBounds
                if (bounds == null || bounds.left != x || bounds.top != y ||
                    bounds.width() != frameW || bounds.height() != frameH
                ) {
                    bodyWindowBounds = Rect(x, y, x + frameW, y + frameH)
                    layoutAuxiliaryWindows("body-frame")
                }
            }
            true
        }
    }

    private fun showOverlay() {
        val wm = getSystemService(WindowManager::class.java) ?: return
        windowManager = wm
        if (rootView != null) return
        if (suppressed) return // 抑制中は View を作らない（前面が変われば unsuppress 側で作る）

        // v2.6: オーバーレイ窓は1つだけにする（単一窓アーキテクチャ）。
        // v2.5 までは「表示窓（FLAG_NOT_TOUCHABLE）＋判定専用窓＋吹き出し窓」の
        // 複数窓構成だったが、その構成が実機で本体を半透明化させる（幽霊化）原因で
        // あることが v2.5.5 の診断トグルD で確定したため、恒常対策として移行した。
        // 表示窓はタッチ可能（FLAG_NOT_TOUCHABLE を付けない）とし、その中に
        // マスコット表示スタック・判定ビューを同居させる。
        // v2.6.2: 吹き出しは同居をやめて独立した別窓に戻した（本体窓と重ならない
        // 位置に限定。詳細は吹き出しセクションのコメントと仕様書 §27）。
        // 位置は「マスコットの画面上の左上」を表す論理座標（logicalX/logicalY）で
        // 管理し、v2.6.2 ではウィンドウの実座標と常に一致する
        // （applyWindowGeometry）。Prefs の保存位置も論理座標で、従来と互換。
        baseWidthPx = dp(Prefs.effectiveSizeDp(this))
        baseHeightPx = mascotHeightPx(baseWidthPx)
        lastInsetSafeAreas = null
        bottomGestureInsetPx = 0
        readPlacementInsets()
        cornerId = Prefs.cornerId(this)
        // v3.9.63 (sub 2206): 保存された隅でひょっこり表示を復元する。
        val savedPeek = Prefs.edgePeekCorner(this)
        edgePeekCorner = if (isPeekCorner(savedPeek)) savedPeek else -1
        peekYRatio = Prefs.edgePeekYRatio(this)
        // v3.9.106: 旧版で保存された高さ比率は近い隅へ寄せ、隅IDも揃える
        if (peekYRatio >= 0f && isEdgePeeking) {
            val target = cornerOf(cornerIsLeft(edgePeekCorner), peekYRatio < 0.5f)
            edgePeekCorner = target
            cornerId = target
            Prefs.setCornerId(this, target)
            Prefs.setEdgePeekCorner(this, target)
            peekYRatio = -1f
            Prefs.clearEdgePeekYRatio(this)
        }
        if (isEdgePeeking) cornerId = edgePeekCorner
        if (cornerId < 0) {
            val oldX = Prefs.posX(this)
            val oldY = Prefs.posY(this)
            cornerId = if (oldX >= 0 && oldY >= 0) {
                nearestCornerFor(oldX, oldY)
            } else {
                Prefs.homeCorner(this)
            }
            Prefs.setCornerId(this, cornerId)
        }
        val initialPosition = cornerPoint(cornerId)
        setLogicalPosition(initialPosition.first, initialPosition.second)
        bubblePlacement = BubblePlacement.NONE
        bubbleWidthPx = 0
        bubbleHeightPx = 0
        bubbleHAlign = BubbleHAlign.RIGHT

        val container = FrameLayout(this).apply {
            // v2.3: 出現トランジションの初期状態（透明＋わずかに小さい）。
            // addView 前に設定するので、表示初フレームからフェードインになる。
            alpha = 0f
            scaleX = 0.92f
            scaleY = 0.92f
            // v2.6: 判定ビューが消費しなかったタッチ（表示枠の縁の
            // 透明余白など）は、この窓の中で吸収して捨てる。単一窓化に伴い、
            // 透明余白のタッチは背面のアプリへ抜けなくなった（仕様変更として
            // 受け入れ済み。詳細は仕様書 §25）。
            // v2.6.2: 窓は表示枠のみのサイズに戻したため、吸収する範囲は
            // 表示枠の中だけ（v2.6.1 のリザーブ帯は廃止。仕様書 §27）。
            // グロー余白の導入後は、表示枠の外側・半径ぶんの余白帯も
            // 吸収範囲に含まれる（余白はグローの逃げ場であり、判定
            // ビューの当たり範囲は従来どおり表示枠内だけに置く）。
            setOnTouchListener { _, _ -> true }
        }

        // アニメーション用ラッパー（呼吸・傾き・ホップはラッパー、素材枠は潰れ・拡大）
        // 上隅では、合成された動きを描画直前に窓内へ収める。
        val artwork = FrameLayout(this).apply {
            pivotY = 0f
            clipChildren = false
        }
        val wrap = FrameLayout(this).apply { clipChildren = false }
        // v3.0: 2レイヤーのスタック。レイヤーと状態の対応は固定せず、アニメーション
        // エンジンが任意の素材をどちらかへ載せ、重ねクロスフェードで切り替える。
        // 素材は全て統一キャンバス（780x779）で同アスペクト・同倍率のため、
        // FIT_CENTER の倍率と隅への窓内オフセットは全素材で共通。
        val stack = FrameLayout(this).apply { clipChildren = false }
        val layerA = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        val layerB = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        stack.addView(layerA)
        stack.addView(layerB)
        layerViews = arrayOf(layerA, layerB)
        layerAssetIds.fill(0)
        releaseFacingCorner = null
        currentLayerIdx = 0
        settledLayerIdx = 0
        currentAssetRes = 0
        mascotStack = stack
        wrap.addView(stack)
        animWrap = wrap
        artwork.addView(wrap)
        artworkContainer = artwork
        val glow = MascotGlowLayout(this)
        glow.addView(artwork)
        glowView = glow
        container.addView(glow)
        // v2.6: 判定ビューを同じ窓の子として最前面に置く（当たり矩形の範囲だけを占める）
        setupGestureView(container)

        val params = WindowManager.LayoutParams(
            baseWidthPx + extraLeftPx() + extraRightPx(),
            baseHeightPx + extraTopPx() + extraBottomPx(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                // 座標計算（実画面サイズ）とウィンドウ配置の基準を一致させ、下端見切れを防ぐ
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            useScreenCoordinates()
            // v2.5.2: ウィンドウ自体の不透明度を明示する（alpha 衛生。デフォルト1f を固定する）
            alpha = 1f
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // 位置変更をラップする OS 側のアニメーションも止める。
                // リサイズ直後のグライドを Surface へ毎フレーム反映できるようにする。
                setCanPlayMoveAnimation(false)
            }
            // 窓の実座標は論理座標からグロー余白ぶん外側（表示枠の画面上の
            // 位置は論理座標のまま。確定は applyWindowGeometry が行う）
            x = if (logicalX >= 0) logicalX - extraLeftPx() else 0
            y = if (logicalY >= 0) logicalY - extraTopPx() else 0
        }
        overlayParams = params
        applyMascotSize()
        try {
            wm.addView(container, params)
        } catch (e: Exception) {
            // オーバーレイ権限がない場合は何もしない（設定画面から許可してもらう）
            // v3.6.4: 失敗の事実だけは記録する（挙動は従来どおり）
            Log.w("MascotService", "addView failed in showOverlay", e)
            rootView = null
            artworkContainer = null
            animWrap = null
            mascotStack = null
            layerViews = arrayOf(null, null)
            currentAssetRes = 0
            overlayParams = null
            touchView = null
            // v3.8: エフェクトの印も畳む
            effectAnimator?.cancel()
            effectAnimator = null
            resetGlowTransition()
            glowView = null
            effectKind = EFFECT_NONE
            bubbleView = null
            bubbleText = null
            // v3.8.6: 反映済み本文の記録も解く（§63）
            bubbleViewTextMessageId = -1L
            bubbleParams = null
            bubbleAttached = false
            return
        }
        rootView = container
        // subtask 1740 (1604 指摘2): API 29 にはインセットの定期取得が
        // 無いため、本体窓へインセットが配信されたタイミングでも除外
        // 矩形を再計算する（初回表示やナビゲーション切替で、幾何更新より
        // 後にインセットが届く場合を取りこぼさない）。インセットは
        // 消費せずそのまま返す。
        // subtask 1768（設計判断 (c)）: 配信値はその場で計算せず、
        // 最新の配信として予約へ渡す（消費時に窓内座標の帯として使う）。
        // subtask 1743 (1741 指摘2): 静止したままジェスチャー帯だけが
        // 変わる場合は配信自体が起きないため、再配信ポーリング
        // （startGestureInsetsRedispatchPolling）も併せて開始する。
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            container.setOnApplyWindowInsetsListener { _, insets ->
                val previousY = edgePeekBodyY()
                // API 29 delivers window-relative gesture insets. Use the screen overlap
                // to recover the bottom band when the window intersects it.
                @Suppress("DEPRECATION")
                val overlap = insets.mandatorySystemGestureInsets.bottom
                if (overlap > 0) {
                    bottomGestureInsetPx = overlap +
                        (screenHeightPx() - params.y - params.height).coerceAtLeast(0)
                }
                if (isEdgePeeking && previousY != edgePeekBodyY()) {
                    container.post { if (rootView === container) applyWindowGeometry() }
                }
                requestGestureExclusionUpdate(insets)
                insets
            }
        }
        bodyWindowBounds = null
        isOverlayShown = true
        observeBodyWindowBounds(container)
        startPlacementInsetsPolling()
        startGestureInsetsRedispatchPolling()
        // v3.0: 現在の状態プールを解決し、最初の素材を確定表示する（初回は
        // フェードなし）。初回だけは従来どおり同期デコードし、以降の切替・
        // ローテーションは全てバックグラウンドデコードで行う。
        val (initKey, initPool) = resolveAnimPool()
        animPoolKey = initKey
        animPool = initPool
        auxAnimPool = initPool
        // v3.3: 表示の作り直しでは保留とドラッグ状態も初期状態に戻す
        pendingPoolKey = null
        pendingPool = emptyList()
        dragPhase = DragPhase.NONE
        dragAxis = null
        pinchOrResizeActive = false
        animGen++
        var firstRes = playableMotions(initPool).random()
        var firstDrawable = decodeAnimatedDrawable(firstRes) ?: decodeStaticDrawable(firstRes)
        if (firstDrawable == null && firstRes != R.drawable.anim_idle_main) {
            firstRes = R.drawable.anim_idle_main
            firstDrawable = decodeAnimatedDrawable(firstRes) ?: decodeStaticDrawable(firstRes)
        }
        if (firstDrawable != null) {
            // v3.1: 初回経路もメインスレッド上で同じ初期設定（repeatCount=0＋
            // 終了コールバック登録）を通す。表示は crossfadeToDrawable の
            // 即時固定経路が担い、見張りタイマーもそちらで張られる。
            setupAnimatedDrawable(firstDrawable)
            crossfadeToDrawable(firstDrawable, firstRes, animate = false)
        }
        // v3.8: 状態エフェクトも現在の状態へ同期する（§57）
        refreshEffect()
        syncBrowserTextWindow()
        // v3.9.0: 初期配置は隅の座標へ（保存座標は隅の決定にだけ使い、
        // 静止位置そのものは常に隅になる。仕様書 §64）
        val initialPlacementGen = slideGeneration
        container.post {
            if (rootView !== container || !isOverlayShown) return@post
            if (slideGeneration == initialPlacementGen) {
                val cp = cornerPoint(cornerId)
                moveOverlayTo(cp.first, cp.second)
            }
            // v3.6.4: 初期座標が確定したこの時点で、レイアウト確定後の
            // 小窓再配置を予約する（新規生成経路のカバー。仕様書 §48）
            requestAuxRelayoutAfterRestore()
            // v2.3: フェードイン（＋わずかなスケールアップ）。呼吸は完了後に合流する
            playAppearTransition(container)
            refreshImeDrivenLayout("show")
        }
    }

    // ---------- 本体窓の形状管理（v2.6 で導入、v2.6.2 で表示枠のみに変更） ----------
    //
    // 【座標の約束】Prefs に保存する位置と、ドラッグ・ピンチ・クランプ等の全ての
    // 計算は「マスコットの画面上の左上」を表す論理座標（logicalX/logicalY）で行う。
    // 通常時の本体窓は表示枠＋グロー余白（四方とも半径ぶん。窓原点は
    // 論理座標から余白ぶん外側）で、表示枠の画面上の位置は論理座標と
    // 一致する。離し再生中は applyWindowGeometry が
    // 拡大窓の原点と、それに対応する窓内の描画原点を一緒に更新する。
    //
    // 【変遷】v2.6 ではリザーブが吹き出しの表示状態に連動し、表示・消去のたびに
    // 窓の位置・サイズが変わっていた。その変更は WindowManager 側で先に有効化
    // される一方、描画バッファは旧ジオメトリのまま数フレーム提示されるため、
    // 本体が拡張分ずれて見え、新バッファ到着で元の場所へ戻る「ギューン」という
    // 動きになっていた（実機fb）。v2.6.1 では窓を生成時に最大サイズ（表示枠＋
    // 上下左右のリザーブ）で常時確保し、吹き出しの表示・消去では窓枠を一切
    // 変更しないことで本体の不動を達成した。代償として、吹き出しが出ていない
    // 間もリザーブ帯がタッチを吸収する範囲になっていた。v2.6.2 ではその代償が
    // 実機で「当たり判定がクッソでかい」と報告されたため、リザーブを廃止して
    // 本体窓を表示枠のみに戻し、吹き出しは本体窓と重ならない別窓へ分離した。
    // 本体窓のジオメトリは吹き出しの表示・消去で一切変更しないため、本体の
    // 画面上座標は遷移中も含めて動かない（v2.6.1 の到達点は維持される）。

    /** マスコットの画面上の左上（別窓の吹き出し・定型文パネルの配置計算用）。
     * subtask 1581 工程3: 拡大モード中は本体窓の実際の原点（拡大枠の
     * 左上）を返す。論理座標（logicalX/Y）は通常枠の原点のままで、
     * 拡大枠の原点は releaseExpandedOriginX/Y に保持する。 */
    private fun mascotScreenX(): Int =
        if (releaseExpandedActive) releaseExpandedOriginX
        else if (positionInitialized) edgePeekBodyX() else (overlayParams?.x ?: 0)

    private fun mascotScreenY(): Int =
        if (releaseExpandedActive) releaseExpandedOriginY
        else if (positionInitialized) edgePeekBodyY() else (overlayParams?.y ?: 0)

    // ---------- subtask 1581 工程3: リリース①方式の拡大ジオメトリ ----------
    //
    // 座標系（単位はすべて px。s = FIT_CENTER 倍率）:
    // - 通常枠: 780x779 の素材キャンバスが (offX, offY) を原点に s 倍で
    //   描かれる。画面上の足元 = logical + off + (400, 699)·s。
    // - 仮想キャンバス: 7本の変換後 union の全体外接
    //   (RELEASE_VIRTUAL_LEFT/TOP/RIGHT/BOTTOM)。リリース素材は
    //   仮想座標へ写してから描く。仮想座標 (vx, vy) の画面上の位置は
    //   窓原点 + margin + (vx − U.left/top)·s。
    // - 拡大枠の原点は、通常枠の足元と拡大枠の足元が画面上の同一位置に
    //   来るよう決める: origin = logical + off − margin + U·(left/top)·s。
    //   隅寄せは窓の枠ではなくキャラの描画位置（足元）で合わせる
    //   （工程1の位置ずれの教訓: 表示窓がパッド分大きいのに隅寄せを
    //   窓枠基準で計算すると、キャラが余白分だけ内側に残る）。
    //
    // レイヤーの行列（ScaleType.MATRIX＋imageMatrix。FIT_CENTER の
    // 倍率 s を維持し、仮想キャンバスへ写す）:
    // - リリース素材: scale(k·s)、tx = margin − U.left·s + 400·s − k·s·A.x、
    //   ty = margin − U.top·s + 699·s − k·s·A.y
    //   （p = A のとき view = margin − U·s + (400, 699)·s となり、
    //   画面上では通常枠の足元と一致する）。
    // - 非リリース素材（拡大中にフェードインしてくる待機素材）:
    //   scale(s)、tx = margin − U.left·s、ty = margin − U.top·s
    //   （キャンバス (400, 699) が同じ画面位置へ来る）。
    // 両者の切り替えで足元が動かないため、拡大の出入りで跳ねない。

    /** FIT_CENTER の倍率（artworkBoundsInFrame と同一の計算）。 */
    private fun fitCenterScale(): Float {
        val frameW = overlayWidthPx()
        val frameH = overlayHeightPx()
        return minOf(frameW / 780f, frameH / 779f)
    }

    /** FIT_CENTER のセンタリングオフセット（同上）。 */
    private fun fitCenterOffsets(): Pair<Float, Float> {
        val s = fitCenterScale()
        val frameW = overlayWidthPx()
        val frameH = overlayHeightPx()
        return Pair((frameW - 780f * s) / 2f, (frameH - 779f * s) / 2f)
    }

    /** 拡大枠の余白（グロー12dp＋artworkOffset 分を吸収する 20dp）。 */
    private fun releaseExpandMarginPx(): Int = dp(RELEASE_EXPAND_MARGIN_DP)

    /** 現在の表示枠の寸法（拡大モード中は拡大枠、通常時は通常枠）。 */
    private fun currentFrameWidthPx(): Int =
        if (releaseExpandedActive) releaseExpandedFrameW else overlayWidthPx()

    private fun currentFrameHeightPx(): Int =
        if (releaseExpandedActive) releaseExpandedFrameH else overlayHeightPx()

    private data class ReleaseWindowGeometry(
        val width: Int,
        val height: Int,
        val x: Int,
        val y: Int,
        val canvasX: Float,
        val canvasY: Float
    )

    /** 窓を画面内へ寄せた分と窓原点の丸め誤差を、窓内の描画原点で吸収する。 */
    private fun releaseExpandedGeometry(): ReleaseWindowGeometry {
        val s = fitCenterScale()
        val (offX, offY) = fitCenterOffsets()
        val margin = releaseExpandMarginPx()
        val display = bodyWindowDisplayBounds()
        val reference = auxLayoutFrameOnScreen()
        val virtualLeft = if (artworkMirrored) reflectArtworkX(RELEASE_VIRTUAL_RIGHT)
            else RELEASE_VIRTUAL_LEFT
        val virtualRight = if (artworkMirrored) reflectArtworkX(RELEASE_VIRTUAL_LEFT)
            else RELEASE_VIRTUAL_RIGHT
        val horizontal = releaseAxis(
            reference.left, offX, artworkOffsetX, s, virtualLeft, virtualRight,
            margin, display.left, display.right
        )
        val vertical = releaseAxis(
            reference.top, offY, artworkOffsetY, s, RELEASE_VIRTUAL_TOP, RELEASE_VIRTUAL_BOTTOM,
            margin, display.top, display.bottom
        )
        return ReleaseWindowGeometry(
            horizontal.size, vertical.size, horizontal.origin, vertical.origin,
            horizontal.canvas, vertical.canvas
        )
    }

    /** 拡大モード中か。 */
    private var releaseExpandedActive = false

    /** 拡大枠の原点（画面座標）と寸法。拡大モード中だけ有効。 */
    private var releaseExpandedOriginX = 0
    private var releaseExpandedOriginY = 0
    private var releaseExpandedFrameW = 0
    private var releaseExpandedFrameH = 0
    /** 通常素材のキャンバス原点を拡大窓内へ写した座標（丸め前）。 */
    private var releaseCanvasOriginX = 0f
    private var releaseCanvasOriginY = 0f

    /**
     * subtask 1621: 拡大の進入・退出で窓をリサイズする瞬間だけ窓の
     * 不透明度（overlayParams.alpha）を 0 にする「リサイズマスク」の
     * 世代カウンタと復帰用リスナー。
     * P1-3 の同期ブロック対策（工程3修正1）でも、WindowManager が
     * 新しい原点・寸法を先に反映し、旧描画バッファが新しい原点へ
     * 再アンカーされて数フレーム見える競合は残り、工程4の実機確認で
     * 「位置の置き直し」として再現した（item 237）。対策として、
     * リサイズを含む updateViewLayout には alpha=0 を一緒に載せ、
     * 新しいジオメトリで描かれた最初のフレームの後に alpha=1 へ
     * 戻す。旧バッファは「ずれた位置に一瞬出る」代わりに「最大で
     * 数フレーム見えない」だけになり、足元は動かない。
     * v2.5.2 の alpha 衛生（デフォルト 1f を固定）との関係: ここでの
     * alpha=0 はリサイズの瞬間だけの明示的なマスクで、復帰は描画
     * リスナーと 300ms の保険の二重化で必ず 1f へ戻す。
     */
    private var resizeMaskGen = 0
    private var resizeMaskDrawListener: ViewTreeObserver.OnDrawListener? = null
    /**
     * subtask 1621 fix2 (Codex 初回レビュー P2): 世代ごとの復帰の成否。
     * params.alpha は updateViewLayout の前に 1f へ書き換えるため、
     * 更新が例外で失敗したときに「もう 1f」と誤認して保険復帰が早期
     * 終了する。復帰が実際に WindowManager へ届いた世代だけをここに
     * 記録し、params.alpha とは別に管理する（-1 は未復帰）。
     */
    private var resizeMaskRestoredGen = -1
    /** subtask 1621 fix2 (P2): 同じ世代での復帰の再試行回数。 */
    private var resizeMaskRestoreAttempts = 0
    /** subtask 1621 fix2 (P3): 現世代で観測したリサイズ後の描画回数。 */
    private var resizeMaskDrawCount = 0
    /** subtask 1621 fix2 (P3): 描画ゲート到達後に復帰を予約済みか。 */
    private var resizeMaskRestoreScheduled = false
    /** subtask 1621 fix3 (P2): 復帰の再試行（または回復ラウンドの遅延
     *  再試行）が予約済みか。描画側・保険側・再試行側の予約を一本化し、
     *  重なった再試行チェーンが並走しないようにする。ワンショットの
     *  復帰トリガ（提出通知・描画ゲート・保険）自体はこのフラグの
     *  対象外で、それぞれ一度だけ試行する。 */
    private var resizeMaskRestoreQueued = false
    /** subtask 1621 fix3 (P2): 提出通知経路の OnPreDraw リスナー。
     *  新しい寸法でのレイアウトを確認したら提出通知を登録し、
     *  役目を終えたら描画走査の外で外す。 */
    private var resizeMaskPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    /** subtask 1621 fix3 (P2): 回復（再生成）ラウンドの実施回数。 */
    private var resizeMaskRecoveryRounds = 0

    /** Both layers use the same canvas mapping, including during a crossfade. */
    private fun applyLayerMatrix(layer: ImageView?, resId: Int) {
        val drawable = layer?.drawable ?: return
        val s = fitCenterScale()
        val (ox, oy) = if (releaseExpandedActive) releaseCanvasOriginX to releaseCanvasOriginY
            else fitCenterOffsets()
        val spec = if (releaseExpandedActive) RELEASE_UNIFORM_SCALE[resId] else null
        val ks = (spec?.scale ?: 1f) * s
        val tx = if (spec == null) ox else ox + RELEASE_BASE_FOOT_X * s - ks * spec.anchorX
        val ty = if (spec == null) oy else oy + RELEASE_BASE_FOOT_Y * s - ks * spec.anchorY
        // Drawable intrinsic dimensions can be density-adjusted. Asset coordinates are 780×779.
        val matrix = android.graphics.Matrix()
        matrix.setScale(
            ks * ARTWORK_CANVAS_WIDTH / drawable.intrinsicWidth.coerceAtLeast(1),
            ks * ARTWORK_CANVAS_HEIGHT / drawable.intrinsicHeight.coerceAtLeast(1)
        )
        matrix.postTranslate(tx, ty)
        if (artworkMirrored) matrix.postScale(-1f, 1f, ox + ARTWORK_CANVAS_WIDTH * s / 2f, 0f)
        layer.scaleType = ImageView.ScaleType.MATRIX
        layer.imageMatrix = matrix
    }

    /**
     * リリース再生ごとの追加変形の初期化（subtask 1581 工程3修正1、P2）。
     * 窓の拡大開始とは別にする。enterReleaseExpanded の早期 return
     * （既に拡大中）が、再ドラッグ後の次のリリースで揺れ・押下・解放の
     * 変形リセットを飛ばしていた。ケース1〜3の全ての再生開始で呼ぶ
     * （crossfadeToDrawable のリリース分岐と、playReleaseFromStart の
     * ケース3分岐）。
     * 進入時に追加変形を整理する: ドラッグの揺れ（バネ）・押下の潰れ／
     * 反動・上部バウンス補正をリリース再生と重ねない。スタックと
     * コンテナの変形を即時に素の状態へ戻す（90ms のクロスフェードの
     * 下で目立たない）。
     * subtask 1581 工程3修正2 (P2-1): ホップもここで止める。ホップは
     * animWrap.scaleY/translationY に作用するため、スタックとコンテナ
     * だけ戻しても、リリースより先に始まったホップが拡大中も描画を
     * 変形し続ける。リリースの実再生直前に進行中のホップを止め、
     * animWrap を素の状態へ戻す（stopInProgressHop。保留分は残す）。
     */
    private fun resetReleaseTransformState() {
        stopInProgressHop()
        stopDragTiltLoop()
        mascotStack?.let { stack ->
            stack.animate().cancel()
            stack.clearAnimation()
            stack.scaleX = 1f
            stack.scaleY = 1f
            stack.rotation = 0f
            stack.translationY = 0f
        }
        artworkContainer?.let { container ->
            container.scaleY = 1f
            container.translationY = 0f
        }
    }

    /**
     * 拡大状態のジオメトリを一か所で反映する（subtask 1581 工程3修正1、
     * P1-2）。窓（applyWindowGeometry 経由で窓＋wrap）・スタック・行列の
     * 寸法は、ここを通して同じ拡大状態から決める。enter/exit/layoutMascot
     * がそれぞれ別々に寸法を書くと、どれか一つだけが古いまま残る。
     * - 拡大中: applyWindowGeometry が窓＋wrap の寸法・原点を決める
     *   （拡大原点はその時点で最新の logicalX/Y から算出される。P1-1）。
     *   その後でスタックを同じ拡大枠の寸法にし、行列を描き直す。
     * - 通常時: スタックを通常枠の寸法に戻してから窓を反映する。
     */
    private fun syncReleaseExpandedLayout(keepAuxFrameReady: Boolean = false) {
        if (releaseExpandedActive) {
            applyWindowGeometry(keepAuxFrameReady)
            mascotStack?.layoutParams =
                FrameLayout.LayoutParams(releaseExpandedFrameW, releaseExpandedFrameH)
            refreshArtworkMatrices()
        } else {
            mascotStack?.layoutParams =
                FrameLayout.LayoutParams(overlayWidthPx(), overlayHeightPx())
            applyWindowGeometry(keepAuxFrameReady)
            refreshArtworkMatrices()
        }
    }

    /**
     * subtask 1621: 拡大進入時の窓リサイズのマスクを開始する。
     * syncReleaseExpandedLayout の直前に呼ぶ。overlayParams.alpha を
     * マスク値にしておくと、続く applyWindowGeometry の updateViewLayout
     * が「新しい原点・寸法＋透明」を一緒に WindowManager へ渡すため、
     * 旧バッファが新しい原点で表示されることがない。
     * fix3 (P2): 復帰の通常経路は、API 29 以降では提出通知
     * （ViewTreeObserver.registerFrameCommitCallback）を使う。
     * OnPreDraw で新しい寸法でのレイアウトを確認してから、その世代の
     * 提出通知を登録する。提出通知は「フレームが Surface へ提出された」
     * ことの確認で、OnDraw（描画開始前の通知）より強い。API 26〜28
     * や提出通知が使えない場合は、従来の「2 回目の描画＋次フレーム」
     * のゲートへフォールバックする。描画が来ない異常時のために 300ms
     * の保険復帰も張る。世代カウンタで古い復帰を無効化する。
     * 限界（Codex 解消確認レビュー指摘のとおり）: AOSP Android 14 には
     * バッファを生成しなかったフレームでも提出通知コールバックを呼ぶ
     * 経路があり、実際の画面表示もこの API の保証範囲外。提出通知は
     * 「提出の確認」であって「表示の保証」ではない。提出未確認のまま
     * 保険（300ms）で解除した場合は、旧バッファが残っていれば位置ずれ
     * が残り得る。
     * fix2 (P4): マスク値は 0f ではなく RESIZE_MASK_ALPHA (0.02f)。
     * AOSP では alpha=0 のレイヤーは入力上も不可視になり、マスク中の
     * タップが背面アプリへ抜ける。0.02f ならレイヤーは入力可視のままで
     * タップは本体へ届き、旧バッファの残像は 2% で目には見えない。
     * 仕様: マスク中のタップは本体へ届く（通常の掴み直し・タップと
     * 同じ扱い）。背面アプリへ抜けることはない。マスクは通常 1〜3
     * フレームで終わる。300ms は保険による初回復帰の予定時刻で、
     * 「最大 300ms」ではない。更新に失敗し続けた場合の最後の回復試行
     * はマスク開始から約 1.6 秒後（再試行 50ms×6 回＋回復ラウンドの
     * 1000ms 遅延再試行。fix4 で Codex レビューの運用指摘を受けて訂正）。
     */
    private fun beginResizeAlphaMask() {
        val params = overlayParams ?: return
        val view = rootView ?: return
        resizeMaskGen++
        val gen = resizeMaskGen
        resizeMaskRestoredGen = -1
        resizeMaskRestoreAttempts = 0
        resizeMaskDrawCount = 0
        resizeMaskRestoreScheduled = false
        resizeMaskRestoreQueued = false
        resizeMaskRecoveryRounds = 0
        params.alpha = RESIZE_MASK_ALPHA
        resizeMaskPreDrawListener?.let { old ->
            try {
                view.viewTreeObserver.removeOnPreDrawListener(old)
            } catch (e: Exception) {
                // 張り直しのための除去で、失敗しても保険復帰が担う
            }
        }
        resizeMaskPreDrawListener = null
        resizeMaskDrawListener?.let { old ->
            try {
                view.viewTreeObserver.removeOnDrawListener(old)
            } catch (e: Exception) {
                // 張り直しのための除去で、失敗しても保険復帰が担う
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setupResizeMaskFrameCommitPath(view, gen)
        } else {
            // API 26〜28: 提出通知 API が無いため、従来の描画ゲートを使う。
            setupResizeMaskDrawGatePath(view, gen)
        }
        handler.postDelayed({
            // fix3 (P2): 再試行チェーンが既に走っている間は、保険からの
            // 追加の試行はしない（予約の一本化）。チェーンが無ければ
            // ここで試行する（描画が止まった場合のフォールバック）。
            if (!resizeMaskRestoreQueued) restoreResizeAlphaMask(gen)
        }, RESIZE_MASK_INSURANCE_MS)
    }

    /**
     * subtask 1621 fix3 (P2): 提出通知による復帰経路（API 29 以降の
     * 通常経路）。OnPreDraw で新しい寸法でのレイアウトを確認してから、
     * その世代の提出通知を登録する。提出通知コールバックはワンショット
     * で、描画走査の外で呼ばれるため、そこからの復帰は安全。
     * 提出通知の登録に失敗した場合は描画ゲートへフォールバックする。
     * 新しい寸法でのレイアウトが確認できない間はリスナーを残し、
     * 次のフレームで再確認する（保険復帰が外側の上限）。
     * fix4 (P2): ハードウェア描画が使えない場合は、登録が例外を出さず
     * 通知も来ないため、提出通知を待たずに描画ゲートへ切り替える
     * （isHardwareAccelerated() で判定）。役目を終えたリスナーの後片
     * 付けは、登録したリスナーそのものを渡す removeResizeMaskPreDrawListener
     * へ寄せる（共有フィールドの読み直しはしない）。
     */
    private fun setupResizeMaskFrameCommitPath(view: View, gen: Int) {
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            // fix4 (P2): 経路を決めたら true。後片付けの post が走るまでの
            // 間に次フレームの onPreDraw が来ても、描画ゲートを重ねて張ら
            // ないためのガード（リスナーの重ね張りは描画回数の水増しに
            // なる）。寸法待ちの間は立てない。
            var pathDecided = false
            override fun onPreDraw(): Boolean {
                if (pathDecided) return true
                if (gen != resizeMaskGen) return true
                if (gen == resizeMaskRestoredGen) return true
                val currentParams = overlayParams ?: return true
                // 新しい寸法でのレイアウトが済んでいなければ次フレームを待つ。
                // （applyWindowGeometry は同じ overlayParams オブジェクトを
                // その場で書き換えるため、ここで読む寸法は常に最新。）
                if (view.width <= 0 || view.height <= 0 ||
                    view.width != currentParams.width ||
                    view.height != currentParams.height
                ) return true
                pathDecided = true
                // fix4 (P2): ハードウェア描画が使えない場合、提出通知は
                // 例外を出さず通知も来ないことがある（Android API リファ
                // レンス）。isHardwareAccelerated() が false なら提出通知
                // を待たずに描画ゲートへ切り替える（登録例外のときと同
                // じフォールバック）。保険（300ms）に直行させない。
                // OnPreDraw の時点では view は接続済みのため、この値は窓
                // のハードウェア加速の有無を表す。なお、登録後に描画が
                // 止まる・提出通知が来ない異常は、従来どおり 300ms の
                // 保険が外側の上限として担う（提出未確認のまま保険で解除
                // した場合は位置ずれが残り得る。fix3 のコメント参照）。
                // 判定が false でも描画ゲート（fix2 の実績ある経路）へ
                // 回すだけなので、誤って false になることがあっても復帰
                // 自体は遅れるだけで壊れない。
                if (!view.isHardwareAccelerated) {
                    Log.w(
                        "MascotService",
                        "hardware rendering unavailable, falling back to draw gate",
                    )
                    setupResizeMaskDrawGatePath(view, gen)
                    removeResizeMaskPreDrawListener(view, this, gen)
                    return true
                }
                try {
                    view.viewTreeObserver.registerFrameCommitCallback {
                        restoreResizeAlphaMask(gen)
                    }
                } catch (e: Exception) {
                    Log.w(
                        "MascotService",
                        "registerFrameCommitCallback failed, falling back to draw gate",
                        e
                    )
                    setupResizeMaskDrawGatePath(view, gen)
                    return true
                }
                // 役目を終えたリスナーは描画走査の外で外す（走査中の除去は
                //  dispatch の反復に影響し得るため、handler 経由にする）。
                // fix4 (P2): 後片付けには登録したリスナーそのものを渡す。
                // 共有フィールドを読み直すと、進入・退出が切り替わって新
                // 世代のリスナーが入っていた場合に、旧世代の後片付けが
                // 新世代のリスナーを外してしまう。
                removeResizeMaskPreDrawListener(view, this, gen)
                return true
            }
        }
        resizeMaskPreDrawListener = listener
        try {
            view.viewTreeObserver.addOnPreDrawListener(listener)
        } catch (e: Exception) {
            // リスナーを張れなくても描画ゲートへフォールバックし、
            // さらに 300ms の保険復帰で必ず戻す
            Log.w("MascotService", "addOnPreDrawListener failed in beginResizeAlphaMask", e)
            setupResizeMaskDrawGatePath(view, gen)
        }
    }

    /**
     * subtask 1621 fix4 (P2): 提出通知経路の OnPreDraw リスナーを外す。
     * 描画走査の外（handler 経由）で行う。引数には登録したリスナーその
     * ものを渡す（共有フィールドを読み直さない）。フィールドのクリアは、
     * 世代とインスタンスが一致する場合だけ行う。旧世代の後片付けが新
     * 世代のリスナーを外す事故を防ぐ。
     */
    private fun removeResizeMaskPreDrawListener(
        view: View,
        listener: ViewTreeObserver.OnPreDrawListener,
        gen: Int
    ) {
        handler.post {
            try {
                view.viewTreeObserver.removeOnPreDrawListener(listener)
            } catch (e: Exception) {
                // 復帰側でも外すため、失敗しても支障はない
            }
            if (gen == resizeMaskGen && resizeMaskPreDrawListener === listener) {
                resizeMaskPreDrawListener = null
            }
        }
    }

    /**
     * subtask 1621 fix2 (P3) / fix3: 描画ゲートによる復帰経路。
     * fix3 では API 26〜28 と提出通知が使えない場合のフォールバック。
     * 1 回目の描画ではまだ復帰しない。2 回目の描画が始まった時点で、
     * 1 回目（新ジオメトリ）のバッファは通常パイプラインでは提出済み
     * のため、次フレームで復帰を予約する。描画が止まれば 300ms の
     * 保険復帰が担う。提出の厳密な保証ではない点に注意（fix3 の
     * コメント参照）。
     */
    private fun setupResizeMaskDrawGatePath(view: View, gen: Int) {
        val listener = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                if (gen != resizeMaskGen) return
                // fix2 (P1): 描画通知の中で removeOnDrawListener を同期
                // 実行しない。targetSdk>=26 では描画通知中の除去が
                // IllegalStateException になる（本アプリ targetSdk=34）。
                // 除去は restoreResizeAlphaMask（描画走査の外）で行う。
                resizeMaskDrawCount++
                if (resizeMaskDrawCount >= RESIZE_MASK_DRAW_GATE &&
                    !resizeMaskRestoreScheduled
                ) {
                    resizeMaskRestoreScheduled = true
                    Choreographer.getInstance().postFrameCallback {
                        restoreResizeAlphaMask(gen)
                    }
                }
            }
        }
        resizeMaskDrawListener = listener
        try {
            view.viewTreeObserver.addOnDrawListener(listener)
        } catch (e: Exception) {
            // リスナーを張れなくても 300ms の保険復帰で必ず戻す
            Log.w("MascotService", "addOnDrawListener failed in beginResizeAlphaMask", e)
        }
    }

    /**
     * subtask 1621: リサイズのマスクを解除して窓を不透明へ戻す。
     * fix2 (P1): 描画走査の外（提出通知コールバック／Choreographer
     * コールバック／handler の postDelayed／拡大退出処理）から呼ばれるため、
     * ここでのリスナー除去は安全。保険復帰の経路でもリスナーを片付ける
     * （タイムアウトが先に走っても、後続の描画で除去の例外が起きない）。
     * fix2 (P2): 復帰の成否は params.alpha とは別に
     * resizeMaskRestoredGen で管理する。updateViewLayout が例外で失敗
     * したらフラグは立たず、同じ窓・同じ世代で再試行する（回数上限
     * つき）。再試行中も params.alpha は 1f のままだが、フラグが
     * 立っていないため保険の早期終了は起きない。
     * fix3 (P2): 再試行の予約は queueResizeMaskRestoreDelayed へ一本化
     * する。描画側・保険側・再試行側のどれから失敗しても、予約済みの
     * 再試行があれば新たに予約しないため、再試行チェーンが並走しない。
     * 再試行を全て使い切った場合は、ログだけで終わらせず
     * recoverResizeMaskWindow（窓の回復／再生成）へ進む。
     */
    private fun restoreResizeAlphaMask(gen: Int) {
        if (gen != resizeMaskGen) return
        if (gen == resizeMaskRestoredGen) return
        val params = overlayParams
        val view = rootView
        if (params == null || view == null) {
            // 窓が既に無い（破棄済み）。リスナーは片付けて終わる。
            // cancelResizeAlphaMask が通常は先に走るが、念のため。
            resizeMaskPreDrawListener?.let { listener ->
                try {
                    view?.viewTreeObserver?.removeOnPreDrawListener(listener)
                } catch (e: Exception) {
                    // 破棄の片付けのため、失敗しても支障はない
                }
                resizeMaskPreDrawListener = null
            }
            resizeMaskDrawListener?.let { listener ->
                try {
                    view?.viewTreeObserver?.removeOnDrawListener(listener)
                } catch (e: Exception) {
                    // 破棄の片付けのため、失敗しても支障はない
                }
                resizeMaskDrawListener = null
            }
            return
        }
        resizeMaskPreDrawListener?.let { listener ->
            try {
                view.viewTreeObserver.removeOnPreDrawListener(listener)
            } catch (e: Exception) {
                // 復帰の除去で、失敗してもリスナーはフィールドから外す
                // （後続の描画で再度除去を試みることはない）。
            }
            resizeMaskPreDrawListener = null
        }
        resizeMaskDrawListener?.let { listener ->
            try {
                view.viewTreeObserver.removeOnDrawListener(listener)
            } catch (e: Exception) {
                // 復帰の除去で、失敗してもリスナーはフィールドから外す
                // （後続の描画で再度除去を試みることはない）。
            }
            resizeMaskDrawListener = null
        }
        params.alpha = 1f
        try {
            windowManager?.updateViewLayout(view, params)
            resizeMaskRestoredGen = gen
        } catch (e: Exception) {
            Log.w("MascotService", "updateViewLayout failed in restoreResizeAlphaMask", e)
            resizeMaskRestoreAttempts++
            if (resizeMaskRestoreAttempts <= RESIZE_MASK_MAX_RETRIES) {
                queueResizeMaskRestoreDelayed(gen, RESIZE_MASK_RETRY_DELAY_MS)
            } else {
                recoverResizeMaskWindow(gen)
            }
        }
    }

    /**
     * subtask 1621 fix3 (P2): 復帰の再試行の予約を一本化する。
     * 既に再試行（または回復ラウンドの遅延再試行）が予約済みなら、
     * 新たに予約しない。予約された runnable は実行時にフラグを外して
     * から復帰を試行するため、失敗時の次回予約もここを通る。
     * fix4 (P2): フラグの解除は runnable の実行時に世代を照合してから
     * 行う（旧世代の遅延が新世代の予約を消さないように）。
     */
    private fun queueResizeMaskRestoreDelayed(gen: Int, delayMs: Long) {
        if (gen != resizeMaskGen || gen == resizeMaskRestoredGen) return
        if (resizeMaskRestoreQueued) return
        resizeMaskRestoreQueued = true
        handler.postDelayed({
            // fix4 (P2): フラグの変更は世代照合の後で行う。旧世代の遅延
            // 処理が世代を確認せずにフラグを外すと、新世代の予約が消え
            // て再試行チェーンの重複を許す。世代が合わない遅延はフラグ
            // に触れずに終わる（新しい世代の予約は残る）。
            if (gen != resizeMaskGen) return@postDelayed
            resizeMaskRestoreQueued = false
            restoreResizeAlphaMask(gen)
        }, delayMs)
    }

    /**
     * subtask 1621 fix3 (P2): 再試行を使い切っても窓が不透明へ戻らない
     * 場合の回復経路。ログだけで終わらせない。
     * (1) 新しい LayoutParams のコピーで更新を一度だけ試す
     *     （params オブジェクト自体の状態が原因の場合の切り分け）。
     * (2) 窓を付け直す（removeView＋addView による再生成。同じビュー
     *     階層を使い回すため、アニメーションや素材の状態は維持される）。
     *     fix4 (P2): 接続済みの窓も対象にする。接続済みでも復帰更新が
     *     失敗し続ける場合、付け直しで回復を試みる（fix3 では接続済み
     *     の場合は付け直しをせず遅延再試行へ回していたが、復帰更新に
     *     失敗し続ける窓は 0.02f のまま残り得た）。
     *     fix5 (P2): 付け直しに成功したら、本体窓の実測リスナー
     *     （observeBodyWindowBounds）を新しい窓へ張り直す。付け直しで
     *     新しい ViewRootImpl／ViewTreeObserver が生成されるため、
     *     showOverlay() で登録した古いリスナーは新しい窓の実測に
     *     使えない。張り直さないと以降の位置ずれ監視が動かなくなる。
     * (3) それでもダメな場合は、有界の遅延再試行をもう1ラウンドだけ
     *     行う。それでも回復しない場合は打ち切る。打ち切り時に窓を
     *     失ったまま（ビューが未接続）の場合は、ログだけで終わらせず
     *     通常の破棄処理（removeOverlayView）と同じ状態へ戻す。そう
     *     しないと rootView と表示状態だけが残り、次の表示要求でも
     *     showOverlay() が rootView != null で新規作成を抑止して窓を
     *     作り直せない。窓が残っている場合（未接続でない場合）は従来
     *     どおりエラーログだけで打ち切り、次の beginResizeAlphaMask
     *     で状態は張り直される（自己回復）。
     */
    private fun recoverResizeMaskWindow(gen: Int) {
        if (gen != resizeMaskGen || gen == resizeMaskRestoredGen) return
        val params = overlayParams
        val view = rootView
        if (params == null || view == null) return
        Log.e(
            "MascotService",
            "resize mask restore exhausted retries, recovering window " +
                "(gen=$gen, rounds=$resizeMaskRecoveryRounds)"
        )
        val freshParams = WindowManager.LayoutParams().apply {
            copyFrom(params)
            alpha = 1f
        }
        try {
            windowManager?.updateViewLayout(view, freshParams)
            overlayParams = freshParams
            resizeMaskRestoredGen = gen
            Log.w("MascotService", "resize mask recovered via fresh params (gen=$gen)")
            return
        } catch (e: Exception) {
            Log.w("MascotService", "fresh-params update failed in recoverResizeMaskWindow", e)
        }
        // fix4 (P2): 接続済みの窓も再生成の対象にする。接続済みでも復帰
        // 更新が失敗し続ける場合、付け直し（removeView＋addView）で回復
        // を試みる。removeView が失敗しても addView へ進む（未接続の場合
        // と同じ扱い。removeView は未接続のビューでは例外になる）。窓は
        // 既に 0.02f で見えない状態のため、付け直しの一瞬の消失は目立た
        // ない。同じビュー階層を使い回すため、アニメーションや素材の
        // 状態は維持される。
        try {
            try {
                windowManager?.removeView(view)
            } catch (e: Exception) {
                // 未接続なら除去は不要で、addView へ進む
            }
            windowManager?.addView(view, freshParams)
            overlayParams = freshParams
            resizeMaskRestoredGen = gen
            // fix5 (P2): 付け直しで新しい ViewRootImpl／ViewTreeObserver
            // が生成されるため、showOverlay() で登録した実測リスナーは
            // 新しい窓では動かない。付け直し直後に実測リスナーを新しい
            // 窓へ張り直す（張り直さないと以降の位置ずれ監視が動かなく
            // なる）。古いリスナーは古い ViewTreeObserver と一緒に死ん
            // でいるため、重ね張りにはならない。
            observeBodyWindowBounds(view)
            Log.w("MascotService", "resize mask recovered via window re-attach (gen=$gen)")
            return
        } catch (e: Exception) {
            Log.w("MascotService", "window re-attach failed in recoverResizeMaskWindow", e)
        }
        if (resizeMaskRecoveryRounds < RESIZE_MASK_MAX_RECOVERY_ROUNDS) {
            resizeMaskRecoveryRounds++
            queueResizeMaskRestoreDelayed(gen, RESIZE_MASK_RECOVERY_DELAY_MS)
        } else {
            // fix5 (P2): 付け直しで窓を失ったまま打ち切ると、rootView
            // と表示状態だけが残り、次の表示要求でも showOverlay() が
            // rootView != null で新規作成を抑止して窓を作り直せない。
            // ビューが未接続（窓を失った）の場合は、通常の破棄処理
            // （removeOverlayView）と同じ状態へ戻し、次の表示要求で窓
            // を再生成できるようにする。ビューが接続済み（窓が画面に
            // 残っている）の場合は従来どおりエラーログだけで打ち切る
            // （窓は 0.02f のまま残るが、次の beginResizeAlphaMask で
            // 状態は張り直される）。
            if (!view.isAttachedToWindow) {
                Log.e(
                    "MascotService",
                    "resize mask recovery gave up (gen=$gen); " +
                        "window was lost, resetting overlay state so " +
                        "the next show request recreates it"
                )
                removeOverlayView()
            } else {
                Log.e(
                    "MascotService",
                    "resize mask recovery gave up (gen=$gen); " +
                        "window may stay at 0.02f until next resize"
                )
            }
        }
    }

    /**
     * subtask 1621: 窓の破棄時にマスクの復帰予約を取り消す（破棄後の
     * ビューへ復帰が飛ばないように。overlayParams 自体も破棄される
     * ため、alpha の戻し自体は不要）。世代を進めるため、保留中の
     * 復帰・再試行の runnable は世代チェックで無効化される。
     * 新しい窓は showOverlay で alpha=1f の新しい LayoutParams から
     * 作られるため、古い復帰が新しい窓へ飛ぶことはない。
     */
    private fun cancelResizeAlphaMask() {
        resizeMaskGen++
        val view = rootView
        val preDrawListener = resizeMaskPreDrawListener
        if (view != null && preDrawListener != null) {
            try {
                view.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
            } catch (e: Exception) {
                // 破棄の片付けのため、失敗しても支障はない
            }
        }
        resizeMaskPreDrawListener = null
        val listener = resizeMaskDrawListener
        if (view != null && listener != null) {
            try {
                view.viewTreeObserver.removeOnDrawListener(listener)
            } catch (e: Exception) {
                // 破棄の片付けのため、失敗しても支障はない
            }
        }
        resizeMaskDrawListener = null
    }

    /**
     * 拡大モードへ入る。入るのは crossfadeToDrawable の、旧レイヤーの
     * 固定が済んだ後・新素材の設定の前（旧レイヤーの行列も拡大写像へ
     * 切り替えるため）。窓リサイズは syncReleaseExpandedLayout 経由で、
     * 同じ処理の中で判定ビュー・小窓も追随する。
     * 追加変形の初期化は resetReleaseTransformState が担う（P2）。
     * 既に拡大モード中なら何もしない（窓の拡大開始と、再生ごとの初期化は
     * 分けてあるため、早期 return が初期化を飛ばすことはない）。
     * P1-3: 窓の原点・寸法と描画行列の切り替えは、同じ同期ブロックの
     * 中で済ませる。WindowManager が新しいジオメトリを先に反映し、旧
     * 描画バッファが数フレーム残る現象（v2.6.1 の実機記録）に対し、
     * リサイズ後の最初の描画バッファが既に拡大行列を持つよう、両方を
     * 次の vsync の前に済ませる。残る数フレームのずれは実機での
     * フレーム送り確認が工程4の範囲（右下など画面に収まる位置で、進入
     * 直前・直後と退出直前・直後を確認する）。再現する場合は、前回の
     * 相談で挙げた固定寸法案を、透明余白による背面タッチの占有範囲と
     * あわせて比較するのが妥当（Codexレビュー指摘）。
     * subtask 1621: 工程4の実機確認（item 237）で再現が確定したため、
     * 固定寸法案（窓の常時拡大＝背面タッチの占有拡大で、v2.6.1／
     * v2.6.2 の経緯から採らない）ではなく、リサイズの瞬間だけ窓を
     * 透明にするマスクで対処した（beginResizeAlphaMask）。
     */
    private fun enterReleaseExpanded() {
        if (releaseExpandedActive) return
        releaseExpandedActive = true
        // subtask 1621: リサイズの瞬間は窓を透明にして、旧バッファが
        // 新しい窓原点へ再アンカーされて見える現象を消す（P1-3 の
        // 残りへの対策。詳細は beginResizeAlphaMask のコメント参照）。
        beginResizeAlphaMask()
        // 旧レイヤー（確定表示中）の行列も拡大写像へ切り替える
        // （sync 内の refreshArtworkMatrices 経由）。入ってくる側は
        // crossfadeToDrawable が Drawable と同時に適用する。
        syncReleaseExpandedLayout(keepAuxFrameReady = true)
    }

    /**
     * 拡大モードから抜ける。抜けるのはフェード完了後（completeStateFade）
     * か、フェードなしの即時固定（crossfadeToDrawable の animate=false
     * 経路／pinCurrentAnimLayer）で、表示素材が非リリースに確定した後。
     * 両レイヤーを通常の描画行列へ戻し、窓を通常サイズへ戻す。
     * 通常枠での FIT_CENTER は、拡大枠での行列描画と画面上の位置・
     * 大きさが一致するよう設計してあるため、切り替えで跳ねない。
     * P1-3 の同期ブロックの考え方は入る時と同じ。
     */
    private fun exitReleaseExpanded() {
        if (!releaseExpandedActive) return
        releaseExpandedActive = false
        releaseExpandedOriginX = 0
        releaseExpandedOriginY = 0
        releaseExpandedFrameW = 0
        releaseExpandedFrameH = 0
        // 退出ではマスクを掛けず、通常枠の寸法・原点と一緒に alpha=1f を渡す。
        // 進入マスクが残っている場合も、新しい枠の提出通知を待たずに解除する。
        val entryMaskGen = resizeMaskGen.takeIf { it != resizeMaskRestoredGen }
        overlayParams?.alpha = 1f
        // subtask 1581 工程3修正1 (P1-2): スタックの寸法も通常枠へ戻す
        // （sync 経由。窓だけ戻してスタックを拡大時のままにすると、待機
        // 素材の FIT_CENTER が別の寸法を基準にしてしまう）。
        syncReleaseExpandedLayout(keepAuxFrameReady = true)
        // 進入マスクのリスナーを片付け、解除の更新に失敗した場合は既存の再試行を使う。
        if (entryMaskGen != null) restoreResizeAlphaMask(entryMaskGen)
        // subtask 1581 工程3修正1 (P2): 拡大中に保留したホップがあれば、
        // 窓が通常サイズへ戻ったここで再生する。
        consumePendingReleaseHop()
    }

    /** 表示素材が非リリースに確定した後、拡大モードを抜ける。 */
    private fun maybeExitReleaseExpanded() {
        if (!releaseExpandedActive || currentAssetRes in DRAG_RELEASE_POOL) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && isAuxMoving()) return
        exitReleaseExpanded()
    }

    private fun refreshArtworkMatrices() {
        for (index in layerViews.indices) {
            applyLayerMatrix(layerViews[index], layerAssetIds[index])
        }
    }

    /**
     * v2.6.3: 論理座標を、本体窓の実際の画面上位置と突き合わせて修復する。
     *
     * 【背景】論理座標（logicalX/logicalY）は本体位置の唯一の基準で、
     * ドラッグ・ピンチ・サイズ変更は全てこの値を経由するため通常時は実位置と
     * 一致する。しかし画面の回転や表示サイズ変更が起きると、WindowManager は
     * 取り付け済みの本体窓を新しい向きへ回転配置する一方、論理座標は旧座標
     * 空間のまま残り、再検証の経路が無かった。そのため次に吹き出しを出すと
     * 古い論理座標（例: 縦画面での右下定位置）を基準に計算してしまい、本体
     * から大きく離れた位置（画面下部など）に吹き出しが単独で出た
     * （2026-11-15 実機報告、仕様書 §28）。
     *
     * 【動作】本体窓（rootView）の実際の画面上座標を getLocationOnScreen で
     * 読み、現在の実画面サイズでクランプしたうえで、論理座標との差が許容差
     * （出現トランジションのスケール等による見かけのずれを無視するため 20dp）
     * を超えていれば論理座標へ取り込んで形状を再反映する。取り込んだ位置は
     * Prefs へ保存しない（回転は一時的な状態であり、保存は従来どおり
     * ドラッグ・ピンチ確定時だけが行う）。
     * ドラッグ中は論理座標こそが最新の基準であるため、本関数はドラッグ経路
     * からは呼ばない（呼び出しは吹き出し表示時と構成変更時のみ）。
     */

    /**
     * グロー余白（px）。通常窓にだけ持たせる、ぼかしハローの逃げ場。
     *
     * 【経緯】v3.9.48 まで通常窓は表示枠ちょうど（オフセット全て 0）で、
     * グローは MascotGlowLayout の RenderEffect（TileMode.DECAL）のため
     * 窓の外へ広がれず、半径（枠幅×12/180、標準 180dp で 12dp）が
     * artworkOffsetForCorner の端ガード（横 3.5%／縦 1.5%）を上回る
     * ポーズでは、ハローが窓端で直線的に切れていた。リリース拡大枠には
     * 20dp の余白（RELEASE_EXPAND_MARGIN_DP）があるのに通常窓には無い
     * 非対称を解消するため、通常窓にも半径ぶんの余白を持たせる。
     * 余白＝半径ちょうどとする根拠: DECAL のぼかしはシルエットから
     * 半径ぶん外側までで打ち切られるため、半径ぶんの逃げ場があれば
     * ハローは窓内で完結する。それ以上広げてもタッチ吸収範囲（窓は
     * 単一窓で、余白部も背面へ抜けない）が無駄に増えるだけになる。
     * 半径は枠幅比例（v3.9.48 のグロー案1）なので、余白も現在の
     * 表示枠幅から同じ式で求め、ピンチ拡縮にも追従させる。
     * リリース拡大中は、拡大枠側が既に 20dp の余白を持ち、拡大
     * ジオメトリ（releaseExpandedGeometry）が窓原点＝描画原点の前提で
     * 組まれているため、通常窓の余白は混ぜず 0 を返す。
     */
    private fun glowMarginPx(): Int =
        if (releaseExpandedActive) 0 else normalGlowMarginPx()

    private fun normalGlowMarginPx(): Int =
        kotlin.math.ceil(overlayWidthPx() * 12.0 / 180.0).toInt().coerceAtLeast(0)

    /**
     * 窓内でのマスコット表示枠の左オフセット。v2.6〜v2.6.1 では吹き出し用
     * リザーブが返ったが、v2.6.2 で本体窓＝表示枠のみとなり常に 0 に
     * なっていた。グロー余白の導入後は、通常時は glowMarginPx を返す。
     * 論理座標（logicalX/Y＝表示枠の画面上の左上）は不変で、窓原点だけが
     * 余白ぶん外へ出る（applyWindowGeometry が x = logicalX − extraLeft
     * で吸収する）ため、足元の画面位置・見かけの大きさは変わらない。
     * 判定ビューの配置・ピンチ焦点の換算・出現/消滅トランジションの基準点は
     * このオフセット経由で計算しているため、関数自体は残してある。
     */
    private fun extraLeftPx(): Int = glowMarginPx()

    /** 窓内でのマスコット表示枠の右オフセット（左と同じグロー余白）。 */
    private fun extraRightPx(): Int = glowMarginPx()

    /** 窓内でのマスコット表示枠の上オフセット（グロー余白）。 */
    private fun extraTopPx(): Int = glowMarginPx()

    /** 窓内でのマスコット表示枠の下オフセット（グロー余白）。 */
    private fun extraBottomPx(): Int = glowMarginPx()

    /**
     * 論理座標と表示枠寸法から、ウィンドウの実座標・実寸と窓内ビューの配置
     * （wrap のマージン、判定ビューの位置）を再計算して反映する。
     * 実寸は表示枠＋グロー余白（通常時。拡大中は拡大枠ちょうど）。
     * あわせて、表示中の吹き出し窓・
     * ブラウザ文小窓が本体の移動・サイズ変更に追随するよう
     * layoutAuxiliaryWindows を呼ぶ（小窓側のジオメトリ変更であり、
     * 本体窓には触らない）。
     * v3.6.6: 反映順序を変更（仕様書 §50）。先に本体窓を確定させてから
     * 判定ビュー・小窓を配置する（従来は小窓の再配置が本体窓の反映より
     * 前だったため、確定前の本体座標を前提に小窓位置が決まる余地が
     * あった）。本体窓の反映に失敗した場合は、小窓だけ先行して動かさ
     * ないよう、その時点で打ち切る。
     */
    private fun applyWindowGeometry(keepAuxFrameReady: Boolean = false) {
        val params = overlayParams ?: return
        val facingChanged = updateArtworkFacing()
        // subtask 1581 工程3修正1 (P1-1): 拡大モード中は、拡大枠の
        // 原点・寸法をその時点で最新の logicalX/Y から算出し直す。
        // ドラッグや四隅へのスライドは logicalX/Y を更新するが、保存済みの
        // 原点を更新する経路が無かったため、リリース再生中に掴み直すと
        // 窓が元の場所に残り、拡大解除時に移動先へ跳んでいた。
        // 原点はキャラの描画位置（足元）で合わせたもので、論理座標
        // （logicalX/Y）は通常枠の原点のまま書き換えない。
        if (releaseExpandedActive) {
            val geometry = releaseExpandedGeometry()
            val matrixChanged = geometry.canvasX != releaseCanvasOriginX ||
                geometry.canvasY != releaseCanvasOriginY ||
                geometry.width != releaseExpandedFrameW || geometry.height != releaseExpandedFrameH
            releaseExpandedFrameW = geometry.width
            releaseExpandedFrameH = geometry.height
            releaseExpandedOriginX = geometry.x
            releaseExpandedOriginY = geometry.y
            releaseCanvasOriginX = geometry.canvasX
            releaseCanvasOriginY = geometry.canvasY
            if (matrixChanged || facingChanged) refreshArtworkMatrices()
        } else if (facingChanged) {
            refreshArtworkMatrices()
        }
        // subtask 1581 工程3: 拡大モード中は拡大枠の寸法・原点を使う。
        val frameW = if (releaseExpandedActive) releaseExpandedFrameW else overlayWidthPx()
        val frameH = if (releaseExpandedActive) releaseExpandedFrameH else overlayHeightPx()
        val extraLeft = extraLeftPx()
        val extraTop = extraTopPx()
        // グロー余白: 通常時は左右対称に半径ぶん広げる（拡大中は
        // extra* が全て 0 のため、拡大枠の寸法は従来と一致する）。
        val windowW = frameW + extraLeft + extraRightPx()
        val windowH = frameH + extraTop + extraBottomPx()
        // v3.9.63 (sub 2206): 端に隠れている間だけ窓の画面外配置を許可する。
        val noLimits = WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        params.flags = if (isEdgePeeking) params.flags or noLimits else params.flags and noLimits.inv()
        val x = if (positionInitialized) {
            if (releaseExpandedActive) releaseExpandedOriginX - extraLeft else edgePeekBodyX() - extraLeft
        } else params.x
        val y = if (positionInitialized) {
            if (releaseExpandedActive) releaseExpandedOriginY - extraTop else edgePeekBodyY() - extraTop
        } else params.y
        if (!keepAuxFrameReady && (params.width != windowW || params.height != windowH ||
            params.x != x || params.y != y)
        ) {
            // 本体の移動・通常サイズの変更後は実測を待つ。リリースの
            // 進入・退出だけなら小窓の通常枠は同じなので、表示を保つ。
            bodyWindowBounds = null
        }
        // subtask 1771 (Codex完成品レビュー指摘1): 変化の有無は実測の
        // 位置・寸法で見る（反映前の値を控える）。
        val prevWinX = params.x
        val prevWinY = params.y
        val prevWinW = params.width
        val prevWinH = params.height
        params.width = windowW
        params.height = windowH
        params.x = x
        params.y = y
        if (!isEdgePeeking) animWrap?.clipBounds = null
        val peekLeft = cornerIsLeft(edgePeekCorner)
        glowView?.setPeekEdge(if (isEdgePeeking) {
            val visible = edgePeekGeometry(frameW, frameH, peekLeft).visibleWidth
            extraLeft + if (peekLeft) frameW - visible else visible
        } else null, peekLeft)
        // マスコット（wrap）を窓内の正しい位置へ置く（オフセット＝グロー余白）
        animWrap?.let { wrap ->
            val current = wrap.layoutParams as? FrameLayout.LayoutParams
            if (current == null || current.width != frameW || current.height != frameH ||
                current.leftMargin != extraLeft || current.topMargin != extraTop
            ) {
                val lp = current ?: FrameLayout.LayoutParams(frameW, frameH)
                lp.width = frameW
                lp.height = frameH
                lp.leftMargin = extraLeft
                lp.topMargin = extraTop
                wrap.layoutParams = lp
            }
        }
        // v3.6.6: 先に本体窓を確定させる（§50。順序の意図は冒頭の
        // コメント参照）。失敗したら小窓側は触らずに打ち切る
        val view = rootView ?: return
        val wm = windowManager ?: return
        try {
            wm.updateViewLayout(view, params)
        } catch (e: Exception) {
            // v3.5.5: 例外を握りつぶすと「動かない」不具合の切り分けができない
            // ため、少なくともログへ残す（サービス継続のため throw はしない）
            Log.w("MascotService", "updateViewLayout failed in applyWindowGeometry", e)
            return
        }
        if (isEdgePeeking) {
            appliedPeekWindow.set(params.x, params.y, params.x + params.width, params.y + params.height)
        } else {
            appliedPeekWindow.setEmpty()
        }
        layoutGestureView()
        // subtask 1458: 窓の移動・リサイズに除外範囲を追従させる。
        // subtask 1768（設計判断 (c)）: updateViewLayout 成功後かつ
        // layoutGestureView 反映後のこの位置で予約だけを入れ、実際の
        // 計算は最新の窓位置・寸法で一度だけ行う。
        requestGestureExclusionUpdate()
        // subtask 1771 (Codex完成品レビュー指摘1): API 29 では窓の
        // 移動だけではインセットが再配信されず、移動前の窓座標で計算
        // された古い帯を読んでしまう。実測の位置・寸法が変わった後に
        // 再配信を予約し、新しい配信を既存のリスナー経路へ渡す。
        // 動きが止まってから一度だけ呼ぶ（デバウンスは予約側で持つ）。
        if (params.x != prevWinX || params.y != prevWinY ||
            params.width != prevWinW || params.height != prevWinH
        ) {
            requestGestureInsetsRedispatchAfterMove()
        }
        layoutAuxiliaryWindows("geometry")
        // v3.6.1: 位置・サイズが変わったら半透明化の条件も変わる
        updateTopFade()
    }

    /**
     * subtask 1458: 本体窓にシステムジェスチャー除外を設定する。
     *
     * マスコットは本体用の安全領域（systemBars＋displayCutout のみ。
     * systemGestures を含まない）の隅に置かれるため、画面端のシステム
     * ジェスチャー領域と重なる。除外を設定しないと、画面端からマスコット
     * を掴むスワイプがシステムの「戻る」（下の隅ではホーム）として奪われ、
     * ドラッグが始まらない。
     *
     * 呼び出しは requestGestureExclusionUpdate の予約の消費
     * （gestureExclusionApplyRunnable）からの一か所だけに集約する
     * （subtask 1768、設計判断 (c)）。予約元は、帯の変化検知
     * （readPlacementInsets）、API 29 のインセット配信リスナー、
     * 窓の幾何変更（applyWindowGeometry）、当たり範囲の変更
     * （layoutGestureView）。内容が前回と同じなら setter を呼ばない。
     * 交差が無くなれば空リストを適用する。API 29 未満では API 自体が
     * 無いため何もしない。
     *
     * subtask 1740（Codex レビュー 1604 の指摘対応）:
     * - 指摘1: API 29 の systemGestureInsets は本体窓との重なりを反映した
     *   窓座標の値で届く。画面端からの幅として扱って窓位置を差し引くと
     *   二重に切り詰めてしまうため、届いた値をそのまま窓座標の帯として使う。
     * - 指摘2: API 29 には定期取得が無いため、showOverlay で本体窓へ
     *   OnApplyWindowInsetsListener を付け、インセットの配信時にも
     *   deliveredInsets として予約経由でここへ渡して再計算する。
     * - 指摘3: 除外は当たり判定（判定ビュー）の範囲とジェスチャー帯の
     *   交差だけに絞る。窓全体を対象にすると、掴めない透明余白でも
     *   「戻る」が抑止されてしまう。当たり範囲の変更（layoutGestureView）
     *   からも予約して追従させる。判定ビューが無い間は窓全体を対象にする。
     * - 指摘4: API 30+ のジェスチャー帯の取得は systemGestureBands の
     *   キャッシュ経由にし、ドラッグ中の毎フレームの同期 IPC を避ける。
     *
     * subtask 2035: 下隅のアシスタント起動ジェスチャーへの隅ガード。
     * 左右下隅からの斜めスワイプでデジタルアシスタントが起動する
     * 問題への対処として、本体窓が画面下端の下帯と重なり、かつ左右
     * どちらかの端に寄っている時、その隅の下帯まわりを除外へ追加
     * する。通常の帯は当たり範囲との交差で絞るが、隅ゾーンは絞ら
     * ない（斜めスワイプの始点は画面の極端な隅で、キャラの当たり
     * 範囲の外＝窓の透明余白に落ちることが多いため）。ゾーンの内側
     * への広さは横帯の幅＋下帯の高さ×2（隅から約45度で入るスワイプ
     * の始点領域の目安）までとし、全面一律ではなくマスコットが
     * いる隅だけに効かせる。
     * 限界: 公開 API の除外は「戻る」のオプトアウトが公式の契約で、
     * ホーム／アシスタント等の下部ジェスチャーには mandatory な
     * 領域があり、アプリ側から完全には上書きできない。除外は
     * システムへの要請であり、隅スワイプに効くかは端末の SystemUI
     * 実装依存（実機確認で判定する）。アプリにできる最大限として、
     * 既存の戻るガードと同じ機構・同じ追従経路（この関数の一元
     * 計算と requestGestureExclusionUpdate の予約）に乗せる。
     * ガード自体にオンオフ設定は無く（戻るガードと同じく常時有効）、
     * 隅ガードもそれに合わせる。
     */
    private fun updateSystemGestureExclusion(deliveredInsets: WindowInsets? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val view = rootView ?: return
        val params = overlayParams ?: return
        val winW = params.width
        val winH = params.height
        if (winW <= 0 || winH <= 0) return
        val screen = realScreenSize()
        if (screen.x <= 0 || screen.y <= 0) return
        val hit = touchHitRectInWindow(winW, winH)
        val rects = ArrayList<Rect>()
        // v3.9.63 (sub 2206): ひょっこり中は画面上に残る窓を戻るガードに使う。
        if (isEdgePeeking) {
            if (hit.intersect(-params.x, -params.y, screen.x - params.x, screen.y - params.y)) {
                rects.add(hit)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 画面座標のジェスチャー帯（measureSafeAreas と同じ取得元で
            // 窓位置に依存しない）を窓座標へ写してから当たり範囲と交差させる
            val bands = systemGestureBands(screen) ?: return
            val winLeft = params.x
            val winTop = params.y
            if (bands[0] > 0) {
                addExclusionBand(
                    rects,
                    Rect(0, 0, (bands[0] - winLeft).coerceIn(0, winW), winH),
                    hit
                )
            }
            if (bands[2] > 0) {
                addExclusionBand(
                    rects,
                    Rect((screen.x - bands[2] - winLeft).coerceIn(0, winW), 0, winW, winH),
                    hit
                )
            }
            if (bands[1] > 0) {
                addExclusionBand(
                    rects,
                    Rect(0, 0, winW, (bands[1] - winTop).coerceIn(0, winH)),
                    hit
                )
            }
            if (bands[3] > 0) {
                addExclusionBand(
                    rects,
                    Rect(0, (screen.y - bands[3] - winTop).coerceIn(0, winH), winW, winH),
                    hit
                )
                // subtask 2035: 隅ガード。下帯と重なり、窓の左右端が
                // 画面の端の帯の中にある（＝マスコットが下隅にいる）
                // 時だけ、その隅の下帯まわりを当たり範囲で絞らずに
                // 除外へ追加する。
                // The assistant zones are tied to the physical corners of the screen.
                val bandTop = (screen.y - bands[3] - winTop).coerceIn(0, winH)
                if (bandTop < winH) {
                    if (winLeft <= bands[0]) {
                        addAssistantCornerGuard(
                            rects,
                            Rect(
                                0, bandTop,
                                (bands[0] - winLeft + 2 * bands[3]).coerceIn(0, winW),
                                winH
                            )
                        )
                    }
                    if (winLeft + winW >= screen.x - bands[2]) {
                        addAssistantCornerGuard(
                            rects,
                            Rect(
                                (screen.x - bands[2] - 2 * bands[3] - winLeft)
                                    .coerceIn(0, winW),
                                bandTop, winW, winH
                            )
                        )
                    }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val gestureInsets =
                (deliveredInsets ?: view.rootWindowInsets)?.systemGestureInsets ?: return
            // 窓座標で届いた値をそのまま帯として使う（窓位置は差し引かない）
            if (gestureInsets.left > 0) {
                addExclusionBand(
                    rects,
                    Rect(0, 0, gestureInsets.left.coerceAtMost(winW), winH),
                    hit
                )
            }
            if (gestureInsets.right > 0) {
                addExclusionBand(
                    rects,
                    Rect((winW - gestureInsets.right).coerceAtLeast(0), 0, winW, winH),
                    hit
                )
            }
            if (gestureInsets.top > 0) {
                addExclusionBand(
                    rects,
                    Rect(0, 0, winW, gestureInsets.top.coerceAtMost(winH)),
                    hit
                )
            }
            if (gestureInsets.bottom > 0) {
                addExclusionBand(
                    rects,
                    Rect(0, (winH - gestureInsets.bottom).coerceAtLeast(0), winW, winH),
                    hit
                )
                // subtask 2035: 隅ガード（API 29）。インセットは窓との
                // 重なりを反映した窓座標で届くため、横帯が正であること
                // 自体が「窓がその端の隅に届いている」条件になる。
                val bandTop = (winH - gestureInsets.bottom).coerceAtLeast(0)
                if (gestureInsets.left > 0) {
                    addAssistantCornerGuard(
                        rects,
                        Rect(
                            0, bandTop,
                            (gestureInsets.left + 2 * gestureInsets.bottom)
                                .coerceAtMost(winW),
                            winH
                        )
                    )
                }
                if (gestureInsets.right > 0) {
                    addAssistantCornerGuard(
                        rects,
                        Rect(
                            (winW - gestureInsets.right - 2 * gestureInsets.bottom)
                                .coerceAtLeast(0),
                            bandTop, winW, winH
                        )
                    )
                }
            }
        }
        if (rects == lastGestureExclusionRects) return
        lastGestureExclusionRects = rects
        view.setSystemGestureExclusionRects(ArrayList(rects))
    }

    /** 判定ビュー（MascotTouchView）の当たり範囲（窓座標）。未生成なら窓全体。 */
    private fun touchHitRectInWindow(winW: Int, winH: Int): Rect {
        val lp = touchView?.layoutParams as? FrameLayout.LayoutParams
            ?: return Rect(0, 0, winW, winH)
        val left = lp.leftMargin.coerceIn(0, winW)
        val top = lp.topMargin.coerceIn(0, winH)
        val right = (lp.leftMargin + lp.width).coerceIn(left, winW)
        val bottom = (lp.topMargin + lp.height).coerceIn(top, winH)
        return Rect(left, top, right, bottom)
    }

    /** ジェスチャー帯（窓座標）と当たり範囲の交差を、空でなければ除外矩形へ追加する。 */
    private fun addExclusionBand(rects: ArrayList<Rect>, band: Rect, hit: Rect) {
        val left = band.left.coerceAtLeast(hit.left)
        val top = band.top.coerceAtLeast(hit.top)
        val right = band.right.coerceAtMost(hit.right)
        val bottom = band.bottom.coerceAtMost(hit.bottom)
        if (right > left && bottom > top) {
            rects.add(Rect(left, top, right, bottom))
        }
    }

    /**
     * subtask 2035: 隅ガードの矩形（窓座標）を、空でなければ除外矩形へ
     * 追加する。通常の帯（addExclusionBand）と違い、当たり範囲では
     * 絞らない。斜めスワイプの始点はキャラの当たり範囲の外（窓の
     * 透明余白）に落ちることが多く、絞ると隅そのものが抜けるため。
     * 呼び出し側で「下帯と重なり、その端の隅に窓が届いている」条件を
     * 満たした時だけ呼ぶこと（全面一律に広げない）。
     */
    private fun addAssistantCornerGuard(rects: ArrayList<Rect>, zone: Rect) {
        if (zone.right > zone.left && zone.bottom > zone.top) {
            rects.add(Rect(zone))
        }
    }

    /**
     * subtask 1740 (1604 指摘4): API 30+ のシステムジェスチャー帯
     * （画面座標の [left, top, right, bottom]）を返す。画面サイズが同じ間は
     * 前回の取得結果を再利用し、maximumWindowMetrics の取得（同期 IPC）は
     * 初回と画面サイズが変わった時だけにする。readPlacementInsets が
     * 取得済みのインセットから記録を更新した場合もそちらを使う。
     */
    private fun systemGestureBands(screen: Point): IntArray? {
        val cached = cachedGestureBands
        val cachedScreen = cachedGestureBandsScreen
        if (cached != null && cachedScreen != null &&
            cachedScreen.x == screen.x && cachedScreen.y == screen.y
        ) {
            return cached
        }
        val wm = windowManager ?: return null
        val fetched = try {
            wm.maximumWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemGestures())
        } catch (_: Exception) {
            return null
        }
        val bands = intArrayOf(fetched.left, fetched.top, fetched.right, fetched.bottom)
        cachedGestureBands = bands
        cachedGestureBandsScreen = Point(screen)
        return bands
    }

    // ---------- v3.5.7: 小窓レイアウトの一元化 ----------
    //
    // 実機報告2件（2026-11-16）: ①キャラを大きくするとブラウザ文の
    // 小窓がキャラから離れて出る、②吹き出し・小窓・本体が重なって本文が
    // 読めない。設計は Codex の読解相談（layout_consult_codex_20261116.md）
    // に従う。
    //
    //
    // - アンカーは「表示枠全体」ではなく、キャラの実描画矩形
    // （mascotVisualBoundsOnScreen: 素材ごとの全フレーム不透明外接矩形の
    // 和集合 × FIT_CENTER 変換。クロスフェード中は新旧素材の和集合）。
    // 旧実装は透明余白を含む表示枠を基準にしていたため、拡大時に余白の
    // 絶対量が増えて小窓が離れて見えた（問題①の原因）。
    // - 配置判断は layoutAuxiliaryWindows へ一元化した（旧
    // positionBubbleWindow / positionBrowserTextWindow は独立に上下を
    // 選んでいたため、下端では両方が「上」、上端では両方が「下」を選んで
    // 重なった。問題③の原因）。優先順位は、上下分離（吹き出し上・
    // ステータス下）→ 上下分離の反転 → 同側積層（キャラに近い順に
    // ステータス→吹き出し、間隔8dp）→ 左右配置 → 吹き出し保留。
    // 最終矩形は安全領域（システムバー・カットアウトを除いた領域
    // ＋8dp）への包含と、両小窓の非交差を検証してから反映する。
    // - 吹き出しは fit-aware 測定: 候補位置に収まる行数を BUBBLE_MAX_LINES
    // （3）→2→1 と減らして再測定し、高さで切って文字を欠けさせることは
    // しない（入りきらない分は省略記号で切り、全文はチャット側で読める）。
    // - 本体窓のジオメトリには一切触らない（v2.6.2 の到達点を維持）。
    // 3ウィンドウ構成と、ステータスの FLAG_NOT_TOUCHABLE も維持する。
    //
    // メモは「小窓のアンカーは描画矩形、
    // 衝突判定は本体窓の矩形と分け、両立できない場合は本体窓との非重複を
    // 優先」とする。本実装では、小窓は描画矩形の外側に置くためキャラの
    // 絵そのものとは決して重ならず、本体窓の「透明余白」の範囲とは重なり
    // 得る（それが拡大時に離れないための要である）。本体窓矩形との非重複
    // まで厳密に優先すると、小窓は表示枠の端まで押し戻されて問題①が
    // 再発するため、非重複の検証対象は「描画矩形」と「両小窓同士」とした
    // （仕様書 §41 にも明記）。
    //
    // v3.6.2: 天井滞在時にステータス小窓が本体へ被る実害（本人の訂正
    // 報告、仕様書 §46）を受け、描画矩形との非交差を「候補の作り方に
    // よる間接保証」から「明示検証＋救済配置」へ格上げした。全候補を
    // 外側へ丸めた描画矩形（visualRect）と照合し、交差する位置は採用
    // しない。通常候補が全滅した場合は statusRescueRect が横ずらし・
    // 反対側・画面端への退避・段階走査で非交差位置を必ず探し、最終
    // 検証でも本体へ被る小窓は保留にして非重複を保証する。
    //
    // v3.6.3: それでも実機で小窓の右端が本体へ約30〜40px 被る事象が
    // 再発した（仕様書 §47）。アンカー／排除矩形を「表示中の1素材」
    // から「現プール全素材＋表示中素材の和集合」
    // （auxVisualBoundsOnScreen）へ替え、プール内ローテーションで
    // 矩形が縮まないようにした。あわせて検証用矩形（visualRect）を
    // AUX_VISUAL_MARGIN_DP（4dp）だけ外側へ広げ、閾値未満の縁
    // ピクセルや丸め誤差を吸収する。候補の作り方・優先順位・救済
    // 配置・最終検証の構造は v3.6.2 のまま。
    //
    // v3.6.8: 本人が実機の挙動を見て原因の見立てと配置ルールの設計を
    // 提示した（仕様書 §52）。見立ては「本体だけ上限のしきい値が低く
    // （本体は画面の一番上まで行けない）、小窓だけが一番上まで行けて
    // しまう。その基準の不一致が重なりの元」。対策として、候補探索
    // （上下分離・反転・同側積層・左右配置・救済スキャン）を廃止し、
    // 本体の表示矩形の中心と安全領域の中心との比較だけで決まる
    // 半分基準ルールへ作り替えた。吹き出しは横（中心が左半分なら
    // 本体の右、右半分なら左。縦は中心合わせ＋安全領域クランプ）、
    // ステータスは縦（中心が上半分なら本体の下、下半分なら上。横は
    // 本体に揃えてクランプ）。配置は「表示矩形＋gap」で決め、最終
    // 検証（安全領域への包含・表示矩形との非交差・小窓同士の非交差）
    // は安全網として残す。ルールどおりの位置で収まらなければ、その
    // 小窓は従来どおり保留にし、無理な位置へは出さない。吹き出しと
    // ステータスが交差する場合は吹き出しを保留にする。本体の移動
    // 範囲（上限のしきい値等）自体は変更していない。
    // あわせて Codex先生の第6弾レビュー（codex_review_halfrule_
    // 20261117.md）の推奨を反映した。①反対側フォールバック: 半分
    // 基準は優先方向の決定に使い、優先側に置けない時は同じ軸の中で
    // だけ反対側を1回試し、それでも無理なら保留（旧探索・救済
    // スキャンは復活させない）。②ヒステリシス: 安全領域の中心±24dp
    // の不感帯＋現在の配置方向の保持（bubbleSideOnRight /
    // statusGoesAbove、状態は auxBubbleOnRight / auxStatusAbove）。
    // 初回表示時は実際の中心で初期方向を決める。③方向判定の基準は
    // 画面中心ではなく安全領域の中心。④移動中の軽量追随:
    // isAuxMoving()（ドラッグ中 or 隅スライド実行中）の間は軽量
    // 配置（方向保持・再測定省略。ただし非交差チェックは省略
    // しない）にし、スライド終了後の最終再配置（世代カウンタ付き）
    // は従来どおり残す。同時表示の衝突時の「吹き出し保留」は現行
    // どおり（先生の優先順位変更案は挙動変更のため今回は見送り）。

    /** 全素材の輪郭が窓に収まる範囲で、隅側の透明余白を詰める。 */
    private fun artworkEdgeOffset(
        start: Float, end: Float, frameSize: Int, towardStart: Boolean, guardPx: Float
    ): Float {
        // v3.9.106: 絵の輪郭が枠幅ほぼ全体に及ぶ素材（耳が内側へ張り出す）
        // では、隅へ詰める量が反対側（画面内側）の輪郭を枠外へ押し出して
        // 直線に切れていた。内側の輪郭が枠内に残る範囲へ詰め量を制限する。
        // 外側（画面端側）は見切れてよい。
        return if (towardStart) {
            val desired = -(start - guardPx).coerceAtLeast(0f)
            // 内側は end 側。end が枠内に収まるまで詰める
            minOf(desired, frameSize - end - 1f)
        } else {
            val desired = (frameSize - end - guardPx).coerceAtLeast(0f)
            // 内側は start 側。start が枠内に残る範囲に制限する
            maxOf(desired, -start + 1f)
        }
    }

    private fun isLeftHalf(frameX: Int): Boolean =
        frameX + overlayWidthPx() / 2f < screenWidthPx() / 2f

    private fun updateArtworkFacing(): Boolean {
        val destination = releaseFacingCorner
        val mirrored = when {
            isEdgePeeking -> cornerIsLeft(edgePeekCorner)
            destination != null -> isLeftHalf(cornerPoint(destination).first)
            dragPhase == DragPhase.DRAGGING -> artworkMirrored
            else -> isLeftHalf(logicalX)
        }
        if (mirrored == artworkMirrored) return false
        artworkMirrored = mirrored
        updateArtworkEnvelope()
        return true
    }

    private fun updateArtworkEnvelope() {
        artworkEnvelope.set(artworkBoundsInFrame(ARTWORK_MOTION_BOUNDS))
        artworkEnvelope.offset(artworkOffsetX, artworkOffsetY)
    }

    /** 正規化された輪郭を FIT_CENTER でオフセット適用前の窓内座標へ変換する。 */
    private fun artworkBoundsInFrame(bounds: FloatArray, mirrored: Boolean = artworkMirrored): RectF {
        val scale = fitCenterScale()
        val (offX, offY) = fitCenterOffsets()
        val drawnW = 780f * scale
        val drawnH = 779f * scale
        return RectF(
            offX + (if (mirrored) 1f - bounds[2] else bounds[0]) * drawnW,
            offY + bounds[1] * drawnH,
            offX + (if (mirrored) 1f - bounds[0] else bounds[2]) * drawnW,
            offY + bounds[3] * drawnH
        )
    }

    /**
     * subtask 1581 工程3: 拡大枠内での描画矩形。仮想キャンバス座標の
     * 矩形を、拡大枠内の座標へ写す（窓原点からのオフセットは呼び出し側
     * が mascotScreenX/Y で付ける）。
     * - リリース素材: RELEASE_UNIFORM_SCALE の変換後 union を使う。
     * - 非リリース素材: VISUAL_BOUNDS（780x779 正規化）をキャンバス
     *   座標へ戻してから写す。
     * 両者とも、通常枠での FIT_CENTER 描画と画面上の位置・大きさが
     * 一致する（足元 (400, 699) が同一位置へ来る設計）。
     */
    private fun artworkBoundsInExpandedFrame(resId: Int): RectF? {
        val s = fitCenterScale()
        val spec = RELEASE_UNIFORM_SCALE[resId]
        val (left, top, right, bottom) = if (spec != null) {
            floatArrayOf(spec.unionLeft, spec.unionTop, spec.unionRight, spec.unionBottom)
        } else {
            val b = VISUAL_BOUNDS[resId] ?: return null
            floatArrayOf(b[0] * 780f, b[1] * 779f, b[2] * 780f, b[3] * 779f)
        }
        return RectF(
            releaseCanvasOriginX + (if (artworkMirrored) reflectArtworkX(right) else left) * s,
            releaseCanvasOriginY + top * s,
            releaseCanvasOriginX + (if (artworkMirrored) reflectArtworkX(left) else right) * s,
            releaseCanvasOriginY + bottom * s
        )
    }

    /** 共通キャンバスの余白を、指定した隅に合わせて詰める量。 */
    private fun artworkOffsetForCorner(corner: Int): Pair<Float, Float> {
        val bounds = artworkBoundsInFrame(
            ARTWORK_MOTION_BOUNDS, mirrored = isLeftHalf(cornerPoint(corner).first)
        )
        val w = overlayWidthPx()
        val h = overlayHeightPx()
        val x = if (isEdgePeeking) {
            edgePeekGeometry(w, h, cornerIsLeft(corner)).artworkOffsetX
        } else {
            artworkEdgeOffset(bounds.left, bounds.right, w, cornerIsLeft(corner), 1f + w * 0.035f)
        }
        return x to artworkEdgeOffset(
            bounds.top, bounds.bottom, h, cornerIsTop(corner), 1f + h * 0.015f
        )
    }

    private fun applyArtworkOffset(x: Float, y: Float) {
        artworkEnvelope.offset(x - artworkOffsetX, y - artworkOffsetY)
        artworkOffsetX = x
        artworkOffsetY = y
        for (layer in layerViews) {
            layer ?: continue
            layer.translationX = x
            layer.translationY = y
        }
    }

    /** 現在描画している素材の矩形。クロスフェード中は新旧2素材の和集合。 */
    private fun mascotVisualBoundsOnScreen(): RectF {
        return visualBoundsOnScreen() ?: RectF(
            mascotScreenX().toFloat(), mascotScreenY().toFloat(),
            (mascotScreenX() + currentFrameWidthPx()).toFloat(),
            (mascotScreenY() + currentFrameHeightPx()).toFloat()
        )
    }

    /** 通常窓を置いた場合の表示枠。グロー余白込みで画面に収めてから余白を戻す。 */
    private fun auxLayoutFrameOnScreen(): Rect {
        if (isEdgePeeking) {
            val x = edgePeekBodyX()
            val y = edgePeekBodyY()
            return Rect(x, y, x + overlayWidthPx(), y + overlayHeightPx())
        }
        val margin = normalGlowMarginPx()
        val frame = Rect(
            logicalX - margin, logicalY - margin,
            logicalX + overlayWidthPx() + margin, logicalY + overlayHeightPx() + margin
        )
        Gravity.applyDisplay(Gravity.TOP or Gravity.LEFT, bodyWindowDisplayBounds(), frame)
        frame.inset(margin, margin)
        return frame
    }

    private fun bodyWindowDisplayBounds(): Rect {
        val screen = realScreenSize()
        val display = Rect(0, 0, screen.x, screen.y)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // 旧OSでは FLAG_LAYOUT_IN_SCREEN の窓もナビゲーションバーより内側に置かれる。
            val safe = safeAreas().body
            display.left = safe.left
            display.right = safe.right
            display.bottom = safe.bottom
        }
        return display
    }

    /**
     * 通常プールと、デコード待ちやフェード中に描画されている通常素材を含める。
     * リリース素材が通常枠から張り出す場合は小窓の定位置を優先する。
     */
    private inline fun forEachAuxVisualAsset(include: (Int) -> Unit) {
        val playable = playableMotions(auxAnimPool)
        for (resId in playable) include(resId)
        if (currentAssetRes != 0 && currentAssetRes !in DRAG_RELEASE_POOL &&
            currentAssetRes !in playable
        ) {
            include(currentAssetRes)
        }
        if (stateFadeInProgress && fadingOutAssetRes != 0 &&
            fadingOutAssetRes !in DRAG_RELEASE_POOL && fadingOutAssetRes !in playable
        ) {
            include(fadingOutAssetRes)
        }
    }

    /** v3.6.3（仕様書 §47）の素材和集合を通常枠に写す。 */
    private fun auxVisualBoundsOnScreen(frame: Rect = auxLayoutFrameOnScreen()): RectF {
        val bounds = RectF()
        forEachAuxVisualAsset { resId ->
            val visual = VISUAL_BOUNDS[resId] ?: return@forEachAuxVisualAsset
            bounds.union(artworkBoundsInFrame(visual))
        }
        if (bounds.isEmpty) bounds.set(artworkBoundsInFrame(CANVAS_FULL_BOUNDS))
        bounds.offset(frame.left + artworkOffsetX, frame.top + artworkOffsetY)
        if (isEdgePeeking) {
            // v3.9.90 (sub 3429): 帯の基準（peek、バーだけ回避）に
            // 合わせて見た目矩形もクランプする。body 基準のままだと
            // インカメラ側で逆転矩形になる（レビュー指摘）
            val safe = safeAreas().peek
            bounds.left = bounds.left.coerceIn(safe.left.toFloat(), safe.right.toFloat())
            bounds.right = bounds.right.coerceIn(safe.left.toFloat(), safe.right.toFloat())
        }
        return bounds
    }

    private fun visualBoundsOnScreen(): RectF? {
        var result: RectF? = null
        fun include(resId: Int) {
            // subtask 1581 工程3: 拡大モード中は、描画矩形を拡大枠内の
            // 座標で求める（VISUAL_BOUNDS は通常枠の正規化座標のため、
            // そのままでは拡大後の描画位置と合わない）。
            val r = if (releaseExpandedActive) {
                artworkBoundsInExpandedFrame(resId)
            } else {
                val bounds = VISUAL_BOUNDS[resId] ?: return
                artworkBoundsInFrame(bounds)
            } ?: return
            val cur = result
            if (cur == null) {
                result = r
            } else {
                cur.union(r)
            }
        }
        include(currentAssetRes)
        if (stateFadeInProgress) include(fadingOutAssetRes)
        return result?.apply { offset(mascotScreenX() + artworkOffsetX, mascotScreenY() + artworkOffsetY) }
    }

    /** 画面全体のインセットから得た本体用・補助窓用の領域。 */
    private fun safeAreas(): SafeAreas = lastInsetSafeAreas ?: measureSafeAreas()

    private fun measureSafeAreas(insets: WindowInsets? = null, bounds: Rect? = null): SafeAreas {
        val size = realScreenSize()
        fun area(left: Int, top: Int, right: Int, bottom: Int, margin: Int): Rect {
            val x = (left + margin).coerceIn(0, size.x)
            val y = (top + margin).coerceIn(0, size.y)
            return Rect(
                x, y,
                (size.x - right - margin).coerceIn(x, size.x),
                (size.y - bottom - margin).coerceIn(y, size.y)
            )
        }

        val auxMargin = dp(AUX_SAFE_MARGIN_DP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && insets != null) {
            // 動く本体窓の可視インセットを画面端の計算に使うと往復が発生する。
            val occupiedTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            val occupied = insets.getInsetsIgnoringVisibility(occupiedTypes)
            // v3.9.90 (sub 3429): 端隠れの帯はカットアウト領域にも
            // 描ける（LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS）ため、
            // カットアウトを除いた安全領域へ寄せると帯が黒帯の中に
            // 浮いて切れて見える。帯だけはシステムバーだけを避け、
            // 物理端に合わせる。通常配置と補助窓は従来どおり
            // カットアウトも避ける。
            val barsOnly = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            val auxiliary = insets.getInsetsIgnoringVisibility(
                occupiedTypes or WindowInsets.Type.systemGestures()
            )
            // v3.9.89 (sub 3425): bounds 原点（カットアウト側のずれ）を
            // 反映する。bounds が無い場合は物理画面全体を基準にする。
            val b = bounds ?: Rect(0, 0, size.x, size.y)
            lastBoundsDiagnostic = "bounds[${b.left},${b.top},${b.right},${b.bottom}] " +
                "inset[${occupied.left},${occupied.top},${occupied.right},${occupied.bottom}] " +
                "bars[${barsOnly.left},${barsOnly.top},${barsOnly.right},${barsOnly.bottom}]"
            fun edges(i: android.graphics.Insets, margin: Int): Rect {
                val e = safeAreaEdges(
                    size.x, size.y, b.left, b.top, b.right, b.bottom,
                    i.left, i.top, i.right, i.bottom, margin
                )
                return Rect(e.left, e.top, e.right, e.bottom)
            }
            return SafeAreas(
                body = edges(occupied, 0),
                auxiliary = edges(auxiliary, auxMargin),
                // システムバーが無い側は bounds 原点によらず物理端まで使う
                peek = edges(barsOnly, 0).apply {
                    if (barsOnly.left == 0) left = 0
                    if (barsOnly.top == 0) top = 0
                    if (barsOnly.right == 0) right = size.x
                    if (barsOnly.bottom == 0) bottom = size.y
                }
            )
        }

        // API 29 以下では全画面の安定インセットを使う。
        @Suppress("DEPRECATION")
        val legacy = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            rootView?.rootWindowInsets
        } else {
            null
        }
        @Suppress("DEPRECATION")
        val left = legacy?.stableInsetLeft ?: 0
        @Suppress("DEPRECATION")
        val right = legacy?.stableInsetRight ?: 0
        @Suppress("DEPRECATION")
        val bottom = legacy?.stableInsetBottom ?: 0
        @Suppress("DEPRECATION")
        val top = legacy?.stableInsetTop ?: run {
            val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) resources.getDimensionPixelSize(resId) else 0
        }
        return SafeAreas(
            body = area(left, top, right, bottom, 0),
            auxiliary = area(left, top, right, bottom, auxMargin)
        )
    }

    // ---------- v3.9.0: 四隅配置の幾何とキーボード（仕様書 §64） ----------
    //
    // Codex先生の設計回答（v390_codex_design_20261119.md）に基づく。
    // 保存する位置は隅のIDだけにし、座標は現在の画面・本体サイズ・
    // キーボード状態から計算する。「四隅」はシステムバー・カットアウト・
    // ジェスチャー余白を除いた安全領域（safeAreaRect）の四隅とする。

    /** 隅IDの分解: 左系の隅か。 */
    private fun cornerIsLeft(corner: Int): Boolean =
        corner == Prefs.CORNER_BOTTOM_LEFT || corner == Prefs.CORNER_TOP_LEFT

    /** 隅IDの分解: 上系の隅か。 */
    private fun cornerIsTop(corner: Int): Boolean =
        corner == Prefs.CORNER_TOP_RIGHT || corner == Prefs.CORNER_TOP_LEFT

    /** 左右・上下から隅IDを組み立てる。 */
    private fun cornerOf(left: Boolean, top: Boolean): Int = when {
        left && top -> Prefs.CORNER_TOP_LEFT
        !left && top -> Prefs.CORNER_TOP_RIGHT
        left && !top -> Prefs.CORNER_BOTTOM_LEFT
        else -> Prefs.CORNER_BOTTOM_RIGHT
    }

    /**
     * 現在の論理上の隅。未確定（cornerId < 0）の間は、論理座標の中心が
     * 安全領域のどちらの半分にあるかで決める（座標が未初期化なら
     * ホームコーナー）。
     */
    private fun currentCorner(): Int {
        if (cornerId in Prefs.CORNER_BOTTOM_RIGHT..Prefs.CORNER_TOP_LEFT) {
            return cornerId
        }
        if (!positionInitialized) return Prefs.homeCorner(this)
        return nearestCornerFor(logicalX, logicalY)
    }

    /** 指定した左上座標（本体窓の左上）に最も近い隅。中心と安全領域の中心で判定する。 */
    private fun nearestCornerFor(x: Int, y: Int): Int {
        val safe = safeAreas().body
        val centerX = x + overlayWidthPx() / 2f
        val centerY = y + overlayHeightPx() / 2f
        return cornerOf(
            centerX <= safe.exactCenterX(),
            centerY <= (safe.top + safe.bottom) / 2f
        )
    }

    /**
     * 隅IDから本体窓の左上座標を計算する。
     * v3.9.6: 旧来の「下の隅をキーボード上端から5行分浮かせる」処理は
     * subtask 621 の一時避難方式へ置き換えたため、ここでは浮かせない
     * （避難先の上の隅の座標もこの関数で計算する）。
     * v3.9.42 (subtask 1962): 一時避難はフェード方式へ置き換えた。
     * ここでは引き続き浮かせない。
     */
    private fun cornerPoint(corner: Int): Pair<Int, Int> {
        val safe = safeAreas().body
        val w = overlayWidthPx()
        val h = overlayHeightPx()
        val x = if (cornerIsLeft(corner)) {
            safe.left
        } else {
            (safe.right - w).coerceAtLeast(safe.left)
        }
        val y = if (cornerIsTop(corner)) {
            safe.top
        } else {
            (safe.bottom - h).coerceAtLeast(safe.top)
        }
        return x.coerceIn(0, (screenWidthPx() - w).coerceAtLeast(0)) to
            y.coerceIn(0, (screenHeightPx() - h).coerceAtLeast(0))
    }

    /** IMEで下辺が浮いていても、実際に移動できる辺の中点で判断する。 */
    private fun nearestTravelCorner(): Int {
        val a = cornerPoint(Prefs.CORNER_TOP_LEFT)
        val b = cornerPoint(Prefs.CORNER_BOTTOM_RIGHT)
        return cornerOf(
            logicalX <= a.first + (b.first - a.first) / 2,
            logicalY <= a.second + (b.second - a.second) / 2
        )
    }

    private fun startPlacementInsetsPolling() {
        if (!screenInteractive) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            handler.removeCallbacks(placementInsetsPoll)
            handler.postDelayed(placementInsetsPoll, IME_POLL_INTERVAL_MS)
        }
    }

    /** subtask 1743: API 29 専用のインセット再配信ポーリングを開始する。 */
    private fun startGestureInsetsRedispatchPolling() {
        if (!screenInteractive) return
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            handler.removeCallbacks(gestureInsetsRedispatchPoll)
            handler.postDelayed(
                gestureInsetsRedispatchPoll, GESTURE_INSETS_REDISPATCH_INTERVAL_MS
            )
        }
    }

    /**
     * 配置に使う安全領域と IME 上端を更新し、変化を再評価の保留に
     * まとめる。ジェスチャー帯の変化は、IME 上端が変わらない場合の
     * 早期 return より前に検知し、除外更新の予約へ回す（subtask 1768、
     * 設計判断 (c)。1458 の「IME 不変でも除外が追従する」要件）。
     */
    private fun readPlacementInsets() {
        var safeChanged = false
        var gestureBandsChanged = false
        var metricsImeTop: Int? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val metrics = windowManager?.maximumWindowMetrics
                if (metrics != null) {
                    val insets = metrics.windowInsets
                    val areas = measureSafeAreas(insets, metrics.bounds)
                    val bottomGestureInset = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.mandatorySystemGestures() or WindowInsets.Type.navigationBars()
                    ).bottom
                    safeChanged = lastInsetSafeAreas != areas ||
                        (isEdgePeeking && bottomGestureInsetPx != bottomGestureInset)
                    bottomGestureInsetPx = bottomGestureInset
                    lastInsetSafeAreas = areas
                    val imeType = WindowInsets.Type.ime()
                    val bottom = insets.getInsets(imeType).bottom
                    val bounds = metrics.bounds
                    // subtask 1768: 取得済みのインセットからジェスチャー
                    // 帯（四辺）と画面寸法を記録し、前回との差分を検知
                    // する。記録は updateSystemGestureExclusion 側の
                    // キャッシュ（subtask 1740 指摘4）を兼ね、読み直し
                    // （同期 IPC）を避ける。取得に失敗した場合は try の
                    // 外へ抜けて最後の正常値を維持する。
                    val gestureInsets = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemGestures()
                    )
                    val bands = intArrayOf(
                        gestureInsets.left, gestureInsets.top,
                        gestureInsets.right, gestureInsets.bottom
                    )
                    val prevBands = cachedGestureBands
                    val prevScreen = cachedGestureBandsScreen
                    // subtask 1771 (Codex完成品レビュー指摘2): キャッシュ
                    // 未取得→取得済みの遷移も変化として扱う。従来は
                    // prevBands/prevScreen が null だと変化なしになり、
                    // 初回の帯取得に失敗して予約を消費した後、後の
                    // ポーリングで取得に成功しても値をキャッシュする
                    // だけで除外更新が予約されなかった。窓が既に正しい
                    // 隅にあり IME 上端も変わらなければ、次に窓や判定枠
                    // が変わるまで除外が未設定のまま残る。
                    gestureBandsChanged = prevBands == null || prevScreen == null ||
                        (!prevBands.contentEquals(bands) ||
                            prevScreen.x != bounds.width() ||
                            prevScreen.y != bounds.height())
                    cachedGestureBands = bands
                    cachedGestureBandsScreen = Point(bounds.width(), bounds.height())
                    if (insets.isVisible(imeType) && bottom in 1..bounds.height()) {
                        metricsImeTop = bounds.bottom - bottom
                    }
                }
            } catch (_: WindowManager.InvalidDisplayException) {
                // 画面の切替途中。最後に確定した配置のまま次の取得を待つ。
                return
            }
        }

        val a11yImeTop = if (metricsImeTop == null && ScreenObstacleRepository.serviceConnected) {
            ImeWindowRepository.snapshot()?.top?.takeIf { it in 0 until screenHeightPx() }
        } else {
            null
        }
        val top = metricsImeTop ?: a11yImeTop
        // subtask 1768（設計判断 (c)）: 帯だけの変化（ジェスチャー操作の
        // 切替等）でも除外を追従させる。窓が動かない場合は
        // applyWindowGeometry が走らないため、早期 return より前に
        // ここで予約する。配置再評価の保留とは独立に扱う。
        if (gestureBandsChanged) requestGestureExclusionUpdate()
        if (safeChanged || imeTopPx != top) imeReevalPending = true
        if (imeTopPx == top) return
        imeTopPx = top
        val source = when {
            metricsImeTop != null -> "display-metrics"
            a11yImeTop != null -> "a11y"
            else -> "none"
        }
        Log.d("ImeLayout", "source=$source topPx=$top")
        // IME 上端が変われば窓の再配置（refreshImeDrivenLayout →
        // applyWindowGeometry）が走り、そちらの予約で除外も追従する。
        // ここでは直接予約しない。
    }

    /** 呼び出し元のスライド開始・退避が済んだ時点で、同じ窓の再評価を試す。 */
    private fun postImeLayoutReevaluation(reason: String) {
        if (!imeReevalPending) return
        val view = rootView ?: return
        val gen = slideGeneration
        handler.post {
            if (rootView === view && slideGeneration == gen) refreshImeDrivenLayout(reason)
        }
    }

    /**
     * IMEの開閉に追随して表示を切り替える。
     * v3.9.42 (subtask 1962): キーボード表示中は本体＋小窓をフェードで
     * 消し、閉じたらフェードで戻す（updateImeFade）。従来の「下の隅から
     * 同じ側の上の隅へスライドで一時避難し、閉じたら戻る」処理は廃止した
     * （subtask 621 由来、subtask 1919 の調査）。座標・隅ID・保存値は
     * フェードでは変わらないため、ここでの再配置は従来どおり現在の隅へ
     * 戻すだけ（安全領域の変化などで目標がずれた場合の追随）。
     */
    private fun refreshImeDrivenLayout(reason: String, force: Boolean = false) {
        if (rootView == null) return
        // 復帰・サイズ変更ではインセットに差がなくても配置を計算し直す。
        if (force) imeReevalPending = true
        if (!imeReevalPending || !isOverlayShown || !positionInitialized ||
            pinchOrResizeActive || isAuxMoving()
        ) return
        imeReevalPending = false
        // v3.9.42: IME表示中はフェードで消す。避難スライドは廃止したため、
        // ここでは移動を起こさず、表示（alpha）だけを切り替える。
        updateImeFade()
        if (isEdgePeeking) {
            // v3.9.105 (sub 3487): 上下移動した高さを隅へ戻さない
            logicalY = edgePeekBodyY()
            applyWindowGeometry()
            return
        }
        val corner = currentCorner()
        val cp = cornerPoint(corner)
        if (cp.first != logicalX || cp.second != logicalY) {
            // subtask 1622: 表示中の窓の元の隅への戻りも、スワイプ時と
            // 同じスライド経路で滑らかに戻す。従来は上の隅・X方向のずれで
            // moveOverlayTo（瞬間移動）になっており、下の隅のY方向のずれ
            // だけがスライドだった。時間は v3.9.6 の体感（180〜340ms）。
            slideToCorner(corner, horizontalFirst = false)
            return
        }
        if (isEdgePeeking) applyWindowGeometry()
        else layoutAuxiliaryWindows("ime-$reason")
    }

    /**
     * v3.6.8: 本体が移動中か（ドラッグ中、または隅スライドの
     * アニメーション実行中）。移動中は layoutAuxiliaryWindows を
     * 軽量経路にし、配置方向も保持する（Codex先生の第6弾レビュー、
     * 仕様書 §52）。スライド終了後の最終再配置（世代カウンタ付き、
     * scheduleCornerAuxRelayout）は従来どおり。
     */
    private fun isAuxMoving(): Boolean =
        dragPhase == DragPhase.DRAGGING || cornerSlideAnimator != null

    private fun statusInnerEdge(
        cornerLeft: Boolean, body: Rect, visual: Rect, safe: Rect, gap: Int
    ): Int = if (cornerLeft) {
        maxOf(body.right + gap, visual.right, safe.left)
    } else {
        minOf(body.left - gap, visual.left, safe.right)
    }

    /** 四隅の規則から小窓を配置する。移動中は小窓と計時を一時保留する。 */
    private fun layoutAuxiliaryWindows(reason: String = "unspecified") {
        if (rootView == null) return
        // v3.8: 配置ID（仕様書 §57）。この回の計算ログと、反映後の実座標
        // ログに同じIDを付け、計算と実表示の対応を追えるようにする。
        val layoutId = ++auxLayoutSeq
        val wantBubble = bubbleView != null && bubbleText?.text?.isNotBlank() == true
        val wantStatus = browserTextView != null &&
        browserTextView?.text?.isNotBlank() == true
        if (!wantBubble && !wantStatus) return
        // Release can expand the body before the corner animator is installed.
        val moving = isAuxMoving() || pinchOrResizeActive ||
            releaseFacingCorner?.let { it != currentCorner() } == true
        val referenceFrame = auxLayoutFrameOnScreen()
        val bodyBounds = referenceFrame.takeIf { bodyWindowBounds != null }
        val full = !moving && bodyBounds != null
        val gap = dp(BUBBLE_GAP_DP)
        // v3.9.20: 吹き出しの縦間隔は専用の bubbleGap（subtask 954）。
        // gap はステータス小窓の横間隔（statusInnerEdge）用に残す。
        // subtask 1909（尾レビュー指摘3）: bubbleGap は候補生成の
        // 中で場面ごとに決める（通常は BUBBLE_VERTICAL_GAP_DP、
        // 縦の空きが小さい場面では段階的に詰める）ため、ここでは
        // 固定しない
        val safe = safeAreas().auxiliary
        val visual = auxVisualBoundsOnScreen(referenceFrame)
        // v3.6.2: 通常プールの描画矩形を外側へ丸めた整数矩形。
        // 小窓候補の通常描画との非交差は、この矩形に対して検証する。従来は
        // 候補の作り方（上下・左右に gap を空けて置く）から間接的に
        // 保証していたが、天井滞在時にステータス小窓が本体へ被る実害が
        // 報告されたため、明示的な検証＋救済配置へ格上げした（§46）。
        // v3.6.3: 検証用矩形は四辺を AUX_VISUAL_MARGIN_DP だけ外側へ
        // 広げる（alpha 閾値未満の縁ピクセルや丸め誤差の吸収。候補の
        // 生成側は従来どおり visual ＋ gap（6dp）で置くため、margin
        // （4dp）より gap が大きい限り第一候補の配置は変わらない）。
        val visualMargin = dp(AUX_VISUAL_MARGIN_DP)
        val visualRect = Rect(
            Math.floor(visual.left.toDouble()).toInt() - visualMargin,
            Math.floor(visual.top.toDouble()).toInt() - visualMargin,
            Math.ceil(visual.right.toDouble()).toInt() + visualMargin,
            Math.ceil(visual.bottom.toDouble()).toInt() + visualMargin
        )
        // v3.6.7: 診断（§51）。検証用矩形を実座標ログ用に保持し、
        // VISUAL_BOUNDS が無く include() で黙って無視される素材を洗い出す
        // （v3.6.8: 可視化は撤去し、ログのみ残置。§52）
        lastVisualRect = Rect(visualRect)
        // v3.7.0: 画面コンテンツ自動回避の障害物（仕様書 §53、
        // Codex先生の第7弾レビューの処方）。ScreenAvoidanceService が
        // 抽出した他アプリの操作要素（ボタン・入力欄）の矩形を、
        // 本体の表示矩形と同じ「排除矩形」として配置計算へ加える。
        // 設定 ON かつユーザー補助サービス接続中のときだけ有効で、
        // それ以外は空リストになり、配置計算は v3.6.8 と完全に同じ
        // になる（既存挙動の維持）。本体は v3.7.0 では動かさず、
        // 逃がすのは吹き出しとステータス小窓だけ。
        val obstacles: List<Rect> =
            if (Prefs.isScreenAvoidanceEnabled(this) &&
                ScreenObstacleRepository.isActive()
            ) {
                ScreenObstacleRepository.snapshot().map { it.rect }
            } else {
                emptyList()
            }
        val missingVisualBounds = ArrayList<Int>()
        fun noteMissingVisualBounds(resId: Int) {
            if (resId != 0 && !VISUAL_BOUNDS.containsKey(resId) &&
                !missingVisualBounds.contains(resId)
            ) {
                missingVisualBounds.add(resId)
            }
        }
        forEachAuxVisualAsset { resId -> noteMissingVisualBounds(resId) }

        // 最終検証で使う述語（v3.6.2〜v3.7.0 の定義を v3.9.0 でも維持）
        fun Rect.withinSafe(): Boolean =
        left >= safe.left && top >= safe.top &&
        right <= safe.right && bottom <= safe.bottom

        // v3.9.9: 吹き出しの端寄せ（subtask 773追加指示）。横幅の上限
        // は従来どおりとし、水平位置だけを本体のいる側の画面端へ
        // 寄せる。安全領域の余分マージン（AUX_SAFE_MARGIN_DP）を
        // 左右とも BUBBLE_EDGE_MARGIN_DP まで詰めた範囲を吹き出しの
        // 左右限界とする（システムバー・カットアウト等のインセット
        // 自体は越えない）。上下は安全領域のまま。
        val bubbleEdgeRelaxPx = dp(AUX_SAFE_MARGIN_DP) - dp(BUBBLE_EDGE_MARGIN_DP)
        val bubbleLeftLimit = safe.left - bubbleEdgeRelaxPx
        val bubbleRightLimit = safe.right + bubbleEdgeRelaxPx

        /** v3.9.9: 吹き出し専用の包含判定（左右は端寄せ分を許す）。 */
        fun Rect.withinBubbleBounds(): Boolean =
        left >= bubbleLeftLimit && top >= safe.top &&
        right <= bubbleRightLimit && bottom <= safe.bottom

        /** v3.6.2: 通常プールの描画矩形（visualRect）と交差しないこと。 */
        fun Rect.avoidsVisual(): Boolean = !Rect.intersects(this, visualRect)

        /** v3.7.0: 他アプリの操作要素（障害物）と交差しないこと（§53）。 */
        fun Rect.avoidsObstacles(): Boolean =
            obstacles.none { Rect.intersects(this, it) }

        // --- v3.9.0: 四隅配置ルール（仕様書 §64、Codex先生の設計回答） ---
        // 静止位置が四隅に限定されるため、小窓の位置も隅の状態から
        // 決定的に決まる:
        // - ステータス小窓: 本体と同じ段で、画面内側の隣に置く
        // - 吹き出し: 上の隅なら段の下へ、下の隅なら段の上へ出す。
        //   横は本体のいる側の端へ揃え、幅は本文に合わせ、最長で安全
        //   領域の左右いっぱいまで（窓自体も測定幅に合わせる）
        //   v3.9.9: 横の揃え先は安全領域の端から端寄せ限界
        //   （withinBubbleBounds の左右限界）へ変更（subtask 773
        //   追加指示。幅の上限は不変）
        // 収まらない小窓は従来どおり保留にする（左右反転・上下退避の
        // ような代替配置はしない。狭い画面では、まず吹き出しの行数を
        // 減らし、それでも読める寸法を確保できない窓は保留にする）。
        // 辺スライド中は補助窓を隠し、吹き出しの計時は止める（残り
        // 時間は減らない。到着した隅で再配置される）。
        val cornerForLayout = currentCorner()
        val cornerLeft = cornerIsLeft(cornerForLayout)
        // v3.9.105 (sub 3487): 端隠れで上下移動した後は実Yで吹き出しの
        // 上下を決める（アンカー隅基準だと移動先と逆側で被る）
        val cornerTop = if (isEdgePeeking) {
            edgePeekBodyY() + overlayHeightPx() / 2 <= screenHeightPx() / 2
        } else cornerIsTop(cornerForLayout)
        // v3.9.19: 尾の狙い先の基準（subtask 928）。
        // プール和集合（visual）は素材ごとの張り出し（しっぽ・耳・
        // 前足）に引っ張られ、その中心はマスコットの見た目の中心
        // から最大で約9dpずれる（実測：承認プール−9.1dp／待機
        // プール+4.7dp／ブラウザプール+3.6dp。qc_bubble_tail2.md）。
        // 配置の非交差判定には従来どおり和集合（visualRect）を使う。
        // canvasRect はキャンバス全体の画面上の矩形で、その中心が
        // 基準ポーズのアルファ重心（実測でキャンバス中心と一致。
        // 基準ポーズの不透明外接矩形は左 0.2359／右 0.7897）と
        // 重なるため、尾の狙い先は canvasRect の中心とする。
        // v3.9.20: 吹き出しの横位置は、v3.9.19 の端揃え（基準ポーズ
        // の見た目の端へ揃える方式、subtask 928 の本人案）を廃止し、
        // 尾がこの中心の真上／真下に来るよう、吹き出し自体を中心へ
        // 合わせる方式へ変更した（subtask 954、本人のやり直し指示。
        // 候補生成側のコメントと qc_bubble_reposition_954.md）。
        val canvasRect = artworkBoundsInFrame(CANVAS_FULL_BOUNDS)
        canvasRect.offset(
            referenceFrame.left + artworkOffsetX,
            referenceFrame.top + artworkOffsetY
        )
        // The face anchor is centered in the artwork, so reflection leaves its local X invariant.
        val tailAnchorCenterX = canvasRect.centerX()
        // ログ・出現アニメーション互換: 吹き出しが右寄せか
        val bubbleOnRight = !cornerLeft
        bubbleHAlign = if (cornerLeft) BubbleHAlign.LEFT else BubbleHAlign.RIGHT

        val statusInnerEdge = bodyBounds?.let {
            statusInnerEdge(cornerLeft, it, visualRect, safe, gap)
        }
        val statusWidthLimit = if (statusInnerEdge == null) 0 else minOf(
            dp(BROWSER_TEXT_MAX_WIDTH_DP),
            if (cornerLeft) safe.right - statusInnerEdge else statusInnerEdge - safe.left
        )
        val statusView = browserTextView
        val statusReady = wantStatus && !bubbleExpanded && full && statusView != null &&
            statusWidthLimit >= statusView.paddingLeft + statusView.paddingRight + dp(24)
        if (statusReady) measureBrowserText(statusWidthLimit)
        val statusW = browserTextWidthPx
        val statusH = browserTextHeightPx

        val minBubbleW = dp(BUBBLE_MIN_READABLE_WIDTH_DP)
        // v3.9.42 (subtask 1962): 吹き出しが使える下限は安全領域の下端。
        // 従来は上の隅でキーボードの占有領域を避けるため IME 上端で
        // 切っていたが、IME表示中は本体＋小窓のすべてをフェードで消す
        // ため不要になった。
        val bubbleBottomLimit = safe.bottom

        // subtask 1909（Codex先生の尾レビュー指摘1）: 尾の長さと
        // 表示可否は、確定したカード辺とキャラの不透明外接矩形との
        // 実際の隙間から決める。従来は縦間隔20dp＋余白4dp の固定
        // 見積もりだったが、段の外側の境界（rowOuterEdge）は本体窓
        // やステータス小窓の端も使うため、実際の隙間は場面で変わる
        // （段の端が8dp張り出せば実際の隙間は32dpになり、固定長
        // 16dpの尾では先端と輪郭の間隔が約16dpへ広がってしまう）。
        /** カード辺から不透明外接矩形までの実際の隙間px。 */
        fun actualBubbleGapPx(r: Rect): Int = if (cornerTop) {
            r.top - (visualRect.bottom - visualMargin)
        } else {
            (visualRect.top + visualMargin) - r.bottom
        }

        /** 実際の隙間から尾の長さを決める（0＝尾なし）。
         *  先端と輪郭の間隔は隙間の35%を 6〜9dp に収めたものとし、
         *  長さは残り（6〜28dp に収める）。隙間が 12dp 未満では
         *  尾を出さない。 */
        fun tailLengthForGapPx(gapPx: Int): Int {
            if (gapPx < dp(BUBBLE_TAIL_MIN_ACTUAL_GAP_DP)) return 0
            val clearance = (gapPx * BUBBLE_TAIL_TIP_CLEARANCE_FRACTION)
                .roundToInt()
                .coerceIn(
                    dp(BUBBLE_TAIL_TIP_CLEARANCE_MIN_DP),
                    dp(BUBBLE_TAIL_TIP_CLEARANCE_MAX_DP)
                )
            return (gapPx - clearance).coerceIn(
                dp(BUBBLE_TAIL_LENGTH_MIN_DP),
                dp(BUBBLE_TAIL_LENGTH_MAX_DP)
            )
        }

        /** 尾の帯を含む実窓（カード＋尾側への帯）が障害物・
         *  ステータス小窓と交差しないこと。候補を採用する時点で
         *  判定し、通らなければ尾の短縮→非表示を試してから
         *  次の候補へ進む（指摘1。従来の反映直前の最終確認は
         *  この判定へ一本化し、重複させない）。 */
        fun tailBandAdoptable(r: Rect, tailLenPx: Int, status: Rect?): Boolean {
            if (tailLenPx <= 0) return true
            val ext = Rect(r)
            if (cornerTop) ext.top -= tailLenPx else ext.bottom += tailLenPx
            return ext.avoidsObstacles() &&
                (status == null || !Rect.intersects(ext, status))
        }

        /** 候補のカード矩形に対して、尾の長さ（短縮・非表示の
         *  フォールバック込み）を決める。 */
        fun adoptTailLengthPx(r: Rect, status: Rect?): Int {
            val fullLen = tailLengthForGapPx(actualBubbleGapPx(r))
            if (fullLen <= 0) return 0
            if (tailBandAdoptable(r, fullLen, status)) return fullLen
            val shortLen = fullLen / 2
            return if (shortLen >= dp(BUBBLE_TAIL_LENGTH_MIN_DP) &&
                tailBandAdoptable(r, shortLen, status)
            ) {
                shortLen
            } else {
                0
            }
        }

        var chosenBubble: Rect? = null
        var chosenBubbleLines = 0
        var chosenBubbleCapW = 0
        // subtask 1909: 採用した候補の尾の長さと実際の隙間
        var chosenBubbleTailLenPx = 0
        var chosenBubbleGapPx = 0
        var chosenStatus: Rect? = null
        var statusDiag = ""
        var bubbleDiag = ""
        var expandedDiag = ""

        if (!moving && bodyBounds != null) {
            val frameRect = bodyBounds
            // --- ステータス: 本体と同じ段で画面内側の隣 ---
            if (statusReady && statusInnerEdge != null) {
                val sx = if (cornerLeft) statusInnerEdge else statusInnerEdge - statusW
                val rowY = if (cornerTop) frameRect.top else frameRect.bottom - statusH
                // 本体より内側の余白を持つ補助窓は、同じ段の範囲で内側へ寄せる。
                val sy = rowY.coerceIn(safe.top, (safe.bottom - statusH).coerceAtLeast(safe.top))
                val r = Rect(sx, sy, sx + statusW, sy + statusH)
                // v3.9.42 (subtask 1962): 従来はここで小窓の下端が IME
                // 上端を越えない条件も見ていたが、IME表示中は本体＋小窓
                // のすべてをフェードで消すため不要になった。
                val ok = r.withinSafe() && !Rect.intersects(r, frameRect) &&
                    r.avoidsVisual() && r.avoidsObstacles()
                statusDiag = " statusCorner(corner=$cornerForLayout,anchor=$statusInnerEdge,rect=$r,ok=$ok)"
                if (ok) chosenStatus = r
            }
            // --- 吹き出し: 段の外側へ ---
            if (wantBubble) {
                // 段の外側の境界（本体と小窓のうち、外側に近い方の端）
                val rowOuterEdge = if (cornerTop) {
                    maxOf(frameRect.bottom, visualRect.bottom, chosenStatus?.bottom ?: frameRect.bottom)
                } else {
                    minOf(frameRect.top, visualRect.top, chosenStatus?.top ?: frameRect.top)
                }
                // subtask 1909（尾レビュー指摘3）: 縦間隔は一律20dpに
                // せず、通常の20dpで収まらない狭い場面では段階的に
                // 詰めて試す（20→14→8dp）。間隔を詰めた分だけ
                // 実際の隙間が小さくなり、尾はその隙間から長さが
                // 決まる（短縮・非表示は adoptTailLengthPx 側）。
                val gapOptionsPx = intArrayOf(
                    dp(BUBBLE_VERTICAL_GAP_DP),
                    dp(BUBBLE_VERTICAL_GAP_NARROW_DP),
                    dp(BUBBLE_VERTICAL_GAP_MIN_DP)
                )
                for (bubbleGap in gapOptionsPx) {
                val availH = if (cornerTop) {
                    bubbleBottomLimit - (rowOuterEdge + bubbleGap)
                } else {
                    (rowOuterEdge - bubbleGap) - safe.top
                }
                // v3.9.6: 横幅の上限は読みやすい幅（画面幅の78%と320dpの
                // 小さい方。subtask 698）。短文は自然幅のまま測る
                val capW = maxOf(
                    minOf(
                        (safe.width() * BUBBLE_MAX_WIDTH_FRACTION).toInt(),
                        dp(BUBBLE_MAX_WIDTH_DP)
                    ),
                    minOf(minBubbleW, safe.width())
                )
                if (capW >= minBubbleW && availH > 0) {
                    if (bubbleExpanded) {
                        // 非表示のステータス小窓の高さは展開に使える。
                        val fullSize = measureBubbleWithLines(capW, Int.MAX_VALUE)
                        val w = fullSize.first
                        val h = minOf(fullSize.second, availH)
                        if (w > 0 && h >= measureBubbleWithLines(capW, 1).second) {
                            // v3.9.20: 横は、尾がキャンバス中心
                            // （tailAnchorCenterX）の真上／真下に来る
                            // よう、吹き出しの中心をアンカーへ合わせる
                            // （subtask 954、本人のやり直し指示。
                            // v3.9.19 の端揃えは廃止）。画面の左右限界
                            // へはみ出す場合だけ吹き出し自体をクランプ
                            // する。その場合も尾の窓内位置はアンカーへ
                            // 追随する（positionBubbleTail）ため、尾が
                            // 中心からずれることはない
                            val centeredX = Math.round(tailAnchorCenterX) - w / 2
                            val x = centeredX.coerceIn(
                                bubbleLeftLimit,
                                (bubbleRightLimit - w).coerceAtLeast(bubbleLeftLimit)
                            )
                            val y = if (cornerTop) {
                                rowOuterEdge + bubbleGap
                            } else {
                                rowOuterEdge - bubbleGap - h
                            }
                            val r = Rect(x, y, x + w, y + h)
                            if (r.withinBubbleBounds() && r.avoidsVisual() && r.avoidsObstacles()) {
                                chosenBubble = r
                                chosenBubbleLines = Int.MAX_VALUE
                                chosenBubbleCapW = capW
                                // subtask 1909: 尾は実際の隙間から
                                // 決め、帯の交差も採用時点で判定する
                                chosenBubbleGapPx = actualBubbleGapPx(r)
                                chosenBubbleTailLenPx = adoptTailLengthPx(r, chosenStatus)
                            }
                            expandedDiag = " expandedCorner(full=" +
                                "${fullSize.first}x${fullSize.second}," +
                                "availH=$availH,rect=$r)"
                        }
                    } else {
                        // 行数を大きい順に試し、段の外側の空き高さに
                        // 収まる最大の行数を選ぶ（最大3行の範囲で縮める）
                        for (lines in BUBBLE_MAX_LINES downTo 1) {
                            val (w, h) = measureBubbleWithLines(capW, lines)
                            if (w <= 0 || h <= 0 || h > availH) continue
                            // v3.9.20: 横は尾がキャンバス中心の
                            // 真上／真下に来るよう、吹き出しの中心を
                            // アンカーへ合わせる（subtask 954。
                            // 展開時と同じ規則。経緯は展開側のコメント）
                            val centeredX = Math.round(tailAnchorCenterX) - w / 2
                            val x = centeredX.coerceIn(
                                bubbleLeftLimit,
                                (bubbleRightLimit - w).coerceAtLeast(bubbleLeftLimit)
                            )
                            val y = if (cornerTop) {
                                rowOuterEdge + bubbleGap
                            } else {
                                rowOuterEdge - bubbleGap - h
                            }
                            val r = Rect(x, y, x + w, y + h)
                            if (r.withinBubbleBounds() && r.avoidsVisual() &&
                                r.avoidsObstacles() &&
                                (chosenStatus == null ||
                                    !Rect.intersects(r, chosenStatus))
                            ) {
                                chosenBubble = r
                                chosenBubbleLines = lines
                                chosenBubbleCapW = capW
                                // subtask 1909: 尾は実際の隙間から
                                // 決め、帯の交差も採用時点で判定する
                                chosenBubbleGapPx = actualBubbleGapPx(r)
                                chosenBubbleTailLenPx = adoptTailLengthPx(r, chosenStatus)
                                break
                            }
                        }
                        bubbleDiag = "bubbleCorner corner=$cornerForLayout" +
                            " availH=$availH capW=$capW chosen=$chosenBubble"
                    }
                } else {
                    bubbleDiag = "bubbleCorner corner=$cornerForLayout" +
                        " availH=$availH capW=$capW noSpace"
                }
                // subtask 1909: 候補が採用できたら、より詰めた間隔は
                // 試さない（通常の20dpを優先する）
                if (chosenBubble != null) break
                }
            }
        } else {
            // 辺スライド中は補助窓を隠す（保留に倒し、計時も止める）
            val hold = if (moving) "moving" else "awaiting-body-frame"
            statusDiag = " statusHold=$hold"
            bubbleDiag = "bubbleHold=$hold"
        }

        if (wantStatus && bubbleExpanded) statusDiag += " statusSuppressedByExpand=1"
        // 吹き出しとステータスが互いに交差する場合は、従来どおり
        // 吹き出しを保留にして非交差を保証する
        val decidedBubble = chosenBubble
        val decidedStatus = chosenStatus
        if (decidedBubble != null && decidedStatus != null &&
            Rect.intersects(decidedBubble, decidedStatus)
        ) {
            chosenBubble = null
            chosenBubbleLines = 0
        }

        // --- 反映（最終検証: 安全領域への包含、両小窓の非交差、
        //     v3.6.2: 本体の描画矩形との非交差） ---
        val verifyBubble = chosenBubble
        val verifyStatus = chosenStatus
        if (verifyStatus != null &&
        (!verifyStatus.withinSafe() || !verifyStatus.avoidsVisual() ||
        !verifyStatus.avoidsObstacles())
    ) {
            // v3.6.2: ステータス小窓が安全領域を出る／本体へ被る場合は
            // ステータス側を保留にして、本体との非重複を必ず守る
            // v3.7.0: 他アプリの操作要素へ被る場合も同様に保留する（§53）
            chosenStatus = null
        }
        if (verifyBubble != null &&
        (!verifyBubble.avoidsVisual() || !verifyBubble.avoidsObstacles())
    ) {
            // v3.6.2: 吹き出しも本体へは被らせない
            // v3.7.0: 他アプリの操作要素へも被らせない（§53）
            chosenBubble = null
        }
        val keptBubble = chosenBubble
        val keptStatus = chosenStatus
        if (keptBubble != null && keptStatus != null &&
        (!keptBubble.withinBubbleBounds() || !keptStatus.withinSafe() ||
        Rect.intersects(keptBubble, keptStatus))
    ) {
            // 想定外の重なりが出たら、吹き出しを保留にして非重複を保証
            // する（設計メモの「収まらない場合は保留」）
            chosenBubble = null
        }
        // v3.9.20 レビュー修正（subtask 977、P2-2）で入れた「尾の帯を
        // 含む実窓の最終確認」は、subtask 1909（尾レビュー指摘1）で
        // 候補を採用する時点の判定（tailBandAdoptable）へ前倒しした。
        // 採用時点で尾の短縮→非表示まで試せるため、帯が理由で吹き
        // 出し全体を保留にしなくて済む。最終確認としてここに残すと
        // 同じ判定が二重になるため置かない。なお尾の先端が
        // visualRect の余白（4dp）へ入り込むのは設計どおりの
        // 不変条件のため、visualRect と安全領域の判定はカード
        // 矩形のまま変えない（帯は本体側＝内向きにしか伸びない）。
        // v3.9.63 (sub 2206): ドラッグ入力中は吹き出し窓を維持する。
        // ひょっこり中は、回避候補が無くても画面内に吹き出しを収める。
        val needsPeekBubbleFallback = wantBubble && isEdgePeeking && chosenBubble == null
        if (needsPeekBubbleFallback &&
            safe.width() > 0 && safe.height() > dp(BUBBLE_TAIL_LENGTH_DP)
        ) {
            chosenBubbleCapW = safe.width()
            chosenBubbleLines = if (bubbleExpanded) Int.MAX_VALUE else BUBBLE_MAX_LINES
            val (w, h) = measureBubbleWithLines(chosenBubbleCapW, chosenBubbleLines)
            chosenBubbleTailLenPx = dp(BUBBLE_TAIL_LENGTH_DP)
            val maxHeight = safe.height() - chosenBubbleTailLenPx
            val stripHeight = if (Prefs.bubbleTouchMode(this) == Prefs.BubbleTouchMode.A) {
                dp(BUBBLE_STRIP_HEIGHT_DP)
            } else 0
            val height = h.coerceIn(1, (maxHeight - stripHeight).coerceAtLeast(1))
            val width = w.coerceIn(1, safe.width())
            val x = if (cornerIsLeft(edgePeekCorner)) safe.left else safe.right - width
            val y = (visualRect.bottom + chosenBubbleTailLenPx)
                .coerceIn(safe.top + chosenBubbleTailLenPx,
                    maxOf(safe.top + chosenBubbleTailLenPx, safe.bottom - stripHeight - height))
            val fitted = Rect(x, y, x + width, y + height)
            chosenBubble = fitted
            val windowRect = Rect(fitted).apply { top -= chosenBubbleTailLenPx }
            if (chosenStatus?.let { Rect.intersects(it, windowRect) } == true) {
                chosenStatus = null
            }
        }
        if (wantBubble) {
            val b = chosenBubble
            if (b != null) {
                bubbleHeldByLayout = false
                bubbleLines = chosenBubbleLines
                bubblePlacement = if (!needsPeekBubbleFallback &&
                    b.centerY().toFloat() <= visual.centerY()
                ) {
                    BubblePlacement.ABOVE
                } else {
                    BubblePlacement.BELOW
                }
                // v3.9.16: 尾の帯を窓へ足す（subtask 915）。窓は
                // カードより尾側へ尾の長さだけ高くする。ABOVE
                // （吹き出しが本体の上）では下端を、BELOW（吹き出し
                // が本体の下）では上端を伸ばす。
                // 伸ばすのは検証（安全領域・本体との非交差）の後だが、
                // 帯を含む実際の窓と障害物・ステータス小窓との交差は
                // 候補の採用時点で判定済み（subtask 1909、
                // tailBandAdoptable）。それ以外の判定はカード矩形の
                // まま行われる。
                // subtask 1907: 先端は visualRect へ届かなくなる
                // （輪郭の手前で止まる）。不変条件はより強い形で
                // 保たれる。subtask 1909: 尾の長さは固定16dpでは
                // なく、採用した候補の実際の隙間から決めた長さ
                // （chosenBubbleTailLenPx。0 のときは尾なしで窓も
                // 伸ばさない）。
                // 窓の寸法（bubbleWidthPx / bubbleHeightPx）は伸ばした
                // 後の窓全体の寸法にする。
                val tailLen = if (isEdgePeeking && chosenBubbleTailLenPx == 0) {
                    val room = if (bubblePlacement == BubblePlacement.ABOVE) {
                        safe.bottom - b.bottom
                    } else {
                        b.top - safe.top
                    }
                    minOf(room.coerceAtLeast(0), dp(BUBBLE_TAIL_LENGTH_DP))
                } else chosenBubbleTailLenPx
                if (bubblePlacement == BubblePlacement.ABOVE) {
                    b.bottom += tailLen
                } else {
                    b.top -= tailLen
                }
                bubbleWidthPx = b.width()
                bubbleHeightPx = b.height()
                if (full && chosenBubbleCapW > 0) {
                    // 本文の maxLines を確定行数へ揃える（窓寸法と実レイアウト
                    // がずれないように、確定した幅キャップ・行数で測り直す）
                    measureBubbleWithLines(chosenBubbleCapW, chosenBubbleLines)
                }
                if (full || isEdgePeeking) {
                    // subtask 1907: 尾の狙い点の縦位置（キャラの
                    // 不透明外接矩形の上端から高さの30%＝頭〜
                    // おでこ付近）。不透明外接矩形は visualRect
                    // （余白4dpを含む）から余白を除いたもの。
                    val marginPx = dp(AUX_VISUAL_MARGIN_DP)
                    val aimScreenY = visualRect.top + marginPx +
                        (visualRect.height() - 2 * marginPx) *
                        BUBBLE_TAIL_AIM_TOP_FRACTION
                    positionBubbleTail(
                        b, tailAnchorCenterX, aimScreenY,
                        tailLen, chosenBubbleGapPx
                    )
                }
                bubbleParams?.let { p ->
                    p.width = b.width()
                    p.height = b.height()
                    p.x = b.left
                    p.y = b.top
                    if (bubbleAttached) {
                        try {
                            windowManager?.updateViewLayout(bubbleView, p)
                        } catch (e: Exception) {
                            // v3.6.4: 反映の失敗を記録する（握りつぶすと
                            // 「計算は正しいのに画面が違う」ケースを
                            // 切り分けられないため。仕様書 §48）
                            // v3.6.6: 失敗時に渡したパラメータも残す（§50）
                            Log.e(
                                "AuxLayout",
                                "Bubble window update failed: x=${p.x}, y=${p.y}, w=${p.width}, h=${p.height}",
                                e
                            )
                        }
                    }
                }
                // 保留が解けて表示期間中（吹き出しセッションが生きている）
                // なら付け直す。表示直前の追加は syncBubbleView 側が行う
                // v3.8: 表示期間の判定はタイマーの有無ではなくキュー
                // セッションの有無で行う（見返し中・展開中はタイマーが
                // 止まっているため。仕様書 §57）
                val reattachTarget = currentBubbleMessage()
                // subtask 1974: IME保留中は付け直さない（閉じるまで窓を
                // 出さない。解除は releaseBubbleHoldForIme 経由の
                // syncBubbleView が行う）。
                if (!bubbleAttached && bubbleParams != null &&
                    reattachTarget != null && !bubbleHeldForIme &&
                    bubbleViewTextMessageId == reattachTarget.id
                ) {
                    try {
                        windowManager?.addView(bubbleView, bubbleParams)
                        bubbleAttached = true
                        // v3.8.5: 付け直しで表示中メッセージが実際に
                        // 画面へ出る（ビューには直近の表示同期で本文が
                        // 反映済み。仕様書 §62、レビュー第5回 P2）
                        // v3.8.6: 付けるのは、ビューに反映済みの本文が
                        // 現在の表示対象と一致するときだけ（仕様書
                        // §63、レビュー第6回 P2）。表示対象が替わって
                        // から表示同期が本文を書き換えるまでの間に再
                        // 配置が走っても、旧本文を載せたまま新しい
                        // 表示対象へ shown は立てない。
                        reattachTarget.shown = true
                        bubbleView?.alpha = 1f
                        // v3.8: レイアウト側で付け直された場合は出現
                        // アニメーションを済んだものとして扱う
                        bubbleAppearPending = false
                    } catch (e: Exception) {
                        Log.w("AuxLayout", "failed to add bubble window", e)
                    }
                } else if (!bubbleAttached && bubbleParams != null &&
                    reattachTarget != null
                ) {
                    // v3.8.6: ビューの本文が現在の表示対象と一致して
                    // いない（表示同期がまだ本文を書き換えていない）
                    // ため、付け直しを保留にする（仕様書 §63）。
                    // 表示同期が本文を書き込めば、その中の配置で
                    // 一致して付け直される。計時も付け直しと一緒に
                    // 待つ（本関数末尾のタイマー再開は未付着では
                    // 走らない）。旧本文の一時表示も防げる。
                    bubbleHeldByLayout = true
                }
            } else if (!bubbleSwipeActive) {
                bubbleHeldByLayout = true
                // v3.9.15: 配置保留のデタッチは「消滅」ではないためフェード
                // しない（subtask 842）。ドラッグ・移動中に毎フレーム呼ばれる
                // 経路で、フェードを掛けると古い位置に残像が残り、付け直し側
                // （alpha=1f へ戻す処理）とも競合するため即時デタッチのまま。
                if (bubbleAttached) {
                    try {
                        windowManager?.removeView(bubbleView)
                    } catch (e: Exception) {
                        Log.w("AuxLayout", "failed to remove bubble window", e)
                    }
                    bubbleAttached = false
                }
                // v3.8.1: 配置保留中は計時を止める（仕様書 §58、
                // P1-1）。残り時間を保存し、付け直された時点で
                // 再開する。
                disarmBubbleTimer(capture = true)
            }
        }
        // v3.9.63 (sub 2206): 帯を本体と吹き出しの配置に追従させる。
        syncBubbleStrip()
        if (wantStatus) {
            val s = chosenStatus
            if (s != null) {
                browserHeldByLayout = false
                browserTextWidthPx = s.width()
                browserTextHeightPx = s.height()
                if (browserTextParams == null) ensureBrowserTextParams()
                browserTextParams?.let { p ->
                    p.width = s.width()
                    p.height = s.height()
                    p.x = s.left
                    p.y = s.top
                    if (browserTextAttached) {
                        try {
                            windowManager?.updateViewLayout(browserTextView, p)
                        } catch (e: Exception) {
                            // v3.6.4: 反映の失敗を記録する（§48）
                            // v3.6.6: 失敗時に渡したパラメータも残す（§50）
                            Log.e(
                                "AuxLayout",
                                "Browser window update failed: x=${p.x}, y=${p.y}, w=${p.width}, h=${p.height}",
                                e
                            )
                        }
                    }
                }
                if (!browserTextAttached && browserTextParams != null) {
                    try {
                        windowManager?.addView(browserTextView, browserTextParams)
                        browserTextAttached = true
                    } catch (e: Exception) {
                        Log.w("AuxLayout", "failed to add browser status window", e)
                    }
                }
            } else {
                browserHeldByLayout = true
                // v3.9.15: 配置保留のデタッチは「消滅」ではないためフェード
                // しない（subtask 842。吹き出し側と同じ理由で即時デタッチのまま）。
                if (browserTextAttached) {
                    try {
                        windowManager?.removeView(browserTextView)
                    } catch (e: Exception) {
                        Log.w("AuxLayout", "failed to remove browser status window", e)
                    }
                    browserTextAttached = false
                }
            }
        }
        // v3.6.7: 診断ログ（§51）。計算座標のログと、配置反映後の
        // 実座標の採取を予約する。移動中（毎 MOVE・毎フレーム呼ばれる
        // 経路）はログで溢れないよう省く。v3.6.8: 排除矩形の可視化は
        // 撤去し、ログのみ残置した（§52）。
        if (full) {
            logAuxLayoutCalc(
                reason, referenceFrame, visualRect, chosenStatus, chosenBubble,
                missingVisualBounds, bubbleDiag + statusDiag + expandedDiag,
                visual, safe, bubbleOnRight, layoutId
            )
            val view = rootView
            if (view != null) {
                view.post {
                    // v3.8.1: 実座標は反映後に採取する（仕様書 §58、
                    // 281の注記）。間に別の配置が入っていたら、旧IDの
                    // 採取は破棄する（古い配置IDに新しい座標が付く
                    // 誤対応を防ぐため）。
                    if (rootView === view && auxLayoutSeq == layoutId) {
                        logAuxLayoutActual(reason, layoutId)
                    }
                }
            }
        }
        // v3.8.1: 配置保留が解けて吹き出し窓が付け直されたら、止めて
        // いた自動進行を残り時間から再開する（仕様書 §58、P1-1）。
        // 作動中のタイマーは触らない（残り時間の正本はタイマー側）。
        // subtask 1974: IME保留中は再開しない（閉じるまで表示しない
        // ため。armBubbleTimer 側のガードと二重になっているが、ここは
        // 呼び出し側の意図を明示するためのもの）。
        if (bubbleAttached && bubbleTimer == null && !bubbleHeldForIme) {
            armBubbleTimer()
        }
        // v3.6.1: 小窓の付け外し（吹き出し・ステータス表示の有無）は
        // 半透明化の条件に含まれるため、レイアウトのたびに再評価する
        updateTopFade()
        // v3.9.42 (subtask 1962): 小窓の付け直しでは表示パス側が
        // alpha=1f へ戻すため、IME表示中はここでフェード状態を張り直す。
        // 目標が変わらなければ何もしない（張り直しは IME表示中の
        // 目標 0f の時だけ）。
        updateImeFade()
    }

    // ---------- v3.6.7: 診断ログ（仕様書 §51）。v3.6.8: ログのみ残置（§52） ----------
    //
    // v3.6.6 でも小窓と本体の重なりが解消しなかった件について、Codex
    // 先生の第5弾診断（codex_review_overlap5_20261117.md）に基づく
    // 切り分けのため、計算座標と実画面座標を分離して記録するログを
    // 入れた（いずれも Log.d、タグ AuxLayout）。v3.6.7 ではあわせて
    // 排除矩形（visualRect）の可視化オーバーレイも入れていたが、
    // v3.6.8（通常版）では可視化を撤去し、ログのみを残している。
    //
    // 【コード照合の結果（v3.6.7）】本体窓（overlayParams）・ブラウザ文
    // 小窓（browserTextParams）・吹き出し窓（bubbleParams）は、いずれも
    // FLAG_LAYOUT_IN_SCREEN を持ち、Gravity は TOP|START、座標の原点は
    // 実画面左上で一致していることを確認した。不一致は小窓側の
    // FLAG_NOT_TOUCHABLE の有無のみ（座標系とは無関係）。よって座標系の
    // 統一修正は入れていない。

    /** リソース ID をログ用の表示名（エントリ名）へ変換する。 */
    private fun auxResName(resId: Int): String {
        if (resId == 0) return "none"
        return try {
            resources.getResourceEntryName(resId)
        } catch (_: Exception) {
            resId.toString()
        }
    }

    /**
     * 配置計算のログ（計算座標系）。採用矩形と visualRect の交差有無、
     * 各窓の LayoutParams、現在のプール・素材、VISUAL_BOUNDS が無い
     * 素材の一覧を1行で出す。呼び出しは layoutAuxiliaryWindows の末尾
     * （ドラッグ中を除く）。
     */
    private fun logAuxLayoutCalc(
        reason: String,
        referenceFrame: Rect,
        visualRect: Rect,
        chosenStatus: Rect?,
        chosenBubble: Rect?,
        missingVisualBounds: List<Int>,
        bubbleDiag: String = "",
        visual: RectF? = null,
        safe: Rect? = null,
        bubbleOnRight: Boolean? = null,
        layoutId: Int = 0
    ) {
        fun fmtParams(p: WindowManager.LayoutParams?): String {
            if (p == null) return "null"
            return "(x=${p.x},y=${p.y},w=${p.width},h=${p.height}," +
                "flags=0x${Integer.toHexString(p.flags)},gravity=${p.gravity})"
        }
        val overlapStatus = chosenStatus != null && Rect.intersects(chosenStatus, visualRect)
        val overlapBubble = chosenBubble != null && Rect.intersects(chosenBubble, visualRect)
        Log.d(
            "AuxLayout",
            // v3.8: 配置IDを先頭に付け、適用後の実座標ログと対応付ける（§57）
            "layout id=$layoutId reason=$reason logical=($logicalX,$logicalY)" +
                " overlayParams=${fmtParams(overlayParams)}" +
                " bodyWindowBounds=$bodyWindowBounds" +
                " auxFrame=$referenceFrame" +
                " visualRect=$visualRect" +
                " chosenStatus=$chosenStatus calcOverlapStatus=$overlapStatus" +
                " chosenBubble=$chosenBubble calcOverlapBubble=$overlapBubble" +
                " statusParams=${fmtParams(browserTextParams)}" +
                " bubbleParams=${fmtParams(bubbleParams)}" +
                " animPool=$animPoolKey" +
                " currentAssetRes=${auxResName(currentAssetRes)}($currentAssetRes)" +
                " missingVisualBounds=" +
                missingVisualBounds.joinToString(prefix = "[", postfix = "]") {
                    "${auxResName(it)}($it)"
                } +
                // v3.7.1: 吹き出し配置の診断情報（§54）
                if (bubbleDiag.isEmpty()) "" else " $bubbleDiag"
        )
        // v3.7.1: 側判定への入力そのもの（浮動小数点の和集合矩形 visual・
        // 安全領域 safe・両者の中心・決定値）を別行で残す。「決まった側と
        // 逆に出ている」疑いの切り分け用（§54）
        if (visual != null && safe != null && bubbleOnRight != null) {
            Log.d(
                "AuxLayout",
                "sides reason=$reason visual=$visual safe=$safe" +
                    " visualCenterX=${visual.centerX()}" +
                    " safeCenterX=${safe.exactCenterX()}" +
                    " bubbleOnRight=$bubbleOnRight" +
                    " chosenBubble=$chosenBubble"
            )
        }
    }

    /**
     * 実画面座標のログ。配置が反映されたタイミング（layoutAuxiliary
     * Windows から post された後）に、本体窓と各小窓の実位置
     * （getLocationOnScreen）・実寸・スケールを、計算側の値（論理座標・
     * LayoutParams）と並べて出す。小窓が1つも付いていない場合は出さない。
     */
    private fun logAuxLayoutActual(reason: String, layoutId: Int = 0) {
        val root = rootView ?: return
        if (!root.isAttachedToWindow) return
        val statusShown = browserTextAttached && browserTextView != null
        val bubbleShown = bubbleAttached && bubbleView != null
        if (!statusShown && !bubbleShown) return
        val loc = IntArray(2)
        try {
            root.getLocationOnScreen(loc)
        } catch (_: Exception) {
            return
        }
        val sb = StringBuilder()
        // v3.8: 計算ログと同じ配置IDを付ける（仕様書 §57）
        sb.append("actual id=").append(layoutId)
            .append(" reason=").append(reason)
            .append(" rootActual=(").append(loc[0]).append(',').append(loc[1]).append(')')
            .append(" rootSize=").append(root.width).append('x').append(root.height)
            .append(" rootScale=").append(root.scaleX).append('/').append(root.scaleY)
        animWrap?.let { w ->
            sb.append(" wrapScale=").append(w.scaleX).append('/').append(w.scaleY)
                .append(" wrapTrans=").append(w.translationX).append('/').append(w.translationY)
        }
        sb.append(" logical=(").append(logicalX).append(',').append(logicalY).append(')')
            .append(" logicalDelta=(").append(loc[0] - logicalX)
            .append(',').append(loc[1] - logicalY).append(')')
        fun appendActual(name: String, view: View?, params: WindowManager.LayoutParams?) {
            if (view == null || !view.isAttachedToWindow) return
            val vl = IntArray(2)
            try {
                view.getLocationOnScreen(vl)
            } catch (_: Exception) {
                return
            }
            val r = Rect(vl[0], vl[1], vl[0] + view.width, vl[1] + view.height)
            sb.append(' ').append(name).append("Actual=").append(r)
                .append(' ').append(name).append("Size=")
                .append(view.width).append('x').append(view.height)
            if (params != null) {
                val pr = Rect(params.x, params.y, params.x + params.width, params.y + params.height)
                sb.append(' ').append(name).append("Params=").append(pr)
                    .append(' ').append(name).append("Delta=(")
                    .append(r.left - pr.left).append(',').append(r.top - pr.top).append(')')
            }
            val vr = lastVisualRect
            if (vr != null && Rect.intersects(r, vr)) {
                sb.append(' ').append(name).append(" INTERSECTS-visualRect")
            }
        }
        if (statusShown) appendActual("status", browserTextView, browserTextParams)
        if (bubbleShown) appendActual("bubble", bubbleView, bubbleParams)
        Log.d("AuxLayout", sb.toString())
    }

    // ---------- v3.0: アニメーションエンジン ----------
    //
    // 【状態とプール】表示状態は7つで、優先順位は
    // 承認待ち ＞ ブラウザ操作中 ＞ タグ付き通知種別 ＞ 作業中 ＞
    // 通常メッセージ ＞ 対応待ち ＞ 待機（v3.8.1 で承認待ちを追加。
    // v3.9.34 で対応待ちを追加。仕様書 §58）。
    // resolveAnimPool が各状態フラグ（browserActive / bubbleAnimActive /
    // bubbleCategoryRes / workingActive）から現在のプールを一元的に決める。
    // 上位状態が来たら即時にプールを切り替え、下位へ戻るときもプール単位で
    // 切り替える（素材はそのたびに新規デコードするため、先頭フレームから再生される）。
    //
    // 【ローテーション】素材は repeatCount=0（1周だけ再生）で開始し、
    // Animatable2.AnimationCallback.onAnimationEnd で「その時点の最新状態」を
    // 再解決する。プールが同じなら次を単純ランダム（重複選択可・同じ素材の
    // 連続も可）で選び、プールが1本だけ／同じ素材が選ばれた場合はそのまま
    // 先頭から再生し直す。
    // ★v3.1: 実機では onAnimationEnd が発火せず1周で止まる事象が確認された
    // ため、表示開始のたびに「実尺＋1500ms」の見張りタイマー（armAnimWatchdog）
    // を併用する。コールバックが正常に届けば進行のたびにタイマーは張り直され、
    // 届かなければタイマーが onAnimFinished を呼んで進行させる（保険経路）。
    //
    // 【メモリと非同期】保持する Drawable は「表示中＋先読みした次候補＋
    // フェード中の旧」の最大3個だけ。他は都度デコードする。デコードは専用
    // スレッドで行い、表示反映はメインスレッドへ集約する。プール変更のたびに
    // 世代番号（animGen）を進め、古い世代のデコード結果は破棄する。

    /**
     * 現在の状態フラグから、表示すべきプール（キー＋素材リスト）を決める。
     * v3.3: ドラッグプールはここでは扱わない（ドラッグは保留方式の例外
     * として dragPhase 側が即時に出し分ける。ここは状態フラグ由来の
     * プール専用で、ドラッグ終了時の復帰先解決にも使う）。
     */
    private fun resolveAnimPool(): Pair<String, List<Int>> {
        return when {
            // v3.8.1: 承認待ちは最優先（仕様書 §58、P2-2）。印だけでなく
            // 本体にも固有モーションを出す。最後の要求が終了したら、
            // この解決をやり直して、その時点で有効な下位の状態
            // （ブラウザ・作業中など）へ戻る。
            // v3.9.22 (subtask 987・989): ブラウザ対応必須も承認と
            // 同じ本体プール（承認系モーション）で知らせる
            hasUrgentAttention() -> POOL_KEY_APPROVAL to APPROVAL_POOL
            browserActive -> POOL_KEY_BROWSER to BROWSER_POOL
            bubbleAnimActive && bubbleCategoryRes != null -> {
                val res = bubbleCategoryRes!!
                // v3.5: 種別によっては複数素材のローテーションにする
                // （訪問 = r4/r5 の2本）。対応表に無い種別は単独プール。
                "CAT:$res" to (CATEGORY_POOLS[res] ?: listOf(res))
            }
            workingActive -> POOL_KEY_WORKING to WORKING_POOL
            bubbleAnimActive -> POOL_KEY_MESSAGE to MESSAGE_POOL
            // v3.9.34 (subtask 1394): 対応待ちは待機の代わりに専用
            // モーション（前足リーチ takeA）を出す。承認・ブラウザ・
            // 種別・作業中・通常メッセージが立つ間はそちらが優先され、
            // ここへは来ない。リリースプールには入れない。
            isWaitingActive() -> POOL_KEY_WAITING to WAITING_POOL
            else -> POOL_KEY_IDLE to IDLE_POOL
        }
    }

    /** 作業中プール表示中か（判定矩形とフォールバック呼吸の切替に使う）。 */
    private fun isWorkingPool(): Boolean = animPoolKey == POOL_KEY_WORKING

    /**
     * 状態フラグの変化を受けてプールを再解決する。
     * v3.3: 保留方式。行き先が現在のプールと違っても即時には切り替えず、
     * 目標プールを保留（pendingPoolKey / pendingPool）として記録するだけ
     * にする。実際の切替は、表示中素材の再生終了時点（onAnimFinished）で
     * 保留を消費して行う。保留中に状態がさらに変われば保留は最新の行き先
     * で上書きされ、状態が現在のプールへ戻れば保留はクリアされる。
     * 例外は3つ:
     * - ドラッグ中: 表示はドラッグ側（即時）が握るため、状態側の行き先は
     *   保留に記録だけする（ドラッグ終了時の復帰は onDragFinished が
     *   その時点の解決結果で即時に行う）。
     * - 静止画フォールバック（API 26〜27。assetsAnimated=false）: 再生
     *   終了イベントが来ないため保留すると永遠に切り替わらない。従来
     *   どおり即時に切り替える。
     * - v3.4: 種別プール（キー "CAT:" 始まり）への切替は即時に行う。
     *   種別は吹き出し連動の一時状態で、吹き出し寿命（約12秒）が種別
     *   素材の1周（約19.8秒）より短いため、保留方式では保留が消費
     *   される前に下位プールへの保留で上書きされ、種別が一度も表示
     *   されなかった（仕様書 §33）。種別から下位プールへの復帰は
     *   保留方式のままで、種別アニメの最低1周再生が保証される。
     * - v3.5.5: 通常メッセージ（キー "MESSAGE"）への切替も即時に行う
     *   （2026-11-16 本人方針）。通常メッセージから下位プールへの復帰は
     *   従来どおり保留方式で、メッセージアニメの最低1周が保証される。
     * 吹き出し自体の表示・非表示やテキスト更新は本関数の対象外で、
     * 従来どおり呼び出し側が即時に行う。
     */
    private fun refreshAnimState() {
        val (key, pool) = resolveAnimPool()
        when {
            // v3.9.8: スライド移動中はアニメーションを切り替えない
            // （本人の設計指示 2026-11-20 22:03「移動終わったあとにして
            // ほしい。それまではそのままのアニメーションで」）。状態側の
            // 行き先は保留に記録だけし、到着後に finishSlideToCorner から
            // 流す。ドラッグ中と違い、即時切替の種別（CAT／MESSAGE／
            // APPROVAL）も移動中は保留する。
            cornerSlideAnimator != null -> {
                pendingPoolKey = key
                pendingPool = pool
            }
            dragPhase != DragPhase.NONE -> {
                pendingPoolKey = key
                pendingPool = pool
            }
            key == animPoolKey -> {
                pendingPoolKey = null
                pendingPool = emptyList()
            }
            // v3.4: 種別プールへの切替は保留せず即時（ドラッグ中は上の
            // 分岐で保留記録のみになるため、ドラッグは妨げない）。
            key.startsWith("CAT:") -> switchAnimPool(key, pool)
            // v3.5.5: 通常メッセージ（タグなし）への切替も即時とする
            // （2026-11-16 本人方針：再生中のループやワンショットの終了を
            // 待たず、到着した瞬間にフェードで切り替える）。種別プール表示中に
            // 通常メッセージが来た場合も、吹き出しが新メッセージへ差し替わる
            // ため即時に追随する。
            key == POOL_KEY_MESSAGE -> switchAnimPool(key, pool)
            // v3.8.1: 承認待ちプールへの切替も即時とする（仕様書 §58、
            // P2-2）。承認は本人の操作待ちを知らせる最優先の状態で、
            // 保留方式では素材1周ぶん気づくのが遅れるため。承認から
            // 下位プールへの復帰は保留方式のままで、承認モーションの
            // 最低1周再生が保証される。
            key == POOL_KEY_APPROVAL -> switchAnimPool(key, pool)
            !assetsAnimated -> switchAnimPool(key, pool)
            else -> {
                pendingPoolKey = key
                pendingPool = pool
            }
        }
    }

    /** プールを切り替える: 世代を進め、先読みを破棄し、新プールの素材を出す。
     *  v3.5.2: fadeMs で切替フェードの長さを指定できる（離しワンショットは
     *  即時性優先で短くする）。 */
    private fun switchAnimPool(key: String, pool: List<Int>, fadeMs: Long = STATE_FADE_MS) {
        animGen++
        animPoolKey = key
        animPool = pool
        auxAnimPool = pool
        // v3.3: 保留中の行き先へ実際に切り替えたら、保留は消費済みとして消す
        if (pendingPoolKey == key) {
            pendingPoolKey = null
            pendingPool = emptyList()
        }
        // v3.8.2: 承認プールへ切り替えたら、承認開始前に残っていた
        // 別プールへの保留も破棄する（仕様書 §59、Codexレビュー
        // 第2回 P1）。保留は素材の終了時点でのみ消費されるため、
        // 古い保留が残っていると、承認が未解決のまま通常のモーション
        // 選択がその保留を消費して承認プールから離脱してしまう。
        // 未解決の承認がある間は承認プールが優先され続けるのが正。
        if (key == POOL_KEY_APPROVAL) {
            pendingPoolKey = null
            pendingPool = emptyList()
        }
        releasePendingDrawable()
        // 判定矩形はプール依存のため張り替える
        layoutGestureView()
        if (animWrap != null) startBreathing()
        if (rootView == null) return
        showAsset(playableMotions(pool).random(), animate = true, fadeMs = fadeMs)
    }

    /**
     * 素材を表示する。先読み済みなら即座にクロスフェードし、そうでなければ
     * バックグラウンドでデコードしてから切り替える（デコード中は現在の素材が
     * そのまま再生され続ける。現在の素材が先に1周終わった場合は
     * onAnimFinished 側で同じ素材を再生し直して繋ぐ）。
     */
    private fun showAsset(resId: Int, animate: Boolean, fadeMs: Long = STATE_FADE_MS) {
        if (rootView == null) return
        if (resId == currentAssetRes && layerViews[currentLayerIdx]?.drawable != null) {
            // 既に表示中なら、先頭から再生し直す（下位状態への復帰時など）
            val current = layerViews[currentLayerIdx]?.drawable
            (current as? AnimatedImageDrawable)?.start()
            // v3.5.1: 明示的な再生し直しなので最終フレーム保持の対象から外す
            finishedDrawable = null
            // v3.9.29 レビュー修正 (subtask 1314): 明示的な再生し直し
            // なので、打ち切り記録からも外す。
            if (current != null) abortedReleaseDrawables.remove(current)
            if (current != null) armAnimWatchdog(current, resId)
            return
        }
        val pending = pendingDrawable
        if (pending != null && pendingAssetRes == resId) {
            pendingDrawable = null
            pendingAssetRes = 0
            crossfadeToDrawable(pending, resId, animate, fadeMs)
            return
        }
        // v3.5.2: 離し素材はドラッグ開始時に先行デコードしてある。
        // 残っていればデコード待ちなしで即座にクロスフェードする。
        // v3.9.34 (subtask 1461): 先読みキャッシュは保持している素材と
        // 同じ resId の要求にだけ使う（リリースプールが複数本になった
        // ため、別素材の要求に流用しない。保持素材は
        // releaseDrawableCacheRes で記録する）。
        if (releaseDrawableCache != null && resId == releaseDrawableCacheRes) {
            val cached = releaseDrawableCache
            if (cached != null) {
                releaseDrawableCache = null
                releaseDrawableCacheRes = 0
                crossfadeToDrawable(cached, resId, animate, fadeMs)
                return
            }
        }
        val gen = animGen
        // v3.9.20 (subtask 942): requestDecode の末尾引数が onFailure に
        // なったため、末尾ラムダではなく括弧内に明示して渡す
        requestDecode(resId, { drawable ->
            // 世代が進んでいたら（その後にプールが切り替わっていたら）破棄する
            if (gen != animGen) {
                (drawable as? AnimatedImageDrawable)?.stop()
                return@requestDecode
            }
            if (rootView == null || resId == currentAssetRes) return@requestDecode
            // v3.9.34 レビュー修正 (subtask 1515、指摘1): 非同期デコード
            // の反映時にも最新の状態を照合する。デコード中に状態が
            // 変わり、行き先が保留の更新だけで済んだ場合は世代が進ま
            // ないため、上の世代照合だけでは古い行き先の素材がその
            // まま表示されてしまう（例: 対応待ちプールへ切り替え中の
            // デコード完了直前に対応待ちが失効したケース）。最新の
            // 解決プールに含まれない素材は反映せず破棄し、表示中の
            // 素材を再生し直して終了処理を再び回すことで、その時点の
            // 保留（最新の行き先）を onAnimFinished に消費させる。
            val (latestKey, latestPool) = resolveAnimPool()
            if (!matchesMotionPool(resId, latestKey, latestPool)) {
                (drawable as? AnimatedImageDrawable)?.stop()
                Log.d(
                    "AnimState",
                    "stale decode discarded res=$resId latest=$latestKey" +
                        " current=$animPoolKey" +
                        " at=${SystemClock.uptimeMillis()}"
                )
                val current = layerViews[currentLayerIdx]?.drawable
                // v3.9.34 レビュー第2回修正（指摘1）: 画面に残る素材が
                // 終了済み／打ち切りのリリース素材の場合は、再生し直し
                // てはいけない。その素材の終了通知と見張りタイマーは
                // onAnimFinished の冒頭ガードでどちらも棄却されるため、
                // 再始動しても通常待機への切替が進まずモーションが
                // 止まる（例: リリース終了直後、takeA のデコード完了
                // 前に対応待ちが解けたケース）。この経路では再始動せず、
                // 最新の状態プールへの切替を進める。
                // v3.9.73: 隠す直前にリリース素材をレイヤーから外した
                // 場合（hideReleaseFramesForPeek）は、レイヤーが空のまま
                // ここへ来る。再生し直す素材が無く、終了通知も来ないため、
                // 何もしないと空のまま止まる。同じく最新の状態プールへ
                // 切り替える。
                if (current == null || current === completedReleaseDrawable ||
                    abortedReleaseDrawables.contains(current)
                ) {
                    Log.d(
                        "AnimState",
                        "discard path: completed release on layer;" +
                            " switch to latest pool=$latestKey" +
                            " at=${SystemClock.uptimeMillis()}"
                    )
                    switchAnimPool(latestKey, latestPool)
                } else if (current is AnimatedImageDrawable) {
                    finishedDrawable = null
                    abortedReleaseDrawables.remove(current)
                    current.start()
                    armAnimWatchdog(current, currentAssetRes)
                }
                return@requestDecode
            }
            crossfadeToDrawable(drawable, resId, animate, fadeMs)
        }, onFailure = {
            if (gen == animGen && resId != R.drawable.anim_idle_main) {
                showAsset(R.drawable.anim_idle_main, animate, fadeMs)
            }
        })
    }

    /**
     * 次候補を先読みする（表示が確定したタイミングで呼ばれる）。
     * 現在のプールから現在の素材以外をランダムに1本デコードしておき、
     * 再生終了時の切替を即時にする。プールが1本だけなら先読みは不要。
     */
    private fun prefetchNext() {
        if (rootView == null) return
        // v3.9.34 レビュー修正 (subtask 1515、指摘3): リリース再生中は
        // 通常ローテーション用の先読みを抑止する。プール4本化後は
        // フェード完了時の先読みが別のリリース素材を単一デコード
        // キューへ積むが、その候補は状態復帰や次の専用リリース開始時
        // に破棄されるため、次に必要な素材のデコードを遅らせる
        // 経路になっていた。復帰後のプール切替は dragPhase が下りて
        // から走るため、そちらの先読みは従来どおり行われる。
        // v3.9.34 レビュー第2回修正（指摘4）: 抑止条件を dragPhase から
        // プールキーへ変える。掴み直しで DRAGGING へ変わってもプールは
        // リリースのままのため、旧条件ではフェード完了時に不要な先読み
        // が再びキューへ入っていた。プールがリリースである間は
        // dragPhase によらず抑止する。復帰時は completeReleaseToStatePool
        // がプールを切り替えてから表示するため、その先読みは従来どおり。
        if (animPoolKey == POOL_KEY_DRAG_RELEASE) return
        val pool = playableMotions(animPool)
        if (pendingDrawable != null) return
        val candidates = pool.filter { it != currentAssetRes }
        if (candidates.isEmpty()) return
        val next = candidates.random()
        val gen = animGen
        // v3.9.20 (subtask 942): 末尾ラムダではなく括弧内に明示して渡す
        // （requestDecode の引数追加に伴う取り違え防止）
        requestDecode(next, { drawable ->
            if (gen != animGen || pendingDrawable != null || next == currentAssetRes) {
                (drawable as? AnimatedImageDrawable)?.stop()
                return@requestDecode
            }
            pendingAssetRes = next
            pendingDrawable = drawable
        })
    }

    /**
     * 素材をバックグラウンドでデコードし、結果をメインスレッドで受け取る。
     * 世代チェックは呼び出し側で行う。
     * v3.9.20 (subtask 942): 失敗も呼び出し元へ伝える（Codex先生レビュー
     * P1-1）。従来は、アニメーションデコードと静止画フォールバックの
     * 両方が失敗した場合も、実行キューへの投入に失敗した場合も、
     * onReady が呼ばれないまま無言で消えていた。離し再生のケース2では
     * その間 dragPhase が RELEASE のまま残り、終了通知も見張りタイマーも
     * 来ないため、状態プールへの復帰が永遠に保留され続けた。失敗時に
     * 確実に知らせるため、onFailure（任意）をメインスレッドで呼ぶ。
     * 静止画フォールバック自体は成功として onReady へ渡るため、終了
     * 通知が来ないことを問題にする呼び出し側は、渡された Drawable が
     * AnimatedImageDrawable でないことで検出すること。
     */
    private fun requestDecode(
        resId: Int,
        onReady: (android.graphics.drawable.Drawable) -> Unit,
        onFailure: (() -> Unit)? = null
    ) {
        val exec = decodeExecutor ?: java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "mascot-anim-decode").apply { isDaemon = true }
        }.also { decodeExecutor = it }
        try {
            exec.execute {
                val drawable = decodeAnimatedDrawable(resId) ?: decodeStaticDrawable(resId)
                if (drawable != null) {
                    handler.post {
                        // ★v3.1: repeatCount=0 の設定と終了コールバックの登録は
                        // メインスレッド側で行う（v3.0 ではデコードスレッド側で
                        // 登録していた）。
                        setupAnimatedDrawable(drawable)
                        onReady(drawable)
                    }
                } else if (onFailure != null) {
                    handler.post { onFailure() }
                }
            }
        } catch (_: Exception) {
            // executor が終了済みの場合は諦める（v3.9.20 (subtask 942):
            // 失敗として呼び出し元へ伝える）
            if (onFailure != null) {
                handler.post { onFailure() }
            }
        }
    }

    /**
     * v3.1: AnimatedImageDrawable へ repeatCount=0（1周だけ再生）を設定し、
     * 終了コールバックを登録する。メインスレッドで呼ぶこと。コールバックは
     * 素材インスタンスごとに付くため、onAnimFinished 側で「現在表示中の
     * インスタンスか」を同一性で判定でき、古い素材の終了が新しい表示を
     * 邪魔することはない。デコード経路（requestDecode の非同期経路と、
     * showOverlay の初回同期経路）の共通処理。
     */
    private fun setupAnimatedDrawable(drawable: android.graphics.drawable.Drawable) {
        if (drawable is AnimatedImageDrawable) {
            drawable.repeatCount = 0
            // v3.9.20 (subtask 939): 終了通知には、その時点の離し再生の
            // 世代番号を捕捉させる（onAnimFinished 側の世代照合用。離し
            // 素材以外の終了では世代は使われない）。登録の実体は
            // registerAnimEndCallback に集約し、離し再生の開始時に現行
            // 世代で登録し直せるようにする。
            registerAnimEndCallback(drawable, releasePlayId)
        }
    }

    /**
     * v3.9.20 (subtask 939): 終了コールバックを、離し再生の世代番号
     * （playGen）を捕捉した新しいものへ登録し直す。旧コールバックは
     * 解除する（参照は animEndCallbacks に保持する）。前の再生の終了が
     * 非同期に遅れて届いても、捕捉した世代が現在の再生と一致しない
     * ことで onAnimFinished 側で破棄できる（Codex先生の見立て
     * subtask 937 の候補2への対策）。
     */
    private fun registerAnimEndCallback(
        drawable: android.graphics.drawable.Drawable,
        playGen: Int
    ) {
        if (drawable !is AnimatedImageDrawable) return
        animEndCallbacks.remove(drawable)?.let {
            drawable.unregisterAnimationCallback(it)
        }
        val callback = object : Animatable2.AnimationCallback() {
            override fun onAnimationEnd(d: android.graphics.drawable.Drawable) {
                // v3.9.20 (subtask 942): 通知を最初に受け取った時刻を
                // ここで捕捉する。ケース3の古い終了へのシールドは処理
                // 時刻ではなく受取時刻で判定する（Codex先生レビュー
                // P2。スライド中の遅延を挟むと処理時刻が受取時刻から
                // 大きく遅れるため）。
                val receivedAtMs = SystemClock.uptimeMillis()
                handler.post { onAnimFinished(d, playGen, receivedAtMs) }
            }
        }
        drawable.registerAnimationCallback(callback)
        animEndCallbacks[drawable] = callback
    }

    /**
     * アニメーション素材をデコードする。API 28以上では ImageDecoder 経由で
     * AnimatedImageDrawable として返し、それ以外・失敗時は null を返す
     * （呼び出し側が静止画フォールバックに切り替える）。
     * ★v3.1: ここではデコードだけを行い、repeatCount=0 の設定と終了
     * コールバックの登録は setupAnimatedDrawable でメインスレッド側で行う。
     */
    private fun decodeAnimatedDrawable(resId: Int): android.graphics.drawable.Drawable? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val name = motionName(resId)
            val source = if (motionPack.isPackName(name)) {
                if (!motionPack.isAvailable(name)) return null
                android.graphics.ImageDecoder.createSource(checkNotNull(motionPack.fileFor(name)))
            } else {
                android.graphics.ImageDecoder.createSource(resources, resId)
            }
            android.graphics.ImageDecoder.decodeDrawable(source)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 静止画フォールバック（API 26〜27、またはアニメーションデコード失敗時）:
     * 素材 WebP の先頭フレームを Bitmap として読み、静止画 Drawable にする。
     * ローテーションのコールバックは無いため、切替は状態変更時のみになる。
     */
    private fun decodeStaticDrawable(resId: Int): android.graphics.drawable.Drawable? {
        return try {
            val name = motionName(resId)
            val bitmap = if (motionPack.isPackName(name)) {
                if (!motionPack.isAvailable(name)) return null
                BitmapFactory.decodeFile(checkNotNull(motionPack.fileFor(name)).path)
            } else {
                BitmapFactory.decodeResource(resources, resId)
            } ?: return null
            BitmapDrawable(resources, bitmap)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * v3.1: 素材の実尺（ms）。同梱 WebP の ANMF チャンクを実測した値
     * （2026-11-15）: 238フレーム×83ms = 19,754ms、anim_idle_main のみ
     * 198フレーム×100ms = 19,800ms。未知の素材は 19,800ms とみなす。
     */
    private fun animDurationMs(resId: Int): Long = when (resId) {
        R.drawable.anim_idle_main -> 19_800L
        // v3.5: ドラッグ専用素材は元の24fps尺のまま（ピンポン化していない）
        R.drawable.anim_drag_grab -> 542L
        R.drawable.anim_drag_move -> 2_708L
        // リリース素材は v3.9.16 版（v3.5.2 の67フレームカット版、
        // 2,791ms）。v3.9.17 で種素材の全125フレーム逆再生構成
        // （5,208ms、subtask 922）へ作り替えたが、本人の実機指摘
        // （逆再生になっていない・大きさが変わった）により
        // v3.9.16 版へ復元した（2026-11-22、subtask 930）。
        R.drawable.anim_drag_release -> 2_791L
        // v3.9.34 (subtask 1461): リリースプールへ追加した3本。
        // 各素材の実尺は仕上げメモの ANMF 実測（tuck2 81フレーム・
        // 3,375ms、tail7 本人カット版 64フレーム・2,667ms、flail6
        // usercut 版 42フレーム・1,750ms）。
        R.drawable.anim_drag_release_tuck2 -> 3_375L
        R.drawable.anim_drag_release_tail7 -> 2_667L
        R.drawable.anim_drag_release_flail6 -> 1_750L
        // v3.9.35 (subtask 1555): リリースプール差し替えで追加した6本。
        // 各素材の実尺は仕上げメモの ANMF 実測（生成版・編集版とも
        // tuck2 81フレーム・3,375ms、tail7 64フレーム・2,667ms、
        // 編集版 flail6 42フレーム・1,750ms、take5 64フレーム・
        // 2,667ms）。上の3本（v3.9.34 版）はプールから外したが、
        // リソースとこの実尺表は互換のため残す。
        R.drawable.anim_drag_release_tuck2_gen -> 3_375L
        R.drawable.anim_drag_release_tail7_gen -> 2_667L
        R.drawable.anim_drag_release_tuck2_edit -> 3_375L
        R.drawable.anim_drag_release_tail7_edit -> 2_667L
        R.drawable.anim_drag_release_flail6_edit -> 1_750L
        R.drawable.anim_drag_release_take5 -> 2_667L
        // v3.9.36 (subtask 1581 工程3): ①方式で使う _pre 3本。
        // 画素は union-fit のみで、尺は _gen 版・take5 版と同一
        // （tuck2 81フレーム・3,375ms、tail7・take5 64フレーム・
        // 2,667ms。再エンコード時のフレーム数で照合済み）。
        R.drawable.anim_drag_release_tuck2_pre -> 3_375L
        R.drawable.anim_drag_release_tail7_pre -> 2_667L
        R.drawable.anim_drag_release_take5_pre -> 2_667L
        // subtask 1619: ④びっくりジャンプ r5 take4 の _pre
        // （64フレーム・2,667ms。尺は生成カット区間と同一）。
        // v4.0.50 (sub 5539): jump4 fix2（192f×42ms=8,064ms、ひろむA採用）。
        R.drawable.anim_drag_release_jump4_pre -> 8_064L
        // v3.9.34 (subtask 1394): 対応待ち専用モーション（前足リーチ
        // takeA、133フレーム×41/42ms = 5,542ms）。
        R.drawable.anim_wait_reach -> 5_542L
        // v3.9.34 (subtask 1412): 待機プールへ追加した前足2本。
        // 各素材の実尺は仕上げメモの ANMF 実測（伸び take1 220フレーム・
        // 9,167ms、ちょいちょい take2 230フレーム・9,583ms）。
        R.drawable.anim_idle_frontpaw_stretch -> 9_167L
        R.drawable.anim_idle_frontpaw_choichoi -> 9_583L
        R.drawable.anim_idle_pawtap -> 9_072L
        // v4.0.49 (sub 5513): 新idle 3本（各214f×42ms=8,988ms）。
        R.drawable.anim_idle_groom -> 8_988L
        R.drawable.anim_idle_sneeze -> 8_988L
        R.drawable.anim_idle_smugwink -> 8_988L
        // v3.9.34 (subtask 1407): タイピング引き直し take2（240フレーム・
        // 10,000ms）へ差し替え。旧版は下の 19,754ms 区分だったが、新版は
        // 10,000ms のためここへ分離する。
        R.drawable.anim_browser_typing -> 10_000L
        // v3.9.17: 旧・到着後ワンショット素材5本は、到着再生の廃止に伴い
        // アイドルプールの短尺バリエーションへ振り分けた（subtask 922）。
        // 由来と作り方は v3.9.16 の等速化（subtask 901）のまま:
        // 耳・見回し・くんくんは種素材のフレーム0〜11を step1・83ms で
        // 逆再生方式に組み直し（25フレーム×83ms = 2,075ms）。
        // しっぽ・前足は subtask 851 の試作2案（24fps相当・総尺2,083ms）
        R.drawable.anim_idle_earalt2, R.drawable.anim_idle_look2,
        R.drawable.anim_idle_sniff2 -> 2_075L
        // v3.5: ブラウザ待機 r2 は末尾カット版のため尺が短い
        R.drawable.anim_browser_wait2 -> 19_422L
        R.drawable.anim_idle_eartilt, R.drawable.anim_idle_yawn,
        R.drawable.anim_idle_earalt, R.drawable.anim_idle_tailtap,
        R.drawable.anim_idle_look, R.drawable.anim_idle_paw,
        R.drawable.anim_idle_tailsway, R.drawable.anim_idle_sniff,
        R.drawable.anim_work_main, R.drawable.anim_work_think,
        R.drawable.anim_work_read, R.drawable.anim_work_check,
        R.drawable.anim_work_scan, R.drawable.anim_work_tap,
        R.drawable.anim_work_focus, R.drawable.anim_work_patapata,
        R.drawable.anim_work_tailgaze,
        R.drawable.anim_msg_normal1, R.drawable.anim_msg_normal2,
        R.drawable.anim_msg_normal3, R.drawable.anim_msg_normal4,
        R.drawable.anim_msg_normal5, R.drawable.anim_msg_normal6,
        R.drawable.anim_msg_normal7, R.drawable.anim_msg_normal8,
        R.drawable.anim_msg_normal9, R.drawable.anim_cat_transfer,
        R.drawable.anim_cat_trivia, R.drawable.anim_cat_departure,
        R.drawable.anim_cat_news, R.drawable.anim_cat_mail,
        R.drawable.anim_cat_battery, R.drawable.anim_cat_delivery,
        R.drawable.anim_cat_cheer, R.drawable.anim_cat_wake,
        R.drawable.anim_cat_visit, R.drawable.anim_cat_visit2,
        R.drawable.anim_cat_spot, R.drawable.anim_cat_browser,
        R.drawable.anim_browser_wait, R.drawable.anim_browser_tap,
        R.drawable.anim_browser_scroll,
        R.drawable.anim_browser_read, R.drawable.anim_browser_swipe -> 19_754L
        else -> 19_800L
    }

    /**
     * v3.1: 再生見張りタイマーを張り直す。表示開始のたびに呼ばれ、
     * 「素材の実尺＋1500ms」後に、世代トークンが現行のままで、かつ対象が
     * 現在表示中レイヤーの drawable と同一なら onAnimFinished を呼んで
     * ローテーションを進行させる。実機では Animatable2 の onAnimationEnd が
     * 発火しないことがあるための保険で、コールバックが正常に届く場合は
     * 進行のたびにこちらが張り直されるため、タイマー側が先に発火することは
     * 原則ない。静止画フォールバック（AnimatedImageDrawable でない場合）は
     * 対象外（従来どおり切替は状態変更時のみ）。
     */
    private fun armAnimWatchdog(drawable: android.graphics.drawable.Drawable, resId: Int) {
        if (drawable !is AnimatedImageDrawable) return
        val token = ++animWatchdogToken
        animWatchdogTarget = drawable
        // v3.9.20 (subtask 945): 離し素材の見張りは、張った時点の離し
        // 再生の世代番号を捕捉し、発火時に現在の再生の世代と一致する
        // 場合だけ進ませる（Codex先生 再レビュー P2-3「見張りは今回の
        // 再生世代に結び付ける」）。世代が進んでいたら、それは前回の
        // 再生に張られた見張りなので、今回の再生の終了として扱わない。
        // 張る側の各経路（ケース1・2のクロスフェード、ケース3の明示
        // リスタート）はいずれも releasePlayDrawable を記録した後に
        // ここへ来るため、捕捉は現在の再生の世代になる。世代の照合を
        // 発火側で閉じるのは、見張り経由の終了（endPlayGen = -1）と
        // コールバック経由の終了を judgeReleaseEnd 側で区別したままに
        // するため（isRunning による古い終了の棄却はコールバック経由
        // だけに適用し、見張りの強制進行は妨げない）。
        val watchdogReleaseGen =
            if (drawable === releasePlayDrawable) releasePlayGeneration else -1
        animWatchdog?.let { handler.removeCallbacks(it) }
        val watchdog = Runnable {
            if (token != animWatchdogToken) return@Runnable
            if (layerViews[currentLayerIdx]?.drawable !== drawable) return@Runnable
            if (watchdogReleaseGen >= 0 &&
                watchdogReleaseGen != releasePlayGeneration
            ) return@Runnable
            onAnimFinished(drawable)
        }
        animWatchdog = watchdog
        handler.postDelayed(watchdog, animDurationMs(resId) + ANIM_WATCHDOG_MARGIN_MS)
    }

    /** v3.1: 見張りタイマーを無効化する（ウィンドウ除去時）。 */
    private fun disarmAnimWatchdog() {
        animWatchdogToken++
        animWatchdog?.let { handler.removeCallbacks(it) }
        animWatchdog = null
        animWatchdogTarget = null
    }

    /**
     * v3.9.20 (subtask 945): 対象素材に張られた見張りタイマーだけを
     * 無効化する。離し再生の復帰時に、その再生へ張られた「旧見張り」を
     * 残さないために使う（Codex先生 再レビュー P2-2）。復帰後も離し
     * 素材は次の素材のデコードが終わるまで現行レイヤーに残るため、
     * 旧見張りが生きていると発火時に現行レイヤーと同一と判定され、
     * 終了済みリリースの終了として通常ローテーションへ入ってしまう。
     * 別の素材へ張られた見張りには触らない。
     */
    private fun disarmAnimWatchdogFor(target: android.graphics.drawable.Drawable) {
        if (animWatchdogTarget !== target) return
        disarmAnimWatchdog()
    }

    /**
     * 表示中の素材が1周再生を終えたときの処理（メインスレッドで実行される）。
     * 終了コールバック経由のほか、v3.1 では見張りタイマー経由でも呼ばれる。
     * v3.9.20 (subtask 939): endPlayGen は終了コールバックが捕捉した離し
     * 再生の世代番号（見張りタイマー経由は -1。離し素材の見張りは、
     * subtask 945 で張った時点の世代との照合を発火側で行うように
     * なったため、ここでは従来どおり -1 のまま）。RELEASE 分岐での
     * 終了の受理条件（現在の再生の素材そのもの＋世代一致）に使う。
     * v3.9.20 (subtask 942): endReceivedAtMs は終了通知を最初に受け取った
     * 時刻（uptimeMillis。見張りタイマー経由など捕捉できない場合は -1）。
     * ケース3の古い終了へのシールドは処理時刻ではなく受取時刻で判定する
     * （Codex先生レビュー P2）。戻り値は「この呼び出しでリリースの終了が
     * 受理され、復帰まで完了したか」で、finishSlideToCorner が遅延終了の
     * 消費判定（二度流し防止）とログの両方に使う（subtask 931 への先生の
     * 改善提案。従来は適用前に同一性だけで「終了済み」と決めていたため、
     * 終了が棄却されても終了済みのログが出ていた）。
     * v3.3: 進行の優先順位は次のとおり。
     * 1. ドラッグ「終わり」フェーズ中なら、ドラッグ前の状態プールへ復帰する。
     * 2. 保留中の目標プールがあれば、それを消費して切り替える
     *    （保留方式の消費点はここだけ。ドラッグ中は消費しない）。
     * 3. それ以外は現在のプール内で次をランダムに選ぶ（プールが1本だけ／
     *    同じ素材が選ばれた場合は先頭から再生し直す）。ドラッグ中
     *    （DRAGGING）もアニメーションは止めないため、このローテーション
     *    は通常どおり回る。
     * 表示中でない素材の終了（フェードで外れた旧素材など）は同一性判定で
     * 無視する。
     * v3.5.1: 終了した素材は finishedDrawable に記録する。ワンショット
     * 素材の最終フレームを保持するためで、pinSettledLayer が再開扱いに
     * して先頭フレームへ戻す不具合（離しモーション末尾のループ見え）を
     * 防ぐ。v3.9.20 (subtask 942): 記録は終了を実際に処理する場合だけに
     * 行う。RELEASE 分岐で棄却した通知では書き換えない（先生 P2 指摘:
     * 棄却する通知を保留や finishedDrawable に入れない）。
     */
    private fun onAnimFinished(
        drawable: android.graphics.drawable.Drawable,
        endPlayGen: Int = -1,
        endReceivedAtMs: Long = -1L
    ): Boolean {
        if (rootView == null) return false
        if (layerViews[currentLayerIdx]?.drawable !== drawable) return false
        // v3.9.20 (subtask 945): 復帰済みの離し素材から遅れて届いた終了
        // 通知は、ここで棄却する。復帰後も次の素材のデコードが終わる
        // まで離し素材は現行レイヤーに残るため、その間の通知を「現在の
        // 表示素材が1周した」と誤認すると、保留消費やプール内
        // ローテーション（承認待ちのような1本プールでは、現行レイヤー
        // の離し素材自体の start()）が誤って走る（Codex先生 再レビュー
        // P2-2）。見張りタイマー経由の発火も同じ経路でここへ来る
        // （復帰時に旧見張りは無効化済みで、これは二重の備え）。
        // dragPhase が RELEASE の間は現在の再生の終了として
        // judgeReleaseEnd が判定するため、このガードは対象外にする
        // （completedReleaseDrawable は新しい再生の開始で解除される）。
        // v3.9.29 レビュー修正 (subtask 1314): 打ち切った素材も同じく
        // 棄却する。失敗復帰で RELEASE を抜けた後、打ち切った旧素材が
        // まだ現行レイヤーに残っていると、遅れて届いた旧通知は
        // judgeReleaseEnd を通らず通常の終了処理へ進み得る（Codex先生
        // レビュー §5.2）。新しい再生が反映されなかった復帰経路では
        // completedReleaseDrawable に旧素材が入らないため、打ち切り
        // 記録（abortedReleaseDrawables）でも照合する。
        if (dragPhase != DragPhase.RELEASE &&
            (drawable === completedReleaseDrawable ||
                abortedReleaseDrawables.contains(drawable))
        ) {
            Log.d(
                "ReleasePlay",
                "late end discarded after recovery gen=$releasePlayGeneration" +
                    " endGen=$endPlayGen" +
                    " at=${SystemClock.uptimeMillis()}"
            )
            return false
        }
        // v3.9.8: スライド移動中は再生終了処理を遅延する（本人の補足
        // 2026-11-20 22:07）。ローテーション・先頭への再生し直し・プール
        // 復帰のどれも移動中には行わず、継続中のアニメーションを途切れ
        // させない。実際の処理は到着後（finishSlideToCorner）に回す。
        if (cornerSlideAnimator != null) {
            // v3.9.20 (subtask 942): 保留する前に、現時点の情報で受理
            // 可否を先行判定する（先生 P2 指摘: 棄却される通知を保留に
            // 入れない）。RELEASE 中に届いた通知のうち、別素材の終了・
            // 世代不一致・ケース3の古い終了は、この時点で棄却が確定
            // しているため保留せず即座に捨てる。受理見込みの通知だけを
            // 保留し、到着後の適用時に改めて判定する（その間に世代が
            // 進んでいたら到着側の判定で棄却される）。
            if (dragPhase == DragPhase.RELEASE &&
                judgeReleaseEnd(
                    drawable, endPlayGen, endReceivedAtMs, "defer-precheck"
                ) != ReleaseEndVerdict.ACCEPT
            ) {
                return false
            }
            deferredFinishedDrawable = drawable
            deferredFinishedPlayGen = endPlayGen
            deferredFinishedReceivedAtMs =
                if (endReceivedAtMs >= 0) endReceivedAtMs
                else SystemClock.uptimeMillis()
            return false
        }
        // 1. 「終わり」素材が終わったら、ドラッグ前の状態
        // （終了時点のフラグで再解決したプール）へ復帰する
        if (dragPhase == DragPhase.RELEASE) {
            // v3.9.20 (subtask 939): 終了の受理条件を厳格化する。従来は
            // dragPhase が RELEASE の間に届いた終了通知を、そのまま
            // 「リリースの終了」として受理していた。しかし
            // playReleaseFromStart は新しい素材のデコード・表示より先に
            // RELEASE を立てるため、その間は旧素材が現行レイヤーに残って
            // おり、旧素材の終了を取り違えるとリリースの途中が飛んで
            // 後続へ急に移る（IME 経由だけ先読みキャッシュが無く、この
            // 隙間に入る。Codex先生の見立て subtask 937 の候補1・2）。
            // 受理条件の判定は judgeReleaseEnd に集約した（subtask 942）。
            if (judgeReleaseEnd(
                    drawable, endPlayGen, endReceivedAtMs, "apply"
                ) != ReleaseEndVerdict.ACCEPT
            ) {
                return false
            }
            Log.d(
                "ReleasePlay",
                "end accepted gen=$releasePlayGeneration endGen=$endPlayGen" +
                    " at=${SystemClock.uptimeMillis()}"
            )
            // v3.5.1: この素材の1周は終わった。最終フレーム保持の対象
            // として記録する（受理した場合だけ。棄却した通知では
            // 書き換えない。subtask 942）
            finishedDrawable = drawable
            // v3.5.5: 終了処理は再生ごとに一度だけ行うための記録
            // （二重発火の棄却は judgeReleaseEnd の DUPLICATE が担う）
            releaseEndHandledFor = drawable
            completeReleaseToStatePool()
            return true
        }
        // v3.5.1: この素材の1周は終わった。最終フレーム保持の対象として記録
        finishedDrawable = drawable
        // 2. 保留の消費
        // v3.9.8: スライド移動中は保留を消費しない（移動中にアニメーション
        // を切り替えないため。到着後に finishSlideToCorner が流す）。
        if (dragPhase == DragPhase.NONE && cornerSlideAnimator == null) {
            var pendingKey = pendingPoolKey
            // v3.8.2: 未解決の承認がある間は承認プールが優先され続ける
            // （仕様書 §59、Codexレビュー第2回 P1）。承認プール以外への
            // 保留は承認開始前の古い行き先なので、ここで消費して承認
            // モーションを途切れさせず、破棄して再解決へ落とす（再解決
            // 結果は承認プール＝現在のプールになるため、そのまま承認
            // プール内のローテーションへ進む）。switchAnimPool 側でも
            // 承認切替時に保留を破棄するが、承認開始と素材終了の順序に
            // 依存しないよう、消費点でも担保する。
            if (pendingKey != null && pendingKey != POOL_KEY_APPROVAL &&
                hasUrgentAttention()
            ) {
                pendingPoolKey = null
                pendingPool = emptyList()
                pendingKey = null
            }
            // v3.9.34 レビュー修正 (subtask 1515、指摘1): 保留の消費時
            // にも最新の状態で再解決し、保留の行き先が最新の解決と
            // 一致する場合だけその行き先へ切り替える。一致しない
            // 場合は保留を最新の解決へ置き換えてから消費する。
            // 従来は、文面ベース対応待ちの失効（グローだけ更新）や、
            // 本文付き #対応待ち での MESSAGE 即時切替の後も古い
            // WAITING 保留が残り、素材終了時にそのまま消費されて、
            // 対応待ちが終わった後や長い吹き出しの表示中に takeA が
            // 始まっていた（先生の JVM 再現2件）。
            if (pendingKey != null) {
                val (freshKey, freshPool) = resolveAnimPool()
                if (freshKey != pendingKey) {
                    pendingKey = freshKey
                    pendingPoolKey = freshKey
                    pendingPool = freshPool
                }
            }
            if (pendingKey != null) {
                val pool = pendingPool
                pendingPoolKey = null
                pendingPool = emptyList()
                if (pendingKey != animPoolKey) {
                    switchAnimPool(pendingKey, pool)
                    return false
                }
            } else {
                // 保険: 保留が無いのに再解決結果が現在と違う場合（想定外の
                // 経路でフラグだけが変わった場合）は従来どおり切り替える
                val (key, pool) = resolveAnimPool()
                if (key != animPoolKey) {
                    switchAnimPool(key, pool)
                    return false
                }
            }
        }
        // 3. 現在のプール内でローテーション
        // v3.5.5: ドラッグ中に離し素材が1周した場合の抑止（レビュー §6.2
        // ケース2）。離し再生中に再び掴んだ状態では、プールが離し素材1本の
        // ため従来はローテーション分岐が start() で先頭へ巻き戻していた。
        // 再掴み中は最終フレームを保持し、離した時点で playReleaseFromStart
        // がフレーム0から再生し直す。
        if (dragPhase == DragPhase.DRAGGING &&
            animPoolKey == POOL_KEY_DRAG_RELEASE
        ) {
            return false
        }
        if (animPool.isEmpty()) return false
        val pool = playableMotions(animPool)
        // 先読み済みの候補があればそれを使う（ランダム性は先読み時点で
        // 確保済み。即時に切り替えられ、デコード待ちで最終フレームに
        // 止まる時間を作らない）
        val prefetched = pendingAssetRes
        if (prefetched != 0 && pendingDrawable != null && pool.contains(prefetched)) {
            showAsset(prefetched, animate = true)
            return false
        }
        val next = pool.random()
        if (next == currentAssetRes) {
            (drawable as? AnimatedImageDrawable)?.start()
            // v3.5.1: 明示的な再生し直しなので最終フレーム保持の対象から外す
            finishedDrawable = null
            // v3.1: 再生し直しも「進行」なので見張りタイマーを張り直す
            armAnimWatchdog(drawable, currentAssetRes)
            return false
        }
        showAsset(next, animate = true)
        return false
    }

    /**
     * v3.9.20 (subtask 942): リリース終了通知の受理可否を判定する
     * （状態は変えない）。subtask 939 で onAnimFinished の RELEASE 分岐に
     * 入れた受理条件をここへ集約し、適用時（onAnimFinished）と、スライド
     * 中の遅延前の先行判定の両方から使う。棄却・重複は ReleasePlay タグ
     * でログに残す（where は呼び出し地点の区別）。
     * 受理条件: (a) 終了したのが現在の再生の素材そのもので、現行レイヤー
     * へ反映済みであること (b) 反映時の世代が現在の再生の世代と一致する
     * こと (c) コールバック経由の場合は、通知が捕捉した世代も現在の再生
     * と一致すること（見張りタイマー経由は、張り直しのたびにトークンで
     * 無効化されるのに加え、離し素材の見張りは張った時点の世代と
     * 現在の再生の世代が一致しない場合は発火側で止めるため、世代が
     * 担保されており、対象外とする）。
     * ケース3（同一インスタンスの stop()→start()）では、停止した前回
     * 再生の終了通知が非同期に混ざり得る。登録し直しを stop() の後に
     * 置くことで旧世代として弾けるのが基本だが、新コールバック側へ
     * 届いた場合に備え、再開直後の窓では受理しない（本物の終了は素材の
     * 実尺が経つまで来ないため、この窓で本物が弾かれることはない）。
     * v3.9.20 (subtask 942): 窓の判定は「通知を処理した時刻」ではなく
     * 「最初に受け取った時刻（endReceivedAtMs）」で行う（Codex先生
     * レビュー P2）。従来はスライド中の通知をシールド判定より先に保留
     * していたため、到着時の処理時刻が受取から大きく遅れると、開始直後
     * に届いた古い終了でも窓を越えて受理され得た。
     */
    private fun judgeReleaseEnd(
        drawable: android.graphics.drawable.Drawable,
        endPlayGen: Int,
        endReceivedAtMs: Long,
        where: String
    ): ReleaseEndVerdict {
        val ownDrawable = drawable === releasePlayDrawable
        val reflectedGenOk = releasePlayDrawable != null &&
            releasePlayDrawableGen == releasePlayGeneration
        val carriedGenOk = endPlayGen < 0 || endPlayGen == releasePlayGeneration
        val judgeAtMs = if (endReceivedAtMs >= 0) endReceivedAtMs
            else SystemClock.uptimeMillis()
        val staleStopEnd = endPlayGen >= 0 && ownDrawable &&
            releasePlaySameInstanceRestart &&
            judgeAtMs - releasePlayStartedAtMs < RELEASE_STALE_END_WINDOW_MS
        // v3.9.20 (subtask 945): 500ms の窓は、アプリ内で保留された通知
        // には効くが、Android 側で配信自体が遅れた通知は窓を越えて
        // 届く（Codex先生 再レビュー P2-3）。同一インスタンス再利用時、
        // 今回の再生がまだ再生中（isRunning）なら、その終了通知は
        // 前回の stop() 由来の古い終了でしかあり得ないため、受取からの
        // 経過時間にかかわらず棄却する。本物の終了は再生が止まって
        // から届くため、この条件で本物が弾かれることはない。見張り
        // タイマー経由（endPlayGen < 0）は、発火時点で再生中でも進行
        // を強制するのが役目なので対象外とする。
        val runningStopEnd = endPlayGen >= 0 && ownDrawable &&
            releasePlaySameInstanceRestart &&
            (drawable as? AnimatedImageDrawable)?.isRunning == true
        if (!ownDrawable || !reflectedGenOk || !carriedGenOk ||
            staleStopEnd || runningStopEnd
        ) {
            Log.d(
                "ReleasePlay",
                "end discarded gen=$releasePlayGeneration" +
                    " endGen=$endPlayGen own=$ownDrawable" +
                    " reflectedGen=$releasePlayDrawableGen" +
                    " staleStop=$staleStopEnd" +
                    " runningStop=$runningStopEnd" +
                    " where=$where" +
                    " at=${SystemClock.uptimeMillis()}"
            )
            return ReleaseEndVerdict.DISCARD
        }
        // v3.5.5: 終了処理は再生ごとに一度だけ行う（終了コールバックと
        // 見張りタイマーの二重発火で復帰が二度走るのを防ぐ）
        if (releaseEndHandledFor === drawable) {
            Log.d(
                "ReleasePlay",
                "end discarded gen=$releasePlayGeneration" +
                    " endGen=$endPlayGen duplicate" +
                    " where=$where" +
                    " at=${SystemClock.uptimeMillis()}"
            )
            return ReleaseEndVerdict.DUPLICATE
        }
        return ReleaseEndVerdict.ACCEPT
    }

    /**
     * v3.9.20 (subtask 942): リリース再生の終了処理の本体。dragPhase を
     * 解除し、終了時点の状態フラグで再解決したプールへ切り替える。
     * onAnimFinished の受理経路と、再生できなかった場合の復帰処理
     * （recoverReleaseWithoutPlayback）で共用する。
     * v3.9.20 (subtask 945): 復帰の後始末もここへ集約する（Codex先生
     * 再レビュー P2-2）。復帰後も離し素材は次の素材のデコードが
     * 終わるまで現行レイヤーに残るため、その間に遅い終了通知や
     * 旧見張りが届くと、通常ローテーションが現行レイヤーの離し素材を
     * 再び start() してしまう。復帰の確定時点で:
     * - この再生に張られた見張りタイマーを無効化する
     * - 終了済みの離し素材として記録し、後から届く通知を
     *   onAnimFinished の通常ローテーションの手前で棄却させる
     * - 反映済み素材の記録を消す（受理対象はもう存在しない。
     *   subtask 942 では recoverReleaseWithoutPlayback 側で消して
     *   いたが、受理経路と後始末を揃えるためこちらへ移した）
     */
    private fun completeReleaseToStatePool() {
        // sub 5548: jump4 の終わりは毛が膨らんだ姿勢から待機へ戻るため、
        // 通常の250msフェードだと「バッ」となる。jump4 の時だけ長めに
        // 重ねる（ReleaseReturnFade）。判定は後始末で消える前に取る。
        val returnFadeMs = ReleaseReturnFade.fadeMs(
            isJump4 = releasePlayRes == R.drawable.anim_drag_release_jump4_pre
        )
        closeReleasePlayback()
        // v3.9.22 (subtask 1050): 保留中の到着リリースがあれば、状態
        // プールへの切り替えより先にそちらを再生する（切り替えは次の
        // リリースの終了まで待つ。到着処理中は到着側の末尾に任せる）。
        if (!arrivalFinishInProgress && tryConsumePendingArrivalRelease()) {
            return
        }
        val (key, pool) = resolveAnimPool()
        pendingPoolKey = null
        pendingPool = emptyList()
        switchAnimPool(key, pool, returnFadeMs)
    }

    /**
     * v3.9.73: リリース再生の後始末（completeReleaseToStatePool から
     * 切り出し、隠す直前の打ち切り finishReleaseForPeek と共用する）。
     * 状態プールへの切り替えと到着リリースの扱いは呼び出し側が決める。
     */
    private fun closeReleasePlayback() {
        // v3.9.20 (subtask 948): 復帰が確定した時点で、到着まで保留した
        // 復帰判定の印は役目を終える
        releaseRecoveryDeferred = false
        val releaseDrawable = releasePlayDrawable
        if (releaseDrawable != null) {
            disarmAnimWatchdogFor(releaseDrawable)
            completedReleaseDrawable = releaseDrawable
            releasePlayDrawable = null
            releasePlayDrawableGen = 0
        }
        dragPhase = DragPhase.NONE
        // v3.9.22 (subtask 1050): 終わったリリースの到着識別子を解く
        currentReleaseArrivalId = 0L
        // v3.6.1: 離しモーションが終わったらアイドル扱いに戻る
        updateTopFade()
    }

    /**
     * v3.9.20 (subtask 942): 現在のリリース世代が「再生できない」または
     * 「完了できない」ことが確定した場合の復帰処理（Codex先生レビュー
     * P1-1／P1-2 で「逃がしは入れるべき」と明言されたもの）。デコード
     * 失敗・静止画フォールバック・保留素材の破棄などでは終了通知も
     * 見張りタイマーも永遠に来ず、dragPhase が RELEASE のまま残って
     * 状態プールの切替が保留され続ける。そうした経路から、まだ同じ
     * 世代のうちに dragPhase を解除し、終了時点の状態でプールを
     * 再解決して戻す。
     */
    private fun recoverReleaseWithoutPlayback(reason: String) {
        if (dragPhase != DragPhase.RELEASE) return
        Log.d(
            "ReleasePlay",
            "recover without playback gen=$releasePlayGeneration" +
                " reason=$reason" +
                " at=${SystemClock.uptimeMillis()}"
        )
        // v3.9.20 (subtask 945): 反映済み素材の記録の解除・終了済み
        // リリースとしての記録・旧見張りの無効化は、受理経路と後始末を
        // 揃えるため completeReleaseToStatePool 側で一括して行う
        completeReleaseToStatePool()
    }

    /**
     * v3.9.20 (subtask 942): リリース再生が「終了通知を永遠に受け取れない」
     * 状態に陥っていないかの保険。遅延素材・遅延終了が消費／破棄される
     * 地点（cancelCornerSlide と finishSlideToCorner の末尾）で呼ぶ。
     * 次のいずれかに当てはまれば、まだ完了できる見込みがあるため何も
     * しない: デコード待ち（完了時に反映か復帰へ進む）、終了通知が
     * 保留に残っている、素材が到着で反映される保留に残っている、
     * 素材が表示中で再生中（終了はこれから来る）。
     * どれにも当てはまらない場合は、素材が破棄されたか、終了通知が
     * どこかで落ちたとみなし、復帰処理へ合流させる。
     */
    private fun ensureReleaseNotStuck(where: String) {
        if (rootView == null || !isOverlayShown) return
        if (dragPhase != DragPhase.RELEASE) return
        val current = releasePlayDrawable ?: return
        if (deferredFinishedDrawable === current) return
        if (deferredCrossfade?.drawable === current) return
        if (layerViews[currentLayerIdx]?.drawable === current) {
            val anim = current as? AnimatedImageDrawable
            if (anim != null && anim.isRunning) return
            // 表示済みだが再生は止まっており、終了処理も走っていない
            // （終了通知が保留の上書き等で落ちた）とみなして復帰する
            // v3.9.20 (subtask 945): この素材は実質的に1周を終えている。
            // 最終フレーム保持を記録せずに復帰すると、復帰後のプール
            // 切替の途中で pinSettledLayer が「止まっているから再開
            // する」と誤認し、フェードの下で旧リリースを start() して
            // 先頭へ巻き戻してしまう（Codex先生 再レビュー P2-1）。
            // 受理経路（onAnimFinished）と揃え、保持と終了処理済みを
            // 記録してから復帰させる。
            finishedDrawable = current
            releaseEndHandledFor = current
            recoverReleaseWithoutPlayback("end lost ($where)")
            return
        }
        // 反映されず、保留にも残っていない = どこかで破棄された
        recoverReleaseWithoutPlayback("discarded ($where)")
    }

    /** 先読みを破棄する（プール切替・ウィンドウ除去時）。 */
    private fun releasePendingDrawable() {
        (pendingDrawable as? AnimatedImageDrawable)?.stop()
        pendingDrawable = null
        pendingAssetRes = 0
    }

    /** 保持している全素材の再生を止める（ウィンドウ除去時）。 */
    private fun stopMascotDrawables() {
        disarmAnimWatchdog()
        // v3.5.1: 停止した素材は「再生終了」ではないため、最終フレーム
        // 保持の記録は解除する（再表示時に pinSettledLayer が再開できる）
        finishedDrawable = null
        for (layer in layerViews) {
            (layer?.drawable as? AnimatedImageDrawable)?.stop()
        }
        releasePendingDrawable()
    }

    /**
     * 指定レイヤーだけを alpha=1 で確定表示し、他方を GONE にする
     * （静止状態の唯一の形）。alpha 衛生（imageAlpha=255、tint/colorFilter の
     * クリア、Drawable alpha=255）もここで毎回明示する。表示側の
     * AnimatedImageDrawable は（再生中でなければ）start、隠す側は stop する。
     * v3.5.1: ただし1周再生を終えた素材（finishedDrawable）は start せず、
     * 最終フレームを保持する（ワンショットの末尾で先頭へ戻さないため）。
     * v2.5.3 の pinSingleLayer を v3.0 でレイヤー番号ベースに一般化したもの。
     */
    private fun pinSettledLayer(layerIdx: Int) {
        // v3.9.29 レビュー修正 (subtask 1314): レイヤーから外れた
        // 打ち切り素材の記録を外す（2レイヤー分だけ保持し、参照を
        // 溜めない）。レイヤー自体が無い（窓の除去直後など）場合も、
        // ここで記録を落としてよい（表示されていない素材は再始動の
        // 対象にならない）。
        if (abortedReleaseDrawables.isNotEmpty()) {
            val onLayers =
                layerViews.mapNotNull { it?.drawable }.toSet()
            abortedReleaseDrawables.retainAll(onLayers)
        }
        val top = layerViews[layerIdx] ?: return
        settledLayerIdx = layerIdx
        top.animate().cancel()
        top.clearAnimation()
        top.alpha = 1f
        top.imageAlpha = 255
        top.imageTintList = null
        top.clearColorFilter()
        top.visibility = View.VISIBLE
        top.drawable?.let {
            it.alpha = 255
            val anim = it as? AnimatedImageDrawable
            if (anim != null && !anim.isRunning) {
                if (anim === finishedDrawable) {
                    // v3.5.1: 1周再生を終えた素材は最終フレームを保持する。
                    // ここで start() すると先頭フレームへ戻り、クロスフェード
                    // の下で「最後に一瞬最初へループした」ように見える
                    // （v3.5 実機の離しモーション末尾の不具合）。見張り
                    // タイマーも張り直さない（進行は onAnimFinished 済み）。
                } else if (abortedReleaseDrawables.contains(anim)) {
                    // v3.9.29 レビュー修正 (subtask 1314): 打ち切った
                    // リリース素材は再始動しない。止まったフレームの
                    // まま保持し、新素材のフェードの下で先頭へ巻き戻る
                    // のを防ぐ（Codex先生レビュー P2）。見張りタイマーも
                    // 張り直さない（打ち切った再生の進行はもう無い）。
                } else {
                    anim.start()
                    // v3.1: settled drawable を（再）開始したら見張りタイマーも張り直す
                    armAnimWatchdog(it, if (layerIdx == currentLayerIdx) currentAssetRes else 0)
                }
            }
        }
        assetsAnimated = top.drawable is AnimatedImageDrawable
        layerViews[1 - layerIdx]?.let { under ->
            under.animate().cancel()
            under.clearAnimation()
            under.alpha = 0f
            under.visibility = View.GONE
            (under.drawable as? AnimatedImageDrawable)?.stop()
        }
    }

    /**
     * 進行中の重ねクロスフェードを終端状態へ固定する。
     * 目標レイヤーの alpha=1 を固定し、旧レイヤーは GONE＋stop する。
     * 正常終了・キャンセル・フォールバックの全経路がここへ合流する
     * （世代番号が古いコールバックは何もしない）。
     * 固定が済んだら次候補の先読みを開始する。
     */
    private fun completeStateFade(gen: Int) {
        if (gen != stateFadeGen || !stateFadeInProgress) return
        val target = stateFadeTargetLayer
        if (target < 0) return
        stateFadeInProgress = false
        stateFadeTargetLayer = -1
        stateFadeAnimator = null
        stateFadeFallback?.let { handler.removeCallbacks(it) }
        stateFadeFallback = null
        pinSettledLayer(target)
        // フェードが畳まれたので、小窓の排除矩形から旧レイヤーを外す。
        fadingOutAssetRes = 0
        // subtask 1746 (1744 指摘): 旧レイヤーを隠したので、判定枠も
        // 現在の素材だけで再計算する（フェード中は fadingOutAssetRes
        // を含めて広げていた分をここで戻す）。
        layoutGestureView()
        // subtask 1581 工程3: 表示素材が非リリースに確定したら、
        // 拡大モードを抜ける（両レイヤーを FIT_CENTER へ戻し、窓を
        // 通常サイズへ戻す。足元が一致する設計のため跳ねない）。
        maybeExitReleaseExpanded()
        layoutAuxiliaryWindows("fadeEnd")
        prefetchNext()
    }

    /**
     * 指定の Drawable を、もう一方のレイヤーへ載せて表示する。
     *
     * 切替方式は「重ねクロスフェード」（本人の希望 2026-11-14 21:42
     * 「ほかのアニメーションに移り変わるときはフェードがいい」「暗転しないで」。
     * v2.5.3 の applyMascotVisualState を v3.0 で任意素材向けに一般化したもの）:
     * - 出ていく側（旧レイヤー）は alpha 1.0 のまま一切フェードせず、下に敷く。
     * - 入ってくる側（新レイヤー）をその上に重ね、alpha 0→1 へ
     *   STATE_FADE_MS（250ms）でフェードインさせる。
     * - 合成 alpha は全区間で 1.0 に保たれるため、暗転も透けも原理的に起きない。
     * - フェード完了時点で旧レイヤーを GONE＋stop し、新レイヤーの alpha=1 を固定。
     * ループの継ぎ目ではなく「素材の切替点」で使うもので、切替は再生終了
     * コールバックか状態変更のタイミングで起きる。
     *
     * 中断安全性（v2.5.1 の教訓）:
     * - 開始時に進行中フェードのアニメーターを cancel する。cancel コールバック
     *   がそのフェードの終端状態を先に固定する（completeStateFade）。
     * - 続いて現在の確定状態（settledLayerIdx の1枚だけ alpha=1、他は GONE）へ
     *   強制固定してから、新しいフェードを始める。
     * - フェード時間＋100ms のフォールバックでも終端固定する。
     * - 切替が高速に連続しても、最後の呼び出しの素材で alpha=1・単一レイヤー
     *   表示に必ず落ち着く。
     * container / wrap の alpha には触らない（出現・消滅フェードは従来どおり別管理）。
     * API 26〜27 の静止画フォールバックでも同じフェードを使う。
     *
     * @param animate false の場合はフェードせず即時に固定する（初回表示用）。
     */
    private fun crossfadeToDrawable(
        drawable: android.graphics.drawable.Drawable,
        resId: Int,
        animate: Boolean = true,
        fadeMs: Long = STATE_FADE_MS
    ) {
        // v3.9.8: スライド移動中のクロスフェード要求は遅延する（本人の
        // 補足 2026-11-20 22:07「継続が途切れないこと」）。到着後に
        // finishSlideToCorner が適用する。新しい要求が来たら古い遅延分は
        // 破棄する（表示されていない Drawable なので stop のみでよい）。
        // v3.9.44 (subtask 2023): ドラッグ由来のリリース切替だけは例外
        // として、グライド中でも即時適用する。本人の実機報告
        // （2026-11-30「リリースモーションが時々到着してから始まって
        // いるように見える。指が離れたらもう始まってていい」）を受けた
        // 修正で、実際に遅れていたのはケース2（デコード完了がグライド
        // 中に届いた場合）。ケース1・3はグライド開始前に切替が済むため
        // 影響しない。線引きは API 34 以上（deferExpansion の旧 OS
        // 線引きと同発想。旧 OS は窓の移動アニメーションを止める公開
        // API が無いため従来どおり遅延する）。安全性の根拠: グライドの
        // 毎フレーム更新は moveOverlayTo → applyWindowGeometry の単一
        // 経路で、拡大中はその時点の logicalX/Y から原点・寸法を算出
        // し直すため、拡大へ突入してもグライドと競合しない。進入時の
        // 旧バッファは既存のリサイズマスク（subtask 1621）が隠す。
        // 即時適用する要求は遅延キューへ積まないため到着時の二重適用
        // は起きない。先に積まれていた遅延分はここで破棄する（到着で
        // 古い切替が後から適用されてリリース表示を上書きしないため。
        // 破棄の作法は従来の遅延分岐と同じ）。
        if (cornerSlideAnimator != null) {
            val dragReleaseImmediate =
                dragPhase == DragPhase.RELEASE && resId in DRAG_RELEASE_POOL &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            deferredCrossfade?.let {
                (it.drawable as? AnimatedImageDrawable)?.stop()
            }
            deferredCrossfade = null
            if (!dragReleaseImmediate) {
                deferredCrossfade =
                    DeferredCrossfade(drawable, resId, animate, fadeMs, animGen)
                return
            }
            Log.d(
                "ReleasePlay",
                "deferred-bypass: apply release crossfade during glide" +
                    " res=$resId"
            )
        }
        // 1) 進行中フェードを畳む（cancel → 終端固定が同期的に走る）
        stateFadeAnimator?.cancel()
        stateFadeAnimator = null
        stateFadeFallback?.let { handler.removeCallbacks(it) }
        stateFadeFallback = null
        // 2) 現在の確定状態へ強制固定する
        pinSettledLayer(settledLayerIdx)
        // v3.9.22 再レビュー修正（subtask 1079、P2・1050）: 終了済み
        // 素材の最終フレーム保持の印（finishedDrawable）は、旧レイヤー
        // の固定（上の pinSettledLayer）が終わるまで保持する。固定より
        // 先に消すと、固定処理が印を失った旧素材を start() してしまい、
        // フェードの下で先頭へ巻き戻る。固定が済んだ時点で、新素材と
        // 同一でない印はここで解除する（先読み・新規デコードの両経路
        // 共通。遅延クロスフェードの場合は適用時にここを通るため、
        // 保留の間も印は保持される）。
        if (finishedDrawable != null && finishedDrawable !== drawable) {
            finishedDrawable = null
        }
        val incomingIdx = 1 - settledLayerIdx
        val incoming = layerViews[incomingIdx] ?: return
        // subtask 1581 工程3修正1 (P2): 入ってくる素材がリリース素材
        // なら、再生ごとの追加変形の初期化をまず行い、拡大モードへ入る
        // （入るのはここ＝旧レイヤーの固定が済んだ後。旧レイヤーの行列も
        // 拡大写像へ切り替える）。初期化は拡大開始とは別で、既に拡大
        // モード中でも毎回行う（再ドラッグ後の次のリリースで揺れ・押下・
        // 解放の変形が残るのを防ぐ）。非リリース素材の場合はここでは
        // 抜けず、フェード完了（completeStateFade）で抜ける。
        if (resId in DRAG_RELEASE_POOL) {
            resetReleaseTransformState()
            enterReleaseExpanded()
        }
        // 3) 新しい素材をもう一方のレイヤーへ載せる（この時点で表示素材として確定）
        incoming.setImageDrawable(drawable)
        layerAssetIds[incomingIdx] = resId
        // subtask 1581 工程3: Drawable の設定と同時に描画行列を適用する
        // （行列は Drawable と対で決まるため、設定と適用の間に描画が
        // 入ると1フレームだけ FIT_CENTER で表示されてしまう）。
        applyLayerMatrix(incoming, resId)
        // フェード完了まで、旧素材の描画・判定用に素材IDを保持する。
        fadingOutAssetRes = currentAssetRes
        currentAssetRes = resId
        currentLayerIdx = incomingIdx
        // デコード失敗から動画素材へ戻る場合、静止画用の上下動を持ち越さない。
        if (drawable is AnimatedImageDrawable && breathingAnimator != null) stopBreathing()
        layoutGestureView()
        if (!animate) {
            fadingOutAssetRes = 0
            pinSettledLayer(incomingIdx)
            // subtask 1746 (1744 指摘): フェードなしの即時固定でも、
            // 旧素材を含めて計算した判定枠を現在の素材だけで計算し直す
            layoutGestureView()
            // subtask 1581 工程3: フェードなしの即時固定でも、表示素材が
            // 非リリースに確定したら拡大モードを抜ける。
            maybeExitReleaseExpanded()
            layoutAuxiliaryWindows("assetSet")
            prefetchNext()
            return
        }
        // 4) 重ねクロスフェード開始: 旧レイヤーは alpha 1 のまま下に残し、
        //    新レイヤーを上へ重ねて 0→1 フェードインさせる
        val gen = ++stateFadeGen
        stateFadeInProgress = true
        stateFadeTargetLayer = incomingIdx
        incoming.bringToFront()
        incoming.clearAnimation()
        incoming.imageAlpha = 255
        incoming.imageTintList = null
        incoming.clearColorFilter()
        drawable.alpha = 255
        (drawable as? AnimatedImageDrawable)?.start()
        // v3.1: 表示開始に合わせて見張りタイマーを張る（終了コールバックが
        // 飛ばなくても実尺＋1500msでローテーションが進行する保険）
        armAnimWatchdog(drawable, resId)
        incoming.alpha = 0f
        incoming.visibility = View.VISIBLE
        val animator = ObjectAnimator.ofFloat(incoming, View.ALPHA, 0f, 1f).apply {
            duration = fadeMs
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) = completeStateFade(gen)
            override fun onAnimationCancel(animation: Animator) = completeStateFade(gen)
        })
        stateFadeAnimator = animator
        animator.start()
        // 5) フォールバック: コールバックが飛ばなくても終端状態へ固定する
        val fallback = Runnable { completeStateFade(gen) }
        stateFadeFallback = fallback
        handler.postDelayed(fallback, fadeMs + 100L)
        // v3.5.7: フェード開始で描画矩形が新旧の和集合へ広がるため、
        // 小窓のアンカーを取り直す
        layoutAuxiliaryWindows("fadeStart")
    }

    /**
     * 現在の表示素材をフェードなしで確定表示し直す（消滅フェードを跨いだ
     * 復帰用。v2.5.1 の pinMascotLayerStates の後継）。レイヤーの alpha 類が
     * 中間値で残らないようにするための張り直し。
     */
    private fun pinCurrentAnimLayer() {
        stateFadeAnimator?.cancel()
        stateFadeAnimator = null
        stateFadeFallback?.let { handler.removeCallbacks(it) }
        stateFadeFallback = null
        stateFadeInProgress = false
        stateFadeTargetLayer = -1
        // v3.5.7: フェードを畳んだので和集合アンカー用の旧素材も破棄する
        fadingOutAssetRes = 0
        pinSettledLayer(currentLayerIdx)
        // subtask 1746 (1744 指摘): 旧レイヤーを隠したので判定枠も再計算する
        layoutGestureView()
        // subtask 1581 工程3: フェードを経ずに固定し直した場合も、
        // 表示素材が非リリースなら拡大モードを抜ける。
        maybeExitReleaseExpanded()
    }

    // ---------- v3.0: ブラウザアクション文の小窓 ----------
    //
    // ブラウザ操作中だけ、キャラの下に「何をしているか」（通知カードの
    // アクション文）を出す小窓。吹き出し（v2.6.2）と同じく本体窓とは別の
    // オーバーレイ窓。本体窓のジオメトリは一切変更しないため、本体は
    // 小窓の表示・消去で動かない。タッチは透過する（FLAG_NOT_TOUCHABLE）。
    // v3.9.10: タップで対象アプリを開けるよう、タッチ透過をやめた
    // （ensureBrowserTextParams／ensureBrowserTextView 参照）。
    // 通常の「処理中」ステータスではこの小窓は出さない（本人の指定）。
    // v3.5.7: 配置は layoutAuxiliaryWindows へ一元化し、アンカーは表示枠
    // ではなくキャラの実描画矩形になった（詳細は同関数のコメント）。

    /** 小窓の表示要否と文面を現在の状態に合わせる。 */
    /** v3.9.6: ブラウザ完了ステータスを小窓に出し、既読化タイマーを張る。 */
    private fun showBrowserCompletionStatus() {
        val n = pendingBrowserCompletionKeys.size
        val text = if (n > 1) {
            "ブラウザ作業が完了しました（${n}件）"
        } else {
            "ブラウザ作業が完了しました"
        }
        // v3.9.22 再レビュー修正（subtask 1079、P2・996/1051）: 完了の
        // 履歴（既読化）と表示用テキストを分ける。抑制中に完了した
        // 場合は表示用テキストを残さず、既読化タイマーだけを進める
        // （復帰時に文面が遅れて出ないようにするため）。
        browserCompletionStatusText = if (suppressed) "" else text
        syncBrowserTextWindow()
        handler.removeCallbacks(browserCompletionReadRunnable)
        handler.postDelayed(browserCompletionReadRunnable, bubbleDurationMsFor(text))
    }

    /** v3.9.6: 表示時間を満了した完了タスクを一括で既読化する（subtask 666）。 */
    private fun markBrowserCompletionsRead() {
        if (pendingBrowserCompletionKeys.isNotEmpty()) {
            Prefs.addReadBrowserTaskIds(this, pendingBrowserCompletionKeys)
            Log.d(
                "BrowserRead",
                "marked read: $pendingBrowserCompletionKeys"
            )
            pendingBrowserCompletionKeys.clear()
        }
        if (browserCompletionStatusText.isNotBlank()) {
            browserCompletionStatusText = ""
            syncBrowserTextWindow()
        }
    }

    private fun syncBrowserTextWindow() {
        // v3.9.6: 完了ステータス表示中はそちらを優先して出す（subtask 666）
        val displayText = if (browserCompletionStatusText.isNotBlank()) {
            browserCompletionStatusText
        } else {
            browserActionText
        }
        // v3.9.22 (subtask 996): アクション文の小窓は短時間表示の期限内
        // だけ出す。完了ステータスは自身の寿命（既読化タイマー）で
        // 表示し続ける。期限切れ後は小窓だけ消え、青グローが残る。
        val peekShowing = browserActive &&
            SystemClock.elapsedRealtime() < browserPeekDeadlineElapsedMs
        val shouldShow = (peekShowing || browserCompletionStatusText.isNotBlank()) &&
            rootView != null && isOverlayShown &&
            !suppressed && !Prefs.isHidden(this) && displayText.isNotBlank()
        if (!shouldShow) {
            // v3.9.15: 小窓が消える時は即時除去ではなくフェードアウトする
            // （subtask 842）。フェード中に再表示が来たら、表示パス側で
            // 世代を進めてフェードを止める。
            hideBrowserTextWindowAnimated()
            return
        }
        // v3.9.15: 消滅フェード中に新しい状態表示が来たら、古い小窓の
        // フェードを止めて不透明に戻す（subtask 842。フェードの除去予約は
        // 世代不一致で無効化される）。
        browserTextFadeGen++
        browserTextFadingOut = false
        browserTextView?.animate()?.cancel()
        browserTextView?.alpha = 1f
        ensureBrowserTextView()
        val view = browserTextView ?: return
        if (view.text.toString() != displayText) {
            view.text = displayText
            measureBrowserText()
        }
        ensureBrowserTextParams()
        // v3.5.7: 配置と付け外しは layoutAuxiliaryWindows へ一元化した
        // （旧 positionBrowserTextWindow は廃止）
        layoutAuxiliaryWindows("browserSync")
    }

    /** 小窓の LayoutParams を用意する（寸法・位置は layoutAuxiliaryWindows が確定する）。 */
    private fun ensureBrowserTextParams() {
        if (browserTextParams != null) return
        browserTextParams = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                // v3.9.10: タップで対象アプリ（Muse）を開けるように
                // するため、タッチ透過（FLAG_NOT_TOUCHABLE）は付けない
                // （本人の希望「ステータスタップでも muse に飛べるように」）。
                // 本体窓と座標基準（実画面）を一致させる
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            useScreenCoordinates()
            alpha = 1f
            windowAnimations = 0
        }
        measureBrowserText()
    }

    private fun ensureBrowserTextView() {
        if (browserTextView != null) return
        browserTextView = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            val padH = dp(10)
            val padV = dp(6)
            setPadding(padH, padV, padH, padV)
            // v3.5: 最大幅を狭めた分、行数は3行まで許して短く折り返す
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            background = GradientDrawable().apply {
                setColor(0xD9262626.toInt())
                cornerRadius = dp(12).toFloat()
            }
            // v3.9.63 (sub 2206): 対象アプリを開く操作は本体のダブルタップに集約する。
        }
    }

    /** アクション文の実寸を測る（最大幅は上限つき）。 */
    private fun measureBrowserText(maxWidthPx: Int = dp(BROWSER_TEXT_MAX_WIDTH_DP)) {
        val view = browserTextView ?: return
        val wSpec = View.MeasureSpec.makeMeasureSpec(
            maxWidthPx.coerceAtLeast(1), View.MeasureSpec.AT_MOST
        )
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(wSpec, hSpec)
        browserTextWidthPx = view.measuredWidth
        browserTextHeightPx = view.measuredHeight
    }

    /** アクション文の小窓を取り外し、状態をリセットする。
     * v3.9.15: 消滅フェードの世代もここで進める（subtask 842）。
     * フェードの終了コールバック／保険の遅延除去は世代不一致で無効化
     * されるため、即時除去の後に古い予約が小窓を触ることはない。 */
    private fun removeBrowserTextWindow() {
        browserTextFadeGen++
        browserTextFadingOut = false
        browserTextView?.let {
            if (browserTextAttached) {
                try {
                    windowManager?.removeView(it)
                } catch (e: Exception) {
                    // v3.6.4: 反映の失敗を記録する（§48）
                    Log.w("AuxLayout", "failed to remove browser status window (removeBrowserTextWindow)", e)
                }
            }
        }
        browserTextAttached = false
        browserTextParams = null
        browserTextView = null
        browserTextWidthPx = 0
        browserTextHeightPx = 0
        browserHeldByLayout = false
        // v3.6.1: ステータス小窓が消えたら半透明化の条件が変わる
        updateTopFade()
    }

    /**
     * v3.9.15: ステータス小窓をフェードアウトしてから取り外す（subtask 842）。
     * ブラウザ状態の終了・完了文の消去・抑制・非表示で小窓が消える時の
     * 共通入口。表示時間の概念はないため、消える判定の直後から
     * STATUS_FADE_OUT_MS（400ms）で透明度を下げ、終わってから除去する。
     * 吹き出しの hideSpeechBubble と同じ世代ガード方式: フェード中に
     * 新しい状態表示が来たら syncBrowserTextWindow 側が世代を進めるため、
     * 終了コールバックと保険の遅延除去はどちらも無効化され、小窓は
     * 消されず不透明に戻る。終了コールバックが飛ばない環境向けに、
     * 遅延除去の保険も同じ世代で予約する（出現トランジションの
     * フォールバックと同じ考え方）。
     * まだ画面に出ていない・ビュー自体が無い場合は即時除去と同じ扱い。
     */
    private fun hideBrowserTextWindowAnimated(durationMs: Long = STATUS_FADE_OUT_MS) {
        val view = browserTextView ?: run {
            removeBrowserTextWindow()
            return
        }
        if (!browserTextAttached) {
            removeBrowserTextWindow()
            return
        }
        browserTextFadingOut = true
        val gen = ++browserTextFadeGen
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .withEndAction {
                // フェード中に新しい状態表示へ差し替わっていたら（世代が
                // 進んでいたら）消さない
                if (gen == browserTextFadeGen && browserTextView === view) {
                    removeBrowserTextWindow()
                }
            }
            .start()
        handler.postDelayed({
            if (gen == browserTextFadeGen && browserTextView === view) {
                removeBrowserTextWindow()
            }
        }, durationMs + 150L)
    }

    // ---------- v2.6: 判定ビュー（表示窓の中の子ビュー） ----------
    //
    // 【設計】v2.5 までは判定専用の別ウィンドウを本体の上に重ねていたが、v2.6 の
    // 単一窓化に伴い、判定ビュー（MascotTouchView、透明な View）を表示窓の子として
    // 同居させた。判定矩形の決め方（素材フレームの不透明ピクセル外接矩形（全フレーム
    // 和集合）を約13%内側へ寄せたものを表示枠に対する割合で持ち、状態（待機/作業中）
    // ごとに切り替える）は従来どおりで、実測値（alpha>10 の和集合、待機 [130,20]-
    // [730,758] / 作業中 [20,22]-[759,707]）を中心基準で 0.87 倍に縮小したものが
    // companion の TOUCH_RECT_* 定数になる（measure_touch_rect.py で再計算）。
    // 配置は窓内座標（吹き出し拡張分＋表示枠内の相対矩形）で計算する。
    // 【仕様変更】単一窓では窓の矩形全体がタッチを受けるため、判定矩形の外側
    // （表示枠の縁の透明余白）のタッチは背面へ抜けず、この窓の中で無視される
    // （コンテナのタッチリスナーが吸収する）。v2.5 までの「余白タップは背面へ
    // 抜ける」挙動は、幽霊化対策（単一窓化）を優先して変更した（仕様書 §25）。

    /** 判定ビューを生成してコンテナの最前面に置く（ジェスチャ判定は従来どおりこのビューが担う）。 */
    private fun setupGestureView(container: FrameLayout) {
        val gesture = MascotTouchView(this).apply {
            // v3.9.63 (sub 2206): 単タップは押し込みだけ。長押しの確定は指を離した時。
            contentDescription = "みゅーちゃん。ダブルタップで通知元アプリを開く。長押しして離すと最小化・復帰。ドラッグで移動、隅フリックで隣の隅へ。ダブルタップ後に上下へスライド、またはピンチでサイズ変更。隅で外向きに払うと端に隠れ、内向きに払うと戻ります。隠れている間もダブルタップで通知元アプリを開き、上下へドラッグ／スワイプすると上隅・下隅へ切り替わります。"
            currentSizeDp = Prefs.effectiveSizeDp(this@MascotService)
            onDoubleTap = {
                // v3.9.75: 隠れたままアプリを開く。v3.9.66 ではここで端から
                // 出していたため、アプリを閉じて戻ると隠れていた所から出て
                // きていた。隠れ状態は Prefs に残っているので、抑制から戻る
                // とき（showOverlay の位置復元）にそのまま隠れた姿で戻る。
                // v3.9.76 (sub 3295): 吹き出し表示中は表示中メッセージ
                // のチャットへ。吹き出しが無い・飛び先が無い場合は
                // openBubbleChat 側で現行の openTargetApp() に倒れる。
                // 承認解除は未表示の承認開始吹き出しを取り下げるため、
                // 解除より先に表示中メッセージを捕まえる（レビュー指摘）
                lastCrossSurfaceTapUpTime = 0L
                lastCrossSurfaceTapSource = ""
                    val target = currentBubbleMessage()
                // v3.9.81 (sub 3357): 承認解除は起動の前面化確認後
                // （開けなかった時に承認表示まで消えないように）
                openBubbleChat(target, "本体ダブルタップ", "body-double-tap-open-chat")
            }
            onTapDiagnostic = { detail, intervalMs ->
                if (intervalMs >= 0L) lastDoubleTapIntervalMs = intervalMs
                recordLaunchDiagnostic("本体タップ判定 $detail")
            }
            onLongPress = { clearBubbleDoubleTapCandidate(); toggleMascotMinimized() }
            // v3.9.97 (sub 3472): 吹き出し表示中の本体単タップを
            // 面またぎ2回タップの1回目として記録する
            onSingleTap = { upTime ->
                if (currentBubbleMessage() != null) {
                    lastCrossSurfaceTapUpTime = upTime
                    lastCrossSurfaceTapSource = "本体"
                    lastCrossSurfaceTapMessageId = currentBubbleMessage()?.id ?: -1L
                }
            }
            onDragStart = { downX ->
                clearBubbleDoubleTapCandidate()
                if (isEdgePeeking) {
                    // v3.9.105 (sub 3487): 上下移動か復帰スワイプかを
                    // 累積移動の主軸で分けるため、開始時に判定を戻す
                    peekDragTotalDx = 0
                    peekDragTotalDy = 0
                    peekDragVertical = null
                } else onDragStarted(downX)
            }
            onDrag = { dx, dy ->
                if (isEdgePeeking) dragPeekVerticallyBy(dx, dy) else dragOverlayBy(dx, dy)
            }
            onDragRelease = { dx, dy, velocity -> finishMascotSwipe(dx, dy, velocity) }
            onDragEnd = {
                if (isEdgePeeking) finishPeekVerticalDrag() else onDragFinished()
            }
            onPressDown = { beginBubbleDoubleTapCandidate(); onPressedDown() }
            onPressUp = { onPressedUp() }
            onPinchSize = { newDp, _, _ ->
                if (!pinchOrResizeActive) {
                    pinchOrResizeActive = true
                    cancelCornerSlide()
                    updateTopFade()
                }
                layoutMascot(newDp)
            }
            onPinchEnd = {
                finishGestureResize()
                pinchOrResizeActive = false
                refreshImeDrivenLayout("resize", force = true)
                updateTopFade()
            }
            onSlideResize = { newDp ->
                if (!pinchOrResizeActive) {
                    pinchOrResizeActive = true
                    cancelCornerSlide()
                    updateTopFade()
                }
                layoutMascot(newDp)
            }
            onSlideResizeEnd = {
                finishGestureResize()
                pinchOrResizeActive = false
                refreshImeDrivenLayout("resize", force = true)
                updateTopFade()
            }
        }
        container.addView(
            gesture,
            FrameLayout.LayoutParams(dp(48), dp(48))
        )
        touchView = gesture
        layoutGestureView()
    }

    /**
     * 判定ビューを表示枠・現在の状態に合わせて窓内に配置する。
     * 窓内座標で計算するため、本体の画面位置には依存しない（サイズ変更・状態切替の
     * たびに applyWindowGeometry 経由でも再計算される。座標はグロー余白
     * （extraLeftPx/extraTopPx）ぶんを加えた窓内座標で、判定矩形の画面上の
     * 位置は余白導入前と一致する）。
     */
    private fun layoutGestureView() {
        val view = touchView ?: return
        val rect = if (isWorkingPool()) {
            floatArrayOf(TOUCH_WORKING_LEFT, TOUCH_WORKING_TOP, TOUCH_WORKING_RIGHT, TOUCH_WORKING_BOTTOM)
        } else {
            floatArrayOf(TOUCH_IDLE_LEFT, TOUCH_IDLE_TOP, TOUCH_IDLE_RIGHT, TOUCH_IDLE_BOTTOM)
        }
        // subtask 1742 (1606 指摘): tailgaze の待機プール移籍（subtask
        // 1736）で、表示中の判定枠は待機枠（左端 0.167）になったが、
        // tailgaze の描画は左端 0.050 まで届くため、見えている耳・頭の
        // 一部が判定外になり入力が親ビューに吸収されていた。tailgaze
        // 表示中だけ、判定枠の左端を描画矩形（VISUAL_BOUNDS の左端）
        // まで広げる。他3辺は待機枠が描画を覆っている（上 0.026<=0.027、
        // 右 0.936>=0.9321、下 0.973>=0.8986）ため変更しない。作業枠
        // （左端 0.026）のときは min のため無変更。拡大モード中は描画が
        // 仮想キャンバス写像（subtask 1581）で通常枠の正規化座標が
        // そのまま対応しないため広げない（拡大を抜ける際に再計算される）。
        // 素材切替のたびに crossfade 側から本関数が呼ばれるため、
        // tailgaze 終了後は自動で元の枠へ戻る。
        // subtask 1746 (1744 指摘): クロスフェード中は旧レイヤーが下に
        // 残って見えているため、フェードアウト中の素材
        // （fadingOutAssetRes）も判定に含める。含めないと、tailgaze
        // から別素材への即時クロスフェードで currentAssetRes が切り
        // 替わった瞬間に枠が基礎枠へ戻り、フェード完了（既定250ms）
        // まで左にはみ出して見える耳・頭が判定外になる。
        // fadingOutAssetRes はクロスフェード開始時に旧素材が入り、
        // 旧レイヤーを隠す経路（completeStateFade／pinCurrentAnim
        // Layer／フェードなしの即時固定）で 0 へ戻され、その直後に
        // 本関数で再計算されるため、フェードが畳まれた時点で枠も
        // 現在の素材だけの形へ戻る。
        val tailgazeVisible = currentAssetRes == R.drawable.anim_work_tailgaze ||
            fadingOutAssetRes == R.drawable.anim_work_tailgaze
        // subtask 1748 (1747 指摘 [P3]): 基礎枠は従来式（subtask 1743
        // 時点）のまま先に確定し、tailgaze で左端を広げるときだけ、
        // 基礎枠の右端を固定して幅を再計算する。1746 では右端の独立
        // 整数化（右端を左端と独立に整数化し、幅を左右座標の差から
        // 算出）を全状態へ適用したため、広げていない通常枠でも
        // サイズによって右端が 1px 外へ広がる差分が出た（例：表示枠
        // 幅 100px・横補正 0 で、待機枠の右端が 92px→93px、作業枠が
        // 96px→97px）。広げた場合に限れば、79px の例でも右端は
        // 基礎枠の 73px に固定され、1746 の修正（縮みの解消）は
        // そのまま保たれる。
        val baseRectLeft = rect[0]
        val baseRectRight = rect[2]
        var tailgazeWidened = false
        if (!releaseExpandedActive && tailgazeVisible) {
            val bounds = VISUAL_BOUNDS[R.drawable.anim_work_tailgaze]
            if (bounds != null && bounds[0] < rect[0]) {
                rect[0] = bounds[0]
                tailgazeWidened = true
            }
        }
        val w = overlayWidthPx()
        val h = overlayHeightPx()
        // Reflect the bounds before adding the display offset, just like the artwork layers.
        val hitLeft = if (artworkMirrored) 1f - rect[2] else rect[0]
        val baseHitLeft = if (artworkMirrored) 1f - baseRectRight else baseRectLeft
        val baseLeftPx = (extraLeftPx() + (baseHitLeft * w + artworkOffsetX)).toInt()
        val baseWidth = ((baseRectRight - baseRectLeft) * w).toInt().coerceAtLeast(1)
        // クランプ上限は窓座標（グロー余白ぶん左へずれた表示枠の右端まで）
        val baseRightPx = baseLeftPx.coerceIn(0, extraLeftPx() + w - baseWidth) + baseWidth
        val frameLeftPx = (extraLeftPx() + (hitLeft * w + artworkOffsetX)).toInt()
        // Tailgaze extends the left edge in the original pose and the right edge when mirrored.
        // v3.9.63 (sub 2206): 画面に残った幅全体を触れる。高さは戻る除外の上限内。
        val peekLeft = cornerIsLeft(edgePeekCorner)
        val peekVisibleWidth = if (isEdgePeeking) edgePeekGeometry(w, h, peekLeft).visibleWidth else 0
        val newWidth = if (isEdgePeeking) {
            peekVisibleWidth + if (peekLeft) extraRightPx() else extraLeftPx()
        } else if (tailgazeWidened) {
            if (artworkMirrored) {
                val frameRightPx = (extraLeftPx() + ((1f - rect[0]) * w + artworkOffsetX)).toInt()
                (frameRightPx - (baseRightPx - baseWidth)).coerceIn(1, w)
            } else {
                (baseRightPx - frameLeftPx).coerceAtLeast(1)
            }
        } else {
            baseWidth
        }
        val normalHeight = ((rect[3] - rect[1]) * h).toInt().coerceAtLeast(1)
        val newHeight = if (isEdgePeeking) minOf(h, dp(EDGE_PEEK_EXCLUSION_HEIGHT_DP))
            else normalHeight
        // subtask 1581 工程3修正1 (P1-1): 拡大モード中は、通常枠で従来
        // どおりクランプした矩形を、拡大窓の座標へ平行移動する。
        // 描画行列と同じ窓原点を使い、画面端の配置補正にも追従する。
        val (newLeft, newTop) = if (isEdgePeeking) {
            val left = if (peekLeft) extraLeftPx() + w - peekVisibleWidth else 0
            val centerY = extraTopPx() + ((rect[1] + rect[3]) * h / 2 + artworkOffsetY).toInt()
            val top = (centerY - extraTopPx() - newHeight / 2).coerceIn(0, h - newHeight)
            val clipLeft = if (peekLeft) w - peekVisibleWidth else 0
            val clipRight = if (peekLeft) w else peekVisibleWidth
            val clip = Rect(clipLeft, top, clipRight, top + newHeight)
            animWrap?.let { if (it.clipBounds != clip) it.clipBounds = clip }
            recordPeekLayout(clip)
            left to (extraTopPx() + top)
        } else if (releaseExpandedActive) {
            val frameW = releaseExpandedFrameW
            val frameH = releaseExpandedFrameH
            // 通常枠での判定矩形（従来どおりのクランプ）
            val baseLeft = (hitLeft * w + artworkOffsetX).toInt()
                .coerceIn(0, w - newWidth)
            val baseTop = (rect[1] * h + artworkOffsetY).toInt()
                .coerceIn(0, h - newHeight)
            val reference = auxLayoutFrameOnScreen()
            val dx = reference.left - releaseExpandedOriginX
            val dy = reference.top - releaseExpandedOriginY
            Pair(
                (baseLeft + dx).coerceIn(0, (frameW - newWidth).coerceAtLeast(0)),
                (baseTop + dy).coerceIn(0, (frameH - newHeight).coerceAtLeast(0))
            )
        } else {
            Pair(
                frameLeftPx.coerceIn(0, extraLeftPx() + w - newWidth),
                (extraTopPx() + (rect[1] * h + artworkOffsetY))
                    .toInt().coerceIn(0, extraTopPx() + h - newHeight)
            )
        }
        val lp = (view.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(dp(48), dp(48))
        // v3.5.5: 矩形が前回と同一なら再設定をスキップする（ドラッグの全 MOVE で
        // applyWindowGeometry 経由で呼ばれるため、無駄なレイアウトを避ける）
        if (lp.width == newWidth && lp.height == newHeight &&
            lp.leftMargin == newLeft && lp.topMargin == newTop &&
            view.layoutParams != null
        ) {
            return
        }
        lp.width = newWidth
        lp.height = newHeight
        lp.leftMargin = newLeft
        lp.topMargin = newTop
        view.layoutParams = lp
        // subtask 1740 (1604 指摘3): 当たり範囲が変わったら除外矩形も
        // 追従させる。待機⇔作業中などの状態切替は、applyWindowGeometry を
        // 経由しない経路（プール切替・素材切替等）でも判定矩形だけが
        // 変わるため、ここからも更新する（内容が同じなら何もしない）。
        // subtask 1768（設計判断 (c)）: LayoutParams を変更した直後の
        // この位置で予約する。同一矩形スキップの早期 return では
        // 予約しない（当たり範囲が変わっていないため）。
        requestGestureExclusionUpdate()
    }

    // 実画面サイズ（ステータスバー・ナビバー込み）。FLAG_LAYOUT_IN_SCREEN と基準を揃える。
    private fun realScreenSize(): Point {
        val point = Point()
        try {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealSize(point)
        } catch (_: Exception) {
        }
        if (point.x <= 0 || point.y <= 0) {
            point.x = resources.displayMetrics.widthPixels
            point.y = resources.displayMetrics.heightPixels
        }
        return point
    }

    private fun screenWidthPx(): Int = realScreenSize().x
    private fun screenHeightPx(): Int = realScreenSize().y

    /**
     * ホームコーナー（既定位置）の X。v3.5: 表示コーナー設定
     * （Prefs.homeCorner）に従う。左系コーナーは左端、右系は右端。
     */
    private fun defaultX(): Int {
        return when (Prefs.homeCorner(this)) {
            Prefs.CORNER_BOTTOM_LEFT, Prefs.CORNER_TOP_LEFT -> dp(8)
            else -> (screenWidthPx() - overlayWidthPx() - dp(8)).coerceAtLeast(0)
        }
    }

    /** ホームコーナーの Y。上系コーナーは上端、下系は下端（従来の余白を維持）。 */
    private fun defaultY(): Int {
        return when (Prefs.homeCorner(this)) {
            Prefs.CORNER_TOP_RIGHT, Prefs.CORNER_TOP_LEFT -> dp(24)
            else -> (screenHeightPx() - overlayHeightPx() - dp(24)).coerceAtLeast(0)
        }
    }

    /**
     * 表示枠の高さ。v2.5.2 から素材が統一キャンバス（780x779）になったため、
     * 表示枠のアスペクト比も素材と同一（779/780）に固定する。両状態で
     * FIT_CENTER 写像が恒等になるため、切替で表示がガタつかない。
     */
    private fun mascotHeightPx(widthPx: Int): Int {
        return (widthPx * 779f / 780f).toInt()
    }

    /**
     * マスコット表示枠の現在の幅・高さ（px）。
     * 表示枠の寸法（baseWidthPx/baseHeightPx、layoutMascot が維持する）を返す。
     * 窓全体の寸法はグロー余白ぶんだけこれより大きい（通常時）。
     * 未初期化時はサイズ設定から推定する。
     */
    private fun overlayWidthPx(): Int =
        baseWidthPx.takeIf { it > 0 } ?: dp(Prefs.effectiveSizeDp(this))

    private fun overlayHeightPx(): Int =
        baseHeightPx.takeIf { it > 0 } ?: mascotHeightPx(overlayWidthPx())

    /** 通常表示枠を基準に、画面内の論理座標を確定する。 */
    private fun setLogicalPosition(x: Int, y: Int) {
        val screen = realScreenSize()
        logicalX = x.coerceIn(0, (screen.x - overlayWidthPx()).coerceAtLeast(0))
        logicalY = y.coerceIn(0, (screen.y - overlayHeightPx()).coerceAtLeast(0))
        positionInitialized = true
    }

    private fun moveOverlayTo(
        x: Int,
        y: Int,
        offsetX: Float = artworkOffsetX,
        offsetY: Float = artworkOffsetY
    ) {
        if (overlayParams == null) return
        setLogicalPosition(x, y)
        if (offsetX != artworkOffsetX || offsetY != artworkOffsetY) {
            applyArtworkOffset(offsetX, offsetY)
        }
        applyWindowGeometry()
    }

    private fun dragOverlayBy(dx: Int, dy: Int) {
        if (overlayParams == null || !positionInitialized) return
        // v3.9.16 (subtask 898): 両軸フリー。初回デルタで軸を固定して他軸を
        // 無視する仕様は廃止し、dx・dy とも常に追随する。dragAxis は離し後の
        // スライド方向のヒントとして、累積移動から決めるだけにする。
        dragTotalDx += dx
        dragTotalDy += dy
        if (dragTotalDx != 0 || dragTotalDy != 0) {
            dragAxis = slideAxisFor(dragTotalDx.toFloat(), dragTotalDy.toFloat())
        }
        val topLeft = cornerPoint(Prefs.CORNER_TOP_LEFT)
        val bottomRight = cornerPoint(Prefs.CORNER_BOTTOM_RIGHT)
        moveOverlayTo(
            (logicalX + dx).coerceIn(topLeft.first, bottomRight.first),
            (logicalY + dy).coerceIn(topLeft.second, bottomRight.second)
        )
    }

    private fun layoutMascot(dpVal: Int) {
        if (mascotStack == null) return
        val corner = currentCorner()
        val displayCorner = corner
        val oldCorner = cornerPoint(displayCorner)
        // 隅でのリサイズはその隅を支点にする。移動が中断された直後は
        // 現在位置を維持し、サイズ確定後の再配置はスライドに任せる。
        val anchored = positionInitialized && dragPhase != DragPhase.DRAGGING &&
            kotlin.math.abs(oldCorner.first - logicalX) <= ARRIVAL_SETTLE_TOLERANCE_PX &&
            kotlin.math.abs(oldCorner.second - logicalY) <= ARRIVAL_SETTLE_TOLERANCE_PX
        val w = dp(dpVal)
        baseWidthPx = w
        baseHeightPx = mascotHeightPx(w)
        updateArtworkEnvelope()
        if (anchored || !isOverlayShown) {
            val (x, y) = artworkOffsetForCorner(corner)
            applyArtworkOffset(x, y)
        }
        touchView?.currentSizeDp = dpVal
        if (positionInitialized) {
            val position = if (anchored) cornerPoint(displayCorner) else logicalX to logicalY
            setLogicalPosition(position.first, position.second)
        }
        syncReleaseExpandedLayout()
    }

    private fun applyMascotSize() {
        if (mascotStack == null) return
        cancelCornerSlide()
        layoutMascot(Prefs.effectiveSizeDp(this))
        if (isOverlayShown && !overlayFadingOut) refreshImeDrivenLayout("size", force = true)
    }

    private fun finishGestureResize() {
        val gesture = touchView ?: return
        Prefs.setMascotSizeDp(this, gesture.currentSizeDp)
        showOperationToast("サイズ: ${gesture.currentSizeDp}dp")
    }

    // ---------- v2.1: プログラムアニメーション ----------

    // v3.0: 旧 setMascotMode（待機/作業中の2値切替）はアニメーションエンジンの
    // プール切替（switchAnimPool / refreshAnimState）に置き換えた。プールが
    // 変わると判定矩形の張り替えと呼吸の組み直しも switchAnimPool 側で行う。
    // 作業中状態の保持・解除タイマーは従来どおり updateWorkingStatus /
    // clearWorkingStatus に一元化されている（失効は v3.9.27 から
    // STATUS_EXPIRY_MS = 約30秒）。

    /**
     * 呼吸ループ: 待機中はゆっくり、作業中は速い小刻みな上下動にする。
     * v2.5: アニメーション素材（API 28以上）使用時は素材自身が動くため、
     * プログラム呼吸は行わない（ラッパーのトランスフォームを初期状態に戻すだけ）。
     * 静止画フォールバック（API 26〜27）でのみ、従来の呼吸・作業中ボブを再生する。
     * v3.0: 「作業中かどうか」はプールキーで判定する（作業中プールのときだけ速い呼吸）。
     */
    private fun startBreathing() {
        val wrap = animWrap ?: return
        if (hopAnimator != null) return
        stopBreathing()
        if (assetsAnimated || layerViews[currentLayerIdx]?.drawable is AnimatedImageDrawable) return
        val working = isWorkingPool()
        val duration = if (working) 550L else 2600L
        val bobPx = if (working) dp(5).toFloat() else dp(3).toFloat()
        val scaleTo = if (working) 1.015f else 1.025f
        val scaleX = ObjectAnimator.ofFloat(wrap, View.SCALE_X, 1f, scaleTo).apply {
            this.duration = duration
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
        }
        val scaleY = ObjectAnimator.ofFloat(wrap, View.SCALE_Y, 1f, scaleTo).apply {
            this.duration = duration
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
        }
        val bob = ObjectAnimator.ofFloat(wrap, View.TRANSLATION_Y, 0f, -bobPx).apply {
            this.duration = duration
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
        }
        breathingAnimator = AnimatorSet().apply {
            playTogether(scaleX, scaleY, bob)
            start()
        }
    }

    private fun stopBreathing() {
        breathingAnimator?.cancel()
        breathingAnimator = null
        animWrap?.let {
            it.scaleX = 1f
            it.scaleY = 1f
            it.translationY = 0f
        }
    }

    /** 拡大モード中に保留されたホップ（subtask 1581 工程3修正1、P2）。 */
    private data class PendingReleaseHop(
        val hop: ValueAnimator,
        val durationMs: Long,
        val browserCompletion: Boolean
    )

    private var pendingReleaseHop: PendingReleaseHop? = null

    /** 保留したホップがあれば再生する（拡大終了時に呼ぶ）。 */
    private fun consumePendingReleaseHop() {
        val pending = pendingReleaseHop ?: return
        pendingReleaseHop = null
        // subtask 1581 工程3修正2 (P2-2): ブラウザ完了ホップは、保留中に
        // 承認待ち等が発生していると古い完了表示を出してしまう。再生時点
        // でも playBrowserCompletion() と同じ開始条件を通し、通らなければ
        // 破棄する（反応ホップには開始条件がないのでそのまま再生する）。
        if (pending.browserCompletion && !canPlayBrowserCompletion()) return
        playHop(pending.hop, pending.durationMs, pending.browserCompletion)
    }

    /**
     * ブラウザ完了ホップを出してよい状態か（subtask 1581 工程3修正2、
     * P2-2）。受付時（playBrowserCompletion）と、保留したホップの消費時
     * （consumePendingReleaseHop）の両方で同じ条件を通す。条件を二か所
     * に直書きすると片方だけ古くなるため、ここに一本化する。
     * v3.9.22 (subtask 987・989): 承認待ちだけでなくブラウザ対応必須が
     * 残っている間も完了ホップは出さない（片方の解決で表示を落とさない
     * ための共通判定）。
     */
    private fun canPlayBrowserCompletion(): Boolean =
        isOverlayShown && !suppressed && !Prefs.isHidden(this) &&
            !hasUrgentAttention() && glowView != null

    /** 通知が届いたときの反応: 呼吸を止めて短く跳ね、終わったら状態に合った呼吸へ戻る。 */
    private fun playReactHop() {
        if (browserCompletionPlaying) return
        playHop(ValueAnimator.ofFloat(0f, dp(14).toFloat(), 0f, dp(8).toFloat(), 0f), 900L)
    }

    private fun playBrowserCompletion() {
        if (!canPlayBrowserCompletion()) return
        playHop(ValueAnimator.ofFloat(0f, 1f), 500L, browserCompletion = true)
    }

    private fun playHop(hop: ValueAnimator, durationMs: Long, browserCompletion: Boolean = false) {
        val wrap = animWrap ?: return
        // subtask 1581 工程3修正1 (P2): リリース拡大中はホップを保留する。
        // ホップは animWrap.scaleY/translationY に作用し、拡大中の行列と
        // 重なる。重ねる仕様は本人確認が必要なため、保留して拡大終了時に
        // 再生する（最新の1件だけを保持する。古い保留は破棄する）。
        // cancelReactHop を呼ばないこと（保留を消してしまうため）。
        if (releaseExpandedActive) {
            pendingReleaseHop = PendingReleaseHop(hop, durationMs, browserCompletion)
            return
        }
        cancelReactHop()
        stopBreathing()
        browserCompletionPlaying = browserCompletion
        if (browserCompletion) refreshEffect()
        var inward = false
        hop.duration = durationMs
        hop.addUpdateListener { animator ->
            if (hopAnimator !== animator) return@addUpdateListener
            val frame = animator.animatedValue as Float
            val rise = if (browserCompletion) {
                val pulse = kotlin.math.sin(frame * Math.PI).toFloat().coerceAtLeast(0f)
                // v3.9.28 レビュー修正（P2-2）: 完了パルスは水色が
                // 実際に表示対象の時だけ描画へ渡す。従来は無条件に
                // renderGlow(pulse) を呼んでいたため、対応待ち（黄）
                // 等が優先表示されている間も黄色の明滅に完了パルスが
                // 混ざっていた。他の色の明滅は各自のアニメーターが
                // 担うので、ここでは渡さない。
                if (effectKind == EFFECT_BROWSER_COMPLETED) {
                    renderGlow(pulse)
                }
                dp(6) * pulse
            } else {
                frame
            }
            inward = inward || cornerIsTop(currentCorner()) || cornerIsTop(slideFinalCorner)
            // 跳ねは全隅で dip 変形（潰れ＋平行移動）にする（subtask 926）。
            // 旧実装は下隅だけ wrap を素の平行移動（translationY = -rise）で
            // 跳ねさせていたが、当時は本体窓＝表示枠のみで上余白が
            // 0（extraTopPx = 0）のため、素材の上側の透明余白だけが頼り
            // だった。グロー余白（半径ぶん）の導入後も、余白は跳躍量の
            // 吸収には使わず dip 方式は不変とする。その余白は実測（VISUAL_BOUNDS）で枠高の 1.8〜2.8%
            // （既定サイズ 180dp で約 3.2〜5.1dp）しかなく、跳躍量 14dp が
            // 頂点で約 9〜11dp 窓の上辺を越えて耳が切れていた（実機報告）。
            // dip 変形は中心基点の scaleY 縮小で素材上端を dip/2 下げ、
            // 符号付きの平行移動 dip/2 と打ち消し合うため、素材上端は
            // 常に余白×(1 - dip/枠高) だけ窓内に残り、どの素材・どの
            // サイズでも切れない。足の浮き上がりは dip 本体（= rise、
            // 上限は枠高の 16%）で従来どおり確保できる。上隅では下へ
            // 沈んで戻り、完了の小さな跳ねもどの隅でも窓内に収まる。
            val height = overlayHeightPx().toFloat()
            val dip = minOf(rise, height * 0.16f)
            wrap.scaleY = 1f - dip / height
            wrap.translationY = if (inward) dip / 2f else -dip / 2f
        }
        hop.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (hopAnimator !== animation) return
                hopAnimator = null
                if (browserCompletion) {
                    browserCompletionPlaying = false
                    refreshEffect()
                }
                startBreathing()
                // v3.9.22 (subtask 1050): ホップが終わったら、保留中の
                // 到着リリースの消費条件が揃ったかもしれないので試す
                tryConsumePendingArrivalRelease()
            }
        })
        hopAnimator = hop
        hop.start()
    }

    /**
     * 進行中のホップだけを止める（保留分は残す。subtask 1581 工程3修正2、
     * P2-1）。ホップは animWrap.scaleY/translationY を更新するため、
     * リリース再生の直前に止めないと、固定行列の外側で縦倍率が変わり
     * 着地位置も動く。resetReleaseTransformState から呼ぶ。
     * hopAnimator を先に null へしてから cancel() するため、終了
     * リスナーは何もしない（呼吸の再開は呼び出し側の流れに任せる）。
     * ホップが動いていない場合は何もしない（呼吸は触らない）。
     * subtask 1581 工程3修正3 (P2): 止めたホップがブラウザ完了用
     * だった場合は、フラグを落として変形を戻した後にグローも再評価
     * する。終了リスナーは hopAnimator の同一性チェックで抜けるため、
     * 自然終了時の refreshEffect() が走らず、放っておくと水色グロー
     * が残る。停止前に browserCompletionPlaying を保存し、停止後に
     * refreshEffect() を呼ぶのは、removeOverlayViewAnimated() の前例
     * と同じ形。refreshEffect() の先頭の分岐は browserCompletionPlaying
     * が false の今は通らないため、ここからの再入はない。
     */
    private fun stopInProgressHop() {
        val hop = hopAnimator ?: return
        val wasCompleting = browserCompletionPlaying
        hopAnimator = null
        browserCompletionPlaying = false
        hop.cancel()
        // animWrap を素の状態へ戻す（ホップの dip 変形を残さない）。
        stopBreathing()
        if (wasCompleting) refreshEffect()
    }

    private fun cancelReactHop() {
        // subtask 1581 工程3修正1 (P2): 保留中のホップも一緒に消す
        // （反応ホップが要らなくなった＝ドラッグ開始・窓の破棄など）。
        // subtask 1581 工程3修正2 (P2-1): 進行中のホップの停止と保留分
        // の破棄は呼び分けられるようにした。保留だけ残したい呼び出し
        // 側は stopInProgressHop() を使うこと。
        pendingReleaseHop = null
        stopInProgressHop()
    }

    /** 上隅の跳ね・伸縮・傾きを合成し、耳が窓の上辺を越えるフレームだけ補正する。 */
    private fun containUpperBounce() {
        val container = artworkContainer ?: return
        val wrap = animWrap ?: return
        val stack = mascotStack ?: return
        // subtask 1581 工程3: 拡大モード中は上部バウンス補正をしない。
        // artworkEnvelope は通常枠の座標で、拡大中のスタック寸法と
        // 合わないため、補正量が誤って出る。enterReleaseExpanded で
        // コンテナの変形は素の状態（scale 1・shift 0）へ戻してある。
        if (releaseExpandedActive) {
            container.scaleY = 1f
            container.translationY = 0f
            return
        }
        val upper = cornerIsTop(currentCorner()) || cornerIsTop(slideFinalCorner) ||
            (dragPhase == DragPhase.DRAGGING && logicalY <= safeAreas().body.top)
        var scale = 1f
        var shift = 0f
        if (upper && container.height > 0 && (!wrap.matrix.isIdentity || !stack.matrix.isIdentity)) {
            val bounds = transformedArtwork
            bounds.set(artworkEnvelope)
            stack.matrix.mapRect(bounds)
            bounds.offset(stack.left.toFloat(), stack.top.toFloat())
            wrap.matrix.mapRect(bounds)
            bounds.offset(wrap.left.toFloat(), wrap.top.toFloat())
            if (bounds.top < 0f) {
                scale = (container.height / bounds.height()).coerceAtMost(1f)
                shift = -bounds.top * scale
            }
        }
        container.scaleY = scale
        container.translationY = shift
    }

    /** 押下: 潰れる（squash）。適用先は素材枠（中の単一 ImageView ごと変形させる）。 */
    private fun onPressedDown() {
        val view = mascotStack ?: return
        view.animate().cancel()
        view.animate().scaleX(1.07f).scaleY(0.92f).setDuration(120L).start()
    }

    /** 解放: 弾んで元に戻る。 */
    private fun onPressedUp() {
        val view = mascotStack ?: return
        view.animate().cancel()
        view.animate().scaleX(1f).scaleY(1f).setDuration(320L)
            .setInterpolator(OvershootInterpolator(2.0f)).start()
    }

    /**
     * ドラッグ開始: 少し大きくして「掴んだ」見た目にする。
     * v3.3〜v3.5: ドラッグ3フェーズの「掴む」として専用素材へ即時切替していた。
     * v3.5.1: 本人の新仕様（2026-11-15 実機テスト後の指示）で変更。ドラッグ
     * 中は専用素材へ切り替えず、その時点で再生中のアニメーションをその
     * まま再生し続け、掴まれている間だけ小さな「ゆらゆら」の揺れ（バネ
     * 追随の回転＋微小な上下動）を付ける。揺れの更新は tickDragTilt が担う。
     * ドラッグが割り込んだ時点で保留中の行き先は破棄する（終了時に
     * その時点の状態で解決し直すため、古い保留は意味を持たない）。
     */
    private fun onDragStarted(downX: Float, fromBubble: Boolean = false) {
        val view = mascotStack ?: return
        dragStartedAtPeekCorner = settledPeekCorner(downX, fromBubble)
        view.animate().cancel()
        view.animate().scaleX(1.06f).scaleY(1.06f).setDuration(150L).start()
        dragPhase = DragPhase.DRAGGING
        // v3.9.22 (subtask 1050): 掴み直したら到着リリースの保留は破棄する
        pendingArrivalRelease = null
        // subtask 1581 工程3修正2 (P2-2): 掴み直したら保留中のホップも
        // 破棄する（修正1のコメントに書いた仕様を明示的に実装する。
        // 進行中のホップも止める）。古い保留を残すと、拡大終了時に
        // 掴み直し前のホップが再生されてしまう。
        cancelReactHop()
        // v3.6.1: 操作中は不透明へ戻す
        updateTopFade()
        // v3.5.9: 前回ドラッグのリリース速度が残っていたら捨てる（防御）
        lastDragVelocityValid = false
        // v3.9.16 (subtask 898): 前回スライドの軸の引き継ぎは廃止。
        // dragAxis はこのドラッグの累積移動から決め直す。
        dragAxis = null
        dragTotalDx = 0
        dragTotalDy = 0
        cancelCornerSlide()
        layoutAuxiliaryWindows("drag-start")
        dragSwayPhaseRad = 0f
        pendingPoolKey = null
        pendingPool = emptyList()
        // v3.5.2: 離した瞬間の切替にデコード待ちを挟まないよう、離し素材を
        // ドラッグ開始の時点で先行デコードしておく
        prefetchReleaseDrawable()
        startDragTiltLoop()
    }

    /**
     * v3.9.27 レビュー修正（subtask 1264、継続P2）: 先行デコードの
     * 完了を待つ側（playReleaseFromStart のケース2）の一覧。メイン
     * スレッドだけで触る。先行デコードが進行中のまま到着すると、
     * 従来は到着側が同じ素材へ2回目のデコードを発行していた
     * （IME到着時の二重デコード）。到着側は新規デコードを発行せず、
     * 先行デコードの結果をここで受け取る。
     */
    private val releasePrefetchWaiters =
        mutableListOf<(android.graphics.drawable.Drawable?) -> Unit>()

    private fun drainReleasePrefetchWaiters(
        drawable: android.graphics.drawable.Drawable?
    ) {
        if (releasePrefetchWaiters.isEmpty()) return
        val waiters = releasePrefetchWaiters.toList()
        releasePrefetchWaiters.clear()
        for (waiter in waiters) waiter(drawable)
    }

    /** v3.5.2: 離し素材の先行デコード（未保持・デコード中でなければ開始）。
     *  v3.9.34 (subtask 1461): リリースプールから今回の1本をランダムに
     *  選び、その素材を先読みする。選んだ素材は releasePrefetchRes に
     *  記録し、キャッシュへ入れる時に releaseDrawableCacheRes へ引き継ぐ
     *  （再生側はこの記録で尺・描画矩形を引く）。 */
    private fun prefetchReleaseDrawable() {
        if (!assetsAnimated) return
        if (releaseDrawableCache != null || releaseDecodeInFlight) return
        if (DRAG_RELEASE_POOL.isEmpty()) return
        val res = DRAG_RELEASE_POOL.random()
        releasePrefetchRes = res
        releaseDecodeInFlight = true
        requestDecode(res, { drawable ->
            releaseDecodeInFlight = false
            // v3.9.34 レビュー第2回修正（指摘3）: このデコードがケース3
            // で消費済みの選択と一致する場合は、結果をキャッシュへ残さ
            // ない（抽選は再生に使われているため、次のドラッグでは
            // 抽選し直す）。記録はこのデコードの完了で役目を終えるため、
            // 成否によらずここで下ろす。待ち側（ケース2）へ渡す経路は
            // そのまま再生に使うため対象外とし、記録だけ下ろす。
            val consumedByCase3 = res == releaseCase3ConsumedRes
            releaseCase3ConsumedRes = 0
            // v3.9.27 レビュー修正（subtask 1264、継続P2）: 到着側が
            // このデコードを待っている場合は、結果をそちらへ渡す
            // （キャッシュには入れない。到着側が再生に使うため）。
            if (releasePrefetchWaiters.isNotEmpty()) {
                drainReleasePrefetchWaiters(drawable)
                return@requestDecode
            }
            if (consumedByCase3) {
                (drawable as? AnimatedImageDrawable)?.stop()
                Log.d(
                    "ReleasePlay",
                    "prefetch result dropped: selection consumed by case3" +
                        " res=$res" +
                        " at=${SystemClock.uptimeMillis()}"
                )
                return@requestDecode
            }
            // v3.9.20 (subtask 942): 静止画フォールバックはキャッシュ
            // しない（ケース1で使うと終了通知が来ず RELEASE が残る。
            // Codex先生レビュー P1-1）。離した時点ではケース2へ進み、
            // そちらの静止画検出で復帰処理へ合流する
            if (drawable !is AnimatedImageDrawable) return@requestDecode
            // v3.5.5: デコード結果は常に新規インスタンスであり、表示中の
            // インスタンスとは別物。離し素材の表示中に先読みした場合も
            // 保持する（旧実装は表示中だと破棄していたため、離し再生中の
            // 再掴み→再リリースで「フレーム0から再生できる新インスタンス」が
            // 手元に無い状態になっていた。レビュー §6.2 ケース3）。
            if (releaseDrawableCache == null) {
                releaseDrawableCache = drawable
                releaseDrawableCacheRes = res
            } else {
                (drawable as? AnimatedImageDrawable)?.stop()
            }
        }, {
            // v3.9.20 (subtask 942): 失敗が無言で消えると
            // releaseDecodeInFlight が立ったままになり、以後の先読みが
            // 止まってしまうため、失敗通知で必ず戻す
            releaseDecodeInFlight = false
            // v3.9.34 レビュー第2回修正（指摘3）: 消費記録はこのデコード
            // の成否によらず下ろす（成功側と同じ）
            releaseCase3ConsumedRes = 0
            // v3.9.27 レビュー修正（subtask 1264）: 待っている到着側
            // へも失敗（null）を伝える
            drainReleasePrefetchWaiters(null)
        })
    }

    /**
     * ドラッグ終了: 「終わり」フェーズ。
     * v3.5.1: 本人の新仕様。手を離した瞬間に、保留方式の例外として即時に
     * 「終わり」素材（anim_drag_release。中盤に目を見開いたかわいい顔が
     * 入っている）へクロスフェードで切り替えて1回だけ再生し、再生終了
     * （onAnimFinished の RELEASE 分岐）でドラッグ前の状態（終了時点の
     * 状態フラグで再解決したプール）へ戻る。切替は指を離した瞬間に
     * 入れる（実機では反応のラグが気になったため、再生終了待ちはしない）。
     * 静止画フォールバック（API 26〜27）では再生終了イベントが来ないため
     * 即時に復帰する。揺れのバネ復帰と位置保存は即時に行う。
     */
    // v3.9.63 (sub 2206): 本体と吹き出しで端隠し・復帰の判定を共用する。
    private fun isPeekCorner(corner: Int): Boolean =
        corner in Prefs.CORNER_BOTTOM_RIGHT..Prefs.CORNER_TOP_LEFT

    private fun settledPeekCorner(downX: Float, fromBubble: Boolean = false): Int {
        // Only a drag initiated inside the screen at (or arriving at) a corner can hide the mascot.
        // v3.9.72: 隅へ滑り込んでいる途中や、数dpずれて止まっているときも隅にいる扱いにする
        // （豆粒で払い直すと「掴んだだけ」になっていた）。
        val sliding = cornerSlideAnimator != null
        val corner = if (sliding && !slideTemporary && isPeekCorner(slideFinalCorner)) {
            slideFinalCorner
        } else currentCorner()
        val (cornerX, cornerY) = cornerPoint(corner)
        val tolerance = dp(if (sliding) EDGE_PEEK_ARRIVING_TOLERANCE_DP else EDGE_PEEK_SETTLED_TOLERANCE_DP)
        val insetFromEdge = dp(1)
        return if (isPeekCorner(corner) &&
            (!fromBubble || cornerIsTop(corner)) &&
            downX >= insetFromEdge && downX < screenWidthPx() - insetFromEdge &&
            kotlin.math.abs(logicalX - cornerX) <= tolerance &&
            kotlin.math.abs(logicalY - cornerY) <= tolerance
        ) corner else -1
    }

    private fun tryShortEdgePeek(
        corner: Int,
        dx: Float,
        dy: Float,
        elapsedMs: Long,
        flickVelocity: Pair<Float, Float>,
        longDragVelocity: Pair<Float, Float>?
    ): Boolean {
        val nearest = nearestTravelCorner()
        val startedSettled = isPeekCorner(corner)
        val outwardSign = if (cornerIsLeft(if (startedSettled) corner else nearest)) -1 else 1
        val density = resources.displayMetrics.density
        val outward = dx * outwardSign / density
        val vertical = kotlin.math.abs(dy) / density
        val speed = flickVelocity.first * outwardSign / density
        val failure = shortOutwardPeekFlickFailure(
            startedSettled, nearest == corner, outward, vertical,
            speed, flickVelocity.second / density, elapsedMs
        )
        val hidden = failure == null || shouldHideAfterLongDrag(dragStartedAtPeekCorner, longDragVelocity)
        val result = if (hidden) "隠す処理を実行" else "不発（${checkNotNull(failure).label}）"
        val settled = if (startedSettled) "はい" else "いいえ"
        val diagnostic = "外向き ${outward.roundToInt()}dp・${elapsedMs}ms・速さ ${speed.roundToInt()}dp/s・" +
            "縦 ${vertical.roundToInt()}dp・開始 隅に静止=$settled → $result"
        if (diagnostic != lastCornerReleaseDiagnostic) {
            lastCornerReleaseDiagnostic = diagnostic
            Prefs.setEdgePeekDiagnostic(this, Prefs.KEY_CORNER_RELEASE_DIAGNOSTIC, diagnostic)
        }
        if (failure != null) return false
        enterEdgePeek(corner)
        return true
    }

    private fun shouldHideAfterLongDrag(corner: Int, velocity: Pair<Float, Float>?): Boolean {
        if (!isPeekCorner(corner) || velocity == null || nearestTravelCorner() != corner) return false
        val (vx, vy) = velocity
        val outward = if (cornerIsLeft(corner)) -vx else vx
        return outward >= dp(EDGE_PEEK_SPEED_DP_PER_SEC) &&
            outward >= kotlin.math.abs(vy) * EDGE_PEEK_HIDE_AXIS_RATIO
    }

    private fun recordPeekLayout(clip: Rect) {
        if (appliedPeekWindow.isEmpty) return
        val screenWidth = screenWidthPx()
        val sizeDp = touchView?.currentSizeDp ?: Prefs.effectiveSizeDp(this)
        val mirrored = if (artworkMirrored) "はい" else "いいえ"
        val clipOriginX = appliedPeekWindow.left + extraLeftPx()
        val visibleWidth = (minOf(appliedPeekWindow.right, screenWidth, clipOriginX + clip.right) -
            maxOf(appliedPeekWindow.left, 0, clipOriginX + clip.left)).coerceAtLeast(0)
        val safe = safeAreas().body
        val diagnostic = "ひょっこり：窓 x=${appliedPeekWindow.left}〜${appliedPeekWindow.right}px／画面幅 ${screenWidth}px、" +
            "安全領域 x=${safe.left}〜${safe.right}px、帯基準 x=${safeAreas().peek.left}〜${safeAreas().peek.right}px、" +
            "見える幅 ${visibleWidth}px、窓の高さ ${appliedPeekWindow.height()}px、" +
            "切り取り [${clip.left},${clip.top},${clip.right},${clip.bottom}]、" +
            "表示サイズ ${sizeDp}dp、反転 $mirrored、$lastBoundsDiagnostic"
        if (diagnostic != lastPeekLayoutDiagnostic) {
            lastPeekLayoutDiagnostic = diagnostic
            Prefs.setEdgePeekDiagnostic(this, Prefs.KEY_PEEK_LAYOUT_DIAGNOSTIC, diagnostic)
        }
    }

    private fun edgePeekBodyX(): Int {
        if (!isEdgePeeking) return logicalX
        val left = cornerIsLeft(edgePeekCorner)
        val width = overlayWidthPx()
        // v3.9.78 (sub 3328): 通常の隅配置（cornerPoint）は安全領域の
        // 左右インセットを避けるのに、隠れ配置だけ画面物理端基準
        // だった。横画面でナビバー／カットアウトのインセットがある側
        // では見える帯がその下に潜り、縦画面より切れて見えた。
        // 帯の端を安全領域の端へ合わせて、縦横で同じ割合で覗かせる。
        val safe = safeAreas().peek
        return edgePeekGeometry(width, overlayHeightPx(), left)
            .bodyX(safe.left, safe.right, width, left)
    }

    /** v3.9.105 (sub 3487): 端隠れで上下に動ける範囲（本体上端のY）。 */
    private fun edgePeekYRange(): IntRange {
        // 復帰後も本体安全領域の外へ出ないよう body 基準にする
        val safe = safeAreas().body
        val safeBottom = minOf(safe.bottom, screenHeightPx() - bottomGestureInsetPx)
        val top = safe.top.coerceAtLeast(0)
        val bottom = (safeBottom - dp(EDGE_PEEK_BOTTOM_MARGIN_DP) - overlayHeightPx())
            .coerceAtLeast(top)
        return top..bottom
    }

    private fun edgePeekBodyY(): Int {
        if (!isEdgePeeking) return logicalY
        // v3.9.105 (sub 3487): 上下移動で決めた位置（比率保存）を優先する。
        // 未設定の間は従来どおり隅の既定位置。
        if (peekYRatio == -2f) peekYRatio = Prefs.edgePeekYRatio(this)
        val ratio = peekYRatio
        val range = edgePeekYRange()
        if (ratio >= 0f) {
            return (range.first + (range.last - range.first) * ratio).toInt()
                .coerceIn(range.first, range.last)
        }
        if (cornerIsTop(edgePeekCorner)) return logicalY
        return minOf(logicalY, range.last).coerceAtLeast(0)
    }

    /**
     * v3.9.105 (sub 3487): 端隠れ中のドラッグ。累積移動が24dpを超えた
     * 時点で主軸を一度だけ決め、縦主体なら上下移動、横主体なら
     * 従来どおり離した時の内向きスワイプ復帰判定へ回す。
     */
    private fun dragPeekVerticallyBy(dx: Int, dy: Int) {
        peekDragTotalDx += dx
        peekDragTotalDy += dy
        if (peekDragVertical == null) {
            val threshold = dp(EDGE_PEEK_RESTORE_DISTANCE_DP)
            // 斜め操作で誤判定しないよう主軸に1.5倍の余裕が付くまで待つ
            val adx = kotlin.math.abs(peekDragTotalDx)
            val ady = kotlin.math.abs(peekDragTotalDy)
            if (maxOf(adx, ady) < threshold) return
            if (ady > adx * 3 / 2) peekDragVertical = true
            else if (adx > ady * 3 / 2) peekDragVertical = false
            else return
            if (peekDragVertical != true) return
            applyPeekY(edgePeekBodyY() + peekDragTotalDy)
            return
        }
        if (peekDragVertical == true) applyPeekY(edgePeekBodyY() + dy)
    }

    private fun applyPeekY(y: Int) {
        val range = edgePeekYRange()
        val clamped = y.coerceIn(range.first, range.last)
        val span = (range.last - range.first).coerceAtLeast(1)
        peekYRatio = (clamped - range.first).toFloat() / span
        // 復帰した時に同じ高さへ出るよう論理位置も合わせる
        logicalY = clamped
        applyWindowGeometry()
    }

    private fun finishPeekVerticalDrag(
        dx: Float = peekDragTotalDx.toFloat(),
        dy: Float = peekDragTotalDy.toFloat(),
        vx: Float = 0f,
        vy: Float = 0f
    ) {
        if (peekDragVertical == true) {
            // v3.9.106: 隠れていない時と同じく上隅・下隅だけに吸着する。
            // v3.9.107 (sub 3496): 縦スワイプ（フリック）は移動方向・速度で
            // 行き先を決める。中心位置だけで決めると、下隅から上へ払っても
            // 中心が下半分のままで下隅へ戻り「スワイプで上下いかない」になる。
            // 方向が弱いドラッグだけ従来どおり中心が近い隅へ吸着する。
            val centerY = edgePeekBodyY() + overlayHeightPx() / 2
            val fastVertical = kotlin.math.abs(vy) >= dp(VERTICAL_SWIPE_SPEED_DP_PER_SEC) &&
                kotlin.math.abs(vy) > kotlin.math.abs(vx)
            val farVertical = kotlin.math.abs(dy) > kotlin.math.abs(dx) &&
                (kotlin.math.abs(dy) >= dp(48) ||
                    (kotlin.math.abs(dy) >= dp(EDGE_PEEK_RESTORE_DISTANCE_DP) &&
                        vy * dy > 0f &&
                        kotlin.math.abs(vy) >= dp(200)))
            val toTop = when {
                fastVertical -> vy < 0f
                farVertical -> dy < 0f
                else -> centerY <= screenHeightPx() / 2
            }
            val reason = when {
                fastVertical -> "縦スワイプ速度"
                farVertical -> "縦スワイプ距離"
                else -> "中心位置"
            }
            val target = cornerOf(cornerIsLeft(edgePeekCorner), toTop)
            edgePeekCorner = target
            cornerId = target
            Prefs.setCornerId(this, target)
            Prefs.setEdgePeekCorner(this, target)
            peekYRatio = -1f
            Prefs.clearEdgePeekYRatio(this)
            logicalY = cornerPoint(target).second
            val (offsetX, offsetY) = artworkOffsetForCorner(target)
            applyArtworkOffset(offsetX, offsetY)
            applyWindowGeometry()
            recordBubbleTapDiagnostic(
                "端隠れ上下移動 dx=${dx.toInt()} dy=${dy.toInt()} " +
                    "vx=${vx.toInt()} vy=${vy.toInt()} 判定=$reason " +
                    "隅吸着=${if (toTop) "上" else "下"} y=${edgePeekBodyY()}"
            )
        }
        peekDragTotalDx = 0
        peekDragTotalDy = 0
        peekDragVertical = null
    }

    private fun finishMascotSwipe(
        dx: Float, dy: Float, velocity: Pair<Float, Float>?,
        fromBubble: Boolean = false
    ) {
        val (vx, vy) = velocity ?: (0f to 0f)
        if (isEdgePeeking) {
            // v3.9.105 (sub 3487): 縦主体のドラッグは上下移動として
            // 確定し、内向き成分があっても復帰させない
            // v3.9.107 (sub 3496): 縦スワイプは距離24dp以上、または
            // 速い縦速度でも成立させる。主軸の余裕は1.5倍から「縦が横より
            // 大きい」へ緩める（内向き復帰は横優位が条件なので競合しない）。
            // 吹き出し上の縦スワイプも同じ経路で上下の隅へ行く。
            val verticalSwipe = kotlin.math.abs(dy) > kotlin.math.abs(dx) &&
                (kotlin.math.abs(dy) >= dp(EDGE_PEEK_RESTORE_DISTANCE_DP) ||
                    (kotlin.math.abs(vy) >= dp(VERTICAL_SWIPE_SPEED_DP_PER_SEC) &&
                        kotlin.math.abs(vy) > kotlin.math.abs(vx)))
            if ((!fromBubble && peekDragVertical == true) || verticalSwipe) {
                if (peekDragVertical == null && !fromBubble) {
                    applyPeekY(edgePeekBodyY() + dy.toInt())
                }
                peekDragVertical = true
                finishPeekVerticalDrag(dx, dy, vx, vy)
                return
            }
            if (fromBubble) {
                // 本体ドラッグの残留ラッチで吹き出し復帰を食わない
                peekDragTotalDx = 0
                peekDragTotalDy = 0
                peekDragVertical = null
            } else {
                finishPeekVerticalDrag(dx, dy, vx, vy)
            }
            if (kotlin.math.abs(dy) > kotlin.math.abs(dx)) {
                recordBubbleTapDiagnostic(
                    "縦スワイプ不成立 dx=${dx.toInt()} dy=${dy.toInt()} " +
                        "vx=${vx.toInt()} vy=${vy.toInt()} " +
                        "理由=距離${dp(EDGE_PEEK_RESTORE_DISTANCE_DP)}px未満かつ速度不足"
                )
            }
            val inward = if (cornerIsLeft(edgePeekCorner)) 1 else -1
            val farEnough = dx * inward >= dp(EDGE_PEEK_RESTORE_DISTANCE_DP) &&
                kotlin.math.abs(dx) > kotlin.math.abs(dy)
            val fastEnough = vx * inward >= dp(EDGE_PEEK_SPEED_DP_PER_SEC) &&
                kotlin.math.abs(vx) > kotlin.math.abs(vy)
            if (farEnough || fastEnough) {
                recordBubbleTapDiagnostic(
                    "内向きスワイプで復帰 dx=${dx.toInt()} dy=${dy.toInt()} " +
                        "vx=${vx.toInt()} vy=${vy.toInt()}"
                )
                setEdgePeek(-1)
            } else {
                recordBubbleTapDiagnostic(
                    "復帰スワイプ不成立 dx=${dx.toInt()} dy=${dy.toInt()} " +
                        "vx=${vx.toInt()} vy=${vy.toInt()}"
                )
            }
            return
        }
        lastDragVelocityValid = velocity != null
        lastDragVelocityX = vx
        lastDragVelocityY = vy
        onDragFinished()
    }

    private fun setEdgePeek(corner: Int) {
        val anchor = if (isPeekCorner(corner)) corner else edgePeekCorner
        if (!isPeekCorner(anchor)) return
        // v3.9.105 (sub 3487): 復帰Yは隠れ状態を消す前に比率から計算する。
        // 新しく隠す時は隅から始めるため旧比率は捨てる（再起動で
        // 隠れ状態を復元する経路ではここを通らないので高さは保たれる）
        val restoreY = if (corner < 0 && isEdgePeeking) edgePeekBodyY() else null
        if (corner >= 0) {
            peekYRatio = -1f
            Prefs.clearEdgePeekYRatio(this)
        }
        // v3.9.78 (sub 3328): 隠れる／復帰する動きで保留中の単タップ
        // 展開予約を残さない（復帰スワイプの後に展開が遅れて発火
        // しないように）
        cancelPendingBubbleSingleTap()
        cancelCornerSlide()
        edgePeekCorner = corner
        cornerId = anchor
        Prefs.setCornerId(this, anchor)
        Prefs.setEdgePeekCorner(this, corner)
        val (x, cornerY) = cornerPoint(anchor)
        // v3.9.105 (sub 3487): 復帰時は上下移動で決めた高さのまま出る
        val y = restoreY ?: cornerY
        val (offsetX, offsetY) = artworkOffsetForCorner(anchor)
        moveOverlayTo(x, y, offsetX, offsetY)
        updateTopFade()
    }

    private fun enterEdgePeek(corner: Int) {
        dragStartedAtPeekCorner = -1
        dragAxis = null
        pendingPoolKey = null
        pendingPool = emptyList()
        stopDragTiltLoop()
        mascotStack?.let {
            it.animate().cancel()
            it.scaleX = 1f
            it.scaleY = 1f
        }
        // v3.9.73: リリース中に隠すと、隠れたあともリリース素材が通常の窓で
        // 最後まで流れ、縮んで見えていた（refreshAnimState は行き先を
        // 「保留」に入れるだけで、リリース素材の終わりまで切り替わらず、
        // completeReleaseToStatePool の後始末も通らなかった）。
        // 順番は「リリースを終わらせて状態プールへ切り替える → 窓を通常へ
        // 戻す → 隠す」。リリース素材は拡大枠の行列でしか正しい大きさに
        // ならないため、窓を戻す前に画面から外す。
        // 再び掴んでから払った場合（DRAGGING のままプールがリリース）も
        // 同じ扱いにする。
        if (dragPhase == DragPhase.RELEASE || animPoolKey == POOL_KEY_DRAG_RELEASE) {
            finishReleaseForPeek()
        } else {
            // リリースは終わっているが、状態素材へのフェードの下にまだ
            // リリース素材が残っている場合の分（リリース中でなければ何もしない）
            hideReleaseFramesForPeek()
        }
        exitReleaseExpanded()
        dragPhase = DragPhase.NONE
        setEdgePeek(corner)
        refreshAnimState()
        updateImeFade()
    }

    /**
     * v3.9.73: 隠す直前に、進行中のリリースをその場で終わらせる。
     * 後始末は completeReleaseToStatePool と同じ（closeReleasePlayback）:
     * 見張りの解除、終了済みリリースとしての記録（completedReleaseDrawable）、
     * 再生中の記録（releasePlayDrawable）と到着識別子の解除、dragPhase の解除。
     * そのうえで状態プールへ短いフェード（RELEASE_FADE_MS）で即時に切り替える。
     *
     * 遅れて届くものの棄却:
     * - 旧リリースの終了通知・見張り: 素材はレイヤーから外す
     *   （hideReleaseFramesForPeek）ため、onAnimFinished と見張りの
     *   「現行レイヤーの素材と同一か」の判定で棄却される。加えて
     *   completedReleaseDrawable に入れてあるので、RELEASE でない間は
     *   onAnimFinished の冒頭ガードでも棄却される。見張りは
     *   disarmAnimWatchdogFor で無効化し、離し素材の見張りは世代
     *   （releasePlayGeneration）照合も持つ。
     * - デコード待ち（ケース2・先読み待ち）の結果とタイムアウト:
     *   switchAnimPool が animGen を進め、dragPhase も RELEASE でなくなる
     *   ため、applyCase2Drawable と各タイムアウトの世代照合で棄却される
     *   （届いた素材は止めて捨てる）。
     *
     * 保留中の到着リリース（pendingArrivalRelease）は流さず、捨てる。
     * - 隠れている間に到着モーションが始まると、同じ「縮んだリリース」が
     *   また起きる（tryConsumePendingArrivalRelease も isEdgePeeking の
     *   間は流さない）。
     * - 隠れるのをやめたときまで残すと、到着した瞬間から時間が経った
     *   無関係な場面で到着モーションが流れる（subtask 1079 で避けた
     *   「後の無関係な操作で再生される」と同じ形）。到着の合図としての
     *   意味はもう無い。掴み直したときに保留を捨てる（onDragStarted）
     *   のと同じ考え方。
     */
    private fun finishReleaseForPeek() {
        Log.d(
            "ReleasePlay",
            "finish for edge peek gen=$releasePlayGeneration phase=$dragPhase" +
                " pool=$animPoolKey at=${SystemClock.uptimeMillis()}"
        )
        closeReleasePlayback()
        if (pendingArrivalRelease != null) {
            Log.d(
                "ArrivalRelease",
                "drop queued arrival release: edge peek" +
                    " id=${pendingArrivalRelease?.arrivalId}"
            )
            pendingArrivalRelease = null
        }
        // 縮んだリリースを1フレームも出さないため、切替の前に画面から外す
        hideReleaseFramesForPeek()
        val (key, pool) = resolveAnimPool()
        pendingPoolKey = null
        pendingPool = emptyList()
        switchAnimPool(key, pool, RELEASE_FADE_MS)
    }

    /**
     * v3.9.73: 窓を通常の大きさへ戻す前に、画面に見えているリリース素材を
     * 外す。リリース素材は拡大枠の行列（RELEASE_UNIFORM_SCALE）で描く前提で、
     * 通常枠の行列で描くと縮んで見える。
     * - フェード中で、どちらかのレイヤーにリリース素材が見えているなら、
     *   フェードをその場で畳む（completeStateFade が入ってくる側だけを
     *   残し、もう一方を GONE＋stop する）。リリースの終わりで状態素材へ
     *   フェードしている最中なら、これで状態素材だけが残る。
     * - 残ったレイヤー自体がリリース素材なら、レイヤーから外して止める。
     *   次の素材（switchAnimPool の非同期デコード）が届くまで本体は空に
     *   なり、届いたら短いフェードで出る。縮んだリリースを見せるより、
     *   デコードの間だけ空になるほうを選ぶ。
     * リリース素材が見えていなければ何もしない（これまでと同じ動き）。
     */
    private fun hideReleaseFramesForPeek() {
        val releaseVisible = layerViews.indices.any { idx ->
            layerViews[idx]?.visibility == View.VISIBLE &&
                layerAssetIds[idx] in DRAG_RELEASE_POOL
        }
        if (!releaseVisible) return
        if (stateFadeInProgress) {
            // cancel で completeStateFade が同期的に走る（世代照合つき）。
            // 届かなかった場合の保険として直接も畳む。
            stateFadeAnimator?.cancel()
            if (stateFadeInProgress) completeStateFade(stateFadeGen)
        }
        val idx = currentLayerIdx
        val layer = layerViews[idx] ?: return
        if (layerAssetIds[idx] !in DRAG_RELEASE_POOL) return
        val drawable = layer.drawable
        // 先にレイヤーから外してから止める。stop() 由来の終了通知が
        // 同期・非同期のどちらで届いても、onAnimFinished の「現行
        // レイヤーの素材と同一か」の判定で棄却される。
        layer.setImageDrawable(null)
        layerAssetIds[idx] = 0
        currentAssetRes = 0
        if (drawable != null) {
            disarmAnimWatchdogFor(drawable)
            if (finishedDrawable === drawable) finishedDrawable = null
            abortedReleaseDrawables.remove(drawable)
            (drawable as? AnimatedImageDrawable)?.stop()
        }
        // 判定枠をリリース素材の分から戻す
        layoutGestureView()
    }

    private fun onDragFinished() {
        val wasDragging = dragPhase == DragPhase.DRAGGING
        // v3.5.9: リリース速度はここで消費する（残すと次の通常終了へ混ざる）
        val releaseVelocity = if (lastDragVelocityValid) {
            lastDragVelocityX to lastDragVelocityY
        } else {
            null
        }
        lastDragVelocityValid = false
        onPressedUp()
        // v3.9.63 (sub 2206): 外向きフリックを既存の隅フリックより先に判定する。
        val peekCandidate = dragStartedAtPeekCorner
        dragStartedAtPeekCorner = -1
        if (wasDragging && shouldHideAfterLongDrag(peekCandidate, releaseVelocity)) {
            enterEdgePeek(peekCandidate)
            return
        }
        pendingPoolKey = null
        pendingPool = emptyList()
        val flick = if (wasDragging && releaseVelocity != null) {
            resolveCornerFlick(releaseVelocity.first, releaseVelocity.second)
        } else null
        // v3.9.107 (sub 3496): 縦スワイプは方向・速度で上下の隅へ行く。
        // 近い隅への吸着だけだと、下隅から上へ短く払っても下隅へ戻る。
        // 隅フリック設定がオフでも、はっきりした縦スワイプは上下移動として扱う。
        val verticalSwipeCorner = if (flick == null && wasDragging) {
            val vy = releaseVelocity?.second ?: 0f
            val vx = releaseVelocity?.first ?: 0f
            val fastVertical = kotlin.math.abs(vy) >= dp(VERTICAL_SWIPE_SPEED_DP_PER_SEC) &&
                kotlin.math.abs(vy) > kotlin.math.abs(vx)
            val farVertical = kotlin.math.abs(dragTotalDy) > kotlin.math.abs(dragTotalDx) &&
                (kotlin.math.abs(dragTotalDy) >= dp(48) ||
                    (kotlin.math.abs(dragTotalDy) >= dp(EDGE_PEEK_RESTORE_DISTANCE_DP) &&
                        vy * dragTotalDy > 0f &&
                        kotlin.math.abs(vy) >= dp(200)))
            if (fastVertical || farVertical) {
                val toTop = if (fastVertical) vy < 0f else dragTotalDy < 0
                recordBubbleTapDiagnostic(
                    "通常縦スワイプ成立 dx=$dragTotalDx dy=$dragTotalDy " +
                        "vx=${vx.toInt()} vy=${vy.toInt()} " +
                        "判定=${if (fastVertical) "速度" else "距離"} " +
                        "隅=${if (toTop) "上" else "下"}"
                )
                cornerOf(cornerIsLeft(nearestTravelCorner()), toTop)
            } else {
                if (kotlin.math.abs(dragTotalDy) > kotlin.math.abs(dragTotalDx) &&
                    kotlin.math.abs(dragTotalDy) >= dp(12)
                ) {
                    recordBubbleTapDiagnostic(
                        "通常縦スワイプ不成立 dx=$dragTotalDx dy=$dragTotalDy " +
                            "vx=${vx.toInt()} vy=${vy.toInt()} 理由=距離・速度不足"
                    )
                }
                null
            }
        } else null
        // v3.9.106: 普通に出ている時も隅だけ。ドラッグ終了時は必ず
        // 近い隅へ吸着し、中間位置に残らない
        val targetCorner = flick?.first ?: verticalSwipeCorner ?: nearestTravelCorner()
        if (targetCorner != null) releaseFacingCorner = targetCorner
        val playRelease =
            wasDragging && DRAG_RELEASE_POOL.isNotEmpty() && assetsAnimated && rootView != null
        // 古い OS では窓の移動アニメーションを止める公開 API がない。
        // 先に移動を開始し、拡大が必要な素材の反映は到着まで既存の保留経路へ流す。
        val deferExpansion = playRelease && !releaseExpandedActive &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        if (playRelease && !deferExpansion) {
            // v3.5.5: 通常切替経路（switchAnimPool）ではなく専用経路へ。
            // 通常経路は同一素材だと showAsset の早期リターンで start() しか
            // 呼ばれず、再生中・再生後の Drawable がフレーム0へ戻らないため、
            // 「離し再生中に掴んで再び離すと頭から再生されない」不具合が
            // あった（レビュー §6）。
            // v3.9.22 (subtask 1050): この再生はドラッグ由来（到着には
            // 属さない）として到着識別子を0に戻す
            currentReleaseArrivalId = 0L
            playReleaseFromStart()
        } else if (!playRelease) {
            dragPhase = DragPhase.NONE
            val (key, pool) = resolveAnimPool()
            switchAnimPool(key, pool)
        }
        if (targetCorner != null) {
            val axis = flick?.second
                ?: if (verticalSwipeCorner != null) SlideAxis.VERTICAL else dragAxis
            slideToCorner(
                targetCorner,
                horizontalFirst = axis != SlideAxis.VERTICAL,
                directDiagonal = axis == SlideAxis.DIAGONAL
            )
        }
        if (deferExpansion) {
            currentReleaseArrivalId = 0L
            playReleaseFromStart()
        }
        dragAxis = null
        // v3.6.1: ドラッグ終了（離しモーション中は RELEASE のため不透明の
        // まま。スライドが始まった場合もスライド中は不透明を保つ）
        updateTopFade()
        // subtask 1974: ドラッグ中に IME が開いてタッチ透過の切り替えが
        // 先送りされていた場合、ここで張り直す（updateImeFade は定常分岐で
        // 保留中の切り替えを拾う。スライドへ進んだ場合は到着側の
        // layoutAuxiliaryWindows が同じ張り直しを行う）。
        updateImeFade()
    }

    private fun slideAxisFor(dx: Float, dy: Float): SlideAxis {
        val ax = kotlin.math.abs(dx)
        val ay = kotlin.math.abs(dy)
        return when {
            minOf(ax, ay) > maxOf(ax, ay) * FLICK_MAIN_AXIS_RATIO -> SlideAxis.DIAGONAL
            ax >= ay -> SlideAxis.HORIZONTAL
            else -> SlideAxis.VERTICAL
        }
    }

    /** 速いフリックは主軸の隣、ほぼ対角なら速度ベクトルが指す隅へ送る。 */
    private fun resolveCornerFlick(vxPxPerSec: Float, vyPxPerSec: Float): Pair<Int, SlideAxis>? {
        if (!Prefs.isCornerFlickEnabled(this)) return null
        if (rootView == null || Prefs.isHidden(this)) return null
        if (!positionInitialized) return null
        val speed = kotlin.math.hypot(vxPxPerSec, vyPxPerSec)
        val minSpeedPx = FLICK_MIN_SPEED_DP_PER_SEC * resources.displayMetrics.density
        // v3.9.6: 判定に使った値をログへ残す（subtask 688、実機調整用）
        Log.d(
            "FlickJudge",
            "vx=$vxPxPerSec vy=$vyPxPerSec speed=$speed minSpeed=$minSpeedPx" +
                " ratio=${if (maxOf(kotlin.math.abs(vxPxPerSec), kotlin.math.abs(vyPxPerSec)) > 0f)
                    minOf(kotlin.math.abs(vxPxPerSec), kotlin.math.abs(vyPxPerSec)) /
                        maxOf(kotlin.math.abs(vxPxPerSec), kotlin.math.abs(vyPxPerSec)) else 0f}" +
                " axis=${slideAxisFor(vxPxPerSec, vyPxPerSec)}"
        )
        if (speed < minSpeedPx) return null
        val axis = slideAxisFor(vxPxPerSec, vyPxPerSec)
        // v3.9.16 (subtask 898): ドラッグ中の軸との不一致による棄却は廃止。
        // 離した瞬間の速度ベクトルだけで判定する（斜めフリックも角へ飛ぶ）。
        val nearest = nearestTravelCorner()
        val target = when (axis) {
            SlideAxis.HORIZONTAL -> cornerOf(vxPxPerSec < 0f, cornerIsTop(nearest))
            SlideAxis.VERTICAL -> cornerOf(cornerIsLeft(nearest), vyPxPerSec < 0f)
            SlideAxis.DIAGONAL -> cornerOf(vxPxPerSec < 0f, vyPxPerSec < 0f)
        }
        return target to axis
    }

    // ---------- v3.9.8: 移動モーションの設計転換（本人の指示 2026-11-20 22:03） ----------
    // v3.9.7（移動中の軌跡バリエーション＋距離比例の時間）は実機で
    // 「バリエーションが感じられない」「避難・復帰にモーションがない」
    // 「全体に遅くなった」と評価された。コード実地確認では、フリックも
    // IME避難／復帰も slideToCorner → startNextSlideSegment の同一経路を
    // 通っており、経路の取り違えは無かった。効かなかった主因は、移動が
    // 速すぎて軌跡の違いを知覚できないことと、時間が伸びた分だけ
    // 「遅い」印象が勝ったことにある。
    // 本人の新方針: 「移動モーションは移動終わったあとにしてほしい。
    // それまではそのままのアニメーションで」。
    // - スライド中は再生中のアニメーションを切り替えない（状態変化に
    //   よるプール切替は refreshAnimState で保留し、到着後に流す）。
    // - スライド自体は素直な滑りだけ（直線＋減速、軌跡の膨らみなし）。
    //   時間は v3.9.6 の体感（180〜340ms）寄りに戻す。
    // - 個性のあるモーション（跳ね・潰れ・傾き等）は到着後に再生する。
    //   素材には触らない変形のみで表現する。
    //   （v3.9.17: この到着後モーションは下記のとおり廃止済み）
    // - IME避難／復帰も同じ扱い（素直に滑って、到着後にモーション）。
    // v3.9.17: 到着後モーションは廃止した（本人の指示 2026-11-22、
    // subtask 922。本人の言う「着地モーション」は到着プールではなく
    // 離し素材 anim_drag_release のことだった）。スライド完了後は
    // 原則モーションを挟まず、保留したプール切替を流して元の状態
    // プールへ速やかに復帰する。例外として、IME避難・復帰の到着では
    // 本人の追加指示で離しモーションを1回再生していた
    // （finishSlideToCorner 参照）。旧・到着素材5本はアイドルプールの
    // 短尺バリエーションへ振り分けた。
    // v3.9.42 (subtask 1962): IME避難・復帰はフェード方式へ置き換えた
    // ため、上の例外も廃止した。
    // v3.9.38: 移動のぎこちなさと移動後の瞬間移動への対応（subtask
    // 1874、Codex先生の診断 codex_move_diagnosis_20261129.md。先生は
    // 本人の実機録画で、横移動が途中で約0.4秒止まった直後に約370〜
    // 620px飛ぶこと、横に動く区間が約0.1秒へ集中することを確認した）。
    // 区間ごとにアニメーターを分け、各区間が Decelerate で減速し切って
    // から次区間が始まる従来構造をやめ、経路全体を1本のアニメーターと
    // 共通の経過時間で駆動する単一グライドへ作り替えた。終点は開始時に
    // 補正込みで確定し、終了時は最後に描いた座標をそのまま確定座標と
    // して引き継ぐ。中断された旧アニメーションのコールバックは世代
    // （slideGeneration）で弾く。詳細は startNextSlideSegment 参照。
    // なお高さの膨らみとポーズ連動は v3.9.8 の本人方針（スライド中は
    // 再生中のアニメーションを切り替えない・軌跡の膨らみなし）により
    // グライドと連動させていない。今回の単一時計化は x・y の駆動を
    // 1本化するもので、この方針は変えていない。
    /**
     * v3.9.8: 移動距離から時間を決める。スライド自体は全パターン共通の
     * 「素直な滑り」で、時間は v3.9.6 の体感（180〜340ms）寄りに戻した
     * （v3.9.7 の距離比例・上限780ms・倍率・IME最低520msは、実機で
     * 「全体に遅くなった」と評価された）。
     * v3.9.38 (subtask 1874): 区間の距離ではなく経路の総距離を渡し、
     * グライド全体の時間を決める。イージングはグライド全体へ1回だけ
     * 効かせ、発進と停止の両端だけを緩める（呼び出し側）。
     * subtask 1892（Codex先生レビュー指摘3）: 基本式のままでは、長い
     * 複数区間の経路を340msへ収めた時にピーク速度が上がりすぎる
     * （L字経路2520pxで最大197px/フレーム。横区間の冒頭100msの進み
     * 割合も旧構造とほぼ同じ59.6%で、横移動への集中を拾えていな
     * かった）。AccelerateDecelerate の最大傾斜は π/2 なので、ピーク
     * 速度は (π/2)×総距離÷時間 で決まる。ピークが目標値
     * SLIDE_PEAK_SPEED_LIMIT_PX_PER_MS（60fps公称で130px/フレーム）
     * を超える長い経路では、ピークが収まるまで時間を延ばす（上限は
     * SLIDE_DURATION_MAX_MS で560ms）。560msで打ち切るため、
     * 約2,781pxを超える経路では計算上のピーク速度は目標値を上回る
     * （「上限」ではなく「目標値」が正確。解消確認レビューの追加指摘）。
     * 短い移動では床が効かないため、従来のキビキビ感は落とさない。
     */
    private fun slideDurationMs(distancePx: Float): Long {
        val density = resources.displayMetrics.density.coerceAtLeast(0.1f)
        val distanceDp = distancePx / density
        val baseMs = (180f + distanceDp * 0.30f).coerceIn(180f, 340f)
        val peakFloorMs = (Math.PI.toFloat() / 2f) * distancePx /
            SLIDE_PEAK_SPEED_LIMIT_PX_PER_MS
        return maxOf(
            baseMs,
            minOf(peakFloorMs, SLIDE_DURATION_MAX_MS.toFloat())
        ).toLong()
    }

    /**
     * 指定した隅へ移動する。通常は辺に沿い、対角の操作時は両軸を
     * 同時に補間する。スライド中は補助窓を隠し（配置計算が
     * cornerSlideAnimator を見て保留に倒す）、吹き出しの残り時間は
     * 減らない。到着したら隅IDを保存し、到着した隅で小窓を再配置する。
     * 途中で掴み直された場合や退避・破棄時は cancelCornerSlide で
     * 止める（その場合はドラッグ終了時の吸着が隅を確定させる）。
     */
    private fun slideToCorner(
        targetCorner: Int,
        horizontalFirst: Boolean = slideAxis != SlideAxis.VERTICAL,
        directDiagonal: Boolean = false,
        temporary: Boolean = false
    ) {
        // v3.9.63 (sub 2206): 回転やインセット変更では隠れた側の隅を維持する。
        if (isEdgePeeking && targetCorner != edgePeekCorner) return
        // v3.9.20 (subtask 942): ここは移動先だけが変わる文脈なので、
        // 現行世代のリリースの遅延素材・遅延終了は次の到着へ引き継ぐ
        cancelCornerSlide(preserveRelease = true)
        // Every slide faces its destination from the start, so an automatic move
        // or a changed target never flips the artwork halfway across the screen.
        releaseFacingCorner = targetCorner
        // subtask 1751: 到着時の目標変更によるスライド継続は、この
        // スライドの到着で数え直す
        slideArrivalContinuationCount = 0
        slideFinalCorner = targetCorner
        slideTemporary = temporary
        // 行き先が変わる移動が始まったら、旧到着への保留は無効にする。
        pendingArrivalRelease?.let {
            if (it.targetCorner != targetCorner) pendingArrivalRelease = null
        }
        val cornerTarget = cornerPoint(targetCorner)
        // v3.9.105 (sub 3487): 回転等で隅へ滑る時も上下移動した高さを保つ
        val targetPoint = if (isEdgePeeking && peekYRatio >= 0f) {
            cornerTarget.first to edgePeekBodyY()
        } else cornerTarget
        // v3.9.8: スライド自体は素直な滑りのみ。バリエーションは移動中に
        // 出さない（設計転換の経緯は上の見出しコメント参照）。
        // v3.9.17: 到着後モーションも廃止し、到着後は状態プールへ復帰する。
        Log.d(
            "SlideMotion",
            "start target=$targetCorner" +
                " from=$logicalX,$logicalY to=${targetPoint.first},${targetPoint.second}" +
                " temporary=$temporary"
        )
        enqueueCornerSegments(targetPoint, horizontalFirst, directDiagonal)
        startNextSlideSegment()
        updateTopFade()
    }

    private fun enqueueCornerSegments(
        target: Pair<Int, Int>, horizontalFirst: Boolean, directDiagonal: Boolean
    ) {
        if (!directDiagonal && logicalX != target.first && logicalY != target.second) {
            slideSegments.add(
                if (horizontalFirst) target.first to logicalY else logicalX to target.second
            )
        }
        if (logicalX != target.first || logicalY != target.second) slideSegments.add(target)
    }

    /**
     * 溜まっている経由点（slideSegments）へのグライドを開始する。
     * 窓の論理座標に加え、素材の描画補正も同じ進捗で補間する。
     * v3.9.38 (subtask 1874): 区間ごとのアニメーターをやめ、始点（現在の
     * 表示座標）から終点までの経路全体を、1本のアニメーターと共通の
     * 経過時間で駆動する。従来は区間ごとに Decelerate で減速し切って
     * から次区間が始まるため、経由点で一度止まって見え、移動も各区間の
     * 冒頭約0.1秒へ集中して「ぎこちない」動きになっていた（Codex先生の
     * 診断 codex_move_diagnosis_20261129.md）。イージングはグライド全体
     * へ1回だけ効かせ、発進と停止の両端だけを緩める。時間は経路の
     * 総距離から決める。終点は開始時に画面内補正込みで確定し、終了時は
     * 最後に描いた座標（＝終点そのもの）を確定座標として
     * finishSlideToCorner へ引き継ぐため、到着時の吸着で跳ぶ余地が無い。
     * リスナーはアニメーターの同一性に加えて世代（slideGeneration）でも
     * 照合し、中断された旧アニメーションのコールバックは座標の書き戻し
     * も到着処理も行わない。
     */
    private fun startNextSlideSegment() {
        // 経路の始点には最後に反映した論理座標と描画補正を使う。
        // 経由点・終点は setLogicalPosition と同じ規則で画面内へ補正
        // してから確定する（移動前の終点確定）。連続する同一点は落とす。
        val view = rootView ?: return
        val fromOffsetX = artworkOffsetX
        val fromOffsetY = artworkOffsetY
        val (targetOffsetX, targetOffsetY) = if (slideTemporary) {
            fromOffsetX to fromOffsetY
        } else {
            artworkOffsetForCorner(slideFinalCorner)
        }
        val offsetMoves = targetOffsetX != fromOffsetX || targetOffsetY != fromOffsetY
        val rawPoints = ArrayList<Pair<Int, Int>>()
        rawPoints.add(logicalX to logicalY)
        while (true) {
            val p = slideSegments.pollFirst() ?: break
            rawPoints.add(p)
        }
        val screen = realScreenSize()
        val maxX = (screen.x - overlayWidthPx()).coerceAtLeast(0)
        val maxY = (screen.y - overlayHeightPx()).coerceAtLeast(0)
        val points = ArrayList<Pair<Int, Int>>(rawPoints.size)
        for (p in rawPoints) {
            val cp = p.first.coerceIn(0, maxX) to p.second.coerceIn(0, maxY)
            if (points.isEmpty() || points[points.size - 1] != cp) points.add(cp)
        }
        if (points.size < 2 && !offsetMoves) {
            if (artworkMirrored != isLeftHalf(cornerPoint(slideFinalCorner).first)) {
                applyWindowGeometry()
            }
            // 論理座標も素材の描画補正も同じなら、到着処理だけを行う。
            slidePathPoints = emptyList()
            slidePathCumLengths = FloatArray(0)
            slidePathTotalLength = 0f
            finishSlideToCorner()
            return
        }
        val cum = FloatArray(points.size)
        var total = 0f
        for (i in 1 until points.size) {
            total += kotlin.math.hypot(
                (points[i].first - points[i - 1].first).toFloat(),
                (points[i].second - points[i - 1].second).toFloat()
            )
            cum[i] = total
        }
        slidePathPoints = points
        slidePathCumLengths = cum
        slidePathTotalLength = total
        // v3.9.8: 時間は距離から決めるが、上限は v3.9.6 の体感（340ms）
        // までに抑える。v3.9.38 では区間ではなく経路の総距離で決める。
        // ただし subtask 1892 以降、長い経路ではピーク速度の床が効いて
        // 340ms を超える場合がある（slideDurationMs 参照）。
        // 軌跡は膨らませず、経由点を通る素直な滑りだけ。
        val glideDur = slideDurationMs(total)
        val glideInterp = AccelerateDecelerateInterpolator()
        slideAnimDurationMs = glideDur
        slideAnimInterpolator = glideInterp
        slideMoved = true
        slideAxis = slideAxisFor(
            (points[points.size - 1].first - points[0].first).toFloat(),
            (points[points.size - 1].second - points[0].second).toFloat()
        )
        val gen = ++slideGeneration
        Log.d(
            "SlideMotion",
            "glide from=${points[0].first},${points[0].second}" +
                " to=${points[points.size - 1].first},${points[points.size - 1].second}" +
                " waypoints=${points.size - 2}" +
                " distancePx=${total.roundToInt()} durationMs=$glideDur" +
                " gen=$gen"
        )
        val animator = ValueAnimator.ofFloat(0f, 1f)
        animator.duration = glideDur
        animator.interpolator = glideInterp
        animator.addUpdateListener { anim ->
            if (rootView !== view || cornerSlideAnimator !== anim || gen != slideGeneration) {
                return@addUpdateListener
            }
            val f = anim.animatedValue as Float
            val (x, y) = slidePathPositionAt(f)
            moveOverlayTo(
                x, y,
                if (f >= 1f) targetOffsetX else fromOffsetX + (targetOffsetX - fromOffsetX) * f,
                if (f >= 1f) targetOffsetY else fromOffsetY + (targetOffsetY - fromOffsetY) * f
            )
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (rootView !== view || cornerSlideAnimator !== animation ||
                    gen != slideGeneration
                ) return
                cornerSlideAnimator = null
                // 座標と描画補正は最後の更新フレームから引き継ぐ。
                finishSlideToCorner()
            }

            override fun onAnimationCancel(animation: Animator) {
                if (rootView === view && cornerSlideAnimator === animation &&
                    gen == slideGeneration
                ) cornerSlideAnimator = null
            }
        })
        cornerSlideAnimator = animator
        layoutAuxiliaryWindows("corner-slide-start")
        animator.start()
    }

    /**
     * v3.9.38 (subtask 1874): グライド経路上の、進捗 f（0〜1）に対応する
     * 座標。経路の総距離に対する弧長で補間するため、経由点の前後でも
     * 進み方が途切れない（共通の経過時間で x・y を更新する）。
     */
    private fun slidePathPositionAt(f: Float): Pair<Int, Int> {
        val points = slidePathPoints
        if (points.size < 2) return logicalX to logicalY
        val total = slidePathTotalLength
        if (total <= 0f) return points[points.size - 1]
        val d = f.coerceIn(0f, 1f) * total
        var i = 1
        while (i < points.size - 1 && slidePathCumLengths[i] < d) i++
        val segStart = slidePathCumLengths[i - 1]
        val segLen = slidePathCumLengths[i] - segStart
        val t = if (segLen <= 0f) 0f else ((d - segStart) / segLen).coerceIn(0f, 1f)
        val a = points[i - 1]
        val b = points[i]
        return (a.first + (b.first - a.first) * t).roundToInt() to
            (a.second + (b.second - a.second) * t).roundToInt()
    }

    /** 辺スライドの最終座標を引き継ぐ。到着できた隅を保存し、小窓を最終再配置する。
     *  v3.9.6: 一時的なスライドの到着は、隅IDと保存値を書き換えない
     *  （subtask 621。一時移動中にフリックや吸着が割り込んでも、
     *  保存済みの隅が別の隅に化けないための安全側の倒し方）。
     *  v3.9.42 (subtask 1962): IME避難の撤去により、一時的なスライドは
     *  現在存在しない（temporary=true を渡す呼び出し元は無い）。 */
    private fun finishSlideToCorner() {
        val target = slideFinalCorner
        if (target < 0) return
        // v3.9.22 (subtask 1050): 到着処理中は復帰経路
        // （completeReleaseToStatePool）での保留消費を止め、消費はこの
        // 関数の末尾へ一本化する。
        // subtask 1751: 到着確定で目標が動いていた場合に、スライド継続
        // 側で一時移動の印を復元するために控える
        val arrivedTemporary = slideTemporary
        arrivalFinishInProgress = true
        // 継続の要否を判定し、許容範囲に到着したときだけ隅を保存する。
        slideFinalCorner = -1
        slideAxis = null
        val temporaryArrival = slideTemporary
        slideTemporary = false
        val cp = cornerPoint(target)
        val settleDx = cp.first - logicalX
        val settleDy = cp.second - logicalY
        val withinTolerance =
            kotlin.math.abs(settleDx) <= ARRIVAL_SETTLE_TOLERANCE_PX &&
                kotlin.math.abs(settleDy) <= ARRIVAL_SETTLE_TOLERANCE_PX
        if (!withinTolerance && slideArrivalContinuationCount < MAX_ARRIVAL_CONTINUATIONS) {
            // インセット等で目標が変わったら、最後に反映した位置から続ける。
            slideArrivalContinuationCount++
            arrivalFinishInProgress = false
            slideFinalCorner = target
            slideTemporary = arrivedTemporary
            Log.d(
                "SlideMotion",
                "continue to updated target=$target dx=$settleDx dy=$settleDy" +
                    " count=$slideArrivalContinuationCount"
            )
            slideSegments.add(cp)
            startNextSlideSegment()
            return
        }

        // 継続上限では現在位置を維持する。次の安全領域変更などで再評価する。
        if (!withinTolerance) {
            imeReevalPending = false
            if (pendingArrivalRelease?.targetCorner == target) pendingArrivalRelease = null
            Log.d("SlideMotion", "hold at continuation cap target=$target dx=$settleDx dy=$settleDy")
        } else if (!temporaryArrival && cornerId != target) {
            cornerId = target
            Prefs.setCornerId(this, target)
        }
        releaseFacingCorner = null
        if (!isEdgePeeking && dragPhase != DragPhase.DRAGGING && artworkMirrored != isLeftHalf(logicalX)) {
            applyWindowGeometry()
        }
        // 旧 OS で移動中にフェードが終わった場合、ここで窓を通常枠へ戻す。
        if (!stateFadeInProgress) maybeExitReleaseExpanded()
        layoutGestureView()
        layoutAuxiliaryWindows("corner-arrived")
        scheduleCornerAuxRelayout()
        // v3.9.8: スライド中に遅延した表示更新を到着後に適用する
        // （クロスフェード→再生終了処理の順。クロスフェードが入った場合、
        // 旧素材の終了処理は対象不一致で onAnimFinished 側が自然に弾く）。
        val dc = deferredCrossfade
        deferredCrossfade = null
        if (dc != null) {
            // v3.9.20 (subtask 939): 遅延クロスフェードは、保留時点では
            // 有効でも適用時点では古い要求になっていることがある。
            // 保留後に状態世代（animGen）が進んでいたら、適用直前の
            // 再照合で弾き、古い要求は適用しない（Codex先生の見立て
            // subtask 937 の指摘）。破棄した Drawable は止めておく。
            if (dc.gen != animGen) {
                (dc.drawable as? AnimatedImageDrawable)?.stop()
                Log.d(
                    "ArrivalRelease",
                    "skip deferred crossfade: stale gen ${dc.gen} != $animGen" +
                        " res=${dc.resId}"
                )
            } else if (dc.resId !in DRAG_RELEASE_POOL) {
                // v3.9.34 レビュー第2回修正（指摘2）: 状態モーションは
                // 実際に表示する時点でも最新のプールを照合する。スライド
                // 中は状態の行き先が保留の更新だけで済むため世代が進まず、
                // 世代照合だけでは古い行き先の素材（例: 対応待ち中に
                // デコードが完了した takeA）が、対応待ち終了後の到着で
                // そのまま表示されていた。最新プールに含まれない素材は
                // 破棄し、切替を最新プールへ進める。専用リリースは従来
                // どおり世代判定のみで上の分岐へ回す（この else if には
                // 入らない）。
                val (latestKey, latestPool) = resolveAnimPool()
                if (!matchesMotionPool(dc.resId, latestKey, latestPool)) {
                    (dc.drawable as? AnimatedImageDrawable)?.stop()
                    Log.d(
                        "ArrivalRelease",
                        "skip deferred crossfade: not in latest pool" +
                            " res=${dc.resId} latest=$latestKey" +
                            " current=$animPoolKey"
                    )
                    // リリース再生中に状態切替は走らないため通常は
                    // dragPhase は NONE。万一 RELEASE の間は切替を
                    // 進めず、破棄だけに留める（復帰処理が終了時点の
                    // 状態で再解決する）。
                    if (dragPhase != DragPhase.RELEASE &&
                        latestKey != animPoolKey
                    ) {
                        switchAnimPool(latestKey, latestPool)
                    }
                } else {
                    crossfadeToDrawable(dc.drawable, dc.resId, dc.animate, dc.fadeMs)
                }
            } else {
                crossfadeToDrawable(dc.drawable, dc.resId, dc.animate, dc.fadeMs)
            }
        }
        val df = deferredFinishedDrawable
        deferredFinishedDrawable = null
        val dfGen = deferredFinishedPlayGen
        deferredFinishedPlayGen = -1
        val dfReceivedAtMs = deferredFinishedReceivedAtMs
        deferredFinishedReceivedAtMs = -1L
        // v3.9.19 (subtask 931): スライド中に終わったのが離しモーション
        // そのものだった場合、到着で遅延終了を適用すると状態プールへ
        // 復帰する。遅延終了がリリース消費だった到着では再生を重ねず、
        // 復帰した状態プールのままにする。
        // v3.9.20 (subtask 942): 「消費だったか」は、適用前に同一性だけ
        // で決めるのではなく、onAnimFinished が実際にリリース終了を
        // 受理した結果（戻り値）で決める（subtask 931 への先生の改善
        // 提案）。終了が世代不一致やシールドで棄却された場合は消費に
        // ならず、ログも「終了済み」とは出ない。なお遅延クロスフェード
        // が先に入って表示が替わっていた場合は、遅延終了は対象不一致で
        // 弾かれて dragPhase が RELEASE のまま残る。
        // v3.9.42 (subtask 1962): 遅延終了が「どの到着のリリース」の
        // 終了だったかの照合（deferredEndArrivalId）は、IME到着リリース
        // の発火とともに廃止した。
        val deferredReleaseEnded =
            if (df != null) onAnimFinished(df, dfGen, dfReceivedAtMs) else false
        // v3.9.8: 実移動があった到着でのみ、移動中に保留したプール切替を
        // 流す（本人の設計指示 2026-11-20 22:03。無移動の内部呼び出し
        // では行わない）。
        // v3.9.17: 到着後モーション（到着プール）は廃止した（subtask 922）。
        // 基本はここで保留を流して元の状態プールへ速やかに復帰する。
        // v3.9.42 (subtask 1962): IME避難・復帰の到着だけ離しモーション
        // （anim_drag_release）を1回再生する例外（本人の追加指示
        // 2026-11-22「キーボードで避難移動してその避難から戻ったあとも
        // そのリリースモーションほしい」）は、避難の撤去とともに廃止
        // する。発火条件だった到着識別子（slideArrivalId）と開始位置
        // からの実移動（slideStartX/Y）も一緒に廃止した。通常の
        // フリック到着では、離した時点で再生済みのため重ねない。
        // 保留の消費基盤（tryConsumePendingArrivalRelease 等）は
        // ドラッグ経路の復帰処理でも使う共通基盤のため残し、この関数の
        // 末尾で従来どおり消費を試す。
        var arrivalReleaseRegistered = false
        if (slideMoved) {
            slideMoved = false
            // subtask 931: スライド中にリリースが終わっていた到着では
            // 再生を重ねない（遅延終了で既に状態プールへ復帰済み）。
            // 実機での切り分け用にログを残す。
            if (deferredReleaseEnded) {
                Log.d(
                    "ArrivalRelease",
                    "skip release at arrival: release already ended during slide" +
                        " target=$target"
                )
            }
            refreshAnimState()
        }
        // v3.9.20 (subtask 942): 遅延素材・遅延終了を全て消費した時点で、
        // リリースが完了不能な状態（保留素材が世代不一致で落ちた等）に
        // 陥っていないか保険をかける（Codex先生レビュー P1-2）
        // v3.9.20 (subtask 948): cancelCornerSlide(preserveRelease = true)
        // で保留した復帰判定は、ここが判定地点になる。到着処理（遅延終了
        // の適用）を終えた後のこの保険が保留分の判定を兼ねるため、判定前に
        // 印を下ろす。復帰した場合も、まだ再生中で完了見込みがある場合も、
        // 保留はこの到着で終わる（Codex先生 再レビュー3回目 P2）。
        if (releaseRecoveryDeferred) {
            releaseRecoveryDeferred = false
            Log.d(
                "ReleasePlay",
                "deferred recovery judged at arrival" +
                    " gen=$releasePlayGeneration" +
                    " at=${SystemClock.uptimeMillis()}"
            )
        }
        ensureReleaseNotStuck("finishSlideToCorner")
        // v3.9.22 (subtask 1050): 到着処理の末尾で保留中の到着リリース
        // を消費する（遅延終了の適用と ensureReleaseNotStuck の後、
        // Codex先生の指定どおり）。再生できた場合は、状態プールへの
        // 切り替えは次のリリースの終了時（復帰処理）へ回る。再生
        // できなかった場合（先行再生中・完了ホップ中など）は、移動中
        // に保留したプール切替を従来どおり流しておく。
        arrivalFinishInProgress = false
        // v3.9.22 レビュー修正（subtask 1076）: 消費の試行は今回の到着で
        // 新規登録があったかどうかに依らず、有効な保留があれば行う。
        // 前の到着で登録された保留が、位置補正スライドの到着の末尾では
        // 消費されずに取り残される経路を塞ぐ。プール切替の流し直しは、
        // 登録があった場合と保留があった場合に限る（従来どおり何も無い
        // 到着では触らない）。
        val hadPendingArrival = pendingArrivalRelease != null
        if (!tryConsumePendingArrivalRelease()) {
            // v3.9.29 (subtask 1314): 消費に失敗した理由が先行リリース
            // の再生中なら、最新到着を即時再生するため先行を打ち切る。
            // 他の理由（承認系・ブラウザ完了再生中・表示抑制・隅変更
            // など）では従来どおり保留を残す。打ち切って再生できた
            // 場合は、状態プールへの切替は次のリリースの終了時へ回る
            // ため、ここでは refreshAnimState を流さない（消費成功時
            // と同じ扱い）。
            if (!tryPreemptPriorReleaseForPendingArrival() &&
                (arrivalReleaseRegistered || hadPendingArrival)
            ) {
                refreshAnimState()
            }
        }
        refreshImeDrivenLayout("slide-arrival")
    }

    /**
     * v3.9.22 再レビュー修正（subtask 1079、P2・1050）: 承認系の最後の
     * 要求が解けた時点で、到着リリースの保留を再評価する。保留が
     * 承認系だけを理由に待っていた場合、その解除は到着でもホップでも
     * ないため、ここで消費を試さなければ保留が残り続け、後の無関係な
     * 操作で再生され得た。方針（先生の処方の本命）: 解けた時点で、
     * 到着先の隅にまだいれば一度だけ消費し、隅が変わっていれば
     * tryConsumePendingArrivalRelease 側が破棄する。判定は現在の
     * インテント処理が終わってから行う（完了ホップ等の後続処理が
     * 消費条件へ反映されるよう、メインスレッドへ post する。post 先で
     * 条件が揃わなければ保留は残り、到着末尾やホップ終了時の既存の
     * 再試行が拾う）。
     */
    private fun reevaluatePendingArrivalReleaseOnUrgentCleared() {
        if (pendingArrivalRelease == null || hasUrgentAttention()) return
        handler.post {
            if (pendingArrivalRelease != null && !hasUrgentAttention()) {
                tryConsumePendingArrivalRelease()
            }
        }
    }

    /**
     * v3.9.22: 保留中の到着リリースを、条件が揃っていれば再生する
     * （subtask 1050）。消費条件は到着側・復帰側で共通: 表示中・
     * 抑制なし・移動や掴み直しなし・先行再生（リリース／完了ホップ）
     * なし。開始できる場合は保留を先に消してから再生へ進む。到着した
     * 隅から既に離れている要求は、古い到着のものとして破棄する。
     * 戻り値は再生を開始したか。
     */
    private fun tryConsumePendingArrivalRelease(): Boolean {
        val req = pendingArrivalRelease ?: return false
        if (rootView == null || !isOverlayShown || suppressed || isEdgePeeking ||
            Prefs.isHidden(this)
        ) return false
        if (cornerSlideAnimator != null) return false
        if (dragPhase != DragPhase.NONE) return false
        if (browserCompletionPlaying) return false
        // v3.9.22 レビュー修正（subtask 1076）: 承認系（承認待ち・
        // ブラウザ対応必須）が未解決の間は、後発の到着リリースで
        // 承認系の本体モーションを上書きしない。保留は残し、承認が
        // 解けた後の到着で改めて消費を試す。
        if (hasUrgentAttention()) return false
        // 到着した隅に今もいるか
        val displayCorner = currentCorner()
        if (displayCorner != req.targetCorner) {
            pendingArrivalRelease = null
            Log.d(
                "ArrivalRelease",
                "drop queued arrival release: corner changed" +
                    " id=${req.arrivalId} target=${req.targetCorner}" +
                    " current=$displayCorner"
            )
            return false
        }
        pendingArrivalRelease = null
        Log.d(
            "ArrivalRelease",
            "play queued arrival release id=${req.arrivalId}" +
                " target=${req.targetCorner}"
        )
        playArrivalRelease(req.arrivalId)
        return true
    }

    /** v3.9.22: 到着リリースとして再生する（到着識別子を記録してから開始）。 */
    private fun playArrivalRelease(arrivalId: Long) {
        lastPlayedArrivalId = arrivalId
        currentReleaseArrivalId = arrivalId
        // v3.9.22 レビュー修正（subtask 1076）: 到着経由では表示中の
        // 旧インスタンスの巻き戻し（ケース3）を避ける
        playReleaseFromStart(avoidSameInstanceRestart = true)
    }

    /**
     * v3.9.29 (subtask 1314): 保留中の到着リリースのため、先行する
     * リリース再生を打ち切って最新到着を即時再生する。導入時の事例は
     * キーボード避難・復帰の連続で、復帰の到着リリースは v3.9.22 の
     * 保留キューで先行リリースの終了まで待たされ、最大 2,791ms 遅れて
     * 出ていた（subtask 1277 の調査）。本人の決定「常に最新到着を
     * 即時再生」に従い、しきい値は入れない。
     * v3.9.42 (subtask 1962): IME避難・復帰の到着リリース自体は廃止
     * したが、打ち切り基盤はドラッグ経路の復帰処理でも使う共通基盤
     * のため残す。
     * 打ち切りの対象は「先行リリースの再生中」だけ。承認系・ブラウザ
     * 完了再生中・表示抑制・隅変更など、他の理由で待っている場合は
     * 従来どおり保留を残す。tryConsumePendingArrivalRelease の条件
     * 自体は変えない（他経路への影響を避ける）。
     * 順序の要点: 新しい再生を先に開始して世代を進めてから旧素材を
     * 止める。playReleaseFromStart が releasePlayGeneration を進め、
     * 反映済み素材の記録を消すため、この後に旧素材を止めても、その
     * 終了通知は世代不一致・対象不一致で judgeReleaseEnd が棄却する
     * （939 の世代管理）。先に止めると、stop() 由来の終了通知が旧
     * 世代のまま受理され、復帰処理が保留を消費してから新しい再生が
     * もう一度始まる二度流しになる恐れがある。保留は tryConsume と
     * 同じく再生の前に消す（新しい再生の終了時に同じ到着をもう一度
     * 再生しないため）。旧素材を finishedDrawable へは記録しない
     * （自然終了の記録とは別物。打ち切り記録は abortedReleaseDrawables
     * へ入れる。レビュー修正 subtask 1314）。新しい再生がデコード失敗・静止画フォール
     * バックになった場合は、playReleaseFromStart の既存経路が
     * recoverReleaseWithoutPlayback へ合流させる（942）。
     * 戻り値は打ち切って再生を開始したか。
     */
    private fun tryPreemptPriorReleaseForPendingArrival(): Boolean {
        val req = pendingArrivalRelease ?: return false
        if (dragPhase != DragPhase.RELEASE) return false
        if (rootView == null || !isOverlayShown || suppressed || isEdgePeeking ||
            Prefs.isHidden(this)
        ) return false
        if (cornerSlideAnimator != null) return false
        if (browserCompletionPlaying) return false
        // v3.9.22 レビュー修正（subtask 1076）と対称: 承認系が未解決の
        // 間は、後発の到着リリースで承認系の本体モーションを上書き
        // しない。保留は残し、承認が解けた後の到着で改めて消費を試す。
        if (hasUrgentAttention()) return false
        // 再生中のリリースがこの到着自身のもの（またはこの到着より
        // 新しい到着のもの）なら打ち切らない。931 の二度流し対策と
        // 競合させない。ドラッグ由来（currentReleaseArrivalId == 0）
        // の先行は打ち切り対象にする（検証項目3）。
        if (currentReleaseArrivalId != 0L &&
            currentReleaseArrivalId >= req.arrivalId
        ) return false
        // 到着した隅に今もいるか（tryConsumePendingArrivalRelease と
        // 同じ照合。隅が変わっていたら古い到着の要求として破棄する）。
        val displayCorner = currentCorner()
        if (displayCorner != req.targetCorner) {
            pendingArrivalRelease = null
            Log.d(
                "ArrivalRelease",
                "drop queued arrival release on preempt: corner changed" +
                    " id=${req.arrivalId} target=${req.targetCorner}" +
                    " current=$displayCorner"
            )
            return false
        }
        val oldDrawable = releasePlayDrawable
        val oldArrivalId = currentReleaseArrivalId
        val oldGen = releasePlayGeneration
        // 保留を先に消してから新しい再生へ進む（tryConsume と同じ順序。
        // 消さないと新しい再生の終了時に同じ到着をもう一度再生する）。
        pendingArrivalRelease = null
        Log.d(
            "ArrivalRelease",
            "preempt prior release for latest arrival" +
                " oldArrivalId=$oldArrivalId newArrivalId=${req.arrivalId}" +
                " oldGen=$oldGen" +
                " at=${SystemClock.uptimeMillis()}"
        )
        // 新しい再生は復帰スライド開始時の先読みインスタンス（ケース1）
        // を使うためデコード待ちは入らない。先読みが進行中の場合は
        // ケース2の待ち＋タイムアウト経路が働く（1283）。
        playArrivalRelease(req.arrivalId)
        // 先行リリースを clean に止める。新しい再生が世代を進めた後
        // なので、stop() 由来の終了通知（同期・非同期を問わず）は
        // judgeReleaseEnd で棄却される。旧見張りも無効化する（新しい
        // 再生が張り直した見張りには触らない。disarmAnimWatchdogFor
        // は対象不一致なら何もしない）。
        // 旧素材がまだデコード待ち（releasePlayDrawable == null）の
        // 場合は、止める素材が無いだけで、新しい再生の世代照合が
        // 古い待ちを無効化する。
        if (oldDrawable != null) {
            disarmAnimWatchdogFor(oldDrawable)
            (oldDrawable as? AnimatedImageDrawable)?.stop()
            // v3.9.29 レビュー修正 (subtask 1314): 打ち切った素材を
            // 記録する。旧素材は現行レイヤーに残ったままのため、記録
            // がないと新素材の適用時の pinSettledLayer が旧素材を
            // start() して先頭から再始動する（Codex先生レビュー P2）。
            // 失敗復帰で RELEASE を抜けた後に遅れて届く終了通知の
            // 棄却にも同じ記録を使う（§5.2）。自然終了の記録
            // （finishedDrawable）とは別に扱う。
            abortedReleaseDrawables.add(oldDrawable)
        }
        return true
    }

    /**
     * v3.6.0: 進行中の隅フリックスライドを取り消す。
     * v3.9.20 (subtask 942): preserveRelease は「移動先だけが変わる」
     * 場合（slideToCorner からの呼び出し）に true を渡す。その場合、
     * 現行世代のリリースに属する遅延素材（到着で反映されるはずだった
     * クロスフェード）と遅延終了は破棄せず、次の到着へ引き継ぐ
     * （Codex先生レビュー P1-2）。従来はここで両方を破棄していたため、
     * リリースのデコードがスライド中に完了して到着待ちになった状態で
     * 移動先が切り替わると、リリースは一度も開始されないまま素材ごと消え、
     * 終了通知も見張りタイマーも来ないため dragPhase が RELEASE のまま
     * 残り続けていた。再生自体を取り消す文脈（掴み直し・退避・破棄等）では
     * 従来どおり破棄し、完了不能になった場合は末尾の ensureReleaseNotStuck
     * が P1-1 の復帰処理へ合流させる。
     * v3.9.20 (subtask 948): ただし preserveRelease の場合、末尾の復帰
     * 判定そのものは行わず、次の到着まで保留する（Codex先生
     * 再レビュー3回目 P2。本文末尾の分岐参照）。
     */
    private fun cancelCornerSlide(preserveRelease: Boolean = false) {
        if (!preserveRelease) releaseFacingCorner = null
        // v3.6.6: 到達後の最終再配置の予約が残っていたら無効化する（§50）
        cornerAuxRelayoutGen++
        // v3.9.0: 辺スライドの残り区間と最終行き先も破棄する（§64）
        slideSegments.clear()
        // v3.9.38 (subtask 1874): 世代を進め、経路も破棄する。中断された
        // アニメーターの遅延コールバック（cancel の後に届く終了通知を
        // 含む）は、世代不一致で座標の書き戻しも到着処理も行わない。
        slideGeneration++
        slidePathPoints = emptyList()
        slidePathCumLengths = FloatArray(0)
        slidePathTotalLength = 0f
        slideFinalCorner = -1
        slideTemporary = false
        slideMoved = false
        slideAxis = null
        // v3.9.8: 遅延中の表示更新は破棄する（掴み直し等で文脈が変わるため）
        val dc = deferredCrossfade
        deferredCrossfade = null
        if (dc != null) {
            if (preserveRelease && dragPhase == DragPhase.RELEASE &&
                dc.drawable === releasePlayDrawable
            ) {
                // v3.9.20 (subtask 942): 現行世代のリリース素材は次の
                // 到着へ引き継ぐ（止めず、保留のまま残す）
                deferredCrossfade = dc
                Log.d(
                    "ArrivalRelease",
                    "carry deferred crossfade over slide change res=${dc.resId}"
                )
            } else {
                (dc.drawable as? AnimatedImageDrawable)?.stop()
            }
        }
        val df = deferredFinishedDrawable
        if (preserveRelease && dragPhase == DragPhase.RELEASE &&
            df != null && df === releasePlayDrawable
        ) {
            // v3.9.20 (subtask 942): 現行世代のリリースの終了通知も
            // 次の到着へ引き継ぐ（世代番号・受取時刻ごと保持する）
            Log.d(
                "ArrivalRelease",
                "carry deferred release end over slide change"
            )
        } else {
            deferredFinishedDrawable = null
            deferredFinishedPlayGen = -1
            deferredFinishedReceivedAtMs = -1L
        }
        val animator = cornerSlideAnimator
        cornerSlideAnimator = null
        animator?.cancel()
        if (preserveRelease) {
            // v3.9.20 (subtask 948): 移動先だけが変わる文脈では、復帰判定を
            // この場で行わず、次の到着（finishSlideToCorner の末尾）まで
            // 待たせる（Codex先生 再レビュー3回目 P2）。スライド中に
            // リリース素材が止まり、Android の終了通知が届く前に反転すると、
            // ここで ensureReleaseNotStuck が先に復帰してしまっていた。
            // その後に届く終了通知は 945 のガードで正しく棄却されるものの、
            // 復帰先の finishSlideToCorner には「反転前にリリースが終わった」
            // という情報が届かず、到着で新しいリリースを開始して二度流しに
            // なっていた。判定を到着まで待たせれば、反転後に届いた終了通知は
            // スライド中の遅延として保持され、到着で deferredReleaseEnded
            // として効く（到着では dragPhase が RELEASE のままのため、
            // IME 到着リリースの発火条件にも入らない）。通知が一度も届かない
            // 場合も、到着時の ensureReleaseNotStuck が保険として復帰させる
            // ため、RELEASE は必ず抜ける。
            if (dragPhase == DragPhase.RELEASE && !releaseRecoveryDeferred) {
                releaseRecoveryDeferred = true
                Log.d(
                    "ReleasePlay",
                    "recovery deferred to next arrival" +
                        " gen=$releasePlayGeneration" +
                        " at=${SystemClock.uptimeMillis()}"
                )
            }
        } else {
            releaseRecoveryDeferred = false
            // v3.9.20 (subtask 942): 破棄した結果、現在のリリースが完了不能に
            // なっていたら復帰処理へ合流させる（P1-1／P1-2 の保険）
            ensureReleaseNotStuck("cancelCornerSlide")
        }
        // slideToCorner から呼ばれる場合もあるため、再評価は post で試す。
        postImeLayoutReevaluation("slide-cancel")
    }


    // ---------- v3.6.1: 上部滞在時の半透明化（仕様書 §45） ----------
    //
    // 【契機】本人の実機動画での指摘（2026-11-16）: フリックで画面上部
    // （天井）へ移動したマスコットが居座ると、ホーム画面のウィジェットや
    // 文字に被って読みにくい。底は入れ替わりが速いため問題は小さく、
    // 対策の主眼は上部滞在時。
    //
    // 【動作】次の全条件を満たす間だけ、本体（mascotStack の alpha）を
    // TOP_FADE_ALPHA（0.5）へ遷移させる:
    // 1. 設定「上部の半透明化」が有効（初期値 ON）。
    // 2. 本体が表示中で、出現・消滅フェード中でない。
    // 3. 実描画矩形（mascotVisualBoundsOnScreen）の上端が、実画面の
    //    高さの TOP_FADE_ZONE_FRACTION（25%）以内にある。
    // 4. アイドルである: ドラッグ／離しモーション中でない、隅フリックの
    //    スライド移動中でない、ピンチ／スライドリサイズ中でない、
    //    吹き出し・ブラウザ文小窓のどちらも表示中でない。
    // 条件が1つでも外れたら不透明（1.0）へ戻す。遷移は
    // TOP_FADE_DURATION_MS のイージング付きで、目標が変わらない再呼び
    // 出しでは何もしない（ドラッグ中の全 MOVE から呼ばれても軽い）。
    //
    // 【適用先の選定】alpha を変えるのは mascotStack のみ。レイヤー
    // ImageView の alpha は重ねクロスフェードの合成（合成 alpha 1.0 の
    // 維持）に使われており、コンテナ（rootView）の alpha は出現・消滅
    // フェードの管理下にあるため、どちらにも触らない。スタック全体へ
    // 一様に掛かるため、クロスフェード中の合成比も変わらない。

    /** 半透明化の目標アルファを現在の状態から決める（1f = 不透明）。 */
    private fun topFadeTargetAlpha(): Float {
        // v3.9.63 (sub 2206): 最小化中とひょっこり表示中は上部でも不透明。
        if (isEdgePeeking || Prefs.isSizeMinimized(this)) return 1f
        if (!Prefs.isTopFadeEnabled(this)) return 1f
        if (rootView == null || !isOverlayShown || overlayFadingOut) return 1f
        if (!positionInitialized) return 1f
        if (dragPhase != DragPhase.NONE) return 1f
        if (cornerSlideAnimator != null) return 1f
        if (pinchOrResizeActive) return 1f
        if (bubbleAttached || browserTextAttached) return 1f
        // subtask 1581 工程3修正1 (P2): 拡大モード中は不透明を保つ。
        // 描画矩形がクリップ全体の変換後 union（最終フレームよりずっと
        // 上まで届く）で計算されるため、上隅のリリース中に通常の判定を
        // すると、着地した最終フレーム自体は上端ゾーンの外でも半透明化へ
        // 向かってしまう（Codexレビュー指摘）。
        if (releaseExpandedActive) return 1f
        // subtask 1581 工程3修正1 (P2): 着地直後のクロスフェード中は、
        // 旧リリースレイヤーが退場するまでフェード判断を保留する。
        // 拡大を抜けた直後でも、旧レイヤーの退場が済むまでは描画矩形が
        // クリップ全体の変換後 union のままのため、同じく着地後だけ
        // 薄くなる場合がある。フェード完了で旧レイヤーは退場し、描画矩形
        // は待機素材のものへ戻るため、保留はその250ms間だけ。
        if (stateFadeInProgress && fadingOutAssetRes in DRAG_RELEASE_POOL) return 1f
        val zonePx = realScreenSize().y * TOP_FADE_ZONE_FRACTION
        return if (mascotVisualBoundsOnScreen().top <= zonePx) TOP_FADE_ALPHA else 1f
    }

    /**
     * 半透明化の状態を現在条件へ合わせる。呼び出し元: applyWindowGeometry
     * （位置・サイズの全変更）、layoutAuxiliaryWindows の末尾（小窓の
     * 付け外し）、ドラッグ開始・終了、離しモーション終了、スライド移動の
     * 開始、設定トグルの変更通知（ACTION_REFRESH_TOP_FADE）。
     */
    private fun updateTopFade() {
        val stack = mascotStack ?: return
        // v3.9.42 (subtask 1962): IME フェードが動いている間・隠れて
        // いる間は、mascotStack.alpha を updateImeFade に譲る。両方の
        // アニメーターが同じプロパティを書くと競合するため、ここでは
        // 何もしない。フェードイン完了時に updateImeFade 側から
        // updateTopFade() を呼んで状態を張り直す。
        if (imeFadeTarget == 0f || imeFadeAnimator != null) return
        val target = topFadeTargetAlpha()
        if (target == topFadeTarget) return
        topFadeTarget = target
        topFadeAnimator?.cancel()
        topFadeAnimator = null
        val from = stack.alpha
        if (from == target) return
        val animator = ValueAnimator.ofFloat(from, target)
        animator.duration = TOP_FADE_DURATION_MS
        animator.interpolator = DecelerateInterpolator()
        animator.addUpdateListener { anim ->
            if (topFadeAnimator !== anim) return@addUpdateListener
            mascotStack?.alpha = anim.animatedValue as Float
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (topFadeAnimator === animation) topFadeAnimator = null
            }

            override fun onAnimationCancel(animation: Animator) {
                if (topFadeAnimator === animation) topFadeAnimator = null
            }
        })
        topFadeAnimator = animator
        animator.start()
    }

    /** 半透明化の遷移を取り消し、スタックを不透明へ即時に戻す（片付け用）。 */
    private fun cancelTopFade() {
        topFadeAnimator?.cancel()
        topFadeAnimator = null
        topFadeTarget = 1f
        mascotStack?.alpha = 1f
    }

    // --- v3.9.42: IME表示中のフェードアウト（subtask 1962） ---
    //
    // 【仕様】キーボード（IME）が表示されている間、本体＋小窓のすべてを
    // フェードで消し、閉じたらフェードで戻す。フェードは表示（alpha）
    // だけを扱い、座標・隅ID・保存値には一切触れない。駆動は
    // refreshImeDrivenLayout（IME検知の再評価）と layoutAuxiliaryWindows
    // の末尾（小窓の付け直し後の張り直し）から行う。検知基盤
    // （imeTopPx・250msポーリング・a11y経路）は従来どおり流用する。
    //
    // 【alpha 経路の分離】既存の alpha 操作とは別の経路を使う:
    // - 出現・消滅フェードはコンテナ（rootView）の alpha。
    // - リサイズマスクは窓パラメータ（overlayParams.alpha、0.02）。
    //   IME フェードはどちらにも触らないため、マスクの復帰（退出時に
    //   overlayParams.alpha=1f を渡す箇所）と干渉しない。マスク中は窓
    //   レベルの alpha が 0.02 になるため、ビューの alpha が何であれ
    //   窓ごと見えなくなり、復帰時に IME フェードの値がそのまま残る。
    // - 上部滞在時の半透明化（updateTopFade）は mascotStack.alpha を
    //   使う。IME フェードも同じプロパティを 1 本の ValueAnimator で
    //   駆動するが、両方のアニメーターが同時に走らないよう、IME フェード
    //   が動いている間・隠れている間は updateTopFade を止める
    //   （updateTopFade 先頭のガード）。フェードイン完了時に
    //   updateTopFade() を呼んで半透明化の状態を張り直す。
    // - 小窓（吹き出し・ブラウザ文）は別窓のため、それぞれのビューの
    //   alpha を同じアニメーターで連動させる。消滅フェード中の小窓
    //   （bubbleFadingOut / browserTextFadingOut）は除去へ向かっている
    //   ため書き込まず、IME フェードで蘇らせない。
    //
    // 【タッチ】消えている間のタッチは窓ごと透過させる（見えないマスコットを
    // 誤って掴んで隅を動かさないため）。判定ビューの isEnabled だけでは
    // 窓自体がタッチを吸うため不十分で、窓パラメータの FLAG_NOT_TOUCHABLE
    // を切り替える（subtask 1974 ③の原因と対策。対象は本体窓・吹き出し窓・
    // ブラウザ文小窓の3窓）。フェードイン開始時に有効化へ戻す。ドラッグ／
    // スライド／ピンチ・リサイズ中にフェードアウトが完了した場合は、進行中の
    // ジェスチャーを切らないよう切り替えを先送りし、後の張り直しで無効化する。

    /** IME フェードの目標アルファ（0f = IME表示中で消す、1f = 通常）。 */
    private fun imeFadeTargetAlpha(): Float = if (imeTopPx != null) 0f else 1f

    /** IME フェードの alpha を本体＋小窓へ一斉に適用する。消滅フェード中
     *  （除去へ向かっている）の小窓には書き込まない。 */
    private fun applyImeFadeAlpha(alpha: Float) {
        mascotStack?.alpha = alpha
        if (!bubbleFadingOut) bubbleView?.alpha = alpha
        if (!browserTextFadingOut) browserTextView?.alpha = alpha
    }

    /** IME フェードに伴うタッチの有効／無効。
     * subtask 1974: 判定ビュー（touchView）の isEnabled だけでは足りない。
     * 本体窓のコンテナが OnTouchListener で窓内のタッチをすべて吸収する
     * 設計（showOverlay の setOnTouchListener { _, _ -> true }、仕様書
     * §25）のため、ビューを無効化しても窓自体がタッチを食い続け、透明な
     * ままキーボード上のキーが入力できなくなる（③の原因）。そのため窓
     * パラメータの FLAG_NOT_TOUCHABLE を切り替え、窓ごとタッチを透過
     * させる。吹き出し窓・ブラウザ文小窓も同じく透過させる（従来は
     * ここが触っておらず、透明なままキーボード上のキーを食っていた）。
     * 無効化は指が画面に触れている間（ドラッグ中）・スライド中・ピンチ／
     * リサイズ中だけ先送りし、進行中のジェスチャーを切らない。先送りした
     * 分は後の張り直し（updateImeFade の定常分岐と onDragFinished）で拾う。
     * なお、離しモーション再生中（RELEASE）は指が既に離れているため、
     * 窓フラグの切り替えは先送りしない（touchView の isEnabled だけは
     * 従来どおり DRAGGING 以外でも無効化を先送りする）。 */
    private fun setImeFadeTouchEnabled(enabled: Boolean) {
        val blocked = !enabled
        // 判定ビュー：従来どおり。無効化はドラッグ／スライド中でない時にだけ行う。
        val touch = touchView
        if (touch != null) {
            if (enabled || (dragPhase == DragPhase.NONE && cornerSlideAnimator == null)) {
                touch.isEnabled = enabled
            }
        }
        // 本体窓：窓ごとタッチ透過にする。指が触れている間・スライド中・
        // ピンチ／リサイズ中は切り替えを先送りする。
        if (enabled || (dragPhase != DragPhase.DRAGGING && cornerSlideAnimator == null &&
                !pinchOrResizeActive)
        ) {
            setWindowTouchBlocked(overlayParams, rootView, blocked)
        }
        // 小窓：吹き出し窓・ブラウザ文小窓も同じく透過させる。小窓に
        // ジェスチャーは無いので即時切り替える。
        // v3.9.63 (sub 2206): IME と A/B のタッチ透過を同じ窓フラグへ合成する。
        updateBubbleTouchMode(imeBlocked = blocked)
        syncBubbleStrip()
        setWindowTouchBlocked(
            browserTextParams, browserTextView?.takeIf { browserTextAttached }, blocked
        )
    }

    /** 1つの窓のタッチ透過（FLAG_NOT_TOUCHABLE）を切り替える。窓が
     *  付いていない（view が null の）場合は何もしない。フラグが既に
     *  目的の状態なら updateViewLayout を呼ばない（冪等）。パラメータは
     *  付け直し時にも使い回すため、フラグの変更はパラメータへ書き込んで
     *  から反映する。applyWindowGeometry 等は同じパラメータオブジェクトを
     *  使い回すため、ここで付けたフラグは幾何更新で消えない。 */
    private fun setWindowTouchBlocked(
        params: WindowManager.LayoutParams?,
        view: View?,
        blocked: Boolean
    ) {
        if (params == null || view == null) return
        val had = (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        if (had == blocked) return
        if (blocked) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w("MascotService", "updateViewLayout failed in setWindowTouchBlocked", e)
        }
    }

    /**
     * IME表示に合わせて本体＋小窓のフェードを駆動する。呼び出し元:
     * refreshImeDrivenLayout（IME検知の再評価）と layoutAuxiliaryWindows
     * の末尾（小窓の付け直し後の張り直し）。
     * 目標が変わらない呼び出しでは何もしないが、IME表示中（目標 0f）
     * は他経路で小窓の alpha が 1f へ戻されていないか張り直す。
     */
    private fun updateImeFade() {
        if (rootView == null || !isOverlayShown) return
        val target = imeFadeTargetAlpha()
        if (target == imeFadeTarget && imeFadeAnimator == null) {
            // 目標変化なし。IME表示中は、表示パス側で alpha=1f へ
            // 戻された小窓が無いか張り直す（幽霊化の逆＝見えてしまう側の対策）。
            if (target == 0f) {
                applyImeFadeAlpha(0f)
                setImeFadeTouchEnabled(false)
                // subtask 1974: 表示中の吹き出しがあればタイマーを止めて
                // 保留する（表示パス側からの再開を防ぐ安全網。主経路は
                // 目標変化時の holdBubbleForIme）。
                holdBubbleForIme()
            } else {
                setImeFadeTouchEnabled(true)
                // subtask 1974: フェードが戻り切っている状態で保留が
                // 残っていれば、ここで再表示する。
                releaseBubbleHoldForIme()
            }
            return
        }
        // 目標が変わる：上部フェードを止める（アニメーターだけ止め、
        // alpha は触らない。現在の alpha をフェードの開始値にする。
        // cancelTopFade は alpha=1f へ即時戻すため使わない）。
        topFadeAnimator?.cancel()
        topFadeAnimator = null
        topFadeTarget = 1f
        imeFadeAnimator?.cancel()
        imeFadeAnimator = null
        imeFadeTarget = target
        if (target == 0f) {
            // subtask 1974: キーボードが開いたら吹き出しを保留する
            // （表示中のものはタイマーを止めて閉じるまで待つ）。
            holdBubbleForIme()
        }
        val stack = mascotStack ?: return
        val from = stack.alpha
        if (target == 1f) setImeFadeTouchEnabled(true)
        if (from == target) {
            applyImeFadeAlpha(target)
            if (target == 1f) {
                updateTopFade()
                // subtask 1974: 既に不透明なら、保留中の吹き出しを
                // ここで再表示する（アニメーターを待たない）。
                releaseBubbleHoldForIme()
            }
            return
        }
        val animator = ValueAnimator.ofFloat(from, target)
        animator.duration = IME_FADE_DURATION_MS
        animator.interpolator = DecelerateInterpolator()
        animator.addUpdateListener { anim ->
            if (imeFadeAnimator !== anim) return@addUpdateListener
            applyImeFadeAlpha(anim.animatedValue as Float)
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (imeFadeAnimator !== animation) return
                imeFadeAnimator = null
                applyImeFadeAlpha(target)
                if (target == 0f) {
                    setImeFadeTouchEnabled(false)
                } else {
                    // 復帰時は上部フェードの状態を張り直す。
                    updateTopFade()
                    // subtask 1974: フェードインが終わったら、保留中の
                    // 吹き出しを再表示する。
                    releaseBubbleHoldForIme()
                }
            }

            override fun onAnimationCancel(animation: Animator) {
                if (imeFadeAnimator === animation) imeFadeAnimator = null
            }
        })
        imeFadeAnimator = animator
        animator.start()
    }

    /**
     * subtask 1974: キーボードが開いたときに吹き出しを保留する。
     * 表示中の吹き出しがあれば、自動進行タイマーを残り時間付きで止め、
     * 閉じるまで再表示を待つ。表示中の出現・遷移アニメーションは止め、
     * IMEフェードのアニメーターへ alpha の主導権を渡す（両方が同じ
     * プロパティを書くとちらつくため）。セッションが無ければ何もしない。
     */
    private fun holdBubbleForIme() {
        if (currentBubbleMessage() == null) return
        bubbleHeldForIme = true
        disarmBubbleTimer(capture = true)
        bubbleView?.animate()?.cancel()
    }

    /**
     * subtask 1974: キーボードが閉じたときに保留した吹き出しを再表示する。
     * 保留が無ければ何もしない。表示は syncBubbleView に任せるため、
     * 残り時間からのタイマー再開・出現アニメーション・配置はそちらが
     * 行う（IMEが再び開いていれば syncBubbleView 側のゲートで再保留になる）。
     */
    private fun releaseBubbleHoldForIme() {
        if (!bubbleHeldForIme) return
        bubbleHeldForIme = false
        if (currentBubbleMessage() != null) syncBubbleView()
    }

    /**
     * v3.5.5: 離しモーションを必ずフレーム0から再生し直す専用経路
     * （レビュー文書 §6.2 ケース1〜4。Codex 読解の優先順位2）。
     * プール切替の手続き（世代・プールキー・レイアウト・呼吸）は
     * switchAnimPool と同等に行うが、表示への反映は「未再生の新しい
     * Drawable インスタンス」を前提に行う:
     * 1. プリフェッチ済みのキャッシュがあれば、それを新規インスタンスとして
     *    90ms クロスフェードで表示する（ケース1: 連続ドラッグ）。
     * 2. キャッシュが無く、表示中が離し素材そのものなら、表示中インスタンスを
     *    ピン留めして finishedDrawable を解除し、stop()→start() で明示的に
     *    フレーム0へ巻き戻す（ケース3: 先読みが間に合わなかった場合）。
     *    AnimatedImageDrawable.start() は再生中の呼び出しでは巻き戻らない
     *    ため、必ず stop() を先に呼ぶ。
     * 3. それ以外（初回ドラッグ等）は背景デコードを要求し、完了時点で
     *    再生世代と DragPhase がまだ RELEASE の場合にのみ反映する。
     * 終了監視は見張りタイマー経由で、世代＋インスタンス＋RELEASE の一致を
     * 一度だけ確認する（onAnimFinished 側で releaseEndHandledFor を使う）。
     * v3.9.20 (subtask 939): 終了の受理条件を「現在の再生の素材そのもの
     * （現行レイヤーへ反映済み）＋世代一致」へ厳格化した。デコード・表示
     * より先に RELEASE が立つ隙間で、旧素材の終了を取り違えるのを防ぐ
     * （受理条件の詳細は onAnimFinished の RELEASE 分岐を参照）。
     * v3.9.20 (subtask 942): 再生できない経路（ケース2のデコード失敗・
     * 静止画フォールバック、ケース1の静止画キャッシュ）は、終了通知が
     * 永遠に来ないため、そのままでは RELEASE が残り続ける。いずれも
     * recoverReleaseWithoutPlayback で復帰処理へ合流させる
     * （Codex先生レビュー P1-1）。
     */
    private fun playReleaseFromStart(
        avoidSameInstanceRestart: Boolean = false
    ) {
        animGen++
        animPoolKey = POOL_KEY_DRAG_RELEASE
        animPool = DRAG_RELEASE_POOL
        dragPhase = DragPhase.RELEASE
        releasePlayId++
        releasePlayGeneration = releasePlayId
        releaseEndHandledFor = null
        // v3.9.20 (subtask 945): 新しい再生が始まるので、前回の復帰済み
        // リリースの記録は解除する（遅い終了の棄却は今回の再生には
        // 適用しない。今回の終了判定は judgeReleaseEnd が担う）
        completedReleaseDrawable = null
        // v3.9.20 (subtask 939): 新しい再生の素材はまだ現行レイヤーへ
        // 反映されていない。反映済み素材の記録を消し、その間（特に
        // ケース2のデコード待ち）に届く旧素材の終了通知を、受理対象から
        // 外す。反映のたびに各経路が記録し直す。
        releasePlayDrawable = null
        releasePlayDrawableGen = 0
        releasePlayStartedAtMs = SystemClock.uptimeMillis()
        releasePlaySameInstanceRestart = false
        // switchAnimPool と同じく、前プールの先読みは破棄する
        releasePendingDrawable()
        layoutGestureView()
        if (animWrap != null) startBreathing()
        val cached = releaseDrawableCache
        releaseDrawableCache = null
        // v3.9.34 (subtask 1461): キャッシュが保持していた素材を今回の
        // 再生素材にする（保持素材は releaseDrawableCacheRes で記録して
        // ある）。消費したら記録も 0 へ戻す。
        val cachedRes = releaseDrawableCacheRes
        releaseDrawableCacheRes = 0
        if (cached != null && cached !is AnimatedImageDrawable) {
            // v3.9.20 (subtask 942): 先読み結果が静止画フォールバック
            // だった場合、その素材では終了通知が来ず RELEASE が残る。
            // 再生できる素材ではないため、復帰処理へ合流させる
            // （Codex先生レビュー P1-1。通常は prefetchReleaseDrawable
            // 側で静止画をキャッシュしないため、ここは防御側）
            Log.d(
                "ReleasePlay",
                "case1 cached instance is static gen=$releasePlayGeneration" +
                    " at=${SystemClock.uptimeMillis()}"
            )
            recoverReleaseWithoutPlayback("static fallback (cached)")
            return
        }
        if (cached != null) {
            // ケース1: 先読み済みの未再生インスタンスへクロスフェード
            // （crossfadeToDrawable が currentAssetRes の更新・start()・
            // 見張りタイマーの張り直しまで担う）
            // subtask 931: 実機での切り分け用に経路をログへ残す
            // （通常のドラッグ離しはほぼこちら。IME到着は先読みが無いため
            // ほぼケース2になる）。
            Log.d(
                "ReleasePlay",
                "case1 cached instance gen=$releasePlayGeneration" +
                    " at=$releasePlayStartedAtMs"
            )
            // v3.9.20 (subtask 939): この再生の素材として記録し、終了
            // コールバックを現行世代で登録し直す（先行デコード時点の
            // コールバックは古い世代を捕捉しているため、そのままだと
            // 本物の終了まで世代不一致で弾かれてしまう）。
            releasePlayRes = cachedRes
            releasePlayDrawable = cached
            releasePlayDrawableGen = releasePlayGeneration
            registerAnimEndCallback(cached, releasePlayGeneration)
            // v3.9.22 再レビュー修正（subtask 1079、P2・1050）: 終了済み
            // 旧素材の保持印（finishedDrawable）はここでは消さない。
            // crossfadeToDrawable が旧レイヤーの固定を終えてから解除
            // する（先に消すと固定処理が旧素材を start() して巻き戻る）。
            crossfadeToDrawable(cached, releasePlayRes, true, RELEASE_FADE_MS)
            return
        }
        // v3.9.22 レビュー修正（subtask 1076）: 到着リリース経由
        // （avoidSameInstanceRestart=true）ではケース3へ入らず、下の
        // ケース2（新規デコード）で未使用のインスタンスを使う。
        // 独立した到着が連続した場合に、表示中の旧インスタンスの
        // 巻き戻しで二度流しになる経路を塞ぐ。ドラッグ経路は従来
        // どおりケース3を使う。
        // v3.9.34 (subtask 1461): リリースプールが複数本になったため、
        // ケース3の対象は「表示中の素材がリリースプールのいずれか」とする
        // （従来の anim_drag_release 単独判定から拡大）。再生素材は
        // 表示中のもの（releasePlayRes = currentAssetRes）で固定する。
        // v3.9.34 レビュー修正 (subtask 1515、指摘2): 先読みが進行中の
        // 場合は、今回の抽選（releasePrefetchRes）が表示中の素材と
        // 一致する時だけケース3を使う。前のリリース表示中に再ドラッグ
        // して先読みが終わる前に離すと、従来はケース3が先読み待ちより
        // 先に実行され、先読みが別素材を選んでいても表示中の素材を
        // 再始動していた。別素材が選ばれている場合はケース3へ入らず、
        // 下のケース2（先読み待ち）で選択済み素材のデコード結果を使う。
        val inflightSelectedRes =
            if (releaseDecodeInFlight) releasePrefetchRes else 0
        // v3.9.34 レビュー第3回修正（第2回指摘3の残存）: 先読みの選択が
        // ケース3で消費済みの場合は、その抽選を再利用しない。デコード
        // 完了前にもう一度掴んで離すと、従来はケース3の判定が消費の
        // 記録を見ないため同じ抽選をもう一度使い、ケース2も消費済みの
        // 先読みを待ってその選択を今回の再生に使えた。消費済みの選択は
        // ケース3・ケース2の両方で再利用の対象から外し、下のケース2の
        // 直接デコードで新しく抽選し直す（先読みのデコード結果は完了時
        // に消費済みとして破棄されるため、再生へは回らない）。
        val inflightConsumed =
            inflightSelectedRes != 0 &&
                inflightSelectedRes == releaseCase3ConsumedRes
        if (!avoidSameInstanceRestart && !inflightConsumed &&
            currentAssetRes in DRAG_RELEASE_POOL &&
            (inflightSelectedRes == 0 ||
                inflightSelectedRes == currentAssetRes)
        ) {
            // ケース3: 表示中インスタンスの明示リスタート
            // v3.9.34 レビュー第2回修正（指摘3）: 先読みの抽選が表示中と
            // 一致してケース3に入った場合、その抽選はこの再生で消費
            // されたものとして記録する。先読みのデコード結果が後から
            // 完了しても、キャッシュへ残して次のリリースへ持ち越さない
            // （prefetchReleaseDrawable の完了側で照合する）。
            if (inflightSelectedRes != 0) {
                releaseCase3ConsumedRes = inflightSelectedRes
            }
            val drawable = layerViews[currentLayerIdx]?.drawable
            if (drawable != null) {
                // subtask 931: ここは同一インスタンスの先頭からの再生し直し。
                // 遅延したリリース終了の直後に IME 到着が重なると二度流しに
                // なるため、finishSlideToCorner 側で該当する到着を弾いている。
                // それ以外の到達（ドラッグ中の再離し等）は従来どおり。
                Log.d(
                    "ReleasePlay",
                    "case3 restart current instance gen=$releasePlayGeneration" +
                        " at=${SystemClock.uptimeMillis()}"
                )
                pinCurrentAnimLayer()
                // subtask 1581 工程3修正1 (P2): 同一インスタンスの
                // 再始動（ケース3）は crossfadeToDrawable を通らないため、
                // ここで再生ごとの変形初期化と拡大モードへの進入を行う。
                // 前のリリースで窓が拡大したまま再ドラッグした場合、
                // 初期化を飛ばすと揺れ・押下・解放の変形が残る。
                resetReleaseTransformState()
                enterReleaseExpanded()
                finishedDrawable = null
                // v3.9.29 レビュー修正 (subtask 1314): 明示的な再生し
                // 直しなので、打ち切り記録からも外す（このインスタンス
                // は今の世代の再生として最初から再生する）。
                abortedReleaseDrawables.remove(drawable)
                (drawable as? AnimatedImageDrawable)?.stop()
                // v3.9.20 (subtask 939): 停止した前回再生の終了通知が
                // 非同期に届く場合、旧世代のコールバック経由なら世代
                // 不一致で弾けるよう、終了コールバックの登録し直しは
                // stop() の後に行う。新コールバック側へ届いた場合の
                // 備えは、onAnimFinished 側の再開直後シールド
                // （RELEASE_STALE_END_WINDOW_MS）。
                registerAnimEndCallback(drawable, releasePlayGeneration)
                releasePlayRes = currentAssetRes
                releasePlayDrawable = drawable
                releasePlayDrawableGen = releasePlayGeneration
                releasePlaySameInstanceRestart = true
                releasePlayStartedAtMs = SystemClock.uptimeMillis()
                (drawable as? AnimatedImageDrawable)?.start()
                armAnimWatchdog(drawable, releasePlayRes)
                return
            }
        }
        // subtask 931: ケース2（非同期デコード）。IME到着は先読みが無いため
        // ほぼこちらになり、到着から再生開始までデコード待ちが入る。
        Log.d(
            "ReleasePlay",
            "case2 async decode gen=$releasePlayGeneration" +
                " at=$releasePlayStartedAtMs"
        )
        // ケース2・4: デコード要求（反映は世代と状態の確認付き。
        // 見送ったインスタンスは停止して破棄する）
        val myPlayId = releasePlayId
        val myGen = animGen
        fun applyCase2Drawable(drawable: android.graphics.drawable.Drawable) {
            if (releasePlayId != myPlayId || animGen != myGen ||
                dragPhase != DragPhase.RELEASE ||
                animPoolKey != POOL_KEY_DRAG_RELEASE
            ) {
                (drawable as? AnimatedImageDrawable)?.stop()
                return
            }
            // v3.9.20 (subtask 942): 静止画フォールバックでは終了通知も
            // 見張りタイマーも来ないため、この素材ではリリースを再生
            // できない。まだ同じ世代のうちに復帰処理へ合流させる
            // （Codex先生レビュー P1-1。検証ケース「静止画だけ成功」）
            if (drawable !is AnimatedImageDrawable) {
                recoverReleaseWithoutPlayback("static fallback (case2)")
                return
            }
            // v3.9.20 (subtask 939): 反映時点で、この再生の素材として
            // 記録し、終了コールバックを現行世代で登録し直す。ここで
            // 記録するまでは releasePlayDrawable が null のため、デコード
            // 待ちの間に届いた旧素材の終了通知は全て破棄される。
            releasePlayDrawable = drawable
            releasePlayDrawableGen = myPlayId
            registerAnimEndCallback(drawable, myPlayId)
            // v3.9.22 再レビュー修正（subtask 1079、P2・1050）: 終了済み
            // 旧素材の保持印（finishedDrawable）はここでは消さない。
            // crossfadeToDrawable が旧レイヤーの固定を終えてから解除
            // する（ケース1と対称）。
            // v3.9.34 (subtask 1461): 今回の再生素材は releasePlayRes
            // （先読み待ちなら先読みが選んだ素材、直接デコードなら
            // この再生で選んだ素材）。尺・描画矩形もこの値で引く。
            crossfadeToDrawable(drawable, releasePlayRes, true, RELEASE_FADE_MS)
        }
        fun applyCase2Failure() {
            // v3.9.20 (subtask 942): デコード失敗（アニメーション・
            // 静止画の両方）または実行キューへの投入失敗。終了通知は
            // 永遠に来ないため、まだ同じ世代なら復帰処理へ合流させる
            // （Codex先生レビュー P1-1。検証ケース「デコード失敗」）
            if (releasePlayId == myPlayId && animGen == myGen &&
                dragPhase == DragPhase.RELEASE &&
                animPoolKey == POOL_KEY_DRAG_RELEASE
            ) {
                recoverReleaseWithoutPlayback("decode failed (case2)")
            }
        }
        // v3.9.27 レビュー修正（subtask 1264、継続P2）: 先行デコード
        // （prefetchReleaseDrawable）が進行中のまま到着した場合は、
        // 同じ素材へ2回目のデコードを発行しない。先行デコードの
        // 結果を待ってケース2として適用する（IME到着時の二重
        // デコードの解消）。
        // v3.9.27 再レビュー修正（subtask 1268、継続P2付記）: 完了
        // 待ちにタイムアウトを入れる。先行デコードの完了通知が
        // 来ないまま（デコード側の異常など）だと、待ちが永久に
        // 残りリリースが始まらない。
        // v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-3）:
        // タイムアウト時の復帰方法を「新規デコードの再発行」から
        // 「待ちを打ち切って状態を復帰させる」へ変えた。デコード
        // は単一スレッドの実行キュー（requestDecode）で動くため、
        // 先行デコード自体が返らない異常では、同じキューへ積んだ
        // 再試行も後ろに並ぶだけで進まない（先生の指摘）。復帰は
        // 世代照合のうえ recoverReleaseWithoutPlayback へ合流
        // させる。先行デコードが遅れて完了した場合、その結果は
        // 待ちが取り下げ済みのためキャッシュ経路へ回る（固定素材
        // のみで、世代固有の解釈は持たない）か、別の再生の待ちへ
        // 世代照合つきで渡るため、この再生の画面を書き換える
        // ことはない。
        // v3.9.34 レビュー第3回修正（第2回指摘3の残存）: 先読みの選択が
        // ケース3で消費済みの場合は、そのデコードを待たない（結果は
        // 消費済みとして破棄され、今回の再生には使わない）。下の直接
        // デコードで新しく抽選し直す。
        if (releaseDecodeInFlight && !inflightConsumed) {
            Log.d(
                "ReleasePlay",
                "case2 waits for in-flight prefetch gen=$releasePlayGeneration"
            )
            // v3.9.34 (subtask 1461): 先読みが選んだ素材を今回の再生素材
            // にする（先読みの選択は releasePrefetchRes に記録してある。
            // 0 の場合は従来の既定素材へフォールバックするが、inFlight が
            // 立っている場合は先読みが必ず選んでいるため通常は起きない）。
            releasePlayRes = if (releasePrefetchRes != 0) {
                releasePrefetchRes
            } else {
                DRAG_RELEASE_RES
            }
            var prefetchWaitSettled = false
            val prefetchWaiter: (android.graphics.drawable.Drawable?) -> Unit =
                { drawable ->
                    if (!prefetchWaitSettled) {
                        prefetchWaitSettled = true
                        if (drawable != null) {
                            applyCase2Drawable(drawable)
                        } else {
                            applyCase2Failure()
                        }
                    }
                }
            releasePrefetchWaiters.add(prefetchWaiter)
            handler.postDelayed({
                if (prefetchWaitSettled) return@postDelayed
                prefetchWaitSettled = true
                releasePrefetchWaiters.remove(prefetchWaiter)
                Log.d(
                    "ReleasePlay",
                    "case2 prefetch wait timed out; recover " +
                        "gen=$releasePlayGeneration"
                )
                // v3.9.27 再々々々レビュー修正（subtask 1283、
                // 継続P2-3）: 再デコードは発行しない（同じ単一
                // スレッドのキューでは進まない）。まだ同じ世代
                // なら、待機中の再生を打ち切って状態を復帰させる
                // （applyCase2Failure と同じ世代照合）。
                if (releasePlayId == myPlayId && animGen == myGen &&
                    dragPhase == DragPhase.RELEASE &&
                    animPoolKey == POOL_KEY_DRAG_RELEASE
                ) {
                    recoverReleaseWithoutPlayback(
                        "prefetch wait timed out (case2)"
                    )
                }
            }, RELEASE_DECODE_WAIT_TIMEOUT_MS)
            return
        }
        // v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-3）:
        // 直接デコードにも同じ上限を入れる。デコードが返らない
        // まま（実行キューが詰まる等）だと、成功・失敗どちらの
        // 通知も来ず RELEASE が残り続ける。タイムアウトしたら
        // 失敗として復帰させ、遅れて届いた結果は破棄する（成功
        // 側は settled で弾き、万一すり抜けても applyCase2Drawable
        // の世代照合で止まる）。
        var case2Settled = false
        handler.postDelayed({
            if (case2Settled) return@postDelayed
            case2Settled = true
            Log.d(
                "ReleasePlay",
                "case2 decode timed out; recover " +
                    "gen=$releasePlayGeneration"
            )
            applyCase2Failure()
        }, RELEASE_DECODE_WAIT_TIMEOUT_MS)
        // v3.9.34 (subtask 1461): 先読みがない場合はこの再生でプールから
        // 1本をランダムに選び、その素材を直接デコードする。選んだ素材は
        // releasePlayRes に記録し、applyCase2Drawable が尺・描画矩形を
        // 引く参照先にする。
        releasePlayRes = DRAG_RELEASE_POOL.random()
        requestDecode(releasePlayRes, { drawable ->
            if (case2Settled) {
                (drawable as? AnimatedImageDrawable)?.stop()
                return@requestDecode
            }
            case2Settled = true
            applyCase2Drawable(drawable)
        }, {
            if (case2Settled) return@requestDecode
            case2Settled = true
            applyCase2Failure()
        })
    }

    /** v3.3: バネ演出の更新ループを起動する（多重起動はしない）。 */
    private fun startDragTiltLoop() {
        if (dragTiltLoopActive) return
        dragTiltLoopActive = true
        dragTiltLastTickMs = SystemClock.uptimeMillis()
        handler.postDelayed(dragTiltRunnable, DRAG_TILT_TICK_MS)
    }

    /** 揺れ演出を止め、傾きとボブを初期状態へ戻す（ウィンドウ除去時）。 */
    private fun stopDragTiltLoop() {
        dragTiltLoopActive = false
        handler.removeCallbacks(dragTiltRunnable)
        dragTiltDeg = 0f
        dragTiltVelDegSec = 0f
        dragSwayPhaseRad = 0f
        dragSwayBobPx = 0f
        mascotStack?.rotation = 0f
        mascotStack?.translationY = 0f
    }

    /**
     * v3.5.1: ドラッグ中の「ゆらゆら」揺れの周期更新。DRAG_TILT_TICK_MS
     * ごとに弱減衰バネを半陰的オイラー積分で1ステップ進め、キャラ表示
     * スタック（mascotStack）の rotation へ適用する。
     * - 掴まれている間（DRAGGING）: 位相を進め、目標角を
     *   sin（位相）× DRAG_SWAY_MAX_DEG の穏やかな往復にする。バネが
     *   遅れて追随するため、指の動きとは独立した小さな揺れになる。
     *   あわせて2倍周期の微小な上下動（ボブ）を translationY に付ける。
     * - 離した後（RELEASE / NONE）: 目標角 0 へバネで戻り、静止したら
     *   ループ自体を止める（常駐負荷にしない）。
     * v3.3〜v3.5 の速度連動の傾きは廃止した（本人の新仕様: ドラッグ中は
     * アニメーションを変えず、揺れだけ付ける）。
     * 適用先は mascotStack のみ。吹き出し窓・本体窓・判定ビュー・ラッパー
     * （呼吸/ホップ用 animWrap）には一切触らない。
     */
    private fun tickDragTilt() {
        if (!dragTiltLoopActive) return
        val now = SystemClock.uptimeMillis()
        var dtSec = (now - dragTiltLastTickMs) / 1000f
        dragTiltLastTickMs = now
        if (dtSec <= 0f) dtSec = DRAG_TILT_TICK_MS / 1000f
        if (dtSec > 0.05f) dtSec = 0.05f
        val grabbed = dragPhase == DragPhase.DRAGGING
        if (grabbed) {
            dragSwayPhaseRad += dtSec * (2f * Math.PI.toFloat() / DRAG_SWAY_PERIOD_SEC)
            if (dragSwayPhaseRad >= 2f * Math.PI.toFloat()) {
                dragSwayPhaseRad -= 2f * Math.PI.toFloat()
            }
        }
        val targetDeg = if (grabbed) {
            kotlin.math.sin(dragSwayPhaseRad) * DRAG_SWAY_MAX_DEG
        } else {
            0f
        }
        val damping = 2f * DRAG_TILT_SPRING_ZETA * kotlin.math.sqrt(DRAG_TILT_SPRING_K)
        val accel = DRAG_TILT_SPRING_K * (targetDeg - dragTiltDeg) - damping * dragTiltVelDegSec
        dragTiltVelDegSec += accel * dtSec
        dragTiltDeg += dragTiltVelDegSec * dtSec
        // 安全クランプ（想定外の発散防止。バネ自体は ±数度に収まる）
        if (dragTiltDeg > 22f) {
            dragTiltDeg = 22f
            dragTiltVelDegSec *= 0.5f
        } else if (dragTiltDeg < -22f) {
            dragTiltDeg = -22f
            dragTiltVelDegSec *= 0.5f
        }
        mascotStack?.rotation = dragTiltDeg
        // 上下のボブは目標へなだらかに寄せる（離したら 0 へ戻す）
        val bobTargetPx = if (grabbed) {
            kotlin.math.sin(dragSwayPhaseRad * 2f) * DRAG_SWAY_BOB_DP * resources.displayMetrics.density
        } else {
            0f
        }
        dragSwayBobPx += (bobTargetPx - dragSwayBobPx) * (dtSec * 10f).coerceIn(0f, 1f)
        mascotStack?.translationY = dragSwayBobPx
        val settled = !grabbed &&
            kotlin.math.abs(dragTiltDeg) < 0.05f &&
            kotlin.math.abs(dragTiltVelDegSec) < 0.6f &&
            kotlin.math.abs(dragSwayBobPx) < 0.2f
        if (settled) {
            dragTiltDeg = 0f
            dragTiltVelDegSec = 0f
            dragSwayPhaseRad = 0f
            dragSwayBobPx = 0f
            mascotStack?.rotation = 0f
            mascotStack?.translationY = 0f
            dragTiltLoopActive = false
            return
        }
        handler.postDelayed(dragTiltRunnable, DRAG_TILT_TICK_MS)
    }

    // ---------- 吹き出し（v2.2 で別ウィンドウ化 → v2.6 で単一窓へ同居 → v2.6.2 で別窓へ復帰） ----------
    //
    // 【変遷】v2.1 までは単一ウィンドウ（縦コンテナ: 吹き出し+本体）で、吹き出しの
    // 表示/消去のたびにウィンドウ全体のサイズが変わり、本体までスライドして見える
    // 問題があった（実機fb 2026-11-14）。v2.2〜v2.5.5 では吹き出しを独立した
    // オーバーレイウィンドウに分離して解消した。v2.6 では幽霊化対策の単一窓化に
    // 伴い吹き出しを同じ窓のビューへ戻し、本体が動く問題は「窓の拡張方式」
    // （表示時に窓を上方向へ拡張し、論理座標を固定したまま窓の実座標を補正）で
    // 解消するはずだったが、実機では窓枠の変更と描画バッファの到着のずれにより
    // 本体が「ギューン」と動いて戻る現象が残った。v2.6.1 では方式を変更した:
    // 窓は生成時に最大サイズ（表示枠＋吹き出し用リザーブ）で常時確保し、
    // 吹き出しの表示・消去では窓枠を一切変更しない。本体スタックの窓内位置は
    // リザーブで固定されるため、本体は遷移中も含めて画面上で動かない。
    // v2.6.2 では、v2.6.1 の代償（リザーブ帯のタッチ吸収が広すぎる）への実機
    // フィードバックを受け、吹き出しを再び独立した別窓に戻した。ただし配置は
    // 本体窓と重ならない位置（本体の上、置けない場合のみ下）に限定し、本体窓の
    // ジオメトリは吹き出しの表示・消去で一切変更しないため、本体が動かない点は
    // v2.6.1 と同等に保たれる。幽霊化（複数窓構成が原因と確定。個別要因は
    // 未分離）については、本体窓がタッチ可能になった v2.6.1 以降は別窓の
    // 定型文パネルが出ても再発していないことと、吹き出し窓が本体窓と重ならない
    // ことから、リスクは相対的に低いと判断した（実機確認が最重要。仕様書 §27）。
    // 吹き出し自身の出現・消滅アニメーションはフェード＋小さいスケールのみ
    // （吹き出しビュー自身にだけ適用）。
    // 位置は「本体の右端に右端を揃え、本体の上に置く」。本体が画面上方にあるなど
    // 上に置けない場合は本体の下に回す。本体の移動（ドラッグ・サイズ変更）には
    // positionBubbleWindow が追随する。
    // v3.2: 横方向は、右端揃えで左端が画面外へはみ出す場合に左端揃え
    // （マスコット左端から右へ伸ばす）も検討し、利用可能幅の広い方を採用する
    // ようになった（layoutBubbleForShow が bubbleHAlign を決定。仕様書 §31）。

    // v3.9.63 (sub 2206): A/B/C の本文と操作帯で横スワイプを共通処理する。
    private inner class BubbleTouchLayout(private val strip: Boolean) : FrameLayout(this@MascotService) {
        val controls = mutableListOf<View>()
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var tracker: VelocityTracker? = null
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var axis: SlideAxis? = null
        private var singlePointer = true
        private var downOnControl = false
        // v3.9.97 (sub 3472): 横ずれがタップ許容を超えるまでドラッグを
        // 開始しない（タップとドラッグの二重処理防止）
        private var bubbleDragStarted = false
        // v3.9.78 (sub 3328 レビュー): 大きく動いて戻ってきた指を
        // タップにしないため、最大変位で判定する
        private var maxMove = 0f

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val x = event.rawX
            val y = event.rawY
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain()
                    axis = null
                    singlePointer = true
                    bubbleDragStarted = false
                    maxMove = 0f
                    downX = x
                    downY = y
                    lastX = x
                    lastY = y
                    downOnControl = controls.any { control ->
                        if (!control.isShown) return@any false
                        val location = IntArray(2)
                        control.getLocationOnScreen(location)
                        x >= location[0] && x < location[0] + control.width &&
                            y >= location[1] && y < location[1] + control.height
                    }
                    // v3.9.79 (sub 3333 レビュー): 判定窓内の2回目の
                    // 本文タッチ開始で単タップ予約をダブルタップ候補へ
                    // 移す（押しが長くても成立し、指の下で単タップ
                    // 動作が発火しない）
                    if (!strip && !downOnControl &&
                        effectiveBubbleTouchMode() != Prefs.BubbleTouchMode.B
                    ) {
                        beginBubbleDoubleTapCandidate()
                        // v3.9.97 (sub 3472): 本体→吹き出しの面またぎは
                        // 2回目のDOWNで捕まえる（本体→本体と同じ測り方）
                        crossDoubleTapCandidate =
                            lastCrossSurfaceTapSource == "本体" &&
                                lastCrossSurfaceTapUpTime != 0L &&
                                event.eventTime - lastCrossSurfaceTapUpTime in
                                0..BUBBLE_DOUBLE_TAP_WINDOW_MS &&
                                lastCrossSurfaceTapMessageId ==
                                currentBubbleMessage()?.id
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> singlePointer = false
            }
            // 窓自体がドラッグで動くので速度計測には画面座標を使う。
            tracker?.let {
                val sample = MotionEvent.obtain(event)
                sample.offsetLocation(x - event.x, y - event.y)
                it.addMovement(sample)
                sample.recycle()
            }
            val dx = x - downX
            val dy = y - downY
            maxMove = maxOf(maxMove, kotlin.math.abs(dx), kotlin.math.abs(dy))
            if (event.actionMasked == MotionEvent.ACTION_MOVE && axis == null &&
                singlePointer && maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) > slop
            ) {
                axis = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                    SlideAxis.HORIZONTAL
                } else SlideAxis.VERTICAL
                if (axis == SlideAxis.HORIZONTAL) {
                    // v3.9.78 (sub 3328): 隠れ状態では本体が動かず、
                    // 横ずれがタップの指のずれであることが多い。展開
                    // 予約はここで取り消さず、離した時点で復帰スワイプ
                    // かタップかを見て決める（ダブルタップ判定も保つ）。
                    if (!isEdgePeeking) {
                        // v3.9.97 (sub 3472): 横ずれが小さいタップの
                        // 指のずれだった場合に備え、単タップ予約は
                        // ここで捨てずダブルタップ候補へ移す。ドラッグ
                        // として離れた時点で候補を捨てる（UP側）。
                        beginBubbleDoubleTapCandidate()
                    }
                    cancelBubbleChildren(event)
                    bubbleSwipeActive = true
                    disarmBubbleTimer(capture = true)
                    // ドラッグ開始はタップ許容（24dp）を超えてから。
                    // それまでは指のずれとして本体を動かさない
                    lastX = x
                    lastY = y
                    return true
                }
            }
            if (axis == SlideAxis.HORIZONTAL) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                        if (!isEdgePeeking && !bubbleDragStarted &&
                            maxMove > dp(BUBBLE_TAP_SLOP_DP)
                        ) {
                            bubbleDragStarted = true
                            onDragStarted(downX, fromBubble = true)
                            dragOverlayBy(dx.toInt(), dy.toInt())
                        } else if (!isEdgePeeking && bubbleDragStarted) {
                            dragOverlayBy(x.toInt() - lastX.toInt(), y.toInt() - lastY.toInt())
                        }
                        lastX = x
                        lastY = y
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            tracker?.computeCurrentVelocity(1000)
                            val velocity = tracker?.let { it.xVelocity to it.yVelocity }
                            val wasPeeking = isEdgePeeking
                            // v3.9.97 (sub 3472): 隠れていない時も、
                            // 小さく短い横ずれはドラッグではなくタップ
                            // として扱う。従来は横に少しずれた吹き出し
                            // タップが全部ドラッグ判定になり、2回
                            // タップが成立しなかった。
                            val tapLike = isTapLike(dx, dy, event)
                            if (tapLike &&
                                effectiveBubbleTouchMode() != Prefs.BubbleTouchMode.B
                            ) {
                                // タップ処理より先にタイマーを再開すると
                                // 残り極小で展開直後に消えるため、再開は
                                // 保留する（展開側が残り時間を保存する）
                                tracker?.recycle()
                                tracker = null
                                axis = null
                                bubbleSwipeActive = false
                            } else {
                                endBubbleSwipe()
                            }
                            // タップ扱い・ドラッグ未開始ではフリックや
                            // 隅スライド等のドラッグ終了処理を走らせない
                            if (singlePointer && (isEdgePeeking || bubbleDragStarted)) {
                                finishMascotSwipe(dx, dy, velocity, fromBubble = true)
                            } else if (!isEdgePeeking && bubbleDragStarted) {
                                onDragFinished()
                            }
                            layoutAuxiliaryWindows("bubble-swipe")
                            // v3.9.78 (sub 3328): 隠れ状態で復帰しな
                            // かった横ずれが小さく短時間なら、スワイプ
                            // ではなく単タップとして扱う。これが無いと
                            // 展開も開くもせずタイマーだけ再開して
                            // 吹き出しが消えたように見えた。
                            if (tapLike &&
                                effectiveBubbleTouchMode() != Prefs.BubbleTouchMode.B &&
                                (isEdgePeeking || !wasPeeking)
                            ) {
                                handleBubbleTap(x, y, event.eventTime)
                            } else {
                                // タップにならなかった横ずれでは
                                // ダブルタップ候補を捨てる
                                if (bubbleDoubleTapCandidateMessageId >= 0L) {
                                    recordBubbleTapDiagnostic(
                                        "ダブルタップ候補を破棄（横ずれ）"
                                    )
                                }
                                clearBubbleDoubleTapCandidate()
                                if (tapLike) armBubbleTimer()
                                if (!wasPeeking) {
                                    // 本物のドラッグでは単タップ予約を残さない
                                    cancelPendingBubbleSingleTap()
                                }
                                if (wasPeeking && isEdgePeeking) {
                                    // 本物のスワイプ（復帰未満）では保留中の
                                    // 展開予約をここで取り消す
                                    recordBubbleTapDiagnostic("横スワイプ判定でタップにならず")
                                    cancelPendingBubbleSingleTap()
                                }
                            }
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        // v3.9.78 (sub 3328): 隠れ状態で保留した展開予約は
                        // キャンセル時に残さない
                        clearBubbleDoubleTapCandidate()
                        if (isEdgePeeking) cancelPendingBubbleSingleTap()
                        endBubbleSwipe()
                        if (!isEdgePeeking && dragPhase == DragPhase.DRAGGING) onDragFinished()
                    }
                }
                return true
            }
            if (strip && bubbleExpanded && axis == SlideAxis.VERTICAL &&
                event.actionMasked == MotionEvent.ACTION_MOVE
            ) {
                bubbleScrollView?.scrollBy(0, lastY.toInt() - y.toInt())
            }
            // v3.9.107 (sub 3496): 吹き出し上の縦スワイプ（展開スクロール
            // 以外）も上下の隅へ行く。タップ扱いの小さいずれは下の
            // タップ判定へ残す。
            if (axis == SlideAxis.VERTICAL && singlePointer && !downOnControl &&
                !bubbleExpanded &&
                effectiveBubbleTouchMode() != Prefs.BubbleTouchMode.B &&
                event.actionMasked == MotionEvent.ACTION_UP &&
                !isTapLike(dx, dy, event) &&
                kotlin.math.abs(dy) > kotlin.math.abs(dx) &&
                kotlin.math.abs(dy) >= dp(EDGE_PEEK_RESTORE_DISTANCE_DP)
            ) {
                tracker?.computeCurrentVelocity(1000)
                val velocity = tracker?.let { it.xVelocity to it.yVelocity }
                tracker?.recycle()
                tracker = null
                axis = null
                clearBubbleDoubleTapCandidate()
                cancelPendingBubbleSingleTap()
                if (!isEdgePeeking) {
                    // 通常状態はドラッグ終了経路（方向判定）へ渡す。
                    // 開始後始末は onDragStarted を通し、外向き隠しの
                    // 誤発火だけ後で打ち消す
                    onDragStarted(downX, fromBubble = true)
                    dragTotalDx = dx.toInt()
                    dragTotalDy = dy.toInt()
                    dragStartedAtPeekCorner = -1
                }
                finishMascotSwipe(dx, dy, velocity, fromBubble = true)
                armBubbleTimer()
                return true
            }
            lastY = y
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                tracker?.recycle()
                tracker = null
            }
            // v3.9.78 (sub 3328): 縦判定に化けた小さなずれも、離した
            // 時点で小さく短時間なら単タップとして扱う（展開中の
            // スクロールは移動が大きいか時間が長いので競合しない）。
            if (!strip && !downOnControl && singlePointer &&
                event.actionMasked == MotionEvent.ACTION_UP &&
                ((axis == null &&
                    maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) <= slop) ||
                    (axis == SlideAxis.VERTICAL &&
                        // v3.9.79 (sub 3333 レビュー): 展開中でも、
                        // ダブルタップ候補がある時と隠れ時は小さな
                        // 縦ずれを単タップとして扱う（通常の展開中
                        // スクロールは従来どおりスクロールへ渡す）
                        (!bubbleExpanded || isEdgePeeking ||
                            bubbleDoubleTapCandidateMessageId ==
                                currentBubbleMessage()?.id) &&
                        effectiveBubbleTouchMode() != Prefs.BubbleTouchMode.B &&
                        isTapLike(dx, dy, event)))
            ) {
                cancelBubbleChildren(event)
                if (event.eventTime - event.downTime < BUBBLE_TAP_MAX_MS) {
                    handleBubbleTap(x, y, event.eventTime)
                } else {
                    // 長押しはタップではないため候補を捨てる
                    if (bubbleDoubleTapCandidateMessageId >= 0L) {
                        recordBubbleTapDiagnostic("ダブルタップ候補を破棄（長押し）")
                    }
                    clearBubbleDoubleTapCandidate()
                }
                return true
            }
            // v3.9.79 (sub 3333 レビュー): タップにならずに離れた
            // （スクロール・ホールド等）場合はダブルタップ候補を捨て、
            // 止めていた自動進行タイマーを再開する
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                if (bubbleDoubleTapCandidateMessageId >= 0L) {
                    recordBubbleTapDiagnostic(
                        "ダブルタップ候補を破棄（スクロール等）"
                    )
                }
                clearBubbleDoubleTapCandidate()
            }
            super.dispatchTouchEvent(event)
            return true
        }

        // v3.9.78 (sub 3328): スワイプ判定に化けた指のずれが単タップ
        // として扱える範囲か。操作部品の上から始まったタッチと
        // ストリップ側は対象外。
        private fun isTapLike(dx: Float, dy: Float, event: MotionEvent): Boolean =
            !strip && !downOnControl && singlePointer &&
                event.eventTime - event.downTime < BUBBLE_TAP_MAX_MS &&
                maxOf(maxMove, kotlin.math.abs(dx), kotlin.math.abs(dy)) <= dp(BUBBLE_TAP_SLOP_DP)

        private fun handleBubbleTap(x: Float, y: Float, eventTime: Long) {
            if (effectiveBubbleTouchMode() == Prefs.BubbleTouchMode.B) {
                recordBubbleTapDiagnostic("方式Bで背面へ転送")
                bubbleFallbackToastShown = false
                forwardBubbleTap(x, y)
            } else {
                noteBubbleFallbackOnTap()
                onBubbleBodyTap(eventTime)
            }
        }

        private fun cancelBubbleChildren(event: MotionEvent) {
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }

        private fun endBubbleSwipe() {
            tracker?.recycle()
            tracker = null
            axis = null
            bubbleSwipeActive = false
            armBubbleTimer()
        }

        override fun onDetachedFromWindow() {
            clearBubbleDoubleTapCandidate()
            if (axis == SlideAxis.HORIZONTAL) {
                if (isEdgePeeking) cancelPendingBubbleSingleTap()
                endBubbleSwipe()
                // 窓の破棄中に再配置へ戻らないよう、ドラッグ終了は次の処理で行う。
                this@MascotService.handler.post { if (!bubbleSwipeActive && dragPhase == DragPhase.DRAGGING) onDragFinished() }
            } else {
                tracker?.recycle()
                tracker = null
            }
            super.onDetachedFromWindow()
        }
    }

    // v3.9.63 (sub 2206): B が使えない時は C の展開操作に戻す。
    // 副作用なし（レイアウトのたびに呼ばれる）。案内は吹き出しをタップした時だけ出す。
    private fun effectiveBubbleTouchMode(): Prefs.BubbleTouchMode {
        val mode = Prefs.bubbleTouchMode(this)
        if (mode != Prefs.BubbleTouchMode.B || ScreenAvoidanceService.canForwardTap) return mode
        return Prefs.BubbleTouchMode.C
    }

    /** B を選んでいるのに転送できない時、吹き出しのタップで一度だけ案内する。使える状態に戻れば次回また案内する。 */
    private fun noteBubbleFallbackOnTap() {
        if (Prefs.bubbleTouchMode(this) != Prefs.BubbleTouchMode.B) return
        if (ScreenAvoidanceService.canForwardTap) {
            bubbleFallbackToastShown = false
            return
        }
        if (bubbleFallbackToastShown) return
        bubbleFallbackToastShown = true
        Toast.makeText(this, "画面回避のユーザー補助が無効です。吹き出しは従来の操作になります。",
            Toast.LENGTH_SHORT).show()
    }

    private fun updateBubbleTouchMode(
        mode: Prefs.BubbleTouchMode = effectiveBubbleTouchMode(),
        imeBlocked: Boolean = imeFadeTargetAlpha() == 0f
    ) {
        val params = bubbleParams ?: return
        val passThrough = mode == Prefs.BubbleTouchMode.A || bubbleForwardingTap != null
        val targetAlpha = if (passThrough) BUBBLE_PASS_THROUGH_ALPHA else 1f
        val blocked = passThrough || imeBlocked
        val mask = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val flags = if (blocked) params.flags or mask else params.flags and mask.inv()
        val expand = bubbleExpandButton
        expand?.visibility = if (mode == Prefs.BubbleTouchMode.B) View.VISIBLE else View.GONE
        expand?.text = if (bubbleExpanded) "▴" else "▾"
        bubbleNavRow?.let { row ->
            val layout = row.layoutParams as FrameLayout.LayoutParams
            val margin = if (mode == Prefs.BubbleTouchMode.B) dp(BUBBLE_CONTROL_DP) else 0
            if (layout.rightMargin != margin) {
                layout.rightMargin = margin
                row.layoutParams = layout
            }
        }
        if (params.flags == flags && params.alpha == targetAlpha) return
        params.flags = flags
        params.alpha = targetAlpha
        if (bubbleAttached) {
            try {
                windowManager?.updateViewLayout(bubbleView, params)
            } catch (e: Exception) {
                Log.w("MascotService", "failed to update bubble touch mode", e)
            }
        }
    }

    private fun forwardBubbleTap(x: Float, y: Float) {
        val frame = bubbleView ?: return
        if (bubbleForwardingTap != null || !bubbleAttached || bubbleFadingOut) return
        val request = Any()
        bubbleForwardingTap = request
        updateBubbleTouchMode()
        // 窓の入力属性が反映されてから同じ位置へタップを打ち直す。
        handler.postDelayed({
            if (bubbleView === frame && bubbleAttached && bubbleForwardingTap === request) {
                val restore = {
                    if (bubbleForwardingTap === request) {
                        bubbleForwardTimeout?.let { handler.removeCallbacks(it) }
                        bubbleForwardTimeout = null
                        bubbleForwardingTap = null
                        updateBubbleTouchMode()
                    }
                }
                if (imeFadeTargetAlpha() == 0f || bubbleFadingOut ||
                    effectiveBubbleTouchMode() != Prefs.BubbleTouchMode.B ||
                    !ScreenAvoidanceService.forwardTap(x, y, restore)
                ) {
                    restore()
                } else {
                    val timeout = Runnable { restore() }
                    bubbleForwardTimeout = timeout
                    handler.postDelayed(timeout, BUBBLE_FORWARD_TIMEOUT_MS)
                }
            } else if (bubbleForwardingTap === request) {
                bubbleForwardingTap = null
                updateBubbleTouchMode()
            }
        }, BUBBLE_FORWARD_DELAY_MS)
    }

    private fun makeBubbleExpandButton() = TextView(this).apply {
        gravity = Gravity.CENTER
        text = "▾"
        setTextColor(0xFF555555.toInt())
        contentDescription = "吹き出しを展開・折りたたむ"
        setOnClickListener { toggleBubbleExpanded() }
    }

    private fun syncBubbleStrip() {
        val params = bubbleParams
        if (params == null || !bubbleAttached || bubbleFadingOut || overlayFadingOut ||
            bubbleHeldForIme || imeFadeTargetAlpha() == 0f ||
            Prefs.bubbleTouchMode(this) != Prefs.BubbleTouchMode.A
        ) {
            removeBubbleStrip()
            return
        }
        val existing = bubbleStrip
        val strip = existing ?: BubbleTouchLayout(strip = true).apply {
            setBackgroundColor(0xFFE9EDF3.toInt())
            val button = makeBubbleExpandButton()
            controls.add(button)
            addView(button, FrameLayout.LayoutParams(
                dp(BUBBLE_CONTROL_DP), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END
            ))
            // A では吹き出し本体に触れないので、閉じる・前後の操作も帯に置く。
            fun stripButton(label: String, description: String, action: () -> Unit) = TextView(this@MascotService).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(0xFF555555.toInt())
                contentDescription = description
                setOnClickListener { action() }
            }
            val row = LinearLayout(this@MascotService).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val closeButton = stripButton("×", "吹き出しを閉じる") { dismissCurrentBubble() }
            val prevButton = stripButton("◀", "前のメッセージ") { navigateBubble(-1) }
            val nextButton = stripButton("▶", "次のメッセージ") { navigateBubble(1) }
            for (view in listOf(closeButton, prevButton, nextButton)) {
                controls.add(view)
                row.addView(view, LinearLayout.LayoutParams(dp(BUBBLE_CONTROL_DP), LinearLayout.LayoutParams.MATCH_PARENT))
            }
            addView(row, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START
            ))
        }
        (strip.controls[0] as TextView).text = if (bubbleExpanded) "▴" else "▾"
        val navVisibility = bubbleNavRow?.visibility ?: View.GONE
        strip.controls[2].visibility = navVisibility
        strip.controls[3].visibility = navVisibility
        val height = dp(BUBBLE_STRIP_HEIGHT_DP)
        val safe = safeAreas().auxiliary
        // 帯は本体の反対側に置く（本体の上に吹き出しがある時は吹き出しの上）。顔や本体の操作に重ねない。
        val below = params.y + params.height
        val above = params.y - height
        val body = overlayParams
        val bubbleAboveBody = body != null && params.y + params.height / 2 < body.y + body.height / 2
        val y = if (bubbleAboveBody) {
            if (above >= safe.top) above else below.coerceAtMost(safe.bottom - height)
        } else {
            if (below + height <= safe.bottom) below else above.coerceAtLeast(safe.top)
        }
        val layout = (strip.layoutParams as? WindowManager.LayoutParams)
            ?: WindowManager.LayoutParams(params.width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { useScreenCoordinates(); windowAnimations = 0 }
        if (existing != null && layout.width == params.width && layout.x == params.x && layout.y == y) return
        layout.width = params.width
        layout.x = params.x
        layout.y = y
        try {
            val wm = windowManager ?: return
            if (existing == null) {
                wm.addView(strip, layout)
                bubbleStrip = strip
            } else wm.updateViewLayout(strip, layout)
        } catch (e: Exception) {
            Log.w("MascotService", "failed to place bubble swipe strip", e)
        }
    }

    private fun removeBubbleStrip() {
        val strip = bubbleStrip ?: return
        bubbleStrip = null
        try {
            windowManager?.removeView(strip)
        } catch (e: Exception) {
            Log.w("MascotService", "failed to remove bubble swipe strip", e)
        }
    }

    /** 吹き出しビューを生成する（吹き出し窓への追加は表示時に行う）。 */
    private fun ensureBubbleView() {
        if (bubbleView != null) return
        // v3.9.6: 吹き出しの尾は ensureBubbleView 本体で frame へ先に
        // 入れる（カードより背面。subtask 622）
        // v3.9.19: 尾の独立ビューは廃止し、輪郭は frame の背景
        // Drawable が描く（subtask 928。frame 生成部を参照）
        // v3.8.6: 作りたてのビューには本文が無い（§63）
        bubbleViewTextMessageId = -1L
        // v3.9.63 (sub 2206): 横スワイプは本文窓で受け、縦は ScrollView へ渡す。
        val frame = BubbleTouchLayout(strip = false)
        // v3.9.19: 輪郭（角丸四角＋尾）は frame の背景 Drawable が
        // 一筆で描く（subtask 928）。旧実装は45°回した四角（ダイヤ）
        // をカードの背後に半分出す方式で、カードの枠線とダイヤの
        // 枠線が両方見える継ぎ目と、先端が窓端で切れる問題があった。
        // 尾の向き・横位置は配置計算（positionBubbleTail）が
        // Drawable へ渡す。カード自体は無地にし、輪郭は背景に任せる。
        val outline = BubbleOutlineDrawable(
            fillColor = 0xFFFFFFFF.toInt(),
            strokeColor = 0xFFCCCCCC.toInt(),
            strokeWidthPx = dp(1).toFloat(),
            cornerRadiusPx = dp(BUBBLE_CORNER_RADIUS_DP).toFloat(),
            initialTailBandPx = dp(BUBBLE_TAIL_LENGTH_DP).toFloat(),
            tailBaseHalfPx = dp(BUBBLE_TAIL_BASE_HALF_DP).toFloat()
        )
        frame.background = outline
        bubbleOutlineDrawable = outline
        val card = FrameLayout(this)
        val bodyText = TextView(this).apply {
            setTextColor(0xFF222222.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, BUBBLE_BODY_TEXT_SP)
            val pad = dp(12)
            // 右上は×ボタンの分だけ余白を広げる
            setPadding(pad, pad, dp(32), pad)
            // v2.3: 名前（タイトル）行を出さない分、本文の最大行数を 5 → 8 に拡大。
            // v3.5.7: 最大行数は BUBBLE_MAX_LINES（3）に縮小し、実際の行数は
            // measureBubbleWithLines が配置先に合わせて 3→2→1 と切り替える
            maxLines = BUBBLE_MAX_LINES
            ellipsize = TextUtils.TruncateAt.END
        }
        // v3.8: 本文は ScrollView で包む。折りたたみ時は行数制限で高さが
        // 決まるためスクロールは実質無効で、展開時だけ全文をスクロール
        // して読める（窓の高さは配置計算が安全領域の62%までに抑える）。
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(bodyText)
        }
        val close = TextView(this).apply {
            text = "×"
            setTextColor(0xFF888888.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(4), dp(8), dp(6))
            setOnClickListener {
                // v3.8: × → 表示中のメッセージを閉じる。後続のメッセージが
                // あれば次を出し、無ければセッションを終える（本体・アプリ
                // には影響しない）
                dismissCurrentBubble()
            }
        }
        // v3.8: 見返し操作行（前後ボタン＋件数）。吹き出しに2件以上の
        // メッセージが溜まっているときだけ出す（仕様書 §57）
        val prevBtn = TextView(this).apply {
            text = "◀"
            setTextColor(0xFF888888.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(2), dp(4), dp(6))
            setOnClickListener { navigateBubble(-1) }
        }
        val countText = TextView(this).apply {
            setTextColor(0xFF888888.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(2), dp(2), dp(2), dp(6))
            // v3.9.63 (sub 2206): 件数行をタップすると省略表示を展開する。
            // v3.9.79 (sub 3333): 件数行は展開専用のまま（折りたたみは
            // 本文単タップと展開ボタンが担う）
            setOnClickListener { onBubbleCountTap() }
        }
        val nextBtn = TextView(this).apply {
            text = "▶"
            setTextColor(0xFF888888.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(2), dp(10), dp(6))
            setOnClickListener { navigateBubble(1) }
        }
        val navRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(prevBtn)
            addView(countText)
            addView(nextBtn)
        }
        // v3.9.63 (sub 2206): B の本文タップは転送し、展開は専用ボタンで行う。
        val expand = makeBubbleExpandButton().apply { visibility = View.GONE }
        bubbleExpandButton = expand
        frame.controls.addAll(listOf(close, prevBtn, countText, nextBtn, expand))
        card.addView(scroll)
        card.addView(
            expand,
            FrameLayout.LayoutParams(dp(BUBBLE_CONTROL_DP), dp(BUBBLE_CONTROL_DP),
                Gravity.BOTTOM or Gravity.END)
        )
        card.addView(
            close,
            FrameLayout.LayoutParams(dp(32), dp(32), Gravity.TOP or Gravity.END)
        )
        card.addView(
            navRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )
        frame.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        // v3.9.16: カード本体への参照を保持する（尾の帯分の上マージン
        // 調整用。subtask 915）。
        bubbleCardView = card
        bubbleView = frame
        bubbleText = bodyText
        bubbleScrollView = scroll
        bubbleNavRow = navRow
        bubbleCountText = countText
        bubblePrevButton = prevBtn
        bubbleNextButton = nextBtn
    }

    /**
     * v3.5.7: 吹き出しを、本文の最大行数を指定して measure し、実寸を返す。
     * 行数を指定するたびに bubbleText.maxLines を切り替えるため、戻り値の
     * 寸法は「その行数で表示した場合」の実寸になる（fit-aware 測定の
     * 基礎。layoutAuxiliaryWindows が候補位置に収まる行数を 3→2→1 と
     * 探すのに使う）。bubbleWidthPx/HeightPx はここでは更新しない
     * （確定寸法の反映は layoutAuxiliaryWindows が行う）。
     */
    private fun measureBubbleWithLines(maxWidthPx: Int, lines: Int): Pair<Int, Int> {
        val frame = bubbleView ?: return 0 to 0
        val text = bubbleText
        // カードの上マージンは測定に参加させない。BELOW 時のカード上
        // マージン（尾の帯）が測定高へ入ると、配置のたびに窓が
        // 帯の分だけ伸びるラチェットになるため、測る前に 0 へ戻す
        // （v3.9.16 subtask 915 の対策を維持）。カードの位置と尾の
        // 輪郭は、配置が確定したあと positionBubbleTail が決める。
        // v3.9.19: 尾は背景 Drawable が描くため、測定時に隠す対象は
        // 無くなった（subtask 928）。
        (bubbleCardView?.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.topMargin != 0) {
                lp.topMargin = 0
                bubbleCardView?.layoutParams = lp
            }
        }
        text?.maxLines = lines
        val width = maxWidthPx.coerceAtLeast(1)
        val hSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST), hSpec)
        val layout = text?.layout
        if (lines != Int.MAX_VALUE && layout != null && layout.lineCount > 0 &&
            (layout.lineCount > lines ||
                layout.getLineEnd(layout.lineCount - 1) < layout.text.length ||
                (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 })
        ) {
            // 自然幅で省略される場合は、行数を減らす前に安全領域の幅を使い切る。
            frame.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), hSpec)
        }
        return frame.measuredWidth to frame.measuredHeight
    }

    /**
     * v3.9.6: 尾を本体方向へ配置する（subtask 622）。吹き出しが本体の
     * 下に出る場合は上端に、上に出る場合は下端に、横位置は本体の中心に
     * 合わせて半分だけカードから出す。
     * v3.9.16: 尾の向きと位置を直す（subtask 915）。窓を尾の半分
     * （7dp）だけ尾側へ広げ（呼び出し側で rect を伸ばす）、カードを
     * 反対側へ寄せることで、尾の正しい半分だけが見えるようにした。
     * 向きの判定は bubblePlacement（配置計算で確定済み）で行い、
     * 伸ばした後の窓矩形との比較では行わない（伸ばした分だけ判定が
     * ずれるため）。
     * v3.9.19: 尾の描画と狙い先を作り替える（subtask 928）。
     * (1) 描画：ダイヤ（45°回した四角）を廃止し、吹き出し窓の背景
     * Drawable（BubbleOutlineDrawable）が角丸四角と尾の三角を一筆の
     * 輪郭で描く。旧方式はカードの枠線とダイヤの枠線が両方見える
     * 継ぎ目があり、対角（約19.8dp）が帯（7dp）を超えて先端が
     * 約2.9dp 切れ、幅約5.8dp の平らな先端になっていた。
     * (2) 狙い先：従来はプール和集合の描画矩形（visualRect）の中心
     * だったが、和集合は素材の張り出しに引っ張られ、プールごとに
     * 見た目の中心から最大で約9dpずれる（実測は qc_bubble_tail2.md）。
     * 呼び出し側が基準ポーズ基準で算出した anchorCenterX（画面座標）
     * を受け取り、窓ローカルへ直して Drawable へ渡す。尾の付け根が
     * 角丸の直線部分に収まる範囲へクランプするため、極端に小さい
     * 本体サイズでは先端が中心から最大で数dpずれる場合がある
     * （パスの形を守るための下限。既定サイズでは発生しない）。
     * カードの位置（BELOW のときだけ尾の帯だけ下へずらす）は従来
     * どおり。
     * v3.9.20: 吹き出しの横位置がアンカー中心合わせになった
     * （subtask 954）。窓ローカルの尾位置は通常は窓幅の中央付近に
     * 来るため、上記のクランプは、画面端で吹き出し自体がクランプ
     * された場合でもアンカーとの距離が 23dp を切るような病的な
     * 形状（極端に狭い窓など）でのみ働く構造的な下限として残る
     * （成立条件の検討は qc_bubble_reposition_954.md）。
     * v3.9.20 レビュー修正（subtask 977、P2-1）：上記の下限が
     * 実際に効く組合せが残っていた。本体はシステムバーと
     * 切り欠きだけを避け、吹き出しは横のジェスチャー領域も
     * 避けるため、最小サイズ（64dp）＋ジェスチャー領域 18dp
     * ＋吹き出し幅 120dp では、付け根中心がアンカーへ届かず
     * 先端が 9.5dp 内側へずれていた（先生の再計算）。対策として
     * 先端X（tailTipXPx）を付け根中心から分離し、先端は窓の
     * 範囲内でのみクランプしてアンカーそのものへ合わせる。
     * 付け根が届かない場合は尾が斜めになるが、先端はアンカー
     * に合う（検証は qc_bubble_tail_review_fix_977.md）。
     * subtask 1437（2026-11-26、本人の回答で仕様確定）：尾の
     * 先端がもっとキャラに向いて見えるよう、傾きを付ける。
     * 先端は従来どおりアンカー（マスコットの中心）へ正確に
     * 置き、付け根中心だけを吹き出しの中心側へ最大 6dp 寄せ
     * る。従来は付け根も先端もアンカーに一致するため通常
     * ケースでは尾が左右対称の真っ直ぐな三角にしか見えな
     * かった（詳細は関数内のコメント。検証は
     * qc_bubble_tail_angle_1437.md）。
     * subtask 1907（2026-11-29、三者面談の統合仕様で 1437 を
     * 置き換え）：本人の実機指摘「尾がキャラのほうを向いて
     * いない。先のほうがくいっと曲がるイメージ」を受け、尾を
     * 勾玉型へ作り替えた。統合仕様（tail_integration_20261129.md、
     * くろにゃん案が基軸）の要点：
     * - 狙い点はキャラの横中央・上から30%（頭〜おでこ）。
     *   呼び出し側が画面座標で算出して aimScreenY として渡す
     * - 付け根は狙い点の真下・真上に置かず、隙間 D（縦間隔＋
     *   visualRect の余白＝24dp）の 0.8 倍（19dp）だけ、先端が
     *   倒れる向きと反対側へずらす
     * - 先端は付け根から長さ L（16dp）を、法線から狙い点への
     *   角度 θ の 0.6 倍（12〜35度に制限）の方向へ進んだ点。
     *   先端は狙い点そのものには置かず、輪郭の手前で止める
     *   （残り約8〜9dp。従来の「先端＝アンカー」からは変更）
     * - 真下付近（アンカーが窓中心から 12dp 以内）では先端の
     *   倒れる向きを前回値に維持し、切替えには 8dp の遊びを
     *   入れる。初回の向きは画面中央側から外へ流す向き
     * ぴーたんの「法線と狙い方向の角度が55°を超えたら側面の
     * 辺から出す」案は、本アプリの吹き出し配置が上下のみで
     * 側面の辺から出す配置自体が無いため適用しない（θ が
     * 大きいケースは曲げ角の上限 35度で受ける）。同じく
     * 「上下の隙間が12dp未満なら左右の辺へ」は、縦間隔を
     * 20dp に固定したため該当しない。
     * subtask 1909（2026-11-29、Codex先生の尾レビューへの対応）：
     * - 尾の長さと付け根ずらしは、固定の隙間 D=24dp ではなく
     *   呼び出し側が候補採用時に確定した実際の隙間
     *   （actualGapPx）から決める。長さ自体も採用時点で確定した
     *   tailLenPx を受け取る（短縮・尾なしのフォールバック込み）
     * - 付け根のずらしは符号の状態を持たず、吹き出し中心の
     *   画面中央からの距離で連続的に決める。中央付近では
     *   ゼロへ寄るため、左右切替時に付け根が跳ばない
     * - 曲げ角 φ の下限クランプも、θ が小さい範囲では
     *   ゼロへなめらかに寄せる形へ変え、先端も跳ばない
     */
    private fun positionBubbleTail(
        bubble: Rect, anchorCenterX: Float, aimScreenY: Float,
        tailLenPx: Int, actualGapPx: Int
    ) {
        val drawable = bubbleOutlineDrawable ?: return
        val tailLen = tailLenPx
        val above = bubblePlacement == BubblePlacement.ABOVE
        // カードの位置：BELOW のときだけ尾の帯（tailLen）だけ下へ
        // ずらす。ABOVE のときはカードを窓の上端に置く。
        val card = bubbleCardView
        val cardLp = card?.layoutParams as? FrameLayout.LayoutParams
        if (cardLp != null) {
            val wantTop = if (above) 0 else tailLen
            if (cardLp.topMargin != wantTop) {
                cardLp.topMargin = wantTop
                card.layoutParams = cardLp
            }
        }
        val minCx = dp(BUBBLE_CORNER_RADIUS_DP + BUBBLE_TAIL_BASE_HALF_DP)
        val maxCx = (bubble.width() - minCx).coerceAtLeast(minCx)
        val anchorLocalX = anchorCenterX - bubble.left
        // subtask 1909: 尾の帯は採用した候補の長さに合わせる
        // （Drawable 側の帯も同じ値へ更新する）
        drawable.tailBandPx = tailLen.toFloat()
        if (tailLen <= 0) {
            // 尾なし（実際の隙間が小さい・帯が障害物に当たる等で
            // 採用時点で尾なしになった候補）。カードだけを描く。
            // 出現アニメーションの横基点は従来どおりアンカーへ
            // 合わせておく
            drawable.tailSide = BubbleOutlineDrawable.TailSide.NONE
            drawable.tailCenterXPx = anchorLocalX.coerceIn(
                minCx.toFloat(), maxCx.toFloat()
            )
            drawable.tailTipXPx = anchorLocalX
                .coerceIn(0f, bubble.width().toFloat())
            drawable.tailTipYPx = null
            return
        }
        // subtask 1909（尾レビュー指摘2）: 付け根のずらしを連続化
        // する。1907 は「倒れる向き（符号）」の状態を持ち、固定
        // 19dp のずらしを符号反転で切り替えていたため、切替時に
        // 付け根が約38dp・先端が約31dp 飛んでいた。ずらし量を
        // 「吹き出し中心の画面中央からの距離」の連続関数にし、
        // 中央付近ではゼロへ寄せる（くろにゃん案の連続化）。
        // 符号の切替そのものが無くなるため、不感帯・ヒステリシス
        // の状態（bubbleTailLeanSign）も不要になった。
        // ずらしの最大量は、実際の隙間（actualGapPx）の 0.8 倍を
        // 40dp で頭打ちにしたもの（1907 の D=24dp 固定から、指摘1
        // の実際の隙間へ変更）。
        val density = resources.displayMetrics.density.coerceAtLeast(0.1f)
        val screenCenterX = resources.displayMetrics.widthPixels / 2f
        val leanFactor = ((screenCenterX - bubble.centerX().toFloat()) /
            dp(BUBBLE_TAIL_SHIFT_TAPER_DP).toFloat()).coerceIn(-1f, 1f)
        val maxShiftPx = ((actualGapPx / density) *
            BUBBLE_TAIL_ROOT_SHIFT_FRACTION)
            .coerceAtMost(BUBBLE_TAIL_ROOT_SHIFT_MAX_DP.toFloat()) * density
        // 付け根中心：狙い点の真下・真上から、画面中央側へ
        // ずらす（先端は中央側から外へ流れる向きに倒れる。
        // 1907 の初回の向き付けと同じ）。付け根が角丸の直線部分へ
        // 収まる範囲へのクランプは従来どおり（角丸半径＋w/2 以上
        // 角から離す、という統合仕様にも一致する）。
        val cx = (anchorLocalX + leanFactor * maxShiftPx)
            .coerceIn(minCx.toFloat(), maxCx.toFloat())
        // 先端：付け根から法線方向へ L を、狙い点への角度 θ の
        // 0.6 倍（12〜35度）だけ倒して進んだ点（くろにゃんの
        // tailPath の決め方）。θ が 5度未満なら符号は倒れる向き
        // から決める（法線まわりで符号が反転するため、辺ごとに
        // 換算する）。付け根の画面座標は、帯を含む窓矩形から
        // カード端を逆算する。
        val rootScreenX = bubble.left + cx
        val rootScreenY = if (above) {
            (bubble.bottom - tailLen).toFloat()
        } else {
            (bubble.top + tailLen).toFloat()
        }
        val nx = 0f
        val ny = if (above) 1f else -1f
        val ux = anchorCenterX - rootScreenX
        val uy = aimScreenY - rootScreenY
        val theta = kotlin.math.atan2(nx * uy - ny * ux, nx * ux + ny * uy)
        val deg = (Math.PI / 180.0).toFloat()
        // subtask 1909（指摘2）: 曲げ角 φ も連続化する。1907 は
        // 下限12度へクランプし、θ が小さいときは符号を倒れる向き
        // から決めていたため、θ の符号が替わる点で φ が -12度から
        // +12度へ跳び、先端が飛んでいた。θ の 0.6 倍が下限未満の
        // 範囲では、下限×(割合)^1.5 でゼロへなめらかに寄せる
        // （θ=0 では真っ直ぐ）。付け根の連続化と合わせて、左右
        // 切替時に付け根・先端のどちらも跳ばない。
        val rawBendDeg = kotlin.math.abs(theta) / deg * BUBBLE_TAIL_BEND_FRACTION
        val phiMagDeg = if (rawBendDeg >= BUBBLE_TAIL_BEND_MIN_DEG) {
            rawBendDeg.coerceAtMost(BUBBLE_TAIL_BEND_MAX_DEG)
        } else {
            BUBBLE_TAIL_BEND_MIN_DEG * Math.pow(
                (rawBendDeg / BUBBLE_TAIL_BEND_MIN_DEG).toDouble(), 1.5
            ).toFloat()
        }
        val phi = kotlin.math.sign(theta) * phiMagDeg * deg
        val tipScreenX = rootScreenX + tailLen * (nx * kotlin.math.cos(phi) -
            ny * kotlin.math.sin(phi))
        val tipScreenY = rootScreenY + tailLen * (nx * kotlin.math.sin(phi) +
            ny * kotlin.math.cos(phi))
        drawable.tailSide = if (above) {
            BubbleOutlineDrawable.TailSide.BOTTOM
        } else {
            BubbleOutlineDrawable.TailSide.TOP
        }
        drawable.tailCenterXPx = cx
        // 先端は付け根中心のクランプ（角丸の直線部分）を受けず、
        // 窓の範囲内でのみ寄せる（subtask 977 の分離は維持）。
        // 出現アニメーションの横基点（tailTipXPx の読み手）は、
        // 算出された実際の先端を指すようになる。
        drawable.tailTipXPx = (tipScreenX - bubble.left)
            .coerceIn(0f, bubble.width().toFloat())
        drawable.tailTipYPx = (tipScreenY - bubble.top)
            .coerceIn(0f, bubble.height().toFloat())
    }

    // v3.5.7: 吹き出しの実寸確定と配置は layoutAuxiliaryWindows へ一元化
    // した（旧 measureBubble / layoutBubbleForShow は廃止）。本体窓の
    // ジオメトリには一切触らないため、マスコット本体は画面上で動かない。

    /**
     * 吹き出し窓を取り外し、吹き出し関連の状態を全てリセットする。
     * v2.6.2: 吹き出しは別窓のため、WindowManager から除去する。
     * 本体窓には触らないので、本体は動かない。
     * v3.8: キュー・展開・タイマーのセッション状態もここで畳む
     * （セッション終了の共通処理。仕様書 §57）。
     */
    private fun removeBubbleView() {
        // v3.9.63 (sub 2206): 吹き出しの寿命に操作帯と転送状態を合わせる。
        removeBubbleStrip()
        bubbleForwardTimeout?.let { handler.removeCallbacks(it) }
        bubbleForwardTimeout = null
        bubbleForwardingTap = null
        bubbleExpandButton = null
        clearBubbleSession()
        bubbleView?.let {
            it.animate().cancel()
            if (bubbleAttached) {
                try {
                    windowManager?.removeView(it)
                } catch (_: Exception) {
                }
            }
        }
        bubbleAttached = false
        bubbleParams = null
        bubbleView = null
        bubbleOutlineDrawable = null
        bubbleCardView = null
        bubbleText = null
        // v3.8.6: ビューごと破棄したので、反映済み本文の記録も解く（§63）
        bubbleViewTextMessageId = -1L
        bubbleScrollView = null
        bubbleNavRow = null
        bubbleCountText = null
        bubblePrevButton = null
        bubbleNextButton = null
        bubblePlacement = BubblePlacement.NONE
        bubbleWidthPx = 0
        bubbleHeightPx = 0
        bubbleHAlign = BubbleHAlign.RIGHT
        bubbleHeldByLayout = false
        bubbleLines = 0
        // v3.0: 吹き出し連動のアニメーション状態を解除し、下位状態へ復帰させる。
        // 本体ごと片付けている最中（退避・抑制・停止で isOverlayShown=false の
        // 経路）では状態の再解決はしない（表示自体が無いため）。
        if (bubbleAnimActive) {
            bubbleAnimActive = false
            bubbleCategoryRes = null
            if (isOverlayShown) refreshAnimState()
        }
        // v3.6.1: 吹き出しが消えたら半透明化の条件が変わる
        updateTopFade()
    }

    /** 吹き出しセッションを終える（フェードアウト後にビュー除去）。本体は一切動かさない。
     * v3.9.15: フェード時間を BUBBLE_HIDE_FADE_OUT_MS（400ms）へ延ばした
     * （subtask 842。従来は 160ms）。表示時間（基本4秒＋10文字ごとに
     * 1秒・上限30秒）が過ぎた後の消滅が、短すぎてパッと消えたように
     * 見えていたため。メッセージ切替のクロスフェード（140ms）とは別。
     * オーバーレイ退避で本体と一緒に消える時だけ、呼び出し側が本体の
     * フェード時間（FADE_OUT_MS = 160ms）を渡して同時に消す。
     * 終了コールバックが飛ばない環境向けに、遅延除去の保険も同じ世代で
     * 予約する（removeOverlayViewAnimated のフォールバックと同じ考え方）。 */
    private fun hideSpeechBubble(durationMs: Long = BUBBLE_HIDE_FADE_OUT_MS) {
        clearBubbleDoubleTapCandidate(resumeTimer = false)
        cancelPendingBubbleSingleTap()
        disarmBubbleTimer()
        // v3.9.9: 進行中の切替遷移も畳む（subtask 773。終了処理の
        // 間に遷移の終了コールバックが表示同期を呼び直して、
        // 吹き出しが復活しないため）
        bubbleTransitionGen++
        bubbleTransitioning = false
        bubbleFadeInPending = false
        speechGeneration++
        val gen = speechGeneration
        val frame = bubbleView ?: return
        if (!bubbleAttached) {
            // まだ画面に出ていない（生成だけ済んでいる）場合はそのまま片付ける
            removeBubbleView()
            return
        }
        // v3.8: フェード中の到着は新規セッションとして扱う（enqueue 側）
        bubbleFadingOut = true
        // v3.9.63 (sub 2206): フェード中の操作帯で背面のタップを遮らない。
        removeBubbleStrip()
        frame.animate().cancel()
        frame.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .withEndAction {
                // フェード中に新しい吹き出しへ差し替わっていたら（世代が進んでいたら）消さない
                if (gen == speechGeneration && bubbleView === frame) removeBubbleView()
            }
            .start()
        handler.postDelayed({
            if (gen == speechGeneration && bubbleView === frame) removeBubbleView()
        }, durationMs + 150L)
    }

    // ---------- v3.8: 吹き出しキュー管理（仕様書 §57） ----------

    /** 表示中のメッセージ（セッションが無ければ null）。 */
    private fun currentBubbleMessage(): BubbleMessage? =
        bubbleMessages.getOrNull(bubbleIndex)

    /** v3.8: 吹き出しセッションの状態を畳む（キュー・展開・タイマー）。 */
    private fun clearBubbleSession() {
        clearBubbleDoubleTapCandidate(resumeTimer = false)
        cancelPendingBubbleSingleTap()
        disarmBubbleTimer()
        // subtask 1974: セッションが無くなれば IME保留も解く（閉じた後の
        // 再表示は、生きているセッションがある時だけ行う）。
        bubbleHeldForIme = false
        bubbleMessages.clear()
        bubbleIndex = -1
        bubbleExpanded = false
        bubbleAppearPending = false
        bubbleFadingOut = false
        // v3.9.9: 遷移状態も畳む（subtask 773）。進行中の遷移の終了
        // コールバックは世代不一致で無効化される
        bubbleTransitionGen++
        bubbleTransitioning = false
        bubbleFadeInPending = false
        // v3.8.1: 見返し状態とスクロール照合も畳む（§58）
        bubbleBrowsing = false
        bubbleSyncedMessageId = -1L
        // v3.8.6: ビュー反映済み本文の記録も畳む（§63）。セッションが
        // 無い以上、ビューに残る本文はどのメッセージのものでもない。
        bubbleViewTextMessageId = -1L
    }

    /** v3.8: 吹き出し連動のアニメーション状態を表示中メッセージへ揃える。 */
    private fun applyCurrentBubbleToAnimState() {
        val cur = currentBubbleMessage()
        // v3.8.2: 表示対象になったメッセージを表示済みとして記録する
        // （仕様書 §59、レビュー第2回 P2。承認待ち中の自動進行の抑制で、
        // 割り込まれた表示済みメッセージへの復帰と未読メッセージへの
        // 進行を区別するため）。表示対象の決定はすべて本関数を通る。
        cur?.displayed = true
        bubbleAnimActive = cur != null
        bubbleCategoryRes = cur?.categoryRes
    }

    /**
     * v3.8: 自動進行タイマーを止める。capture=true のときは、作動中
     * だった分の残り時間を表示中メッセージへ書き戻す（見返し・展開・
     * 割り込み・配置変更で残り時間がリセットされないための要）。
     */
    private fun disarmBubbleTimer(capture: Boolean = false) {
        bubbleTimer?.let { handler.removeCallbacks(it) }
        bubbleTimer = null
        if (capture && bubbleTimerMessageId >= 0) {
            val cur = currentBubbleMessage()
            if (cur != null && cur.id == bubbleTimerMessageId) {
                cur.remainingMs =
                    (bubbleTimerDeadlineMs - SystemClock.uptimeMillis())
                        .coerceAtLeast(0)
            }
        }
        bubbleTimerDeadlineMs = 0
        bubbleTimerMessageId = -1
    }

    /**
     * v3.8: 自動進行タイマーを現在の条件で張る。タイマーは
     * メッセージIDに紐づけ、発火時にID・表示位置・展開状態を照合する。
     * 計時は表示開始時点（この張り直しは残り時間ベースなので、
     * 張り直し自体では残りは減らない）。
     * v3.8.1: 進行条件を「未読進行中（見返しでない）・非展開・窓が
     * 実際に付いている」に改めた（仕様書 §58、P1-1）。v3.8 の
     * 「末尾のメッセージを表示中だけ」という条件では、Aの表示中に
     * Bが積まれると A が末尾でなくなり、表示同期が A のタイマーを
     * 取り消したまま張り直さず、自動で次へ進まなくなっていた。
     * 見返し中（bubbleBrowsing）は従来どおり進まない。配置保留で
     * 窓が付いていない間は計時せず、実際に表示できた時点から
     * 開始・再開する（再開は呼び出し側が残り時間で行う）。
     */
    /**
     * v3.8.2: 未解決の承認がある間、未読の通常メッセージへの自動進行を
     * 止めるか（仕様書 §59、Codexレビュー第2回 P2）。承認タグが
     * キューへ入る前に積まれた通常メッセージが自動表示されると、その
     * 表示が承認を待つ通常表示として残ってしまうため、対象の要求が
     * 解決されるまでは未読の通常メッセージを表示しない。判定対象は
     * 自動進行タイマーだけ（手動の見返し・×での前進は利用者の操作
     * なので止めない）。次のメッセージが承認通知自体の場合と、
     * 割り込まれた表示済みメッセージへの復帰（§58、P1-3）の場合は
     * 止めない。次が無い（表示中が末尾）場合も止めない（セッション
     * 終了は表示の進行ではない）。
     */
    private fun autoAdvanceBlockedByApproval(): Boolean {
        // v3.9.22: ブラウザ対応必須も承認と同じく自動進行を止める
        if (!hasUrgentAttention()) return false
        val next = bubbleMessages.getOrNull(bubbleIndex + 1) ?: return false
        return !next.approvalNotice && !next.displayed
    }

    /**
     * v3.8.3: 現在位置より後ろにある承認通知のうち、最初のものの
     * 位置（仕様書 §60、Codexレビュー第3回 P2）。自動進行が保留中の
     * 通常メッセージで止まるときでも、承認通知だけは飛び越えて表示
     * するための探査。承認通知が無ければ -1。呼び出し側は未解決の
     * 承認がある文脈でのみ使う。
     */
    private fun indexOfApprovalNoticeAhead(): Int {
        if (bubbleIndex < 0) return -1
        for (i in bubbleIndex + 1..bubbleMessages.lastIndex) {
            val m = bubbleMessages[i]
            if (!m.approvalNotice) continue
            // v3.8.4: 要求が既に解決済みの開始通知は飛び越し先に
            // しない（仕様書 §61、レビュー第4回 P2）。通常は承認
            // 終了時の取り下げ（withdrawUndisplayedApprovalStart）
            // で残らないが、どの要求の通知か照合しないまま飛び
            // 越す穴をここでも塞ぐ。
            val startId = m.approvalStartRequestId
            // v3.9.22: ブラウザ対応必須の開始文も飛び越し先に含める
            // v3.9.22 レビュー修正（subtask 1076）: 解決済みかの判定は
            // 種別まで含めて行う（同じ要求IDが別種別で未解決でも、
            // この開始文は飛び越し先にしない）
            if (startId != null) {
                val active = if (m.browserActionStart) {
                    // v3.9.22 再レビュー修正（subtask 1079）: 開始文の
                    // ひもづけは複合キーだが、キー繰り上げ前に積まれた
                    // 開始文は要求ID単独で持っている場合があるため、
                    // 両方の形で照合する
                    startId in browserActionRequests ||
                        browserActionRequests.values.any {
                            it.requestId == startId
                        }
                } else {
                    startId in approvalRequestIds
                }
                if (!active) continue
            }
            return i
        }
        return -1
    }

    /**
     * v3.8.4: 承認終了時に、同じ要求IDの未表示の開始通知をキュー
     * から取り下げる（仕様書 §61、Codexレビュー第4回 P2）。解決
     * 済みの要求の「承認してください」という開始通知が、未解決の
     * 要求の通知より先に飛び越し表示されたり、後から遅れて出たり
     * することを防ぐ。
     * v3.8.5: 取り下げの判定を「実際に画面へ表示されたか（shown）」
     * で行うよう改めた（仕様書 §62、Codexレビュー第5回 P2）。
     * 配置保留で窓が一度も付かないまま表示対象に選ばれた開始通知
     * は、displayed（表示対象への選択）が立っていても未表示で
     * あり、現在位置にあっても取り下げる。実際に表示された開始
     * 通知は従来どおり取り下げない（§58、P1-3 の表示済み記録の
     * 扱いは壊さない）。表示対象そのものを取り下げた場合は、
     * 表示位置を範囲内へ戻し、タイマーと連動状態を新しい表示
     * 対象（無ければセッションなし）へ揃える。現在位置より前に
     * ある未表示分を消した場合は、表示位置のずれを補正する。
     * 戻り値: キューが変わったか（呼び出し側が表示同期をかける
     * ための印。§62、レビュー第5回 P3）。
     */
    private fun withdrawUndisplayedApprovalStart(
        requestId: String, browserAction: Boolean = false
    ): Boolean {
        val currentBefore = currentBubbleMessage()
        var removedAny = false
        var i = bubbleMessages.lastIndex
        while (i >= 0) {
            val m = bubbleMessages[i]
            // v3.9.22 レビュー修正（subtask 1076）: 要求IDに加えて
            // 種別（承認／ブラウザ対応必須）も照合する
            if (m.approvalStartRequestId == requestId &&
                m.browserActionStart == browserAction && !m.shown
            ) {
                bubbleMessages.removeAt(i)
                removedAny = true
                if (i < bubbleIndex) bubbleIndex--
            }
            i--
        }
        if (!removedAny) return false
        // v3.9.79 (sub 3333 再レビュー): 保留予約・ダブルタップ候補の
        // 対象が取り下げられたら畳む（残留候補の誤判定防止）
        if (bubbleMessages.none { it.id == pendingBubbleSingleTapMessageId }) {
            cancelPendingBubbleSingleTap()
        }
        if (bubbleMessages.none { it.id == bubbleDoubleTapCandidateMessageId }) {
            clearBubbleDoubleTapCandidate()
        }
        // 表示対象を取り下げて末尾を越えた場合は、末尾（直前の
        // メッセージ）へ戻す
        if (bubbleIndex > bubbleMessages.lastIndex) {
            bubbleIndex = bubbleMessages.lastIndex
        }
        if (currentBefore != null && currentBefore !in bubbleMessages) {
            // 表示対象そのものが消えたので、タイマーと連動状態を
            // 新しい表示対象へ揃える（セッションが空なら連動状態も
            // 戻す。ビューは未付着のはずだが、表示同期側でも
            // 空セッションとして扱われる）
            disarmBubbleTimer()
            if (bubbleMessages.isEmpty()) {
                clearBubbleSession()
                bubbleAnimActive = false
                bubbleCategoryRes = null
                refreshAnimState()
            } else {
                applyCurrentBubbleToAnimState()
                refreshAnimState()
            }
        }
        return true
    }

    private fun armBubbleTimer() {
        // subtask 1974: IME保留中はタイマーを張らない（閉じるまで表示
        // しないため、表示時間の計時は再表示のときに残り時間から始める。
        // ここで止めないと、保留中にタイマーが満了して吹き出しが
        // 消えてしまう。解除は releaseBubbleHoldForIme 経由の
        // syncBubbleView が行う）。
        // v3.9.63 (sub 2206): 操作中の吹き出しは指を離すまで保持する。
        if (bubbleHeldForIme || bubbleSwipeActive) return
        // v3.9.81 (sub 3357 レビュー): 起動の前面化待ち中は自動進行
        // タイマーを張らない。新着・再配置・操作経由で再開すると、
        // 開けなかった時に表示を残して再試行できる保証が崩れる。
        // 再開は確定（抑制側で畳む）・期限満了の各経路が行う
        if (pendingLaunchWatchActive) return
        // v3.9.79 (sub 3333 再レビュー): 単タップ判定窓・ダブルタップ
        // 候補の保持中は自動進行タイマーを張らない。新着の表示同期や
        // 承認解除・再配置が窓内に走っても、満了で表示が替わらない
        // ようにする。再開は単タップ確定・予約取消・候補破棄の各経路が
        // 保留を畳んだ後に行う
        val pendingId = pendingBubbleSingleTapMessageId
        val candidateId = bubbleDoubleTapCandidateMessageId
        val currentId = currentBubbleMessage()?.id
        if (currentId != null &&
            ((pendingBubbleSingleTap != null && pendingId == currentId) ||
                candidateId == currentId)
        ) return
        bubbleTimer?.let { handler.removeCallbacks(it) }
        bubbleTimer = null
        bubbleTimerDeadlineMs = 0
        bubbleTimerMessageId = -1
        val cur = currentBubbleMessage() ?: return
        if (bubbleBrowsing) return
        if (bubbleExpanded) return
        if (!bubbleAttached) return
        // v3.8.3: フェードアウト中はタイマーを張らない（仕様書 §60、
        // Codexレビュー第3回 P3）。吹き出しが閉じる途中で再配置が
        // 入ると、窓がまだ付いているため !bubbleAttached を通過して
        // タイマーが再登録されてしまう。最後の承認終了による
        // タイマー再開も同じ入口（refreshBubbleTimer → 本関数）を
        // 通るため、ここで一律に止める。新規セッションの開始は
        // enqueue 側で bubbleFadingOut が解けてから進み、
        // syncBubbleView でも同フラグは解けるため影響しない。
        if (bubbleFadingOut) return
        // v3.8.2: 未解決の承認がある間は未読の通常メッセージへ進む
        // タイマーを張らない（仕様書 §59、P2）。承認の解決時に
        // handleSpeech 側で張り直される。
        // v3.8.3: 後ろに承認通知がある場合は例外（仕様書 §60、
        // レビュー第3回 P2）。発火時に advanceBubble が承認通知へ
        // 飛び越えるため、タイマーは張る。
        if (autoAdvanceBlockedByApproval() &&
            indexOfApprovalNoticeAhead() < 0
        ) return
        val id = cur.id
        val delay = cur.remainingMs.coerceAtLeast(0)
        val r = Runnable {
            if (bubbleTimerMessageId != id) return@Runnable
            val now = currentBubbleMessage() ?: return@Runnable
            if (now.id != id) return@Runnable
            if (bubbleBrowsing || bubbleExpanded) {
                return@Runnable
            }
            advanceBubble()
        }
        bubbleTimer = r
        bubbleTimerMessageId = id
        bubbleTimerDeadlineMs = SystemClock.uptimeMillis() + delay
        handler.postDelayed(r, delay)
    }

    /** v3.8: 残り時間を保存してからタイマーを張り直す（イベント共通手順）。 */
    private fun refreshBubbleTimer() {
        disarmBubbleTimer(capture = true)
        armBubbleTimer()
    }

    /**
     * v3.8: 吹き出しキューへメッセージを追加する（仕様書 §57）。
     * セッションが無ければ開始し、表示中のセッションへは末尾へ積む
     * （到着順キュー）。interrupt=true（承認待ちの開始で本文がある場合）
     * だけは、表示中メッセージの残り時間を保存したうえで割り込んで
     * 即時表示し、割り込まれたメッセージは次に回す。
     * 戻り値: このメッセージが即時に表示対象になったか（開始・割り込み）。
     */
    /** v3.9.86 (sub 3407): 吹き出し重複判定用の正規化。空白と
     *  記号・絵文字的な飾りを落とし、文字と数字だけを残す。 */
    private fun normalizeBubbleTextForDedupe(text: String): String =
        text.filter { it.isLetterOrDigit() }

    /**
     * v3.9.88 (sub 3415): 正規化済み文同士の重複判定。完全一致に
     * 加え、一方が他方に含まれて短い側が長い側の半分以上ある
     * 場合（通知本文の切り捨て版と全文版など）も重複とみなす。
     */
    private fun isDuplicateBubbleText(a: String, b: String): Boolean {
        if (a == b) return true
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        return shorter.length >= 12 &&
            shorter.length * 2 >= longer.length &&
            longer.startsWith(shorter)
    }

    /** v3.9.88 (sub 3415): ページ追加元と重複判定結果の診断。
     *  本文は残さず、時刻・追加元・結果・文字数・ページ数だけ。 */
    private fun recordBubblePageDiagnostic(
        origin: String, result: String, textLength: Int,
        pageCount: Int = bubbleMessages.size
    ) {
        val time = java.text.SimpleDateFormat("M/d H:mm:ss", java.util.Locale.JAPAN)
            .format(java.util.Date())
        val line = "吹き出しページ $time 追加元:$origin 結果:$result" +
            " 文字数:$textLength ページ数:$pageCount"
        val previous = Prefs.edgePeekDiagnostic(this, Prefs.KEY_BUBBLE_PAGE_DIAGNOSTIC)
        val lines = (listOf(line) + (previous?.lines() ?: emptyList())).take(12)
        Prefs.setEdgePeekDiagnostic(
            this, Prefs.KEY_BUBBLE_PAGE_DIAGNOSTIC, lines.joinToString("\n")
        )
    }

    private fun enqueueBubbleMessage(
        text: String,
        categoryRes: Int?,
        interrupt: Boolean,
        // v3.8.2: 承認タグの本文なら true（仕様書 §59、レビュー
        // 第2回 P2 の自動進行抑制の判定用）
        approvalNotice: Boolean = false,
        // v3.8.4: 承認開始タグの本文なら、その要求ID（仕様書 §61、
        // レビュー第4回 P2 の取り下げ照合用）
        approvalStartRequestId: String? = null,
        // v3.9.22 レビュー修正（subtask 1076）: 開始IDの種別
        // （true はブラウザ対応必須の開始文）
        browserActionStart: Boolean = false,
        // v3.9.76 (sub 3295): 通知タップ時の飛び先
        contentIntent: PendingIntent? = null,
        // v3.9.88 (sub 3415): ページ追加元の診断用
        origin: String = "unknown"
    ): Boolean {
        // v3.8: セッション終了のフェード中に来たメッセージは、旧
        // セッション（タイマー停止済み）を引き継がず新規セッション
        // として扱う。フェードの除去予約は、この後の syncBubbleView
        // が世代を進めることで無効化される。
        if (bubbleFadingOut) {
            bubbleMessages.clear()
            bubbleIndex = -1
            bubbleExpanded = false
            bubbleFadingOut = false
        }
        // v3.9.86 (sub 3407): 同じ文が記号の有無だけ違う形で二重に
        // 届くことがある（通知の本文フィールド違いで♡が落ちた版と
        // 付いた版が別々に投稿される）。同一セッション内に正規化
        // して同じ文が既にあれば、2ページ目を作らず間引く。
        val normalized = normalizeBubbleTextForDedupe(text)
        // 承認・ブラウザ対応・割り込みは飛び先や表示優先度を持つため
        // 間引かない。比較先も通常ページだけにする（レビュー指摘）
        if (normalized.length >= 8 && !approvalNotice && !browserActionStart &&
            !interrupt &&
            bubbleMessages.any {
                !it.approvalNotice && !it.browserActionStart &&
                    isDuplicateBubbleText(normalized, normalizeBubbleTextForDedupe(it.text))
            }
        ) {
            recordBubblePageDiagnostic(origin, "deduped", text.length)
            return false
        }
        recordBubblePageDiagnostic(origin, "added", text.length, bubbleMessages.size + 1)
        val msg = BubbleMessage(
            bubbleNextMessageId++, text, categoryRes,
            bubbleDurationMsFor(text), approvalNotice,
            approvalStartRequestId, browserActionStart, contentIntent
        )
        if (bubbleMessages.isEmpty()) {
            bubbleMessages.add(msg)
            bubbleIndex = 0
            bubbleExpanded = false
            bubbleBrowsing = false
            bubbleAppearPending = true
            applyCurrentBubbleToAnimState()
            return true
        }
        if (interrupt && bubbleExpanded) {
            // v3.8.1: 展開中は割り込まない（仕様書 §58、P1-3）。
            // 承認印は handleSpeech 側で即時に切り替わっており、
            // 本文は通常の到着順キューへ積むだけにする。表示中の
            // ID・展開状態・スクロール位置はすべて維持される。
            bubbleMessages.add(msg)
            return false
        }
        if (interrupt) {
            // v3.9.79 (sub 3333 レビュー): 割り込みで表示が替わる前に
            // 保留中の単タップ動作を畳む（タイマーは直後に止めるため
            // 候補の再開はしない）
            bubbleDoubleTapCandidateMessageId = -1L
            cancelPendingBubbleSingleTap()
            disarmBubbleTimer(capture = true)
            // 表示中メッセージの位置へ挿入し、そのまま表示対象にする
            // （割り込まれたメッセージは直後へずれ、次に表示される。
            // 割り込みが終われば、残り時間を保持した元のメッセージへ
            // 復帰する。§58、P1-3）
            bubbleMessages.add(bubbleIndex, msg)
            bubbleExpanded = false
            bubbleBrowsing = false
            applyCurrentBubbleToAnimState()
            return true
        }
        bubbleMessages.add(msg)
        // 表示中メッセージは変わらないため、タイマーにも触らない
        return false
    }

    /** v3.8: 次のメッセージへ進む。後続が無ければセッションを終える。
     *  v3.8.1: 自動進行は未読進行の継続なので、進んだ先でも見返し
     *  状態にはしない（後ろに未読が残っていても残り時間で進み続ける。
     *  仕様書 §58、P1-1）。 */
    private fun advanceBubble() {
        // v3.9.79 (sub 3333 レビュー): 表示が替わる前に保留中の
        // 単タップ動作とダブルタップ候補を畳む
        bubbleDoubleTapCandidateMessageId = -1L
        cancelPendingBubbleSingleTap()
        // v3.8.2: タイマーが張られた後に承認が始まった場合の発火も、
        // 未読の通常メッセージへは進めない（仕様書 §59、レビュー
        // 第2回 P2）。表示中のメッセージは維持し、表示済みの残り
        // 時間は書き戻してから止める（承認の解決後に同じ時間を
        // 二重に数えないため）。タイマーは張り直さない（解決時に
        // handleSpeech 側で再開される）。
        if (autoAdvanceBlockedByApproval()) {
            // v3.8.3: 後ろに承認通知がある場合は、保留中の通常
            // メッセージを飛び越えて承認通知へ進む（仕様書 §60、
            // Codexレビュー第3回 P2）。承認通知を現在位置の直後へ
            // 移してから通常どおり進む。保留した通常メッセージ
            // 同士の到着順はそのまま残り、承認の解決後は保留分から
            // 再開する（承認通知の表示後に張られるタイマーは、
            // 解決前は次が保留中の通常メッセージのため止まり、
            // 解決時は handleSpeech 側の張り直しで再開する）。
            // 承認通知が無ければ従来どおり、残り時間を書き戻して
            // 止める。
            val noticeIndex = indexOfApprovalNoticeAhead()
            if (noticeIndex < 0) {
                disarmBubbleTimer(capture = true)
                return
            }
            val notice = bubbleMessages.removeAt(noticeIndex)
            bubbleMessages.add(bubbleIndex + 1, notice)
        }
        disarmBubbleTimer()
        if (bubbleIndex < bubbleMessages.lastIndex) {
            bubbleIndex++
            bubbleExpanded = false
            bubbleBrowsing = false
            applyCurrentBubbleToAnimState()
            refreshAnimState()
            syncBubbleView()
            armBubbleTimer()
        } else {
            hideSpeechBubble()
        }
    }

    /** v3.8: 前後のメッセージへ見返し移動する（範囲外は端で止まる）。 */
    private fun navigateBubble(delta: Int) {
        if (bubbleMessages.isEmpty()) return
        val target = (bubbleIndex + delta)
            .coerceIn(0, bubbleMessages.lastIndex)
        if (target == bubbleIndex) {
            // v3.9.79 (sub 3333 レビュー): 端で動けなくても保留中の
            // 単タップ動作を残さない
            clearBubbleDoubleTapCandidate()
            cancelPendingBubbleSingleTap()
            return
        }
        clearBubbleDoubleTapCandidate()
        cancelPendingBubbleSingleTap()
        disarmBubbleTimer(capture = true)
        bubbleIndex = target
        bubbleExpanded = false
        // v3.8.1: 末尾以外への移動は見返し（自動進行を止める）。
        // 末尾へ戻ったら未読進行へ復帰し、残り時間から数え直す（§58）
        bubbleBrowsing = target < bubbleMessages.lastIndex
        applyCurrentBubbleToAnimState()
        refreshAnimState()
        syncBubbleView()
        armBubbleTimer()
    }

    /**
     * v3.8: ×ボタン。表示中のメッセージを閉じ、後続があれば次を出す。
     * 無ければセッションを終える（従来の「吹き出しだけ消す」と等価）。
     */
    private fun dismissCurrentBubble() {
        clearBubbleDoubleTapCandidate()
        cancelPendingBubbleSingleTap()
        if (currentBubbleMessage() == null) return
        if (bubbleIndex < bubbleMessages.lastIndex) {
            disarmBubbleTimer()
            bubbleIndex++
            bubbleExpanded = false
            // v3.8.1: ×での前進は未読進行として扱う（§58）
            bubbleBrowsing = false
            applyCurrentBubbleToAnimState()
            refreshAnimState()
            syncBubbleView()
            armBubbleTimer()
        } else {
            hideSpeechBubble()
        }
    }

    /**
     * v3.8: 吹き出し本文のタップで全文を展開／折りたたみする。
     * 展開中は自動消去を止め（残り時間は保存される）、ステータス小窓は
     * 配置計算側で一時的に隠れる。閉じたら残り時間から再開する。
     * 展開中の新着はキューへ積まれるだけで、読んでいる表示は維持される
     * （enqueue が表示中メッセージを動かさないため）。
     */
    private fun toggleBubbleExpanded() {
        clearBubbleDoubleTapCandidate()
        cancelPendingBubbleSingleTap()
        if (currentBubbleMessage() == null) return
        if (bubbleExpanded) {
            bubbleExpanded = false
            syncBubbleView()
            armBubbleTimer()
        } else {
            disarmBubbleTimer(capture = true)
            bubbleExpanded = true
            syncBubbleView()
        }
    }

    // v3.9.63 (sub 2206): C の本文タップは省略表示の展開だけを行う。
    // v3.9.76 (sub 3295): 省略中は展開のまま、展開中・短文の本文
    // タップでは表示中メッセージのチャットを開くようにした。
    // v3.9.77 (sub 3306): 省略表示中でも本文ダブルタップで展開を
    // 経ずにチャットへ飛べるよう、省略中の単タップ展開だけを
    // BUBBLE_DOUBLE_TAP_WINDOW_MS 遅らせた。
    // v3.9.79 (sub 3333): ダブルタップで飛べるようになったため、
    // 単タップで開く必要は無くなった。単タップは省略表示の展開／
    // 展開中の折りたたみだけにし、短文では何もしない（消えない・
    // 開かない）。ダブルタップは省略・展開・短文のすべてで表示中
    // メッセージのチャットへ飛ぶ。単タップ動作はすべて判定窓だけ
    // 遅らせ、窓内の2回目タップは予約を取り消して開くため、展開
    // してから飛ぶ・折りたたんでから飛ぶ二重動作にはならない。
    // （以下の診断は v3.9.78 sub 3328 の切り分け用で、設定画面の
    // 「端に隠す：診断」に直近のタップ判定を残す。本文は含めない。）
    private var lastBubbleTapDiagnostic: String? = null

    private fun recordBubbleTapDiagnostic(outcome: String) {
        val remainingMs = if (bubbleTimer != null) {
            (bubbleTimerDeadlineMs - SystemClock.uptimeMillis()).coerceAtLeast(0L)
        } else {
            -1L
        }
        val time = java.text.SimpleDateFormat("M/d H:mm:ss", java.util.Locale.JAPAN)
            .format(java.util.Date())
        val diagnostic = "吹き出しタップ $time：$outcome、方式 ${effectiveBubbleTouchMode()}、" +
            "前面 $fgVerdict、" +
            "隠れ ${if (isEdgePeeking) "隅$edgePeekCorner" else "なし"}、" +
            "展開 ${if (bubbleExpanded) "中" else "なし"}、" +
            "省略 ${if (isCurrentBubbleTruncated()) "あり" else "なし"}、" +
            "タイマー残り ${if (remainingMs >= 0) "${remainingMs}ms" else "なし"}"
        if (diagnostic != lastBubbleTapDiagnostic) {
            lastBubbleTapDiagnostic = diagnostic
            Prefs.setEdgePeekDiagnostic(this, Prefs.KEY_BUBBLE_TAP_DIAGNOSTIC, diagnostic)
        }
    }

    private fun onBubbleBodyTap(eventTime: Long) {
        // v3.9.77 (sub 3306 レビュー): フェードアウト中の消えかけ
        // 吹き出しへのタップでは何もしない
        if (bubbleFadingOut) {
            recordBubbleTapDiagnostic("フェードアウト中で無効")
            return
        }
        val cur = currentBubbleMessage() ?: return
        // v3.9.86 (sub 3408): 承認待ちの吹き出しは単タップで該当
        // 画面へ飛ぶ。展開／折りたたみ待ちにすると「タップしても
        // 開かない」になるため、承認だけ即時起動にする。飛び先が
        // 無い・送信失敗の場合は openBubbleChat が対象アプリ起動へ
        // 倒し、起動診断に理由を残す。
        if (cur.approvalNotice) {
            recordBubbleTapDiagnostic("承認単タップでチャットを開く")
            lastCrossSurfaceTapUpTime = 0L
            lastCrossSurfaceTapSource = ""
            clearBubbleDoubleTapCandidate()
            cancelPendingBubbleSingleTap()
            openBubbleChat(cur, "承認吹き出し単タップ", "approval-bubble-tap-open-chat")
            return
        }
        val crossIntervalMs = if (lastCrossSurfaceTapUpTime != 0L) {
            eventTime - lastCrossSurfaceTapUpTime
        } else {
            -1L
        }
        val crossDoubleTap = crossDoubleTapCandidate &&
            lastCrossSurfaceTapMessageId == cur.id
        crossDoubleTapCandidate = false
        if ((pendingBubbleSingleTap != null &&
                pendingBubbleSingleTapMessageId == cur.id) ||
            bubbleDoubleTapCandidateMessageId == cur.id ||
            crossDoubleTap
        ) {
            // 窓内の2回目 = ダブルタップ。単タップ動作（展開／
            // 折りたたみ／無動作）を実行せずに開く
            // v3.9.97 (sub 3472): 本体→吹き出しの面またぎも2回目
            recordBubbleTapDiagnostic(
                if (crossDoubleTap) {
                    "本体→吹き出しの2回タップでチャットを開く 間隔 ${crossIntervalMs}ms"
                } else {
                    "ダブルタップでチャットを開く"
                }
            )
            lastCrossSurfaceTapUpTime = 0L
            lastCrossSurfaceTapSource = ""
            // 候補経由では保留予約が無いため、候補破棄でタイマーを
            // 再開しないと止まったままになる（再レビュー指摘）。
            // v3.9.81: 起動待ちに入る場合は beginLaunchWatch が
            // 改めてタイマーを止める
            clearBubbleDoubleTapCandidate()
            cancelPendingBubbleSingleTap()
            // v3.9.81 (sub 3357): 承認解除は起動の前面化確認後
            openBubbleChat(cur, "吹き出しダブルタップ", "bubble-double-tap-open-chat")
            return
        }
        // v3.9.79 (sub 3333): 単タップ動作は表示状態で決める。
        // 省略中は展開、展開中は折りたたみ、短文（省略なし・
        // 未展開）は何もしない。いずれも開かないため、単タップで
        // 仮抑制によりマスコットごと消えることはない
        // v3.9.97 (sub 3472): 窓を少し過ぎた2回目は不成立理由を残す
        val crossFailureNote =
            if (crossIntervalMs in (BUBBLE_DOUBLE_TAP_WINDOW_MS + 1)..900L) {
                "、2回タップ不成立 間隔 ${crossIntervalMs}ms" +
                    "（窓 ${BUBBLE_DOUBLE_TAP_WINDOW_MS}ms、前回 $lastCrossSurfaceTapSource）"
            } else {
                ""
            }
        // 吹き出し→本体の面またぎに備え、本体側の判定も武装する
        lastCrossSurfaceTapUpTime = eventTime
        lastCrossSurfaceTapSource = "吹き出し"
        lastCrossSurfaceTapMessageId = cur.id
        touchView?.noteExternalTapUpTime(eventTime)
        val expandOnSingleTap = !bubbleExpanded && isCurrentBubbleTruncated()
        val collapseOnSingleTap = bubbleExpanded
        // v3.9.79 (sub 3333 レビュー): 判定窓の間は自動進行タイマーを
        // 一時停止する。満了直前のタップでも、窓内に次へ進んだり
        // 消えたりせず、ダブルタップが成立する。単タップ確定時と
        // 予約取消時に残り時間から再開する（cancelPendingBubbleSingleTap）
        cancelPendingBubbleSingleTap()
        val messageId = cur.id
        val singleTap = Runnable {
            if (pendingBubbleSingleTapMessageId != messageId) return@Runnable
            pendingBubbleSingleTap = null
            pendingBubbleSingleTapMessageId = -1L
            // 予約中に表示が替わった・フェード中なら実行しない
            // （見返し・自動進行・×との競合回避）。表示が残って
            // いれば止めていたタイマーを再開する（再レビュー指摘）
            if (currentBubbleMessage()?.id != messageId || bubbleFadingOut) {
                armBubbleTimer()
                return@Runnable
            }
            // v3.9.97 (sub 3472): 端隠れからの復帰は内向きスライド
            // だけ（本人仕様）。吹き出し単タップは隠れ中も展開／
            // 折りたたみだけを行い、2回タップでチャットへ行く。
            when {
                expandOnSingleTap -> {
                    if (!bubbleExpanded && isCurrentBubbleTruncated()) {
                        recordBubbleTapDiagnostic("単タップで展開した")
                        toggleBubbleExpanded()
                    }
                }
                collapseOnSingleTap -> {
                    if (bubbleExpanded) {
                        recordBubbleTapDiagnostic("単タップで折りたたんだ")
                        toggleBubbleExpanded()
                    }
                }
                else -> {
                    // 短文単タップは無動作。予約はダブルタップ判定の
                    // 窓としてだけ保持していた
                    recordBubbleTapDiagnostic("短文単タップで何もしなかった")
                }
            }
            // 判定窓で止めていた自動進行タイマーを残り時間から再開
            // する（展開中は armBubbleTimer 側で張らない）
            armBubbleTimer()
        }
        recordBubbleTapDiagnostic(
            when {
                expandOnSingleTap -> "省略中タップで展開予約"
                collapseOnSingleTap -> "展開中タップで折りたたみ予約"
                else -> "短文タップで何もしない"
            } + crossFailureNote
        )
        pendingBubbleSingleTap = singleTap
        pendingBubbleSingleTapMessageId = messageId
        disarmBubbleTimer(capture = true)
        handler.postDelayed(singleTap, BUBBLE_DOUBLE_TAP_WINDOW_MS)
    }

    /**
     * v3.9.77 (sub 3306): 遅延中の単タップ動作予約を取り消す。
     * v3.9.79 (sub 3333): 予約中は自動進行タイマーを止めているため、
     * 取り消したら残り時間から再開する。呼び出し側が直後にタイマーを
     * 張り直す・止める経路でも、armBubbleTimer の条件判定と後続処理で
     * 最終状態が決まるため二重に進むことはない。
     */
    private fun cancelPendingBubbleSingleTap() {
        val hadPending = pendingBubbleSingleTap != null
        pendingBubbleSingleTap?.let { handler.removeCallbacks(it) }
        pendingBubbleSingleTap = null
        pendingBubbleSingleTapMessageId = -1L
        if (hadPending) armBubbleTimer()
    }

    /**
     * v3.9.79 (sub 3333 レビュー): 判定窓内に2回目の本文タッチが
     * 始まったら、単タップ予約をダブルタップ候補へ移す。タイマーは
     * 止めたままにし、タップで開くか、タップにならずに離れた時点で
     * 再開する。
     */
    private fun beginBubbleDoubleTapCandidate() {
        if (pendingBubbleSingleTap == null) return
        pendingBubbleSingleTap?.let { handler.removeCallbacks(it) }
        bubbleDoubleTapCandidateMessageId = pendingBubbleSingleTapMessageId
        pendingBubbleSingleTap = null
        pendingBubbleSingleTapMessageId = -1L
    }

    /**
     * ダブルタップ候補を捨てる。既定では止めていた自動進行タイマーを
     * 残り時間から再開する。セッション終了系では再開しない。
     */
    private fun clearBubbleDoubleTapCandidate(resumeTimer: Boolean = true) {
        crossDoubleTapCandidate = false
        if (bubbleDoubleTapCandidateMessageId < 0L) return
        bubbleDoubleTapCandidateMessageId = -1L
        if (resumeTimer) armBubbleTimer()
    }

    // v3.9.76 (sub 3295): 件数行タップは展開専用のまま（現行維持）。
    // v3.9.79 (sub 3333): 本文単タップも展開／折りたたみだけになった
    // が、件数行は従来どおり展開のみで折りたたまない
    private fun onBubbleCountTap() {
        // v3.9.79 (sub 3333 レビュー): 展開しない場合でも保留中の
        // 単タップ動作を残さない
        clearBubbleDoubleTapCandidate()
        if (!bubbleExpanded && isCurrentBubbleTruncated()) {
            toggleBubbleExpanded()
        } else {
            cancelPendingBubbleSingleTap()
        }
    }

    /** 現在の表示が省略されていて展開可能かどうか（レイアウトの省略判定）。 */
    private fun isCurrentBubbleTruncated(): Boolean {
        val text = bubbleText ?: return false
        val layout = text.layout ?: return false
        if (layout.lineCount == 0) return false
        val last = layout.lineCount - 1
        return layout.getLineEnd(last) < layout.text.length ||
            (0..last).any { layout.getEllipsisCount(it) > 0 }
    }

    /**
     * v3.8: 吹き出しの表示をキュー状態へ同期する（旧 showSpeechBubble の
     * 後継。仕様書 §57）。表示中メッセージの本文・件数行・展開状態を
     * ビューへ反映し、配置は layoutAuxiliaryWindows へ委ねる。
     * 出現アニメーションはセッション開始時だけにする。
     * v3.9.9: 表示メッセージの切替（自動進行・見返し・×での前進・
     * 割り込み）はクロスフェードで遷移する（subtask 773）。タイマー
     * は表示に同期してここで張る（表示開始時点から計時するため）。
     * 表示文と連動状態（種別）は呼び出し側（handleSpeech →
     * enqueueBubbleMessage）が確定済み。
     */
    private fun syncBubbleView() {
        handler.post {
            val cur = currentBubbleMessage()
            if (cur == null) return@post
            if (rootView == null) {
                // 吹き出しを出せない場合は、セッションと連動状態も戻す
                clearBubbleSession()
                bubbleAnimActive = false
                bubbleCategoryRes = null
                refreshAnimState()
                return@post
            }
            val wm = windowManager ?: return@post
            // subtask 1974: キーボード表示中は吹き出しを出さない。
            // 新規到着はキューに残したまま保留し、閉じたら再表示する。
            // ここで止めないと、表示パス側が frame.alpha=1f へ戻すため
            // IMEフェードが新規到着で無効化される（②の原因。出現・
            // クロスフェードの後半・即時表示の3分岐すべてが該当する）。
            // bubbleAppearPending は消費しないため、解除時の再表示では
            // 出現アニメーションがそのまま再生される。
            // なお、ここで止まる場合も通常パス先頭の世代進行だけは行う。
            // 行わないと、進行中の消滅フェード（hideSpeechBubble）の
            // 終了コールバックが、保留中の新しいメッセージを消してしまう。
            if (imeTopPx != null) {
                speechGeneration++
                bubbleFadingOut = false
                bubbleHeldForIme = true
                return@post
            }
            ensureBubbleView()
            val frame = bubbleView ?: return@post
            // フェードアウト中の除去予約（hideSpeechBubble）を無効化する
            speechGeneration++
            bubbleFadingOut = false
            // v3.9.9: 表示メッセージが替わるときはクロスフェードで
            // 遷移する（subtask 773）。旧本文をフェードアウトし、
            // 透明な間に本文と寸法を差し替えてからフェードインする
            // （寸法の変更も透明な間のレイアウトで確定するため、
            // 画面上ではフェードに追随して切り替わる）。出現直後・
            // 窓が付いていない間・遷移の後半（フェードイン適用回）
            // では遷移を始めない。単一メッセージのセッションでは
            // 表示メッセージが替わらないため遷移自体が発生しない。
            val bubbleMessageChanged =
                bubbleSyncedMessageId != -1L && cur.id != bubbleSyncedMessageId
            val bubbleFadeIn = bubbleFadeInPending
            bubbleFadeInPending = false
            if (bubbleMessageChanged && !bubbleFadeIn && bubbleAttached &&
                !bubbleAppearPending && !bubbleTransitioning
            ) {
                bubbleTransitioning = true
                val gen = ++bubbleTransitionGen
                val targetId = cur.id
                frame.animate().cancel()
                frame.animate()
                    .alpha(0f)
                    .setDuration(BUBBLE_FADE_OUT_MS)
                    .withEndAction {
                        // 世代が進んでいたら、後続の同期が状態を
                        // 引き継いでいるため何もしない
                        if (gen == bubbleTransitionGen) {
                            bubbleTransitioning = false
                            if (bubbleView === frame) {
                                // 遷移中に表示対象がさらに替わって
                                // いたらフェードインはせず、最新の
                                // 状態で同期し直す（そちらで改めて
                                // 遷移が決まる）
                                bubbleFadeInPending =
                                    currentBubbleMessage()?.id == targetId
                                syncBubbleView()
                            }
                        }
                    }
                    .start()
                return@post
            }
            // 通常の適用パスへ進む場合は、進行中の遷移を無効化する
            // （古い遷移の終了コールバックが後から割り込まないため）
            bubbleTransitionGen++
            bubbleTransitioning = false
            bubbleText?.text = cur.text
            // v3.8.6: 本文を書き込んだ時点で、その本文のIDを記録する
            // （仕様書 §63、レビュー第6回 P2）。再付着側はこのIDと
            // 表示対象が一致するときだけ shown を立てる。
            bubbleViewTextMessageId = cur.id
            // 展開状態の反映（行数の最終確定は配置計算側でも行う）
            bubbleText?.maxLines =
                if (bubbleExpanded) Int.MAX_VALUE else BUBBLE_MAX_LINES
            bubbleText?.ellipsize =
                if (bubbleExpanded) null else TextUtils.TruncateAt.END
            // 件数行は2件以上のときだけ出し、本文の下余白を確保する
            val multi = bubbleMessages.size > 1
            bubbleNavRow?.visibility = if (multi) View.VISIBLE else View.GONE
            if (multi) {
                bubbleCountText?.text = "${bubbleIndex + 1} / ${bubbleMessages.size}"
                bubblePrevButton?.alpha =
                    if (bubbleIndex > 0) 1f else 0.35f
                bubbleNextButton?.alpha =
                    if (bubbleIndex < bubbleMessages.lastIndex) 1f else 0.35f
            }
            bubbleText?.setPadding(
                dp(12), dp(12), dp(32), if (multi) dp(30) else dp(12)
            )
            bubbleScrollView?.isVerticalScrollBarEnabled = bubbleExpanded
            if (bubbleParams == null) {
                // v2.6.2: 吹き出し専用ウィンドウのパラメータを用意する。
                // 寸法・位置は layoutAuxiliaryWindows が実寸に合わせて
                // 確定する（ここでは仮値）。
                bubbleParams = WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        // 本体窓と座標基準（実画面）を一致させる
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    useScreenCoordinates()
                    // 本体窓と同じくウィンドウ自体の不透明度を明示する
                    alpha = 1f
                    // OSのウィンドウ遷移アニメーションで吹き出しがスライドしないようにする
                    windowAnimations = 0
                }
            }
            // 実寸を測って吹き出し窓の位置・寸法を確定する（本体窓には一切触らない）。
            // v3.5.7: 配置先が確保できない場合はレイアウト側で「保留」にし、
            // 窓を付けない（本体が動いて入るようになれば自動で付け直される）
            // v3.9.63 (sub 2206): 窓の初回追加より前に方式を反映する。
            updateBubbleTouchMode()
            layoutAuxiliaryWindows("bubbleSync")
            if (!bubbleAttached && !bubbleHeldByLayout) {
                frame.alpha = 0f
                try {
                    wm.addView(frame, bubbleParams)
                    bubbleAttached = true
                } catch (_: Exception) {
                    // オーバーレイ権限が無い等で窓を追加できない場合は諦める
                    bubbleParams = null
                    return@post
                }
            }
            syncBubbleStrip()
            if (bubbleAttached) {
                // v3.8.5: 窓が付いた状態でこの同期が本文を反映した
                // 時点で「実際に表示された」ことにする（仕様書
                // §62、レビュー第5回 P2）。配置保留で窓が付いて
                // いない同期では立たない。
                cur.shown = true
                if (bubbleAppearPending) {
                    bubbleAppearPending = false
                    // v3.2: 出現アニメーションの横基点は揃え方向に合わせる
                    // （右端揃えは右端、左端揃えは左端）。縦基点は従来どおり下端。
                    // v3.9.20（subtask 954）: 吹き出しが尾を中心に配置
                    // されるようになったため、横基点は尾の位置（窓
                    // ローカル）を優先し、尾位置が未確定の場合だけ
                    // 従来の揃え方向の端へ倒す
                    // v3.9.20 レビュー修正（subtask 977）: 基点は尾の
                    // 先端（アンカーに合う点）を優先し、未設定なら
                    // 付け根中心へ倒す
                    val outlineForPivot = bubbleOutlineDrawable
                    val tailPivotX = (outlineForPivot?.tailTipXPx
                        ?: outlineForPivot?.tailCenterXPx)
                        ?.coerceIn(0f, bubbleWidthPx.toFloat())
                    frame.pivotX = tailPivotX ?: if (bubbleHAlign == BubbleHAlign.LEFT) {
                        0f
                    } else {
                        bubbleWidthPx.toFloat()
                    }
                    frame.pivotY = bubbleHeightPx.toFloat()
                    frame.animate().cancel()
                    // 開始値は animator 起動前に設定する（起動後に変えると開始値として拾われない）
                    frame.alpha = 0f
                    frame.scaleX = 0.92f
                    frame.scaleY = 0.92f
                    frame.visibility = View.VISIBLE
                    frame.animate()
                        .alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(180L)
                        .start()
                } else if (bubbleFadeIn) {
                    // v3.9.9: クロスフェードの後半（subtask 773）。
                    // 本文と寸法は透明な間に差し替え済みなので、
                    // alpha 0 からフェードインする
                    frame.animate().cancel()
                    frame.alpha = 0f
                    frame.scaleX = 1f
                    frame.scaleY = 1f
                    frame.visibility = View.VISIBLE
                    frame.animate()
                        .alpha(1f)
                        .setDuration(BUBBLE_FADE_IN_MS)
                        .start()
                } else {
                    // 進行・見返し・展開切替: アニメーションはせず即時に揃える
                    frame.animate().cancel()
                    frame.alpha = 1f
                    frame.scaleX = 1f
                    frame.scaleY = 1f
                    frame.visibility = View.VISIBLE
                }
            }
            // v3.8.1: スクロールを先頭へ戻すのは表示メッセージが
            // 替わったときだけ（仕様書 §58、P1-3）。同じメッセージの
            // 再同期（キュー追加・配置変更など）では、読んでいる
            // スクロール位置を維持する。
            if (cur.id != bubbleSyncedMessageId) {
                bubbleSyncedMessageId = cur.id
                bubbleScrollView?.scrollTo(0, 0)
            }
            // v3.8.1: 計時は窓が実際に付いている間だけ（仕様書 §58、
            // P1-1）。配置保留で窓が付いていなければ、残り時間を
            // 保存してタイマーを止める。付け直されたら、レイアウト
            // 側の再開処理と合わせて残り時間から再開する。作動中の
            // タイマーは触らない（Aの表示中にBが積まれても、Aの
            // 残り時間はタイマー側が正本として保持し続ける）。
            if (bubbleAttached) {
                if (bubbleTimer == null) armBubbleTimer()
            } else {
                disarmBubbleTimer(capture = true)
            }
        }
    }

    // ---------- 作業中ハート: v2.5 で完全廃止 ----------
    //
    // v2.4.2〜v2.4.5 に存在した作業中ドット／ハート（別ウィンドウ＋脈打ち）は、
    // 本人の決定（2026-11-14 20:57「アニメーションで作業中ってわかるから」）により
    // v2.5 で全て削除した。作業中の表現は素材アニメーションの切り替えだけが担う。
    // 作業中状態の状態機械（workingActive / updateWorkingStatus /
    // clearWorkingStatus、存在ベース維持・解除条件3経路）は、アニメーション切替の
    // 駆動のためだけに残している。

    /**
     * v3.8: 吹き出しの表示時間を本文から決める（仕様書 §57、
     * bubble_display_spec_20261118）。基本4秒＋10文字（書記素
     * クラスタ）ごとに1秒、上限30秒。「10文字ごと」は10文字に
     * 達するたびに1秒を加える数え方（9文字→4秒、10文字→5秒、
     * 260文字以上→30秒）。アクセシビリティの推奨タイムアウトに
     * よる延長は、従来（旧 speechDurationMs）と同じ考え方で基本
     * 時間へ適用する。
     */
    private fun bubbleDurationMsFor(text: String): Long {
        val clusters = countGraphemeClusters(text)
        val steps = clusters / BUBBLE_CHARS_PER_SECOND_STEP
        val base = BUBBLE_BASE_DURATION_MS + steps * 1000L
        val capped = base.coerceAtMost(BUBBLE_MAX_DURATION_MS)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val am = getSystemService(AccessibilityManager::class.java)
                am?.getRecommendedTimeoutMillis(
                    capped.toInt(),
                    AccessibilityManager.FLAG_CONTENT_TEXT or
                        AccessibilityManager.FLAG_CONTENT_CONTROLS
                )?.toLong() ?: capped
            } else {
                capped
            }
        } catch (_: Exception) {
            capped
        }
    }

    /**
     * v3.8: 書記素クラスタ（利用者が1文字と感じる単位）の数を数える。
     * BreakIterator の文字境界で数え、結合文字・絵文字のZWJ連結・
     * サロゲートペアを1文字として扱う。改行も1文字として数える
     * （表示時間の見積もり用途のため、厳密さより安定性を優先する）。
     */
    private fun countGraphemeClusters(text: String): Int {
        if (text.isEmpty()) return 0
        return try {
            val it = java.text.BreakIterator.getCharacterInstance()
            it.setText(text)
            var count = 0
            var next = it.next()
            while (next != java.text.BreakIterator.DONE) {
                count++
                next = it.next()
            }
            count
        } catch (_: Exception) {
            text.length
        }
    }

    // ---------- 対象アプリ起動 ----------

    /**
     * v3.9.76 (sub 3295): 表示中メッセージのチャットを開く。
     * そのメッセージを出した通知の contentIntent（通知タップ時の
     * 飛び先）があればそれを send し、無い・失敗した場合は現行の
     * openTargetApp()（対象アプリを開く＝最後のチャット）へ倒す。
     * v3.9.81 (sub 3357): 先行仮抑制はやめ、前面化確認後に通常
     * 抑制・未読既読化・承認解除を行う。開けなかった場合は表示と
     * 未読と承認表示を残して再試行できるようにする。
     * 通常メッセージは吹き出し表示後に通知が自動消去されるため、
     * 消去後も保持した PendingIntent が生きているかは実機確認待ち。
     * 死んでいた場合は CanceledException でここに落ちて従来動作に
     * なるだけで、開けない状態にはならない。
     */
    private fun openBubbleChat(
        message: BubbleMessage?,
        source: String,
        approvalReason: String
    ) {
        // v3.9.97 (sub 3472): 起動経路では面またぎ記録と本体側の
        // タップ履歴を消し、直後の1回タップで再起動しないようにする
        lastCrossSurfaceTapUpTime = 0L
        lastCrossSurfaceTapSource = ""
        lastCrossSurfaceTapMessageId = -1L
        crossDoubleTapCandidate = false
        touchView?.clearTapHistory()
        if (pendingLaunchWatchActive) {
            // v3.9.87 (sub 3412): 起動待ち中の再ダブルタップを無言で
            // 捨てると「開かない・反応が遅い」に見える。前面判定の
            // ポーリング遅延を見込んだ700msを過ぎ、前面確定もして
            // いない再操作だけ、代替起動（対象アプリを開く＝最後の
            // チャット）で再試行する。それ以前は二重送信を避けて
            // 診断だけ残す
            if (isTargetForegroundConfirmed()) {
                confirmPendingLaunch()
                return
            }
            val waitedMs = android.os.SystemClock.elapsedRealtime() -
                pendingLaunchStartedElapsedMs
            if (waitedMs < LAUNCH_RETRY_AFTER_MS) {
                clearBubbleDoubleTapCandidate()
                recordLaunchDiagnostic(
                    "操作 $source、起動待ち中の再操作を抑制、経過 ${waitedMs}ms"
                )
                return
            }
            // 再試行が失敗しても元の承認解除を取り残さないよう、
            // 旧理由を late 猶予へ移してから旧watchを畳む
            lateLaunchApprovalReason = pendingLaunchApprovalReason
            lateLaunchDiagnosticBase = pendingLaunchDiagnosticBase
            handler.removeCallbacks(lateLaunchExpiry)
            handler.postDelayed(lateLaunchExpiry, LATE_LAUNCH_GRACE_MS)
            pendingLaunchWatchActive = false
            pendingLaunchApprovalReason = null
            pendingLaunchDiagnosticBase = null
            handler.removeCallbacks(launchWatchTimeout)
            clearBubbleDoubleTapCandidate()
            cancelPendingBubbleSingleTap()
            openTargetApp(
                source, approvalReason,
                "起動待ち ${waitedMs}ms 未確認のため再試行"
            )
            return
        }
        clearBubbleDoubleTapCandidate()
        cancelPendingBubbleSingleTap()
        // フェードアウト中のセッションは消えた吹き出しなので、
        // その飛び先は開かず従来動作に倒す（レビュー指摘）
        val pending = if (bubbleFadingOut) null else message?.contentIntent
        if (pending == null) {
            openTargetApp(source, approvalReason, "飛び先なし")
            return
        }
        // v3.9.81 (sub 3357): 起動要求より先に仮抑制しない。
        // send() の正常終了と画面表示は別物なので、前面化を
        // 確認するまで本体・吹き出し・未読・承認表示を残す
        try {
            pending.send()
        } catch (e: PendingIntent.CanceledException) {
            openTargetApp(source, approvalReason, "送信失敗 CanceledException")
            return
        } catch (e: Exception) {
            openTargetApp(
                source, approvalReason,
                "送信失敗 ${e.javaClass.simpleName}"
            )
            return
        }
        beginLaunchWatch(
            "操作 $source、飛び先あり、送信正常終了", approvalReason,
            autoFallback = true
        )
    }

    private fun openTargetApp(
        source: String,
        approvalReason: String,
        fallbackReason: String
    ) {
        val pkg = Prefs.targetPackage(this)
        if (pkg == null) {
            recordLaunchDiagnostic(
                "操作 $source、$fallbackReason、代替起動不可 対象未設定、表示維持"
            )
            return
        }
        try {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                recordLaunchDiagnostic(
                    "操作 $source、$fallbackReason、代替起動不可 起動Intentなし、表示維持"
                )
                return
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            // v3.9.81 (sub 3357): 失敗情報を空catchで捨てない
            recordLaunchDiagnostic(
                "操作 $source、$fallbackReason、" +
                    "代替起動失敗 ${e.javaClass.simpleName}、表示維持"
            )
            return
        }
        beginLaunchWatch(
            "操作 $source、$fallbackReason、代替起動正常終了", approvalReason
        )
    }

    /** 対象アプリが前面と確定しているか（前面判定の共通化）。 */
    private fun isTargetForegroundConfirmed(): Boolean {
        val target = Prefs.targetPackage(this) ?: return false
        return fgVerdict == FgVerdict.TARGET &&
            currentForegroundPkg == target
    }

    /**
     * v3.9.81 (sub 3357): 起動要求後の前面化待ちを開始する。
     * 既に対象アプリが前面と確定している場合（アプリ内ジャンプ）は
     * 前面変更イベントが発生しないため、その場で承認解除と既読化を
     * 行い、抑制はしない（v3.9.77 の挙動を維持）。
     * 未確定の場合は吹き出しタイマーを止めて前面化を待ち、確認
     * できたら onForegroundChanged 側で通常抑制・既読化・承認解除、
     * 期限内に確認できなければ表示維持のままタイマーを再開する。
     * v3.9.98 (sub 3474): contentIntent経路だけ、前面化未確認2.2秒で
     * 自動代替起動を1回試す（画面OFF・前面変化時は見送る）。遅れて
     * 開いた正しいチャットを戻す危険との釣り合いは実機診断で見る。
     */
    private fun beginLaunchWatch(base: String, approvalReason: String, autoFallback: Boolean = false) {
        if (isTargetForegroundConfirmed()) {
            clearAllApprovalRequests(approvalReason)
            clearUnreadMessages()
            val intervalNote = if (lastDoubleTapIntervalMs >= 0L) {
                "、ダブルタップ間隔 ${lastDoubleTapIntervalMs}ms"
            } else {
                ""
            }
            lastDoubleTapIntervalMs = -1L
            recordLaunchDiagnostic("$base$intervalNote、結果 前面確定済み")
            return
        }
        // 新しいwatchが始まるので旧late猶予は畳む（再試行失敗時は
        // ここに来ないため旧理由が残る）
        lateLaunchApprovalReason = null
        lateLaunchDiagnosticBase = null
        handler.removeCallbacks(lateLaunchExpiry)
        pendingLaunchWatchActive = true
        pendingLaunchAutoFallback = autoFallback
        pendingLaunchStartFgPkg = currentForegroundPkg
        pendingLaunchApprovalReason = approvalReason
        pendingLaunchStartedElapsedMs =
            android.os.SystemClock.elapsedRealtime()
        pendingLaunchDiagnosticBase = if (lastDoubleTapIntervalMs >= 0L) {
            "$base、ダブルタップ間隔 ${lastDoubleTapIntervalMs}ms"
        } else {
            base
        }
        lastDoubleTapIntervalMs = -1L
        disarmBubbleTimer(capture = true)
        handler.removeCallbacks(launchWatchTimeout)
        handler.postDelayed(launchWatchTimeout, LAUNCH_WATCH_TIMEOUT_MS)
        handler.removeCallbacks(launchAutoFallback)
        if (autoFallback) handler.postDelayed(launchAutoFallback, LAUNCH_AUTO_FALLBACK_MS)
        recordLaunchDiagnostic("${pendingLaunchDiagnosticBase ?: base}、結果 前面化待ち")
    }

    /** v3.9.81 (sub 3357): 前面化確認時に起動待ちを確定させる。 */
    private fun confirmPendingLaunch() {
        if (pendingLaunchWatchActive) {
            val base = pendingLaunchDiagnosticBase ?: "起動"
            val approvalReason = pendingLaunchApprovalReason
            pendingLaunchWatchActive = false
            pendingLaunchAutoFallback = false
            pendingLaunchApprovalReason = null
            pendingLaunchDiagnosticBase = null
            handler.removeCallbacks(launchWatchTimeout)
            handler.removeCallbacks(launchAutoFallback)
            if (approvalReason != null) clearAllApprovalRequests(approvalReason)
            recordLaunchDiagnostic("$base、結果 前面化確認、前面化まで ${android.os.SystemClock.elapsedRealtime() - pendingLaunchStartedElapsedMs}ms")
            return
        }
        // 期限を過ぎて遅れて前面化した場合も承認解除を行う
        val lateReason = lateLaunchApprovalReason ?: return
        val lateBase = lateLaunchDiagnosticBase ?: "起動"
        lateLaunchApprovalReason = null
        lateLaunchDiagnosticBase = null
        handler.removeCallbacks(lateLaunchExpiry)
        clearAllApprovalRequests(lateReason)
        recordLaunchDiagnostic("$lateBase、結果 遅れて前面化確認")
    }

    /**
     * v3.9.81 (sub 3357): 起動診断を設定画面の診断欄へ残す。
     * 操作元・飛び先有無・送信／代替起動結果・前面判定・起動後
     * 判定だけを記録し、本文や Intent の中身は記録しない。
     */
    private fun recordLaunchDiagnostic(detail: String) {
        val time = java.text.SimpleDateFormat("M/d H:mm:ss", java.util.Locale.JAPAN)
            .format(java.util.Date())
        val diagnostic = "起動診断 $time：$detail、" +
            "前面 $fgVerdict、前面Pkg ${currentForegroundPkg ?: "不明"}"
        lastBubbleTapDiagnostic = diagnostic
        Prefs.setEdgePeekDiagnostic(
            this, Prefs.KEY_BUBBLE_TAP_DIAGNOSTIC, diagnostic
        )
    }

    private fun showOperationToast(text: String) {
        if (Prefs.isOperationToastEnabled(this)) {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * v3.9.63 (sub 2206): 本体の長押しを離した時にサイズを最小化／復帰。
     * 1回目の長押しで最小サイズ（MIN_SIZE_DP）へ、もう一度で元の
     * サイズ（ユーザーが設定した通常サイズ）へ戻る。通常サイズ自体は
     * 変更せず、Prefs の最小化フラグだけを切り替える（表示サイズは
     * effectiveSizeDp 経由で決まる）。ピンチ確定や設定スライダーで通常
     * サイズを設定し直すと最小化は解除される。
     * （旧割当の定型文パネルは v3.5.2 で機能ごと削除した。仕様書 §36 参照。
     * v2.4.1〜v3.5.1 にあった前面アプリ等のガードは、パネル表示のための
     * ものだったためトグル化に伴い廃止した。本体が表示されていない間は
     * タッチ自体が届かない。）
     */
    private fun toggleMascotMinimized() {
        val minimized = !Prefs.isSizeMinimized(this)
        Prefs.setSizeMinimized(this, minimized)
        applyMascotSize()
        showOperationToast(if (minimized) "小さくしたよ" else "元のサイズに戻したよ")
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    /**
     * v2.6: 判定ビュー（透明な View）。ジェスチャ判定だけを担う。
     *
     * v2.4.1 までは表示と一体の AlphaImageView がピクセルの alpha で当たり判定を
     * していたが、v2.5 で判定矩形を独立ウィンドウとして切り出し、v2.6 では単一窓化に
     * 伴い表示窓の中の子ビューへ同居させた。このビューの内側は全面が当たり
     * （＝キャラの実体に寄せた矩形）になる。判定矩形の決め方は setupGestureView /
     * layoutGestureView 側のコメント参照。
     * ビュー自体は完全に透明で何も描かない。判定矩形の外側のタッチは、単一窓の
     * コンテナが吸収して捨てる（背面へは抜けない。v2.6 の仕様変更）。
     *
     * ジェスチャ:
     * - ドラッグで onDragStart → onDrag（raw座標の差分、端数持ち越しつき）→ onDragEnd
     * - 2本指ピンチで onPinchSize（ライブ、焦点座標付き）→ onPinchEnd（確定）。
     *   ピンチ中はドラッグ・長押し・タップを全て抑止
     * - v3.9.63 (sub 2206): 単タップは起動せず、300ms以内の2回目の押下で
     *   ダブルタップ／スライドを判定する。550msの長押しは UP で最小化する。
     * - 押下/解放で onPressDown / onPressUp（潰れアニメーション用）
     * - v2.3 のピクセルハロー（小サイズ時に周囲12dpをサンプリングする当たり判定の
     *   緩和）は、判定矩形方式に置き換わったため廃止した。
     *
     * v3.5.5 の変更（gesture_review_20261115.md の設計）:
     * - 状態は単一 enum（GestureState）に集約し、並行ブール群を廃止した。
     *   後片付けは resetGesture に一元化する。
     * - ScaleGestureDetector へは ACTION_DOWN を含む全イベントを無条件に
     *   転送する（旧実装は転送条件の都合で DOWN が届かず、ピンチの入口が
     *   壊れていた）。あわせて setQuickScaleEnabled(false) でクイック
     *   スケールを無効化する（既定 ON のままだとダブルタップ＋スライドが
     *   検出器側のスケール処理と競合する）。
     * - ダブルタップ後の縦スライドによるリサイズを復活させた（v3.5.2 で
     *   最小化トグル化に巻き込まれて廃止されていたもの。本人の再要望）。
     *   2回目の ACTION_DOWN で RESIZE_ARMED に入り、決定 slop（24dp）を
     *   初めて超えた瞬間に縦優位なら RESIZING、横優位ならドラッグへ
     *   一回だけ決める（ラッチ。取消経路は作らない）。サイズは DOWN 地点
     *   からの累積 dy のみの絶対写像（上＝拡大／下＝縮小、dx は使わない）。
     *   v3.9.63 (sub 2206): 短いダブルタップで通知元アプリを開く。
     *   リサイズで離した場合は確定のみで、離しモーションは再生しない。
     *
     * v3.5.9 の変更:
     * - 隅フリック用に、ドラッグ中の速度サンプル（リングバッファ）を記録し、
     *   v3.9.63 (sub 2206): ACTION_UP の DRAGGING 分岐で onDragRelease を呼ぶ。状態機械の遷移・既存コールバックの順序には
     *   一切手を入れていない（速度の受け渡しは追加のみ）。ACTION_CANCEL や
     *   ピンチ移行では速度を発火しない。
     */
    inner class MascotTouchView(context: Context) : View(context) {
        var onDoubleTap: (() -> Unit)? = null
        var onTapDiagnostic: ((String, Long) -> Unit)? = null
        private var armedDoubleTapIntervalMs = -1L
        var onLongPress: (() -> Unit)? = null
        // v3.9.97 (sub 3472): 本体単タップのUP時刻（面またぎ判定用）
        var onSingleTap: ((Long) -> Unit)? = null
        /** v3.9.97 (sub 3472): 吹き出し側の単タップを1回目として引き継ぐ。 */
        fun noteExternalTapUpTime(upTime: Long) {
            lastTapUpTime = upTime
        }

        /** v3.9.97 (sub 3472): 起動後にタップ履歴を残さない。 */
        fun clearTapHistory() {
            lastTapUpTime = 0L
        }
        var onDragStart: ((Float) -> Unit)? = null
        var onDrag: ((dx: Int, dy: Int) -> Unit)? = null
        var onDragEnd: (() -> Unit)? = null
        // v3.9.63 (sub 2206): UP の変位とリリース速度を端操作の判定に渡す。
        var onDragRelease: ((Float, Float, Pair<Float, Float>?) -> Unit)? = null
        var onPressDown: (() -> Unit)? = null
        var onPressUp: (() -> Unit)? = null
        /** ピンチ中のサイズ変更。focusX/focusY はこのビュー（判定矩形）のローカル座標での焦点（2本指の中点）。 */
        var onPinchSize: ((dp: Int, focusX: Float, focusY: Float) -> Unit)? = null
        var onPinchEnd: (() -> Unit)? = null
        /** v3.5.5: ダブルタップ後の縦スライドによるサイズ変更（ライブ反映、dp）。 */
        var onSlideResize: ((dp: Int) -> Unit)? = null
        /** v3.5.5: スライドリサイズの確定（保存）。発火前に currentSizeDp は確定値へ更新済み。 */
        var onSlideResizeEnd: (() -> Unit)? = null

        /** 現在の表示サイズdp。ピンチの拡縮基準としてサービスが保持する。 */
        var currentSizeDp: Int = Prefs.DEFAULT_SIZE_DP

        private var flickTracker: VelocityTracker? = null
        private var downPeekCorner = -1

        private fun trackFlickMovement(event: MotionEvent) {
            val tracker = flickTracker ?: return
            // The view moves during a drag, so track positions in screen coordinates.
            val sample = MotionEvent.obtain(event)
            sample.offsetLocation(event.rawX - event.x, event.rawY - event.y)
            tracker.addMovement(sample)
            sample.recycle()
        }

        private var downRawX = 0f
        private var downRawY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f

        /**
         * v3.5.5: ジェスチャの排他状態。旧実装は gestureActive / dragging /
         * pinching / afterPinch 等の並行ブール群で状態を表していたため、
         * 「ピンチ検出器へ DOWN が転送されない」「クイックスケール既定 ON と
         * 競合する」「2回目の DOWN の保留取消がドラッグ開始を阻害する」
         * 「取消フラグの残留でドラッグが固まる」といった組み合わせ不具合が
         * 成立していた（レビュー §3）。状態は単一 enum に集約し、後片付けは
         * resetGesture に一元化する。
         * - IDLE: ジェスチャなし
         * - TOUCHING: 1本指が触れている（タップ/長押し/ドラッグ未確定）
         * - DRAGGING: ドラッグ中
         * - RESIZE_ARMED: 2回目の DOWN で武装（ダブルタップ後のスライド待ち）
         * - RESIZING: 縦スライドでリサイズ中
         * - PINCHING: 2本指ピンチ中
         * - SETTLING: ピンチ終了後、指が全部離れるまでの無効化区間
         * （enum 本体は inner class 内に宣言できないため MascotService 側に置く）
         */
        private var state = GestureState.IDLE
        private var singlePointer = true
        private var movedBeyondTapSlop = false
        private var lastTapUpTime = 0L

        private var pinchSizeDp = 0f

        /** v3.5.5: 2本目の DOWN 直後の基準スパンpx（ピンチ開始ゲート用）。 */
        private var spanAtSecondDown = 0f

        /** v3.5.5: スライドリサイズの基準サイズdp（2回目の DOWN 時点の表示サイズ）。 */
        private var resizeBaseDp = 0
        /** v3.5.5: スライドリサイズの累積 dy（px、DOWN 地点基準）。 */
        private var resizeDyTotalPx = 0f

        /** v3.5.5: ドラッグ差分の端数持ち越し（px）。 */
        private var dragRemX = 0f
        private var dragRemY = 0f

        /** v3.5.9: 速度サンプルの保持数。100ms 窓＋αで十分な数だけ残す。
         *  （プロパティ初期化子で使うため、この位置で宣言する） */
        private val VELOCITY_RING_SIZE = 16

        /** v3.5.9: リリース速度の算出窓（ms）。この時間内の移動だけを速度と
         *  する（指を止めてから離した場合は速度が残らない）。 */
        private val VELOCITY_WINDOW_MS = 100L

        /** v3.5.9: 速度算出に必要な最小の時間幅（ms）。これ未満の区間しか
         *  無い場合はノイズとして速度なしにする。 */
        private val VELOCITY_MIN_SPAN_MS = 16L

        /**
         * v3.5.9: リリース速度の算出用サンプル（リングバッファ）。
         * DOWN と TOUCHING/DRAGGING 中の MOVE で (時刻, rawX, rawY) を記録し、
         * ACTION_UP の瞬間に直近 VELOCITY_WINDOW_MS の区間だけから速度を出す。
         * 指を止めてから離した場合は窓内にサンプルが残らず速度なしになる
         * （隅フリックの誤発防止として意図した挙動）。
         */
        private val velTimes = LongArray(VELOCITY_RING_SIZE)
        private val velXs = FloatArray(VELOCITY_RING_SIZE)
        private val velYs = FloatArray(VELOCITY_RING_SIZE)
        private var velHead = 0
        private var velCount = 0

        private fun clearVelocitySamples() {
            velHead = 0
            velCount = 0
        }

        private fun addVelocitySample(timeMs: Long, x: Float, y: Float) {
            velTimes[velHead] = timeMs
            velXs[velHead] = x
            velYs[velHead] = y
            velHead = (velHead + 1) % VELOCITY_RING_SIZE
            if (velCount < VELOCITY_RING_SIZE) velCount++
        }

        /**
         * リリース速度（px/s）を返す。窓（VELOCITY_WINDOW_MS）内の最古
         * サンプルと最新サンプルの差分で計算する。窓内の区間が
         * VELOCITY_MIN_SPAN_MS 未満しか確保できない場合は null
         * （速度なし＝フリック判定を行わない）。
         */
        private fun computeReleaseVelocity(nowMs: Long): Pair<Float, Float>? {
            if (velCount < 2) return null
            val newest = (velHead - 1 + VELOCITY_RING_SIZE) % VELOCITY_RING_SIZE
            var oldest = newest
            var steps = 0
            while (steps < velCount - 1) {
                val prev = (oldest - 1 + VELOCITY_RING_SIZE) % VELOCITY_RING_SIZE
                if (velTimes[prev] < nowMs - VELOCITY_WINDOW_MS) break
                oldest = prev
                steps++
            }
            val dtMs = velTimes[newest] - velTimes[oldest]
            if (dtMs < VELOCITY_MIN_SPAN_MS) return null
            val vx = (velXs[newest] - velXs[oldest]) * 1000f / dtMs
            val vy = (velYs[newest] - velYs[oldest]) * 1000f / dtMs
            return vx to vy
        }

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (isEdgePeeking || state == GestureState.IDLE || state == GestureState.SETTLING) {
                        return false
                    }
                    // v3.5.5: 開始ゲート。2本目の DOWN 直後の微小なスパン変化で
                    // 誤ってピンチが始まらないよう、基準スパンからの変化が
                    // SCALE_COMMIT_DP を超えるまで確定しない（レビュー §5.2。
                    // 返し続ける false は検出器側で再試行される）。
                    val commitPx = TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP, SCALE_COMMIT_DP.toFloat(),
                        resources.displayMetrics
                    )
                    if (kotlin.math.abs(detector.currentSpan - spanAtSecondDown) < commitPx) {
                        return false
                    }
                    // ピンチ確定: 進行中だった単指ジェスチャはここで畳む
                    // （ドラッグ中なら onDragEnd、リサイズ中なら確定を通知）
                    when (state) {
                        GestureState.DRAGGING -> onDragEnd?.invoke()
                        GestureState.RESIZING -> {
                            currentSizeDp = sizeDpForDy(resizeDyTotalPx)
                            onSlideResizeEnd?.invoke()
                        }
                        else -> Unit
                    }
                    pinchSizeDp = currentSizeDp.toFloat()
                    state = GestureState.PINCHING
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    // v2.3: scaleFactor を指数ブーストして感度を上げる。
                    // ScaleGestureDetector は指間隔（スパン）が下限以下になるとスケールを
                    // 返さなくなるため、素の係数では1回のピンチで縮み切らず途中で止まって
                    // 見える（v2.2 実機報告「164くらいまでしか小さくならない」の主因候補）。
                    // 増幅により1回の操作でも下限へ届きやすくする。届かない場合も、
                    // 次のピンチは現在サイズから継続するので繰り返せば下限まで下がる。
                    val boosted = Math.pow(detector.scaleFactor.toDouble(), PINCH_SENSITIVITY)
                    val next = (pinchSizeDp.toDouble() * boosted)
                        .coerceIn(Prefs.MIN_SIZE_DP.toDouble(), Prefs.MAX_SIZE_DP.toDouble())
                    pinchSizeDp = next.toFloat()
                    // 焦点（ビュー座標）を一緒に渡し、サービス側で焦点基準に拡縮する
                    onPinchSize?.invoke(next.toInt(), detector.focusX, detector.focusY)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (state != GestureState.PINCHING) return
                    // 指が全部離れるまで SETTLING でタップ/ドラッグ判定を無効化する
                    state = GestureState.SETTLING
                    onPinchEnd?.invoke()
                }
            }
        ).apply {
            // v3.5.5: クイックスケール（ダブルタップ＋スライドの1本指スケール）を
            // 無効化する。既定 ON のままだと、2回目の DOWN 後に指を滑らせるだけで
            // 検出器側がピンチ相当の処理を始め、自前の状態機械と競合する
            // （レビュー §3.2）。スライドリサイズは自前の RESIZING 状態で担う。
            setQuickScaleEnabled(false)
        }

        // v3.9.63 (sub 2206): 長押しは UP の時刻で確定する。移動確定後は判定しない。
        private fun resetGesture() {
            state = GestureState.IDLE
            singlePointer = true
            movedBeyondTapSlop = false
            dragRemX = 0f
            dragRemY = 0f
            clearVelocitySamples()
            flickTracker?.recycle()
            flickTracker = null
            downPeekCorner = -1
        }

        /**
         * v3.5.5: ドラッグ差分の端数蓄積つき発行。旧実装は MOVE ごとに
         * Float 差分を toInt() で切り捨てていたため、ゆっくりしたドラッグで
         * 1px 未満の移動が毎回消え、指に遅れて見える一因だった（Codex 指摘）。
         * 端数は次回へ持ち越す。
         */
        private fun emitDragDelta(dxF: Float, dyF: Float) {
            dragRemX += dxF
            dragRemY += dyF
            val dx = dragRemX.toInt()
            val dy = dragRemY.toInt()
            dragRemX -= dx
            dragRemY -= dy
            if (dx != 0 || dy != 0) onDrag?.invoke(dx, dy)
        }

        /**
         * v3.5.5: スライドリサイズのサイズ写像。DOWN 地点からの累積 dy のみの
         * 絶対写像で、指を戻せばサイズも戻る（レビュー §5.3）。上へ引く
         * （dy が負）ほど拡大する。範囲は Prefs の MIN/MAX に合わせる
         * （レビュー文書の式は上限 400dp だが、Prefs.MAX_SIZE_DP（v3.9.71 から 180）が
         * アプリ全体の上限として既に運用されているため、そちらへ統一した）。
         */
        private fun sizeDpForDy(dyPx: Float): Int {
            val dyDp = dyPx / resources.displayMetrics.density
            val factor = Math.pow(1.5, -dyDp / RESIZE_REF_DP)
            return (resizeBaseDp * factor)
                .coerceIn(Prefs.MIN_SIZE_DP.toDouble(), Prefs.MAX_SIZE_DP.toDouble())
                .toInt()
        }

        private fun dpToPx(dpVal: Int): Float =
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dpVal.toFloat(), resources.displayMetrics
            )

        override fun onDetachedFromWindow() {
            // v3.9.63 (sub 2206): 再表示をまたぐダブルタップ履歴を破棄する。
            lastTapUpTime = 0L
            resetGesture()
            super.onDetachedFromWindow()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            // v3.5.5: ScaleGestureDetector へは ACTION_DOWN を含む全イベントを
            // 無条件に転送する。旧実装は「ジェスチャ処理中」の条件付き転送で
            // DOWN が届かず、ピンチの入口自体が壊れていた（レビュー §3.1）。
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 前ジェスチャの取り残しがあれば先に畳む（防御。通常は
                    // UP/CANCEL で IDLE に戻っている）
                    when (state) {
                        GestureState.DRAGGING -> onDragEnd?.invoke()
                        GestureState.RESIZING -> {
                            currentSizeDp = sizeDpForDy(resizeDyTotalPx)
                            onSlideResizeEnd?.invoke()
                        }
                        else -> Unit
                    }
                    resetGesture()
                    if (!isEdgePeeking) {
                        downPeekCorner = settledPeekCorner(event.rawX)
                        flickTracker = VelocityTracker.obtain()
                        trackFlickMovement(event)
                    }
                    downRawX = event.rawX
                    downRawY = event.rawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    // v3.5.9: 速度サンプルの起点（resetGesture で消去済み）
                    addVelocitySample(event.eventTime, event.rawX, event.rawY)
                    // v3.9.63 (sub 2206): 直前の UP から300ms以内の DOWN で武装する。
                    val tapIntervalMs = if (lastTapUpTime != 0L) {
                        event.eventTime - lastTapUpTime
                    } else {
                        -1L
                    }
                    if (tapIntervalMs in 0..DOUBLE_TAP_MS) {
                        resizeBaseDp = currentSizeDp
                        resizeDyTotalPx = 0f
                        armedDoubleTapIntervalMs = tapIntervalMs
                        state = GestureState.RESIZE_ARMED
                    } else {
                        if (tapIntervalMs in (DOUBLE_TAP_MS + 1)..900L) {
                            onTapDiagnostic?.invoke(
                                "ダブルタップ不成立 間隔 ${tapIntervalMs}ms（窓 ${DOUBLE_TAP_MS}ms）",
                                -1L
                            )
                        }
                        state = GestureState.TOUCHING
                    }
                    lastTapUpTime = 0L
                    onPressDown?.invoke()
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 2本目が触れたら長押し判定は取り消す（ピンチへ移行するため）
                    singlePointer = false
                    flickTracker?.recycle()
                    flickTracker = null
                    // ピンチ開始ゲートの基準スパン（転送済みのため現在値が取れる）
                    spanAtSecondDown = scaleDetector.currentSpan
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (state == GestureState.TOUCHING || state == GestureState.DRAGGING ||
                        state == GestureState.RESIZE_ARMED
                    ) {
                        trackFlickMovement(event)
                    }
                    // v3.5.9: リリース速度の算出用サンプル（ドラッグ確定前後で記録）
                    if (state == GestureState.TOUCHING || state == GestureState.RESIZE_ARMED ||
                        state == GestureState.DRAGGING
                    ) {
                        val offsetX = event.rawX - event.x
                        val offsetY = event.rawY - event.y
                        for (i in 0 until event.historySize) {
                            addVelocitySample(
                                event.getHistoricalEventTime(i),
                                event.getHistoricalX(i) + offsetX,
                                event.getHistoricalY(i) + offsetY
                            )
                        }
                        addVelocitySample(event.eventTime, event.rawX, event.rawY)
                    }
                    // v3.9.63 (sub 2206): 端では複数指で復帰を発動しない。
                    if (isEdgePeeking && !singlePointer) return true
                    when (state) {
                        GestureState.IDLE -> return false
                        GestureState.PINCHING, GestureState.SETTLING -> {
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            return true
                        }
                        GestureState.TOUCHING -> {
                            // v3.9.87 (sub 3412): 1回目のタップも微動で
                            // ドラッグ判定にならないよう各軸16dpまで許容
                            val totalMove = maxOf(
                                kotlin.math.abs(event.rawX - downRawX),
                                kotlin.math.abs(event.rawY - downRawY)
                            )
                            // v3.9.97 (sub 3472): 隠れ中は1回目のずれ
                            // 許容も24dp（17dp以上のずれで履歴が残らず
                            // 2回タップが成立しなかった）
                            val touchSlopDp = if (isEdgePeeking) {
                                DOUBLE_TAP_MOVE_SLOP_DP
                            } else {
                                TAP_STATIONARY_SLOP_DP
                            }
                            if (totalMove > dpToPx(touchSlopDp)) {
                                state = GestureState.DRAGGING
                                onDragStart?.invoke(downRawX)
                                dragRemX = 0f
                                dragRemY = 0f
                                // 開始までの移動量も含めて一括で適用する
                                emitDragDelta(
                                    event.rawX - downRawX,
                                    event.rawY - downRawY
                                )
                            }
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            return true
                        }
                        GestureState.DRAGGING -> {
                            emitDragDelta(
                                event.rawX - lastRawX,
                                event.rawY - lastRawY
                            )
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            return true
                        }
                        GestureState.RESIZE_ARMED -> {
                            val totalDxPx = event.rawX - downRawX
                            val totalDyPx = event.rawY - downRawY
                            // v3.9.97 (sub 3472): 2回目の指のずれ許容は
                            // 吹き出し側（24dp）に合わせる。16dpでは
                            // 吹き出し表示中の慌てた2回タップが外れた
                            if (maxOf(
                                    kotlin.math.abs(totalDxPx),
                                    kotlin.math.abs(totalDyPx)
                                ) > dpToPx(DOUBLE_TAP_MOVE_SLOP_DP)
                            ) {
                                movedBeyondTapSlop = true
                            }
                            // v3.9.63 (sub 2206): 隠れている間は2回目の移動も復帰候補にする。
                            val held = event.eventTime - event.downTime >= LONG_PRESS_MS
                            // v3.9.97 (sub 3472): 隠れ中の2回目は24dpまで
                            // タップとして保つ（10dpでは復帰判定に化けた。
                            // 内向きスライド復帰は24dp以上で従来どおり）
                            val decidePx = when {
                                isEdgePeeking -> dpToPx(DOUBLE_TAP_MOVE_SLOP_DP)
                                held -> dpTouchSlop().toFloat()
                                else -> dpToPx(RESIZE_DECIDE_SLOP_DP)
                            }
                            if (maxOf(
                                    kotlin.math.abs(totalDxPx),
                                    kotlin.math.abs(totalDyPx)
                                ) > decidePx
                            ) {
                                // モード決定はこの一回限りのラッチ。再評価や
                                // 取消の経路は作らない（レビュー §5.1）。
                                if (!isEdgePeeking && !held &&
                                    kotlin.math.abs(totalDyPx) > kotlin.math.abs(totalDxPx)
                                ) {
                                    state = GestureState.RESIZING
                                    resizeDyTotalPx = totalDyPx
                                    onSlideResize?.invoke(sizeDpForDy(totalDyPx))
                                } else {
                                    // 案A: 横優位はドラッグへフォールバックし、
                                    // 溜まった総移動量を初回デルタとして適用する
                                    state = GestureState.DRAGGING
                                    onDragStart?.invoke(downRawX)
                                    dragRemX = 0f
                                    dragRemY = 0f
                                    emitDragDelta(totalDxPx, totalDyPx)
                                }
                            }
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            return true
                        }
                        GestureState.RESIZING -> {
                            // サイズは累積 dy のみで決める（dx は使わない）
                            resizeDyTotalPx = event.rawY - downRawY
                            onSlideResize?.invoke(sizeDpForDy(resizeDyTotalPx))
                            lastRawX = event.rawX
                            lastRawY = event.rawY
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val finishedState = state
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val singlePointerBeforeUp = singlePointer
                    // v3.9.87 (sub 3412): 縦横合計10dpは指の微動で外れやすく
                    // ダブルタップ不成立の一因だった。各軸16dpまで許容する
                    val stationarySlopDp =
                        if (finishedState == GestureState.RESIZE_ARMED || isEdgePeeking) {
                            DOUBLE_TAP_MOVE_SLOP_DP
                        } else {
                            TAP_STATIONARY_SLOP_DP
                        }
                    val stationary = singlePointerBeforeUp && !movedBeyondTapSlop &&
                        maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) <=
                        dpToPx(stationarySlopDp)
                    val held = event.eventTime - event.downTime >= LONG_PRESS_MS
                    // v3.5.9: ドラッグ終了時は、状態リセット（サンプル消去）の
                    // 前に UP 地点を最終サンプルとして速度を確定させる
                    val releaseVelocity = if (finishedState == GestureState.DRAGGING) {
                        emitDragDelta(event.rawX - lastRawX, event.rawY - lastRawY)
                        addVelocitySample(event.eventTime, event.rawX, event.rawY)
                        computeReleaseVelocity(event.eventTime)
                    } else {
                        null
                    }
                    // v3.9.72: タップ直後の払い（ダブルタップの構え中）も端隠しを先に試す。
                    val checkPeek = !isEdgePeeking && singlePointerBeforeUp &&
                        (finishedState == GestureState.TOUCHING || finishedState == GestureState.DRAGGING ||
                            (finishedState == GestureState.RESIZE_ARMED && movedBeyondTapSlop))
                    val flickVelocity = if (checkPeek) flickTracker?.let { tracker ->
                        trackFlickMovement(event)
                        tracker.computeCurrentVelocity(1000)
                        tracker.xVelocity to tracker.yVelocity
                    } else null
                    val peekCorner = downPeekCorner
                    resetGesture()
                    if (finishedState == GestureState.IDLE) return false
                    onPressUp?.invoke()
                    if (checkPeek && tryShortEdgePeek(
                            peekCorner, dx, dy, event.eventTime - event.downTime,
                            flickVelocity ?: (0f to 0f), releaseVelocity
                        )
                    ) return true
                    when (finishedState) {
                        GestureState.PINCHING, GestureState.SETTLING -> return true
                        GestureState.DRAGGING -> {
                            if (!isEdgePeeking || singlePointerBeforeUp) {
                                onDragRelease?.invoke(dx, dy, releaseVelocity)
                            }
                            return true
                        }
                        GestureState.RESIZING -> {
                            // リサイズ確定。この経路ではドラッグを開始して
                            // いないため onDragEnd は呼ばず、離しモーションも
                            // 再生しない（レビュー §5.3）。
                            currentSizeDp = sizeDpForDy(resizeDyTotalPx)
                            onSlideResizeEnd?.invoke()
                            return true
                        }
                        GestureState.RESIZE_ARMED, GestureState.TOUCHING -> {
                            if (stationary && held) {
                                if (finishedState == GestureState.RESIZE_ARMED) {
                                    onTapDiagnostic?.invoke(
                                        "ダブルタップ不成立 2回目長押し寄り " +
                                            "${event.eventTime - event.downTime}ms",
                                        -1L
                                    )
                                }
                                // v3.9.97 (sub 3472): 端隠れ中の長押しでは
                                // 復帰しない（復帰は内向きスライドだけ）
                                if (!isEdgePeeking) onLongPress?.invoke()
                            } else if (stationary) {
                                if (finishedState == GestureState.RESIZE_ARMED) {
                                    onTapDiagnostic?.invoke(
                                        "ダブルタップ成立 間隔 ${armedDoubleTapIntervalMs}ms",
                                        armedDoubleTapIntervalMs
                                    )
                                    onDoubleTap?.invoke()
                                } else {
                                    lastTapUpTime = event.eventTime
                                    onSingleTap?.invoke(event.eventTime)
                                    // v3.9.97 (sub 3472): 端隠れ中の本体単タップ
                                    // では復帰しない（復帰は内向きスライドだけ）。
                                    // lastTapUpTime を残すので、続く2回目で
                                    // チャットへ行く。
                                }
                            } else if (finishedState == GestureState.RESIZE_ARMED) {
                                onTapDiagnostic?.invoke(
                                    "ダブルタップ不成立 2回目の移動量 " +
                                        "dx=${dx.toInt()} dy=${dy.toInt()} " +
                                        "movedBeyond=$movedBeyondTapSlop",
                                    -1L
                                )
                            }
                            armedDoubleTapIntervalMs = -1L
                            return true
                        }
                        GestureState.IDLE -> return false // 到達しない（上で処理済み）
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    val activeState = state
                    if (activeState == GestureState.DRAGGING) onDragEnd?.invoke()
                    if (activeState == GestureState.RESIZING) {
                        // キャンセルでもサイズは表示中の値で確定させる
                        currentSizeDp = sizeDpForDy(resizeDyTotalPx)
                        onSlideResizeEnd?.invoke()
                    }
                    resetGesture()
                    onPressUp?.invoke()
                    return true
                }
                else -> return state != GestureState.IDLE
            }
        }

        private fun dpTouchSlop(): Int =
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, ON_TOUCH_SLOP_DP.toFloat(), resources.displayMetrics
            ).toInt()

        // v3.9.63 (sub 2206): 1回目の UP から2回目の DOWN まで。
        // v3.9.87 (sub 3412): 300msはゆっくりしたダブルタップで外れるため450msへ
        private val DOUBLE_TAP_MS = 550L // v3.9.98 (sub 3474)
        private val TAP_STATIONARY_SLOP_DP = 24 // v3.9.98 (sub 3474): 1回目も24dpまでタップ扱い
        // v3.9.97 (sub 3472): 2回目タップの移動許容（吹き出し側と統一）
        private val DOUBLE_TAP_MOVE_SLOP_DP = 24
        private val LONG_PRESS_MS = 550L
        private val ON_TOUCH_SLOP_DP = 10

        /** v2.3: ピンチ感度の指数ブースト（1.0で等倍）。 */
        private val PINCH_SENSITIVITY = 1.5

        /** v3.5.5: ダブルタップ後のモード決定 slop（dp）。これを初めて超えた
         *  瞬間にリサイズかドラッグかを一回だけ決める（ラッチ）。 */
        private val RESIZE_DECIDE_SLOP_DP = 24

        /** v3.5.5: スライドリサイズの感度基準（dp）。この距離のスライドで
         *  サイズが 1.5 倍（上方向）/ 1.5 分の1（下方向）になる。 */
        private val RESIZE_REF_DP = 240.0

        /** v3.5.5: ピンチ開始ゲート（dp）。2本目の DOWN からスパンがこれだけ
         *  変化するまでピンチを確定しない。 */
        private val SCALE_COMMIT_DP = 12
    }

    companion object {
        /** v3.9.22 再レビュー修正: 解決済み要求の墓標の保持上限。 */
        private const val MAX_RESOLVED_BROWSER_ACTIONS = 128

        /** subtask 1621 fix2 (P4): マスク中の窓の不透明度。0f ではなく
         *  0.02f にする。AOSP では alpha=0 のレイヤーは入力上も不可視
         *  になり、マスク中のタップが背面アプリへ抜ける。0.02f なら
         *  レイヤーは入力可視のままでタップは本体へ届き、旧バッファの
         *  残像は 2% で目には見えない。 */
        private const val RESIZE_MASK_ALPHA = 0.02f
        /** subtask 1621 fix2 (P3): 復帰ゲートの描画回数（2回目の描画）。 */
        private const val RESIZE_MASK_DRAW_GATE = 2
        /** subtask 1621 fix2: 描画が来ない異常時の保険復帰までの時間。 */
        private const val RESIZE_MASK_INSURANCE_MS = 300L
        /** subtask 1621 fix2 (P2): 復帰失敗時の再試行の間隔。 */
        private const val RESIZE_MASK_RETRY_DELAY_MS = 50L
        /** subtask 1621 fix2 (P2): 復帰失敗時の再試行の上限回数。 */
        private const val RESIZE_MASK_MAX_RETRIES = 6
        /** subtask 1621 fix3 (P2): 回復（再生成）ラウンドの遅延。
         *  再試行を使い切った後、窓の回復をもう一度だけ試すまでの待ち時間。 */
        private const val RESIZE_MASK_RECOVERY_DELAY_MS = 1000L
        /** subtask 1621 fix3 (P2): 回復ラウンドの上限回数（1回だけ）。 */
        private const val RESIZE_MASK_MAX_RECOVERY_ROUNDS = 1

        /** v3.9.22 レビュー8回目修正（subtask 1118、P1-2）: 墓標1件に
         *  残す解決済みの回のキー（識別情報）の上限。 */
        private const val MAX_RESOLVED_ROUND_KEYS = 16

        /** v3.9.22 レビュー10回目修正（subtask 1128、P2-2）: 墓標1件に
         *  残す復元照合用の別途保持キー（主集合から押し出された、
         *  削除が観測されていない＝通知欄に残る解決済みキー）の上限。 */
        private const val MAX_RETAINED_RESOLVED_ROUND_KEYS = 128

        /** v3.9.22 レビュー8回目修正（subtask 1118、P1-1）: 削除を
         *  観測した開始通知キーの記録の保持上限。 */
        private const val MAX_REMOVED_BROWSER_ACTION_KEYS = 128
        const val ACTION_SHOW_SPEECH = "mascot.overlay.SHOW_SPEECH"
        const val ACTION_NOTIFICATION_REMOVED = "mascot.overlay.NOTIFICATION_REMOVED"
        // v3.6.4: 削除された通知の種別ごとの解除シグナル（仕様書 §48）。
        // 従来の ACTION_NOTIFICATION_REMOVED（両状態の一括解除）は、
        // SpeechListener 側で分類できない削除のフォールバック専用になった。
        const val ACTION_WORKING_REMOVED = "mascot.overlay.WORKING_REMOVED"
        const val ACTION_BROWSER_REMOVED = "mascot.overlay.BROWSER_REMOVED"
        private const val ACTION_BROWSER_COMPLETED = "mascot.overlay.BROWSER_COMPLETED"
        private const val ACTION_CLEAR_LOCAL_APPROVAL = "mascot.overlay.CLEAR_LOCAL_APPROVAL"
        // v3.9.22 (subtask 989): 同じタスクの失敗・再開が確認できたため、
        // そのタスクのブラウザ対応必須を解除するシグナル
        private const val ACTION_BROWSER_ACTION_RESOLVED = "mascot.overlay.BROWSER_ACTION_RESOLVED"
        // v3.9.22 レビュー修正（subtask 1076）: リスナー再接続時の
        // ブラウザ対応必須の復元（登録のみ・演出なし）と、残っていた
        // 終了タグとの照合
        private const val ACTION_BROWSER_ACTION_RESTORED = "mascot.overlay.BROWSER_ACTION_RESTORED"
        private const val ACTION_BROWSER_ACTION_END_TAG = "mascot.overlay.BROWSER_ACTION_END_TAG"
        // v3.9.22 レビュー7回目修正（subtask 1111、P1-2・988/989）:
        // 対応必須の開始通知が削除されたことを伝える（同じキーの
        // 再投稿を新しい回として扱うための印）
        private const val ACTION_BROWSER_ACTION_KEY_REMOVED = "mascot.overlay.BROWSER_ACTION_KEY_REMOVED"
        const val ACTION_WORKING_ALIVE = "mascot.overlay.WORKING_ALIVE"
        const val ACTION_BROWSER_ALIVE = "mascot.overlay.BROWSER_ALIVE"
        private const val ACTION_REFRESH_INTERCOM = "mascot.overlay.REFRESH_INTERCOM"
        internal const val EXTRA_OPEN_INTERCOM = "extra_open_intercom"
        private const val ACTION_REFRESH_GLOW_RELAY = "mascot.overlay.REFRESH_GLOW_RELAY"
        private const val ACTION_REFRESH_VOICE_AUTOPLAY = "mascot.overlay.REFRESH_VOICE_AUTOPLAY"
        private const val ACTION_TOGGLE_VOICE = "mascot.overlay.TOGGLE_VOICE"
        const val ACTION_EARPHONE_QUEUE_PLAY =
            "mascot.overlay.EARPHONE_QUEUE_PLAY"
        const val ACTION_EARPHONE_QUEUE_HOLD =
            "mascot.overlay.EARPHONE_QUEUE_HOLD"
        const val ACTION_EARPHONE_QUEUE_DISCARD =
            "mascot.overlay.EARPHONE_QUEUE_DISCARD"
        // v3.9.116 (sub 3652): 溜まった音声の要約ブリーフィング。
        const val ACTION_EARPHONE_QUEUE_SUMMARY =
            "mascot.overlay.EARPHONE_QUEUE_SUMMARY"
        const val EXTRA_EARPHONE_SERVICE_DATE = "extra_earphone_service_date"
        const val ACTION_VOICE_ABORT =
            "mascot.overlay.VOICE_ABORT"
        // sub 5142: 画面スリープ中の音声ポーリング起床アラーム。
        const val ACTION_VOICE_POLL_WAKEUP =
            "mascot.overlay.VOICE_POLL_WAKEUP"
        // sub 4845: 声の手動一時停止／再開（常駐・再生中通知）。
        const val ACTION_VOICE_PAUSE_TOGGLE =
            "mascot.overlay.VOICE_PAUSE_TOGGLE"
        // sub 5394: 要約だけを終わらせて通常キューへ戻る
        // （再生中通知、要約進行中だけ表示。再開しない）。
        const val ACTION_VOICE_END_SUMMARY =
            "mascot.overlay.VOICE_END_SUMMARY"
        const val EXTRA_VOICE_PAUSED = "extra_voice_paused"
        const val ACTION_UPDATE_SIZE = "mascot.overlay.UPDATE_SIZE"
        // v3.9.63 (sub 2206): 実機で調整する端操作の閾値。
        private const val BUBBLE_PASS_THROUGH_ALPHA = 0.8f
        private const val BUBBLE_CONTROL_DP = 24 // 仮置き(sub 2206)
        private const val BUBBLE_STRIP_HEIGHT_DP = 20 // 仮置き(sub 2206)
        private const val BUBBLE_TAP_MAX_MS = 550L // v3.9.97 (sub 3472): 本体の長押し判定550msに統一
        // v3.9.78 (sub 3328): 隠れ状態の吹き出し単タップで消える報告への
        // 対策。タップのつもりでも指が touch slop（約8dp）を超えて
        // ずれると横スワイプ／縦判定に化け、展開予約が取り消された
        // うえ自動進行タイマーが再開して吹き出しがそのまま消えていた。
        // 離した時点の移動がこの範囲内・短時間なら単タップとして扱う。
        // 隠れ復帰（EDGE_PEEK_RESTORE_DISTANCE_DP 以上で内向き）が
        // 成立した場合はタップにしない。
        private const val BUBBLE_TAP_SLOP_DP = 24
        // v3.9.77 (sub 3306): 省略中本文のダブルタップ判定窓。
        // v3.9.97 (sub 3472): 本体の判定窓450msより短い280msでは、
        // 自然な間隔の2回タップが単タップ（展開／折りたたみ）の
        // 繰り返しになって開かなかった。本体と同値に統一する。
        // 単タップ展開の遅延もこの値になる。
        private const val BUBBLE_DOUBLE_TAP_WINDOW_MS = 550L // v3.9.98 (sub 3474): 本体と統一して広げた
        private const val BUBBLE_FORWARD_DELAY_MS = 100L // 仮置き(sub 2206)
        private const val BUBBLE_FORWARD_TIMEOUT_MS = 300L // 仮置き(sub 2206)
        private const val ACTION_REFRESH_BUBBLE_TOUCH = "mascot.overlay.REFRESH_BUBBLE_TOUCH"

        private const val EDGE_PEEK_SPEED_DP_PER_SEC = 1200 // 仮置き(sub 2206)
        // v3.9.107 (sub 3496): 縦スワイプ成立の速度（隅フリックの下限と同値）
        private const val VERTICAL_SWIPE_SPEED_DP_PER_SEC = 400
        private const val EDGE_PEEK_HIDE_AXIS_RATIO = 1f // v3.9.72: 45度まで外向きとみなす
        private const val EDGE_PEEK_SETTLED_TOLERANCE_DP = 12
        private const val EDGE_PEEK_ARRIVING_TOLERANCE_DP = 48
        private const val EDGE_PEEK_RESTORE_DISTANCE_DP = 24 // 仮置き(sub 2206)
        private const val EDGE_PEEK_BOTTOM_MARGIN_DP = 8
        private const val EDGE_PEEK_EXCLUSION_HEIGHT_DP = 200 // Android の縦上限

        const val ACTION_REFRESH_TOP_FADE = "mascot.overlay.REFRESH_TOP_FADE"
        const val ACTION_REFRESH_AVOIDANCE = "mascot.overlay.REFRESH_AVOIDANCE"
        const val ACTION_HIDE = "mascot.overlay.HIDE"
        const val ACTION_SHOW = "mascot.overlay.SHOW"
        const val ACTION_TOGGLE = "mascot.overlay.TOGGLE"
        private const val ACTION_STOP = "mascot.overlay.STOP"
        private const val ACTION_CONFIRM_STOP = "mascot.overlay.CONFIRM_STOP"
        private const val ACTION_CANCEL_STOP = "mascot.overlay.CANCEL_STOP"
        private const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
        const val ACTION_RESET_POSITION = "mascot.overlay.RESET_POSITION"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_BODY = "extra_body"
        private const val EXTRA_BROWSER_TEXT = "extra_browser_text"
        private const val EXTRA_APPROVAL_ID = "extra_approval_id"
        // v3.9.22 レビュー修正（subtask 1076）: 手動解除の対象種別と、
        // 復元・終了タグ照合で使う要求ID
        private const val EXTRA_CLEAR_KIND = "extra_clear_kind"
        private const val EXTRA_REQUEST_ID = "extra_request_id"
        // v3.9.22 再レビュー修正（subtask 1079）: 復元元の通知の投稿
        // 時刻（解決済みの墓標との時系列照合用）
        private const val EXTRA_POST_TIME = "extra_post_time"
        const val CLEAR_KIND_UNSPECIFIED = -1
        const val CLEAR_KIND_APPROVAL = 0
        const val CLEAR_KIND_BROWSER_ACTION = 1
        private const val EXTRA_TASK_KEY = "extra_task_key"
        // v3.9.22 (subtask 988): 通知の extras から読めたブラウザタスクID
        // （SpeechListener が対応必須の要求のひもづけに渡す）
        private const val EXTRA_TASK_ID = "extra_task_id"
        // v3.7.2: 通知の分類結果（KIND_*）を SpeechListener から伝える（§55）
        private const val EXTRA_KIND = "extra_kind"
        // v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
        // 開始を届けた通知のキー（StatusBarNotification.key）。回の
        // 同一性判定（同じ通知の更新かどうか）に使う
        private const val EXTRA_NOTIFICATION_KEY = "extra_notification_key"
        // v3.9.27 レビュー修正（subtask 1264、P2-2）: 分類に使った
        // 文面（代替フィールドの候補）が表示用の本文と別の場合に、
        // 分類用の文面だけを伝える。サービス側は承認バナーの検知に
        // だけこれを使い、表示本文は元の本文のままにする（分類に
        // 使う文面と表示する本文の分離）。
        private const val EXTRA_CLASSIFY_BODY = "extra_classify_body"
        // v3.9.76 (sub 3295): 通知タップ時の飛び先（PendingIntent）
        private const val EXTRA_CONTENT_INTENT = "extra_content_intent"
        // v3.9.27 レビュー修正（subtask 1264、P2-3）: 設定画面から
        // 対応待ちタグを個別解除する非常口（終了タグが届かなかった
        // 場合専用。通常の解除は終了タグだけ）
        private const val ACTION_CLEAR_LOCAL_WAITING =
            "mascot.overlay.CLEAR_LOCAL_WAITING"
        private const val EXTRA_WAITING_ID = "extra_waiting_id"

        /**
         * v3.7.2: 通知の4状態分類（仕様書 §55）。SpeechListener が投稿時に
         * 分類して Intent の extra で伝え、サービス側はこの値で処理を分ける。
         * - KIND_BROWSER: ブラウザカード（最優先。状態だけ更新）
         * - KIND_WORKING: ステータス通知（作業中状態だけ更新）
         * - KIND_NORMAL: 通常メッセージ（吹き出し表示＋両状態の解除）
         * - KIND_UNKNOWN_TASK: タスクカードらしい語を含むがブラウザ／
         *   ステータスの分類には一致しない通知。消去しない・吹き出しに
         *   出さない・既存の作業中／ブラウザ状態を変更しない。
         *   v3.9.19（subtask 936）: 語の一致だけでは落とさず、短文の
         *   構造も必須にした（looksLikeTaskCard のコメント参照）。
         */
        const val KIND_BROWSER = 0
        const val KIND_WORKING = 1
        const val KIND_NORMAL = 2
        const val KIND_UNKNOWN_TASK = 3
        /**
         * v3.8.1: 特殊タグ通知（仕様書 §58、P1-2）。文頭の有効な特殊
         * タグ（承認待ち／承認終了／ダウンロード完了）は、文面分類
         * （ブラウザ／ステータス／タスクカード語）より先に判定して
         * この分類にする。投稿・存在確認・削除の全経路が
         * classifyNotification の結果を共有するため、本文に
         * 「ブラウザ」「リクエスト」「Completed」等を含んでいても
         * 特殊タグ処理へ確実に届く。制御系として、自動消去しない・
         * 状態カードとして数えない・削除でも状態を解除しない。
         */
        const val KIND_SPECIAL = 4
        const val KIND_BROWSER_COMPLETED = 5
        /**
         * v3.9.22 (subtask 988): ブラウザ対応必須の通知（操作の引き継ぎ
         * 要求等）。汎用のブラウザカード判定より前に置く専用カテゴリ。
         * 承認待ちと同じ表示（オレンジグロー＋承認プール）で知らせ、
         * 状態は承認とは別に管理する。自動消去しない・未読に数えない。
         */
        const val KIND_BROWSER_ACTION = 6
        /**
         * v3.9.22 (subtask 989): ブラウザタスクの失敗・キャンセル・
         * タイムアウトのカード。吹き出しや状態には出さず、同じタスクの
         * ブラウザ対応必須の解除信号としてだけ使う。
         */
        const val KIND_BROWSER_FAILED = 7
        /**
         * v3.9.27 再々々々々々レビュー修正（subtask 1291、新規P2）:
         * リスナー内部専用の破棄マーカー。サービスへは渡らない。
         * 墓標に一致した旧進捗（完了済み実行の同一キー更新）を
         * 終端種別で返して配送へ回すと、完了・失敗の配送がその
         * 通知自身の投稿時刻で対応必須の解除信号を送り、後から
         * 始まった新しい要求まで解除してしまう（先生の指摘）。
         * SpeechListener.applyStickyKind がこの値を返したら、
         * リスナーは表示・状態・解除のいずれにも使わず、その場
         * で破棄する。
         */
        const val KIND_DISCARD = -1
        /** v3.8: 特殊タグの種別（parseSpecialTag の戻り値用。仕様書 §57）。 */
        const val SPECIAL_APPROVAL_START = 10
        const val SPECIAL_APPROVAL_END = 11
        const val SPECIAL_DOWNLOAD = 12
        /**
         * v3.9.22 (subtask 988): ブラウザ対応必須の開始・終了タグ。
         * 形式は「#ブラウザ対応必須 <タスクID> <要求ID> [本文]」と
         * 「#ブラウザ対応終了 <タスクID> <要求ID> [本文]」（タスクIDは
         * 省略可で、その場合は要求IDだけになる）。
         */
        const val SPECIAL_BROWSER_ACTION_START = 14
        const val SPECIAL_BROWSER_ACTION_END = 15
        /**
         * v3.9.15: 承認通知バナーの文面による承認待ちの開始（subtask 895）。
         * 承認通知の文面パターン（parseApprovalNotice）を検知したときに
         * 使う種別。タグ方式と同じ approvalRequestIds へ、要求IDを
         * 持たない代わりの固定の合成IDで登録する。
         */
        const val SPECIAL_APPROVAL_NOTICE = 13
        /** v3.9.15: 承認通知バナー由来の承認待ちの合成要求ID（subtask 895）。 */
        const val APPROVAL_NOTICE_REQUEST_ID = "notification"
        /** v3.9.15: 承認通知バナーの中核句（subtask 895）。実機で確認された
         *  文面は「みゅーちゃんさんは承認を得る必要があります」だが、
         *  名前部分は変わりうるため安定した中核句だけで照合する。 */
        const val APPROVAL_NOTICE_PHRASE = "承認を得る必要があります"
        /** v3.9.15: 承認通知として照合する文面の長さ上限（subtask 895）。
         *  長い通常メッセージに同句が引用される誤検知を抑えるため。 */
        const val APPROVAL_NOTICE_TEXT_MAX_CHARS = 120
        /** v3.9.77 (sub 3307): wants to 形式の全文照合の長さ上限。
         *  実機文面は112字で、操作文が伸びても拾えるよう緩める。 */
        const val APPROVAL_WANTS_TO_TEXT_MAX_CHARS = 200
        /**
         * v3.9.27 (subtask 1260): 対応待ちの開始・終了タグ。形式は
         * 承認タグと同じ「#対応待ち <ID> [本文]」と
         * 「#対応待ち終了 <ID> [本文]」。ID が空のものは承認タグと
         * 同じく無効入力として扱う。タグ経路の対応待ちは文面ベース
         * 検知（120秒タイムアウト）とは別に ID の集合で保持し、
         * 終了タグでしか解除しない。
         */
        const val SPECIAL_WAITING_START = 16
        const val SPECIAL_WAITING_END = 17
        // v3.9.28 再々レビュー修正（継続P2）: 文面ベース検知の
        // 長さ上限（旧 WAITING_TEXT_MAX_CHARS）は廃止した。補助
        // 検知を待ち開始の定型文との全文一致に絞ったため、上限で
        // 絞る必要が無くなった（isWaitingStartText を参照）。

        /** v3.9.27 レビュー修正（subtask 1264、P2-3）: 未解決の
         *  対応待ちタグIDの一覧（設定画面の手動解除用）。サービス
         *  側の waitingTagIds と同期する。 */
        @Volatile
        var pendingWaitingTagIds: List<String> = emptyList()
            private set

        /**
         * v3.9.27 レビュー修正（subtask 1264、P2-3）: 設定画面から
         * 対応待ちタグを個別に手動解除する非常口。終了タグが届か
         * なかった場合専用で、通常の解除は終了タグだけ（自動失効
         * やタイムアウトでの解除は入れない）。
         */
        fun clearLocalWaitingTag(context: Context, id: String) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_CLEAR_LOCAL_WAITING
                putExtra(EXTRA_WAITING_ID, id)
            }
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to clear waiting display", e)
            }
        }

        const val NOTIF_FGS_ID = 1001
        const val NOTIF_RECALL_ID = 1002
        /**
         * v3.9.85 (sub 3384): 常駐通知（ID 1001）をライブ通知へ昇格
         * させるかのオン／オフ。切る時はここ1か所だけを false にする
         * （くろこ先生レビュー指摘）。false でも通常の常駐通知は出る。
         * 実際の昇格要求は SDK_INT 36 以上の時だけ出す。
         */
        private const val LIVE_NOTIFICATION_PROMOTION_ENABLED = true

        // v3.9.95 (sub 3446): 稼働中の常駐サービスへの入口。通知
        // リスナーのコールバックがどのスレッドでも、状態変更は
        // メインスレッドの handler へ寄せる。
        @Volatile
        private var liveChipService: MascotService? = null

        internal fun setOtherLiveUpdateActive(context: Context, active: Boolean) {
            try {
                // 常駐無効でも状態は届ける（sub 4017 レビュー）。
                val service = liveChipService ?: return
                service.handler.post {
                    if (liveChipService === service) {
                        service.applyOtherLiveUpdateActive(active)
                    }
                }
            } catch (_: Exception) {
            }
        }

        internal fun refreshOtherLiveUpdateDiagnostic(context: Context) {
            try {
                if (!Prefs.isResidentEnabled(context)) return
                val service = liveChipService ?: return
                service.handler.post {
                    if (liveChipService === service) {
                        service.refreshLiveChipDiagnostic()
                    }
                }
            } catch (_: Exception) {
            }
        }
        private const val CHANNEL_FGS = "mascot_resident"
        private const val CHANNEL_RECALL = "mascot_recall"
        private const val RC_SHOW = 10
        private const val RC_HIDE = 11
        private const val RC_TOGGLE_VOICE = 12
        private const val RC_PAUSE_VOICE = 18
        private const val RC_RESUME_VOICE = 19

        // sub 5401: getForegroundService で届く通知ボタン操作。
        // 前景化できていない状態で受けたら先に前景化を試す。
        private val FOREGROUND_BUTTON_ACTIONS = setOf(
            ACTION_SHOW,
            ACTION_TOGGLE_VOICE,
            ACTION_VOICE_PAUSE_TOGGLE,
            ACTION_VOICE_ABORT,
            ACTION_VOICE_END_SUMMARY,
            ACTION_EARPHONE_QUEUE_PLAY,
            ACTION_EARPHONE_QUEUE_HOLD,
            ACTION_EARPHONE_QUEUE_SUMMARY,
            ACTION_EARPHONE_QUEUE_DISCARD
        )
        private const val RC_QUEUE_PLAY = 15
        private const val RC_QUEUE_DISCARD = 16
        private const val RC_QUEUE_SUMMARY = 17
        private const val NOTIF_STOPPED_ID = 1003
        private const val STOP_CONFIRMATION_MS = 5_000L
        private const val RC_OPEN_SETTINGS = 13
        private const val RC_OPEN_INTERCOM = 14

        /**
         * v3.5.7: 吹き出しの標準表示時間を 12 秒 → 約5秒へ短縮した（本人の
         * 要望: 長文の吹き出しが画面に残り続けて本文が読めないため）。
         * v3.8: 表示時間は bubble_display_spec_20261118 の決定により
         * 「基本4秒＋10文字ごとに1秒・上限30秒」へ置き換えた
         * （bubbleDurationMsFor が本文ごとに計算する。仕様書 §57）。
         * アクセシビリティが有効な場合の延長は従来どおり維持する。
         */
        private const val BUBBLE_BASE_DURATION_MS = 4_000L
        private const val BUBBLE_MAX_DURATION_MS = 30_000L
        private const val BUBBLE_CHARS_PER_SECOND_STEP = 10

        /** v3.9.9: メッセージ切替のクロスフェード時間（subtask 773）。
         * 旧本文のフェードアウト→透明な間に差し替え→フェードイン。 */
        private const val BUBBLE_FADE_OUT_MS = 140L
        private const val BUBBLE_FADE_IN_MS = 200L

        /** v3.9.15: 吹き出しの消滅フェード時間（subtask 842）。
         * 表示時間（基本4秒＋10文字ごとに1秒・上限30秒）が過ぎて消える時、
         * ×ボタン・自動進行の最終メッセージで閉じる時、オーバーレイ退避で
         * 本体と一緒に消える時はこの時間で透明度を下げてから除去する。
         * メッセージ切替のクロスフェード（BUBBLE_FADE_OUT_MS = 140ms）とは
         * 別物で、こちらは「表示の終わり」専用。 */
        private const val BUBBLE_HIDE_FADE_OUT_MS = 400L
        /** v3.9.15: ステータス小窓の消滅フェード時間（subtask 842）。
         * ブラウザ状態の終了・完了文の消去・抑制・非表示で小窓が消える時は
         * この時間で透明度を下げてから除去する（従来は即時除去だった）。 */
        private const val STATUS_FADE_OUT_MS = 400L

        /** v3.9.25 (subtask 1214): グローの状態遷移フェード時間（ms）。
         *  本人の希望「移り変わりもフェードがいい」への対応。200〜400ms の
         *  範囲で自然に見える中間として 300ms を採用。 */
        private const val GLOW_TRANSITION_MS = 300L

        /** v3.9.28 (subtask 1303): グロー下段4色の交互表示で、1色を
         *  表示する時間（ms）。色数によらず約2秒で統一する（本人の
         *  決定。Codex先生の調整可能範囲 1.8〜2.5秒の内側）。
         *  黄は v3.9.33 (subtask 1363) で下段へ移った。 */
        private const val GLOW_ROTATION_MS = 2_000L

        /** subtask 1961 (v3.9.43): グロー信号の中継（リレー）読み取り。
         *  エージェント側が POST /state で書いた信号を、アプリが
         *  10秒ポーリング＋起動時照合で GET /state から読む。
         *  中継が正の状態で、再起動後も承認待ち（赤）・対応待ち（黄）
         *  が復元される（従来は通知リスナー由来の ID 集合だけが
         *  立ち条件で、再起動で消えていた）。
         *  読み取りキーだけをアプリ内保持する（書き込みキーは
         *  入れない。厳密な秘匿は対象外で、当面はアプリ内保持）。
         *  信号の kind 語彙（書き込み側＝エージェント側と共有）:
         *  "approval"＝承認待ち・ブラウザ「対応が必要」（赤）、
         *  "waiting"＝対応待ち（黄）。未知の kind は無視する。
         *  失敗時は直前の状態を維持し、グローは消さない（中継の
         *  一時的な到達不能で赤が落ちるのを防ぐ）。
         *  Cloudflare のエッジは既定の UA だと弾くことがあるため
         *  （sub 1961 第3工程の実測）、明示の UA を付ける。 */
        private const val GLOW_RELAY_POLL_INTERVAL_MS = 10_000L
        /** sub3770: 予備中、主への復帰判定は5分ごと1回だけ。
         *  平常時は予備を叩かず、主の読み取りも増やさない。 */
        private const val GLOW_RELAY_PRIMARY_PROBE_INTERVAL_MS =
            5 * 60_000L
        private const val GLOW_RELAY_CONNECT_TIMEOUT_MS = 5_000
        private const val GLOW_RELAY_READ_TIMEOUT_MS = 5_000
        /** 軽いリトライ（第3工程の実測で初回接続の切断が1回あった）。 */
        private const val GLOW_RELAY_MAX_ATTEMPTS = 2
        private const val GLOW_RELAY_RETRY_DELAY_MS = 500L
        internal const val GLOW_RELAY_USER_AGENT = "MyuchanMascot (Android)"
        private const val GLOW_RELAY_KIND_APPROVAL = "approval"
        private const val GLOW_RELAY_KIND_WAITING = "waiting"

        /** v3.8: 状態エフェクトの種別（仕様書 §57）。 */
        private const val EFFECT_NONE = UtataneGlowLogic.EFFECT_NONE
        private const val EFFECT_WORKING = UtataneGlowLogic.EFFECT_WORKING
        private const val EFFECT_BROWSER = UtataneGlowLogic.EFFECT_BROWSER
        private const val EFFECT_APPROVAL = UtataneGlowLogic.EFFECT_APPROVAL
        private const val EFFECT_BROWSER_COMPLETED = UtataneGlowLogic.EFFECT_BROWSER_COMPLETED
        /** v3.9.6: 対応待ち（オレンジグロー）。 */
        private const val EFFECT_WAITING = UtataneGlowLogic.EFFECT_WAITING
        /** v3.9.15: 未読メッセージの知らせ（紫グロー＋注意引きホップ、subtask 843）。
         *  優先順位は最下位。色はみゅーちゃん色の紫で既存色と被らないもの。 */
        private const val EFFECT_UNREAD = UtataneGlowLogic.EFFECT_UNREAD
        /** v3.9.15: 未読がある間の注意引きホップの繰り返し間隔（subtask 843）。
         *  グローが常時脈動しているため、アニメーション側は 8 秒おきの
         *  ワンショット跳ねに留める（到着時の反応ホップと同じ跳ね）。 */
        private const val UNREAD_HOP_INTERVAL_MS = 8_000L
        /** subtask 1751: 到着確定で即時反映してよい、目標との差の上限
         *  （px、各軸）。補間の roundToInt と cornerPoint の dp 換算の
         *  丸め誤差は各軸2px以内に収まるため、これを超える差は
         *  「移動中に目標の隅自体が動いた」とみなしてスライドを
         *  継続する（Codex先生レビュー subtask 1750 の指摘2）。 */
        private const val ARRIVAL_SETTLE_TOLERANCE_PX = 2
        /** subtask 1751: 目標変更による到着スライド継続の上限回数。
         *  超えた場合は目標が揺れ続ける異常事態として即時確定へ倒す。 */
        private const val MAX_ARRIVAL_CONTINUATIONS = 3
        /** subtask 1892: グライドのピーク速度の目標値（px/ms）。
         *  60fps公称では130px/フレームに相当する。所要時間は
         *  SLIDE_DURATION_MAX_MS（560ms）で打ち切るため、約2,781pxを
         *  超える経路では計算上のピーク速度はこの値を上回る（「上限」
         *  ではなく「目標値」が正確。subtask 1897 の解消確認レビュー
         *  の追加指摘）。根拠は slideDurationMs 側のコメント参照。 */
        private const val SLIDE_PEAK_SPEED_LIMIT_PX_PER_MS = 7.8f
        /** subtask 1892: ピーク速度の床で所要時間を延ばす場合の上限。 */
        private const val SLIDE_DURATION_MAX_MS = 560L
        /** v3.9.6: 同一ファイル名のダウンロード完了を二重表示しない間隔（subtask 278）。 */
        private const val DOWNLOAD_DEDUPE_WINDOW_MS = 600_000L

        /** v2.3: 本体の出現・消滅フェード時間（速めにキビキビと）。 */
        private const val FADE_IN_MS = 180L
        private const val FADE_OUT_MS = 160L
        /** v2.5.3: 状態切替の重ねクロスフェード（新レイヤーのフェードイン）時間。 */
        private const val STATE_FADE_MS = 250L
        /** v3.5.2: 離した瞬間への切替フェード時間。即時性の例外扱いに合わせ、
         *  通常の状態切替より短くする（フェード自体は本人の希望で残す）。 */
        private const val RELEASE_FADE_MS = 90L

        /** v3.1: 再生見張りタイマーの余裕分。素材の実尺にこれを足した時刻に発火させる。 */
        private const val ANIM_WATCHDOG_MARGIN_MS = 1_500L

        /** v3.9.20 (subtask 939): ケース3（同一インスタンスの stop()→start()）
         *  で、停止した前回再生の終了通知が非同期に混ざるのを弾く窓の幅。
         *  古い終了通知は stop() の時点で既に発信済みで、この窓内に届く。
         *  本物の終了は素材の実尺（離し素材は 2,791ms）が経つまで来ない
         *  ため、窓は実尺より十分に小さく取る。 */
        private const val RELEASE_STALE_END_WINDOW_MS = 500L

        /** v3.9.27 再レビュー修正（subtask 1268、継続P2付記）:
         * ケース2がデコードの完了を待つ時間の上限。先行デコード
         * はドラッグ開始・スライド開始の時点で始まっており、到着
         * 時点では通常ほぼ完了している。3秒待っても来なければ
         * デコード側の異常とみなす。
         * v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-3）:
         * 先行デコード待ちと直接デコードの両方に使うよう名前を
         * RELEASE_DECODE_WAIT_TIMEOUT_MS へ改めた。タイムアウト
         * 時は再デコードせず、待機中の再生を打ち切って状態を
         * 復帰させる（同じ単一スレッドのキューへの再試行は、
         * 先行デコード自体が返らない異常では進まないため）。 */
        private const val RELEASE_DECODE_WAIT_TIMEOUT_MS = 3_000L

        private const val FG_POLL_INTERVAL_MS = 900L
        /** v3.9.22 (subtask 1051): 前面判定の初回ポーリングの遡り幅。 */
        private const val FG_INITIAL_LOOKBACK_MS = 24 * 60 * 60 * 1000L
        /** v3.9.81 (sub 3357): 起動要求後の前面化確認の期限。 */
        private const val LAUNCH_WATCH_TIMEOUT_MS = 4_000L
        private const val LAUNCH_RETRY_AFTER_MS = 700L // v3.9.98 (sub 3474): 1800msでは連打が抑制され続けた
        private const val LAUNCH_AUTO_FALLBACK_MS = 2_200L
        /** v3.9.81 (sub 3357): 遅れて前面化した時の承認解除の猶予。 */
        private const val LATE_LAUNCH_GRACE_MS = 30_000L
        private const val IME_POLL_INTERVAL_MS = 250L
        /** v3.9.42 (subtask 1962): IME表示中のフェードアウト／
         *  復帰のフェードインの時間。タスク指定の 300ms。 */
        private const val IME_FADE_DURATION_MS = 300L
        /** subtask 1743: API 29 のインセット再配信ポーリングの間隔。 */
        private const val GESTURE_INSETS_REDISPATCH_INTERVAL_MS = 2_000L
        /** subtask 1771: 窓の移動後に再配信を予約するまでの静止待ち (ms)。 */
        private const val GESTURE_INSETS_REDISPATCH_SETTLE_MS = 150L

        /**
         * v3.9.19: 通知リスナーの健全性チェックの間隔（subtask 936）。
         * 前面ポーリング（約900ms）に相乗りし、この間隔に間引いて
         * SpeechListener の接続状態を確認する。requestRebind の
         * 乱発を避けるための間引きで、切断の検知遅れは最大この時間。
         */
        private const val LISTENER_HEALTH_CHECK_INTERVAL_MS = 5 * 60 * 1000L

        /** v2.4: 作業中表示の解除タイムアウト（最後の状態更新からこの時間で待機へ戻す）。 */
        private const val STATUS_TIMEOUT_MS = 120_000L
        /**
         * v3.9.27 (subtask 1259): 作業中／ブラウザ状態の失効までの猶予
         * （最後の生存確認からこの時間で解除する）。当初は先生処方の
         * 約120秒（STATUS_TIMEOUT_MS と同値）で設計したが、本人の
         * 希望「理想はリアルタイムで、今作業してるかしてないかの
         * 実態を知りたいだけ」（2026-11-23）で約30秒に短縮した。
         * 文面ベース対応待ちのタイムアウト（STATUS_TIMEOUT_MS）は
         * 別機能のため従来どおり120秒。定期存在確認の間隔
         * （SpeechListener 側 15秒）は、この窓の中で生きている
         * カードを複数回再確認できる値に合わせている。
         */
        private const val STATUS_EXPIRY_MS = 30_000L
        /** v3.9.22 (subtask 996): ステータス小窓の短時間表示の上限。
         *  基本は吹き出しと同じ長さ計算（4秒＋文字数）だが、常駐廃止が
         *  目的のため上限はこちらで別に絞る。 */
        private const val BROWSER_PEEK_MAX_MS = 8_000L

        /**
         * v2.4.2: ステータス扱いにできる文面の最大文字数。これより長い本文は、
         * 状態キーワードを含んでいても絶対にステータス扱いしない（吹き出しへ回す）。
         */
        private const val STATUS_TEXT_MAX_CHARS = 30

        /**
         * v2.5.2: 判定矩形（表示枠に対する割合、left/top/right/bottom）。
         * 統一キャンバス（780x779）素材の不透明ピクセル（alpha>10）外接矩形の
         * 全フレーム和集合を実測し（待機: [130,20]-[730,758]、作業中: [20,22]-[759,707]）、
         * 中心基準で 0.87 倍（約13%内側）へ縮小したもの。両素材とも表示枠と
         * 同アスペクトのため、FIT_CENTER のレターボックス換算は不要（恒等写像）。
         * 導出値: 待機 (0.217, 0.087, 0.886, 0.911) / 作業中 (0.087, 0.085, 0.911, 0.850)。
         * 再計算は animation_assets/measure_touch_rect.py で行う。
         * v3.5: 縮小をやめ、実測の不透明外接矩形そのものへ広げた
         * （drag_issue_investigation.md 修正案1）。縮小していた分、見えている
         * キャラの縁（耳先・しっぽ・足元）から掴んでも判定ビュー外になり、
         * ジェスチャ全体が無反応になる死角があった。窓自体は従来どおり
         * 表示枠全体のタッチを吸収するため、背面へ抜ける範囲は変わらない。
         * 導出値: 待機 (0.167, 0.026, 0.936, 0.973) / 作業中 (0.026, 0.028, 0.973, 0.907)。
         */
        private const val TOUCH_IDLE_LEFT = 0.167f
        private const val TOUCH_IDLE_TOP = 0.026f
        private const val TOUCH_IDLE_RIGHT = 0.936f
        private const val TOUCH_IDLE_BOTTOM = 0.973f
        private const val TOUCH_WORKING_LEFT = 0.026f
        private const val TOUCH_WORKING_TOP = 0.028f
        private const val TOUCH_WORKING_RIGHT = 0.973f
        private const val TOUCH_WORKING_BOTTOM = 0.907f

        /** v2.2: 吹き出しの論理幅dp（テキスト最大幅300dp＋余白込みの上限）。 */

        /**
         * v3.7.1: 吹き出しの最低幅dp（仕様書 §54、Codex先生の第8弾
         * レビューの推奨初期値）。候補側の空き幅がこれ未満なら、その
         * 側には吹き出しを置かない（読めない帯状表示の禁止）。
         */
        private const val BUBBLE_MIN_READABLE_WIDTH_DP = 120

        /** v2.6: 小窓と本体の間隔dp（同窓化後も v2.2 以来の 6dp を維持）。
         *  v3.9.20（subtask 954）からはステータス小窓の横間隔
         *  （statusInnerEdge）専用。吹き出しの縦間隔は
         *  BUBBLE_VERTICAL_GAP_DP へ分離した（statusInnerEdge は
         *  visualRect の余白 4dp より大きい間隔を前提に本体の枠から
         *  位置を決めるため、共通の間隔まで下げるとステータス小窓が
         *  検証用矩形へ交差しうる）。 */
        private const val BUBBLE_GAP_DP = 6

        /** v3.9.20: 吹き出しと本体の縦間隔dp（subtask 954、本人の
         *  やり直し指示「吹き出しをもっとキャラに寄せて」）。
         *  従来の共通間隔 6dp から 2dp へ詰める。尾の突出
         *  （BUBBLE_TAIL_HALF_DP=5）との差 3dp が、尾先端の検証用
         *  矩形（visualRect）への入り込み量で、余白
         *  （AUX_VISUAL_MARGIN_DP=4）以内に収まるため、先端がプール
         *  和集合の不透明外接矩形へ届かない従来の不変条件を維持
         *  できる（根拠は qc_bubble_reposition_954.md）。
         *  subtask 1907（2026-11-29）: 勾玉型の尾（長さ16dp）が
         *  入る距離を確保するため 2→20 へ広げる。カード端から
         *  キャラの不透明外接矩形までの距離は、本間隔＋visualRect
         *  の余白（4dp）＝24dp で、三者面談の統合仕様
         *  （tail_integration_20261129.md）の寸法（尾の長さ＝
         *  隙間×0.65、先端は輪郭の6〜10dp手前）の土台になる。
         *  954 の「寄せて」は尾が短い三角だった頃の調整で、尾が
         *  橋渡しする形になった分、距離の役割が変わった。
         *  subtask 1909（2026-11-29）: 通常時の間隔として維持し、
         *  縦の空きが小さい場面では下記の段階値まで詰めて試す
         *  （一律適用の廃止。尾レビュー指摘3）。 */
        private const val BUBBLE_VERTICAL_GAP_DP = 20
        /** subtask 1909: 狭い場面で段階的に詰める縦間隔dp。
         *  候補生成は 20→14→8 の順に試し、採用できたら止める。 */
        private const val BUBBLE_VERTICAL_GAP_NARROW_DP = 14
        private const val BUBBLE_VERTICAL_GAP_MIN_DP = 8

        /**
         * v2.3: 吹き出し本文の最大行数。名前行を廃した分、v2.2までの5行から8行へ拡大。
         * v3.5.7: 長文の吹き出しが本文を覆い続ける問題への対策として3行へ
         * 縮小し、実際の行数は layoutAuxiliaryWindows が配置先の空きに
         * 合わせて 3→2→1 と適応させる（fit-aware 測定）。入りきらない分は
         * 省略記号で切り、全文はチャット側で読める。
         */
        // v3.9.6: 横幅を読みやすい上限に絞った分、既定の行数上限を
        // 3→4 へ引き上げた（subtask 698）
        private const val BUBBLE_MAX_LINES = 4
        /** v3.9.6: 吹き出し横幅の上限（subtask 698）。画面幅の78%と
         *  320dp の小さい方。短文は自然幅のまま。 */
        private const val BUBBLE_MAX_WIDTH_DP = 320
        private const val BUBBLE_MAX_WIDTH_FRACTION = 0.78f
        /** v3.9.9: 吹き出しの端寄せ（subtask 773追加指示）。吹き出しの
         *  マスコット側の端と、安全領域の素の境界（システムインセット
         *  の内側）との間に残す余白dp。安全領域の余分マージン
         *  （AUX_SAFE_MARGIN_DP=8）より小さくし、その差分だけ画面端へ
         *  寄せる。横幅の上限は従来どおり。
         *  v3.9.16: 本人の指示（2026-11-21「もうちょい端に寄せて」）
         *  で 2→0 へ（subtask 915）。吹き出しのマスコット側の端を
         *  安全領域の素の境界にぴったり付ける。横幅の上限は不変。 */
        private const val BUBBLE_EDGE_MARGIN_DP = 0
        /** v3.9.19: 吹き出しの角丸半径dp（subtask 928）。旧実装では
         *  カードの GradientDrawable へ 16 と直書きしていた。輪郭は
         *  BubbleOutlineDrawable が吹き出し窓の背景として描く。 */
        private const val BUBBLE_CORNER_RADIUS_DP = 16
        /** v3.9.16: 尾のうちカードから出す高さdp（subtask 915）。
         *  窓を尾側へ広げる量でもある。v3.9.19（subtask 928）からは
         *  三角の尾の突出量そのものを指す。
         *  v3.9.20（subtask 954）: 縦間隔を詰めるのに合わせ 7→5 へ
         *  短縮する。付け根半幅（7dp）は不変のため斜辺は約35.5°に
         *  なる。縦間隔（2dp）との差 3dp が visualRect の余白
         *  （4dp）以内に収まり、尾先端が不透明画素へ届かない
         *  不変条件を維持する。
         *  subtask 1907（2026-11-29）: 勾玉型の尾の長さ L として
         *  5→16 へ伸ばし、定数名も実態に合わせて改名した。根拠は
         *  三者面談の統合仕様（tail_integration_20261129.md）：
         *  カード端からキャラの不透明外接矩形までの隙間
         *  D＝縦間隔20＋余白4＝24dp に対し、L＝D×0.65＝15.6 を
         *  16 に丸めた。先端は曲げ角ぶんだけ浅くなり、輪郭までの
         *  残りは約8〜9dp（仕様の6〜10dpの範囲内）。窓の拡張量も
         *  この値で、先端は visualRect へ届かなくなるため、先端が
         *  不透明画素へ触れない不変条件は従来より強い形で保たれる。
         *  subtask 1909（2026-11-29）: 実際の尾の長さは固定では
         *  なく、候補採用時に確定した実際の隙間から
         *  tailLengthForGapPx が決める（下記の定数群）。この値は
         *  標準の隙間（24dp）のときの長さとして、Drawable の
         *  初期の帯幅にだけ使う。 */
        private const val BUBBLE_TAIL_LENGTH_DP = 16
        /** subtask 1909: 尾を出すのに必要な実際の隙間の下限dp。
         *  これ未満では尾なしにする（短縮・非表示の最終段）。 */
        private const val BUBBLE_TAIL_MIN_ACTUAL_GAP_DP = 12
        /** subtask 1909: 先端とキャラ輪郭の間隔の決め方。実際の
         *  隙間の35%を 6〜9dp に収めたものを間隔とし、残りが
         *  尾の長さになる（隙間24dpでは間隔8dp・長さ16dpで
         *  1907 の寸法と一致する）。 */
        private const val BUBBLE_TAIL_TIP_CLEARANCE_FRACTION = 0.35f
        private const val BUBBLE_TAIL_TIP_CLEARANCE_MIN_DP = 6
        private const val BUBBLE_TAIL_TIP_CLEARANCE_MAX_DP = 9
        /** subtask 1909: 尾の長さの範囲dp。統合仕様の上限28と、
         *  帯の交差で短縮するときの下限6。 */
        private const val BUBBLE_TAIL_LENGTH_MIN_DP = 6
        private const val BUBBLE_TAIL_LENGTH_MAX_DP = 28
        /** v3.9.19: 尾の付け根の半幅dp（subtask 928）。当初は突出量
         *  と同値にして尾の斜辺を45°に保った（付け根の全幅は14dp）。
         *  v3.9.20（subtask 954）で突出量が 5dp へ変わり、斜辺は
         *  約35.5°になる。付け根の全幅は不変。
         *  subtask 1907: 勾玉型の根元の全幅 w として継続使用する。
         *  統合仕様の w＝L×0.9＝14.4 は 14 に丸め、範囲（14〜20dp）
         *  の下限に一致する。 */
        private const val BUBBLE_TAIL_BASE_HALF_DP = 7
        /** subtask 1907: 付け根のずらし量を決める割合。付け根は
         *  狙い点の真下・真上に置かず、隙間の 0.8 倍だけ画面
         *  中央側へずらす（くろにゃん案）。ずらした付け根から
         *  狙い点への角度 θ が生まれ、その 0.6 倍が先端の曲げ角
         *  になる。subtask 1909: 隙間は固定の24dpではなく候補
         *  採用時に確定した実際の隙間を使う。 */
        private const val BUBBLE_TAIL_ROOT_SHIFT_FRACTION = 0.8f
        /** subtask 1907: 付け根のずらし量の上限dp（統合仕様）。
         *  subtask 1909: 下限（12dp）は連続化で不要になったため
         *  置かない。ずらしは画面中央付近でゼロへ寄る。 */
        private const val BUBBLE_TAIL_ROOT_SHIFT_MAX_DP = 40
        /** subtask 1909: 付け根のずらしの連続化の物差しdp。
         *  吹き出し中心が画面中央からこの距離だけ離れたら、
         *  ずらし量は最大（実際の隙間×0.8）に達する。中央では
         *  ゼロ。左右切替時に付け根が跳ばないための形
         *  （尾レビュー指摘2）。 */
        private const val BUBBLE_TAIL_SHIFT_TAPER_DP = 96
        /** subtask 1907: 先端の曲げ角の決め方（くろにゃん案）。
         *  辺の法線から狙い点への角度 θ の 0.6 倍を、12〜35度に
         *  制限したものが先端の曲げ角 φ。
         *  subtask 1909: θ の 0.6 倍が下限12度未満の範囲では、
         *  下限×(割合)^1.5 でゼロへなめらかに寄せる（θ の符号が
         *  替わる点で φ が跳ばないようにするため。指摘2）。
         *  1907 の不感帯・ヒステリシス（BEND_HOLD／CENTER_HOLD／
         *  SIDE_HYSTERESIS）は、符号の切替自体が無くなったため
         *  廃止した。 */
        private const val BUBBLE_TAIL_BEND_FRACTION = 0.6f
        private const val BUBBLE_TAIL_BEND_MIN_DEG = 12f
        private const val BUBBLE_TAIL_BEND_MAX_DEG = 35f
        /** subtask 1907: 狙い点の縦位置。キャラの不透明外接矩形
         *  （visualRect から余白を除いたもの）の上端から高さの
         *  30% の点（頭〜おでこ付近。統合仕様の三者一致）。 */
        private const val BUBBLE_TAIL_AIM_TOP_FRACTION = 0.3f
        private const val BUBBLE_BODY_TEXT_SP = 14f

        /** v3.5.7: 小窓の安全領域マージンdp（システムバー・カットアウトを除いた領域へさらに取る余白）。 */
        private const val AUX_SAFE_MARGIN_DP = 8

        /**
         * v3.6.3: 小窓の非交差検証用矩形（visualRect）を描画矩形から
         * 外側へ広げる余白dp。alpha 閾値（>10）未満の縁ピクセルや
         * 座標の丸め誤差を吸収するためのもので、BUBBLE_GAP_DP（6dp）
         * より小さく保ち、候補の生成位置（visual ＋ gap）には影響
         * させない。
         */
        private const val AUX_VISUAL_MARGIN_DP = 4

        /**
         * v3.6.8: 配置方向のヒステリシスの不感帯dp（安全領域の中心から
         * ±この幅）。現在の配置方向を保持し、反対側のしきい値を越えた
         * ら切り替える（Codex先生の第6弾レビューの推奨値。テストで
         * 調整可）。
         */

        /**
         * v3.6.4: 復帰後の再配置要求で、pre-draw が配送されない環境向けの
         * 保険実行までの遅延ms（仕様書 §48）。出現トランジションの
         * フォールバック（FADE_IN_MS + 150）と同じ考え方で、通常は
         * pre-draw 側が先に実行し、保険は実行済み世代として無効化される。
         */
        private const val AUX_RELAYOUT_FALLBACK_MS = 400L

        /**
         * v3.0: ブラウザアクション文の小窓の最大幅dp。
         * v3.5: 本人の希望で 280 → 176 へ狭め、短い行長で2〜3行に
         * 折り返すようにした（行数は ensureBrowserTextView の maxLines=3）。
         */
        private const val BROWSER_TEXT_MAX_WIDTH_DP = 176

        /**
         * v3.5.7: 素材ごとの不透明外接矩形（alpha>10 の全フレーム和集合、
         * キャンバス 780x779 に対する正規化座標 [left, top, right, bottom]）。
         * mascotVisualBoundsOnScreen が小窓のアンカー（実描画矩形）を
         * 求めるのに使う。実測は v357_work/compute_bounds.py
         * （元素材のアルファはフリンジ除去で不変のため、新規7素材は
         * .pre_fringe から実測）。表に無い素材は表示枠全体へフォールバック。
         * v3.5.8: 新規2素材（anim_browser_read / anim_browser_swipe）は
         * ブロブ修復でアルファが変わるため、最終素材（blobfix）から実測した
         * （v358_work/compute_bounds_v358.py）。差し替えた5素材も同じ実測で
         * 従来値と完全一致を確認済み（ブロブは輪郭内部のため矩形は不変）。
         */
        private val VISUAL_BOUNDS: Map<Int, FloatArray> = mapOf(
            R.drawable.anim_browser_read to floatArrayOf(0.1936f, 0.0231f, 0.9397f, 0.9807f),
            R.drawable.anim_browser_scroll to floatArrayOf(0.2244f, 0.0128f, 0.9026f, 0.8986f),
            R.drawable.anim_browser_swipe to floatArrayOf(0.1590f, 0.0244f, 0.9038f, 0.9615f),
            R.drawable.anim_browser_tap to floatArrayOf(0.2077f, 0.0167f, 0.9038f, 0.9525f),
            // v3.9.34 (subtask 1407): タイピング引き直し take2 へ差し替え
            // （240フレーム・10,000ms。旧版は 238フレーム・ヘッドホン写り込み
            // ありで没）。値は仕上げ WebP 本体から alpha>10 の union で実測。
            // グロー切れ対策（素材正規化）: 本素材だけ union が
            // 高さ 768px・下端 773px と基準（高さ約 681px・下端約 700px）
            // から外れて大きく、足元も落ちていたため、全フレーム一様に
            // 0.8867 倍＋平行移動で基準へ揃えた（subtask_glowfix_
            // normalize_typing.py）。値は正規化後の本体から alpha>10 の
            // union で再実測したもの（x 171..607, y 20..700）。
            R.drawable.anim_browser_typing to floatArrayOf(0.2192f, 0.0257f, 0.7795f, 0.8999f),
            R.drawable.anim_browser_wait to floatArrayOf(0.0821f, 0.0231f, 0.9500f, 0.9178f),
            R.drawable.anim_browser_wait2 to floatArrayOf(0.1859f, 0.0282f, 0.9577f, 0.9294f),
            R.drawable.anim_cat_battery to floatArrayOf(0.0872f, 0.0270f, 0.8026f, 0.9012f),
            R.drawable.anim_cat_browser to floatArrayOf(0.2013f, 0.0128f, 0.9231f, 0.9756f),
            R.drawable.anim_cat_cheer to floatArrayOf(0.1551f, 0.0128f, 0.8538f, 0.8986f),
            R.drawable.anim_cat_delivery to floatArrayOf(0.0026f, 0.0218f, 0.8064f, 0.8986f),
            R.drawable.anim_cat_departure to floatArrayOf(0.0833f, 0.0282f, 0.8679f, 0.8960f),
            R.drawable.anim_cat_mail to floatArrayOf(0.0679f, 0.0244f, 0.8756f, 0.8999f),
            R.drawable.anim_cat_news to floatArrayOf(0.0436f, 0.0282f, 0.8397f, 0.8986f),
            R.drawable.anim_cat_spot to floatArrayOf(0.1179f, 0.0295f, 0.9308f, 0.9230f),
            R.drawable.anim_cat_transfer to floatArrayOf(0.1333f, 0.0282f, 0.8628f, 0.9012f),
            R.drawable.anim_cat_trivia to floatArrayOf(0.0397f, 0.0231f, 0.9372f, 0.8999f),
            R.drawable.anim_cat_visit to floatArrayOf(0.1167f, 0.0282f, 0.9654f, 0.9615f),
            R.drawable.anim_cat_visit2 to floatArrayOf(0.1013f, 0.0218f, 0.9321f, 0.9397f),
            R.drawable.anim_cat_wake to floatArrayOf(0.0641f, 0.0270f, 0.8346f, 0.9089f),
            R.drawable.anim_drag_grab to floatArrayOf(0.2141f, 0.0077f, 0.8654f, 0.9795f),
            R.drawable.anim_drag_move to floatArrayOf(0.1205f, 0.0077f, 0.8795f, 0.9923f),
            R.drawable.anim_drag_release to floatArrayOf(0.1244f, 0.0013f, 0.9205f, 1.0000f),
            // v3.9.34 (subtask 1461): リリースプールへ追加した3本。値は各
            // 仕上げ WebP 本体から alpha>10 の union で実測（tuck2 81フレーム・
            // tail7 本人カット版 64フレーム・flail6 usercut 版 42フレーム）。
            R.drawable.anim_drag_release_tuck2 to floatArrayOf(0.1897f, 0.0077f, 0.8090f, 0.9923f),
            R.drawable.anim_drag_release_tail7 to floatArrayOf(0.1077f, 0.0000f, 0.8474f, 1.0000f),
            R.drawable.anim_drag_release_flail6 to floatArrayOf(0.1487f, 0.0077f, 0.7769f, 0.9884f),
            // v3.9.35 (subtask 1555): プール差し替えで追加した6本。値は
            // 各仕上げ WebP 本体から alpha>10 の union で実測。6本とも
            // 最終フレームの外接矩形は基本ポーズ (184, 22, 616, 699) に
            // 一致する（生成版は subtask 1554 のアンカー合わせ仕上げ、
            // 編集版は subtask 1552 の終盤補正、take5 は subtask 1555
            // で通常工程＋アンカー補正をして仕上げた）。
            R.drawable.anim_drag_release_tuck2_gen to floatArrayOf(0.1654f, 0.0077f, 0.8346f, 0.9923f),
            R.drawable.anim_drag_release_tail7_gen to floatArrayOf(0.1769f, 0.0077f, 0.8231f, 0.9923f),
            R.drawable.anim_drag_release_tuck2_edit to floatArrayOf(0.1897f, 0.0077f, 0.8090f, 0.9923f),
            R.drawable.anim_drag_release_tail7_edit to floatArrayOf(0.1077f, 0.0000f, 0.8474f, 1.0000f),
            R.drawable.anim_drag_release_flail6_edit to floatArrayOf(0.1487f, 0.0077f, 0.7897f, 0.9872f),
            R.drawable.anim_drag_release_take5 to floatArrayOf(0.2359f, 0.0077f, 0.7910f, 0.9923f),
            // v3.9.36 (subtask 1581 工程3): ①方式で使う _pre 3本。値は
            // 再エンコード済み WebP 本体から alpha>10 の union で実測
            // （subtask_1581_step3_encode_pre_report.json）。
            // tuck2_pre・tail7_pre は union-fit の union と一致し、
            // _gen 版と同一の値。take5_pre は WebP ロッシーのため
            // メタデータの union (200.6, 6.0, 579.4, 773.0) と 1px
            // だけ違い、実ファイルの実測 (201, 6, 579, 773) を採用する。
            R.drawable.anim_drag_release_tuck2_pre to floatArrayOf(0.1654f, 0.0077f, 0.8346f, 0.9923f),
            R.drawable.anim_drag_release_tail7_pre to floatArrayOf(0.1769f, 0.0077f, 0.8231f, 0.9923f),
            R.drawable.anim_drag_release_take5_pre to floatArrayOf(0.2577f, 0.0077f, 0.7423f, 0.9923f),
            // subtask 1619: jump4_pre。本人の確定が take4 から
            // take1 へ変わったため差し替え（2026-11-27）。実ファイル
            // の実測 union (83, 6, 697, 772) を正規化した値
            // （encode_pre_report_jump4）。メタデータの union
            // (83, 6, 697, 773) とは WebP ロッシーのため下端が
            // 1px だけ違う。
            // v4.0.50 (sub 5539): jump4 fix2 union (93,19,474,559)/600x599。
            R.drawable.anim_drag_release_jump4_pre to floatArrayOf(0.1550f, 0.0317f, 0.7900f, 0.9332f),
            // v3.9.16: 旧・到着素材の等速化に合わせて実測した値
            // （耳・見回し・くんくんは作り直し、しっぽ・前足は試作851採用）
            // v3.9.17: 到着再生の廃止に伴い、アイドルプールの短尺
            // バリエーションへ改名・移籍（subtask 922）。実測値は不変
            R.drawable.anim_idle_earalt2 to floatArrayOf(0.2000f, 0.0257f, 0.7897f, 0.8986f),
            R.drawable.anim_idle_look2 to floatArrayOf(0.2026f, 0.0282f, 0.8090f, 0.9101f),
            R.drawable.anim_idle_sniff2 to floatArrayOf(0.1462f, 0.0270f, 0.7923f, 0.8973f),
            R.drawable.anim_idle_earalt to floatArrayOf(0.1962f, 0.0244f, 0.7897f, 0.8986f),
            R.drawable.anim_idle_eartilt to floatArrayOf(0.0833f, 0.0282f, 0.9038f, 0.9435f),
            R.drawable.anim_idle_look to floatArrayOf(0.1974f, 0.0282f, 0.8090f, 0.9101f),
            R.drawable.anim_idle_main to floatArrayOf(0.1667f, 0.0257f, 0.9372f, 0.9743f),
            R.drawable.anim_idle_paw to floatArrayOf(0.2141f, 0.0180f, 0.7936f, 0.8973f),
            // v3.9.34 (subtask 1412): 待機プールへ追加した前足2本。値は各
            // 仕上げ WebP 本体から alpha>10 の union で実測（伸び take1
            // 220フレーム・ちょいちょい take2 230フレーム）。
            R.drawable.anim_idle_frontpaw_stretch to floatArrayOf(0.1654f, 0.0167f, 0.8026f, 0.9166f),
            R.drawable.anim_idle_frontpaw_choichoi to floatArrayOf(0.2179f, 0.0167f, 0.7962f, 0.8973f),
            R.drawable.anim_idle_pawtap to floatArrayOf(0.2300f, 0.0184f, 0.8133f, 0.9566f),
            // v4.0.49 (sub 5513): 新idle 3本。alpha>10 union実測。
            R.drawable.anim_idle_groom to floatArrayOf(0.1667f, 0.0284f, 0.8433f, 0.9115f),
            R.drawable.anim_idle_sneeze to floatArrayOf(0.0500f, 0.0401f, 0.8000f, 0.9215f),
            R.drawable.anim_idle_smugwink to floatArrayOf(0.2200f, 0.0150f, 0.8000f, 0.9032f),
            R.drawable.anim_idle_sniff to floatArrayOf(0.1051f, 0.0270f, 0.7962f, 0.8986f),
            R.drawable.anim_idle_tailsway to floatArrayOf(0.2141f, 0.0282f, 0.9692f, 0.9974f),
            R.drawable.anim_idle_tailtap to floatArrayOf(0.2256f, 0.0205f, 0.8295f, 0.9448f),
            R.drawable.anim_idle_yawn to floatArrayOf(0.2346f, 0.0231f, 0.7936f, 0.8999f),
            R.drawable.anim_msg_normal1 to floatArrayOf(0.1115f, 0.0282f, 0.7923f, 0.8986f),
            R.drawable.anim_msg_normal2 to floatArrayOf(0.0897f, 0.0270f, 0.8872f, 0.9012f),
            R.drawable.anim_msg_normal3 to floatArrayOf(0.1397f, 0.0205f, 0.8744f, 0.9089f),
            R.drawable.anim_msg_normal4 to floatArrayOf(0.0859f, 0.0180f, 0.9244f, 0.8986f),
            R.drawable.anim_msg_normal5 to floatArrayOf(0.0513f, 0.0257f, 0.7949f, 0.8999f),
            R.drawable.anim_msg_normal6 to floatArrayOf(0.1859f, 0.0270f, 0.8128f, 0.9178f),
            R.drawable.anim_msg_normal7 to floatArrayOf(0.1769f, 0.0180f, 0.9487f, 0.9166f),
            R.drawable.anim_msg_normal8 to floatArrayOf(0.2192f, 0.0141f, 0.7962f, 0.8973f),
            R.drawable.anim_msg_normal9 to floatArrayOf(0.2026f, 0.0013f, 0.8154f, 0.9114f),
            R.drawable.anim_work_check to floatArrayOf(0.1346f, 0.0257f, 0.9231f, 0.8973f),
            R.drawable.anim_work_focus to floatArrayOf(0.0808f, 0.0026f, 0.8346f, 0.9153f),
            R.drawable.anim_work_main to floatArrayOf(0.0013f, 0.0295f, 0.9872f, 0.9063f),
            R.drawable.anim_work_patapata to floatArrayOf(0.1641f, 0.0244f, 0.8731f, 0.8999f),
            R.drawable.anim_work_read to floatArrayOf(0.1269f, 0.0282f, 0.8000f, 0.8973f),
            R.drawable.anim_work_scan to floatArrayOf(0.1679f, 0.0282f, 0.8051f, 0.8986f),
            R.drawable.anim_work_tailgaze to floatArrayOf(0.0500f, 0.0270f, 0.9321f, 0.8986f),
            R.drawable.anim_work_tap to floatArrayOf(0.2244f, 0.0180f, 0.8077f, 0.9114f),
            R.drawable.anim_work_think to floatArrayOf(0.0872f, 0.0270f, 0.9462f, 0.8986f),
            // v3.9.34 (subtask 1394): 対応待ち専用モーションの union 実測
            // （takeA1394_work/unified 全133フレーム。耳の上端 y=19px が
            // 最小余白で、ARTWORK_MOTION_BOUNDS の極値は変わらない）
            R.drawable.anim_wait_reach to floatArrayOf(0.1692f, 0.0244f, 0.7974f, 0.8986f),
        )

        private val ARTWORK_MOTION_BOUNDS = floatArrayOf(
            VISUAL_BOUNDS.values.minOf { it[0] },
            VISUAL_BOUNDS.values.minOf { it[1] },
            VISUAL_BOUNDS.values.maxOf { it[2] },
            VISUAL_BOUNDS.values.maxOf { it[3] }
        )

        /** v3.9.19: キャンバス全体を表す正規化矩形（subtask 928）。
         *  artworkBoundsInFrame へ渡してキャンバスの画面上の矩形を
         *  得るために使う。 */
        private val CANVAS_FULL_BOUNDS = floatArrayOf(0f, 0f, 1f, 1f)

        // ---------- v3.0: アニメーションプール ----------
        /** v3.8.1: 承認待ちプールのキー（仕様書 §58）。 */
        private const val POOL_KEY_APPROVAL = "APPROVAL"
        private const val POOL_KEY_IDLE = "IDLE"
        private const val POOL_KEY_WAITING = "WAITING"
        private const val POOL_KEY_WORKING = "WORKING"
        private const val POOL_KEY_MESSAGE = "MESSAGE"
        private const val POOL_KEY_BROWSER = "BROWSER"

        /** v3.0: 待機プール。ローテーションはこの中から単純ランダムで選ぶ。
         *  v3.9.17: 旧・到着後ワンショット素材5本（元 anim_arrival_*）を
         *  短尺バリエーション（*2）として追加し、14本体制にした
         *  （subtask 922）。5本ともアイドル系素材（earalt／look／sniff／
         *  paw／tailsway）由来の等速・逆再生方式で、フレーム0＝最終
         *  フレーム＝デフォポーズのためループ再生でも段差が出ない。
         *  尺は約2.1秒と短いため、長尺9本の合間に短いジェスチャが
         *  挟まる形のローテーションになる。各 *2 は由来の長尺版の
         *  直後に置いた。
         *  subtask 1480（subtask 1736 で現行ラインへ移植）:
         *  anim_work_tailgaze を作業中プールから移籍し、17本体制に
         *  した。しっぽを気にして振り向く所作で、作業中より待機の
         *  文脈に合う（8コマの目視で確認）。 */
        private val IDLE_POOL: List<Int> = listOf(
            R.drawable.anim_idle_main,
            R.drawable.anim_idle_eartilt,
            R.drawable.anim_idle_yawn,
            R.drawable.anim_idle_earalt,
            R.drawable.anim_idle_earalt2,
            R.drawable.anim_idle_tailtap,
            R.drawable.anim_idle_look,
            R.drawable.anim_idle_look2,
            R.drawable.anim_idle_paw,
            R.drawable.anim_idle_tailsway,
            R.drawable.anim_idle_sniff,
            R.drawable.anim_idle_sniff2,
            // v3.9.34 (subtask 1412): 前足2本を追加し、16本体制にした。
            // 伸び take1（220フレーム・9,167ms）と片足ちょいちょい take2
            // （230フレーム・9,583ms）。伸び take2 は控えのため入れない。
            R.drawable.anim_idle_frontpaw_stretch,
            R.drawable.anim_idle_frontpaw_choichoi,
            // v4.0.48 (sub 5510): 新idle pawtap（216f・長尺動画生成）。
            R.drawable.anim_idle_pawtap,
            // v4.0.49 (sub 5513): 新idle groom/sneeze/smugwink（各214f）。
            R.drawable.anim_idle_groom,
            R.drawable.anim_idle_sneeze,
            R.drawable.anim_idle_smugwink,
            // subtask 1480（subtask 1736 で移植）: 作業中プールから移籍。
            R.drawable.anim_work_tailgaze
        )

        /** v3.0: 作業中プール。v3.5: 9本体制へ拡張（タイピング引き直しが
         *  anim_work_main の後継。scan/tap/focus/patapata/tailgaze を追加）。
         *  subtask 1480（subtask 1736 で現行ラインへ移植）: tailgaze を
         *  待機プールへ移籍し、8本体制に戻す。しっぽを気にして振り向く
         *  所作で、作業中の文脈より待機に合う。 */
        private val WORKING_POOL: List<Int> = listOf(
            R.drawable.anim_work_main,
            R.drawable.anim_work_think,
            R.drawable.anim_work_read,
            R.drawable.anim_work_check,
            R.drawable.anim_work_scan,
            R.drawable.anim_work_tap,
            R.drawable.anim_work_focus,
            R.drawable.anim_work_patapata
        )

        /**
         * v3.8.1: 承認待ちプール（仕様書 §58、P2-2）。承認待ちの間だけ
         * 本体へ出す固有モーション。専用素材はまだ無いため、当面は
         * 既存素材 anim_cat_wake（起床。目を開ける動きで、待機・作業中・
         * ブラウザ・通常メッセージのどのプールとも重ならない）を
         * 仮割り当てする。専用素材が採用されたら、このプールの
         * 中身を差し替えるだけで済む。尺は animDurationMs の
         * 19,754ms 区分（anim_cat_wake が既に含まれる）。
         */
        private val APPROVAL_POOL: List<Int> = listOf(
            R.drawable.anim_cat_wake
        )

        /**
         * v3.9.34 (subtask 1394): 対応待ちプール。対応待ちの間だけ本体へ
         * 出す固有モーションで、前足リーチ takeA（座ったまま前足を伸ばす。
         * 2026-11-24 に本人が対応待ち専用への転用を決定）を 1 本だけ
         * 入れる。リリースモーション（着地）のプールには入れない。
         * 切替は従来の保留方式（作業中プールと同じ）で、表示中素材の
         * 終了時点で切り替わる。尺は animDurationMs の 5,542ms 区分。
         */
        private val WAITING_POOL: List<Int> = listOf(
            R.drawable.anim_wait_reach
        )

        /**
         * v3.0: 通常メッセージプール（3本）。吹き出し表示中に回す。
         * v3.5.7: 本人の採用判定（2026-11-16）で新規6本（頷き・首かしげ・
         * 耳ピク＋キョロキョロ・しっぽ＋顔上げ・前足ちょいちょい・
         * 小さくホップ）を追加し、9本体制にした。
         */
        private val MESSAGE_POOL: List<Int> = listOf(
            R.drawable.anim_msg_normal1,
            R.drawable.anim_msg_normal2,
            R.drawable.anim_msg_normal3,
            R.drawable.anim_msg_normal4,
            R.drawable.anim_msg_normal5,
            R.drawable.anim_msg_normal6,
            R.drawable.anim_msg_normal7,
            R.drawable.anim_msg_normal8,
            R.drawable.anim_msg_normal9
        )

        /**
         * v3.5: ブラウザプール（5本）。v3.0〜v3.4 は anim_cat_browser 単独
         * だったが、引き直し r3 をメイン（anim_cat_browser の後継素材）とし、
         * 待機 v1/r2・タップ・スクロールをバリエーションとして追加した。
         * v3.5.7: 候補 cand2（タイピング）を本人の採用判定（2026-11-16）で
         * 追加し、6本体制にした。ヘッドホンが2フレーム目以降に出現する
         * ことと、終盤に約4秒の連続閉眼があることは、承知の上での採用。
         * v3.9.34 (subtask 1407): タイピングを引き直し take2（240フレーム・
         * 10,000ms）へ差し替え。ヘッドホンは写っていない。リソース名は
         * anim_browser_typing のまま（差し替えのみでプール構成は不変）。
         * v3.5.8: 候補 cand3r（読み進める）・cand4r（前足で払う）を本人の
         * 採用判定（2026-11-16）で追加し、8本体制にした。両素材とも
         * フリンジ再検討ステップ2のブロブ修復済み版（blobfix）で同梱する。
         */
        private val BROWSER_POOL: List<Int> = listOf(
            R.drawable.anim_cat_browser,
            R.drawable.anim_browser_wait,
            R.drawable.anim_browser_wait2,
            R.drawable.anim_browser_tap,
            R.drawable.anim_browser_scroll,
            R.drawable.anim_browser_typing,
            R.drawable.anim_browser_read,
            R.drawable.anim_browser_swipe
        )

        /**
         * v3.5: 種別アニメの複数素材ローテーション対応表（種別の代表素材 →
         * プール）。ここに無い種別は代表素材の単独プールになる。
         * 訪問は本人の決定で r4（anim_cat_visit）と r5（anim_cat_visit2）の
         * 2本ローテーション。
         */
        private val CATEGORY_POOLS: Map<Int, List<Int>> = mapOf(
            R.drawable.anim_cat_visit to listOf(
                R.drawable.anim_cat_visit,
                R.drawable.anim_cat_visit2
            )
        )

        // ---------- v3.3: ドラッグ3フェーズ → v3.5.1: 離しワンショットのみ ----------
        private const val POOL_KEY_DRAG_RELEASE = "DRAG_RELEASE"

        /**
         * ドラッグ用素材のリソース参照。
         * v3.3 では全て仮素材だったが、v3.5 で専用素材（drag8 の3フェーズ
         * 切り分け）を投入した。3素材は同一の union-fit 変換（scale 約0.85、
         * 既定ポーズが正規素材より約62px下に描画される配置補正）で統一
         * キャンバスへ配置されている（drag8_assets_work/unify_report.json 参照）。
         * 尺は元の24fpsのまま（grab 542ms / move 2,708ms / release 5,208ms、
         * ピンポン化なし）。
         * v3.5.1: 本人の新仕様でドラッグ中は専用素材へ切り替えなくなったため、
         * grab / move は未使用になった（リソース自体は互換のため残す）。
         * 離した瞬間だけ release を1回再生する。release を選んだ理由は
         * 素材の目視確認（2026-11-15）: 3素材のうち「目を見開いたかわいい
         * 顔」が入っているのは release の中盤（フレーム58〜70付近）だけで、
         * grab / move は終始半目のぶら下がり顔だったため。
         * v3.9.17 で release 素材を種素材の全125フレーム逆再生構成
         * （5,208ms）へ作り替えた（subtask 922、組み立ては
         * animation_assets/release_v3917/）が、本人の実機指摘
         * （逆再生になっていない・大きさが変わった）により
         * v3.9.16 版へ復元した（2026-11-22、subtask 930）。
         * 復元後の素材は v3.5.2 の67フレームカット版（2,791ms）で、
         * 控え anim_drag_release_v3916_backup.webp とバイト同一。
         */
        private val DRAG_RELEASE_RES: Int = R.drawable.anim_drag_release

        /**
         * v3.9.34 (subtask 1461): リリースプールを4本体制にした。現行の
         * anim_drag_release（67フレーム・2,791ms）に加え、タック滞空
         * take2（81フレーム・3,375ms）、⑤尻尾 take7 本人カット版
         * （64フレーム・2,667ms）、②バタバタ take6 usercut 版
         * （42フレーム・1,750ms）を追加する。再生のたびにこの中から
         * 1本をランダムに選び、releasePlayRes に固定してから再生する
         * （先読み・ケース1/2/3・見張りの尺・描画矩形はすべてその選択に
         * 追随する。DRAG_RELEASE_RES は既定素材・フォールバック用の
         * 参照として残す）。
         * v3.9.35 (subtask 1555): 本人の実機指摘（着地後の最終フレームの
         * 大きさが基本ポーズと合っていない）を受けてプールを7本へ
         * 差し替えた。従来の anim_drag_release はそのまま残し、
         * v3.9.34 の3本は、最終フレームの外接矩形を基本ポーズ
         * (184, 22, 616, 699) に一致させた後継へ置き換える：生成版
         * tuck2・tail7（成功レシピで生成し直し、subtask 1554 で
         * アンカー合わせ仕上げ）、編集版 tuck2・tail7・flail6
         * （v3.9.34 版の終盤へ幾何補正、subtask 1552）。加えて
         * リリース別バリエーション take5（生成 f0〜f63 の逆再生
         * 64フレーム、通常工程＋アンカー補正で仕上げ）を追加する。
         * v3.9.34 の3本は再生対象から外すだけで、リソース自体は
         * 互換のため残す。
         * v3.9.36 (subtask 1581 工程3): ①方式（表示側一律拡大）へ
         * 移行し、プールを「編集前」素材へ差し替えた。_gen・_edit・
         * take5 の仕上げ済み版は、終盤40%へ幾何補正が掛かっている
         * ため行列を掛けると二重補正になる。代わりに使うのは、
         * v3.9.34 版 WebP（_edit 枠の編集前ソース）と、PNG マスター
         * を union-fit のみで再エンコードした _pre 3本
         * （anim_drag_release_{tuck2,tail7,take5}_pre）。
         * 仕上げ済み版のリソースと VISUAL_BOUNDS・animDurationMs の
         * エントリは互換のため残す（再生対象からは外す）。
         * subtask 1619: ④びっくりジャンプ第5ラウンド take4
         * （生成 f0〜f63 の逆再生64フレーム、本人のカット型で
         * 仕上げ）を _pre として追加。変換後 union (59.1, -168.5,
         * 712.1, 749.3) は仮想キャンバスの内側のため
         * RELEASE_VIRTUAL_* は不変。
         */
        private val DRAG_RELEASE_POOL: List<Int> = listOf(
            DRAG_RELEASE_RES,
            R.drawable.anim_drag_release_tuck2_pre,
            R.drawable.anim_drag_release_tail7_pre,
            R.drawable.anim_drag_release_tuck2,
            R.drawable.anim_drag_release_tail7,
            R.drawable.anim_drag_release_flail6,
            R.drawable.anim_drag_release_take5_pre,
            R.drawable.anim_drag_release_jump4_pre
        )

        // ---------- subtask 1581 工程3: リリース①方式（表示側一律拡大） ----------
        //
        // 設計は design_consult_release_uniform_scale_20261126.md
        // （Codex先生の設計相談）。再生レイヤーごとに固定の描画行列
        // （ScaleType.MATRIX＋imageMatrix）を適用する。倍率とアンカーは
        // 工程2の実測（subtask_1581_step2_metadata.json）で、素材登録時に
        // 自動計測した値の生成済み定数表として持つ。
        //
        // 変換: 素材座標 p → 仮想キャンバス座標 C + k×(p − A)。
        //   k = 677 / 最終フレーム外接矩形の高さ
        //   A = 最終フレーム外接矩形の (中心x, 下端)
        //   C = (400, 699) … 基本ポーズの足元（待機ポーズの足元と同一位置）
        // これにより全8本の変換後最終フレームは高さ 677・下端 699・
        // 中心x 400 に揃い、着地後の待機ポーズと大きさが一致する。
        //
        // 注意: この表の k・アンカーは「編集前」素材に対する値。
        // 現在のプール WebP（v3.9.34 版＋_pre 再エンコード版）にだけ
        // 掛けること。仕上げ済み版（_gen・_edit・take5）には掛けては
        // いけない（二重補正になる）。プールは上記のとおり編集前素材
        // へ差し替えてある。
        //
        // 仮想キャンバス（全8本の変換後 union の全体外接）は
        // x −2.5〜820.3、y −397.7〜785.0（幅 822.8 × 高さ 1182.7）。
        // subtask 1619 で追加した jump4 の変換後 union もこの
        // 範囲の内側に収まるため、値は据え置き。
        // リリース再生中は表示窓をこの範囲＋余白へ広げる。
        // 余白はグロー（12dp）＋artworkOffset 分を吸収する 20dp。
        private const val RELEASE_VIRTUAL_LEFT = -2.5f
        private const val RELEASE_VIRTUAL_TOP = -397.7f
        private const val RELEASE_VIRTUAL_RIGHT = 820.3f
        private const val RELEASE_VIRTUAL_BOTTOM = 785.0f
        private const val RELEASE_EXPAND_MARGIN_DP = 20
        private const val RELEASE_BASE_FOOT_X = 400f
        private const val RELEASE_BASE_FOOT_Y = 699f

        /** 1枠分の行列パラメータ。union は変換後の全フレーム外接矩形。 */
        private data class ReleaseUniformScale(
            val scale: Float,
            val anchorX: Float,
            val anchorY: Float,
            val unionLeft: Float,
            val unionTop: Float,
            val unionRight: Float,
            val unionBottom: Float
        )

        private val RELEASE_UNIFORM_SCALE: Map<Int, ReleaseUniformScale> = mapOf(
            R.drawable.anim_drag_release to ReleaseUniformScale(
                1.011958f, 398.5f, 694.0f, 94.9f, -2.3f, 723.3f, 785.0f
            ),
            R.drawable.anim_drag_release_tuck2_pre to ReleaseUniformScale(
                1.139505f, 371.6f, 701.0f, 123.5f, -93.0f, 718.5f, 781.0f
            ),
            R.drawable.anim_drag_release_tail7_pre to ReleaseUniformScale(
                1.448187f, 380.5f, 739.1f, 49.5f, -362.6f, 778.0f, 748.1f
            ),
            R.drawable.anim_drag_release_tuck2 to ReleaseUniformScale(
                1.084936f, 409.0f, 736.0f, 116.8f, -93.0f, 640.9f, 739.1f
            ),
            R.drawable.anim_drag_release_tail7 to ReleaseUniformScale(
                1.340594f, 347.5f, 777.0f, 46.8f, -342.6f, 820.3f, 701.7f
            ),
            R.drawable.anim_drag_release_flail6 to ReleaseUniformScale(
                1.437367f, 396.0f, 769.0f, -2.5f, -397.7f, 701.8f, 700.4f
            ),
            R.drawable.anim_drag_release_take5_pre to ReleaseUniformScale(
                1.302080f, 394.1f, 771.2f, 147.9f, -297.3f, 641.3f, 701.4f
            ),
            // v4.0.50 (sub 5539): jump4 fix2。最終コマ外接(156,82,456,554)を
            // 780x779座標へ換算し k=677/高さ、アンカー=(中心x,下端)。
            R.drawable.anim_drag_release_jump4_pre to ReleaseUniformScale(
                1.102900f, 397.8f, 720.5f, 94.6f, -68.4f, 640.9f, 706.2f
            )
        )

        /** v3.5.1: ゆらゆら揺れの最大角（度）。掴まれている間だけ付ける
         *  小さな揺れなので、旧・速度連動の傾き（±12度）よりずっと小さくする。 */
        private const val DRAG_SWAY_MAX_DEG = 2.2f

        /** v3.5.1: ゆらゆら揺れの周期（秒）。 */
        private const val DRAG_SWAY_PERIOD_SEC = 1.5f

        /** v3.5.1: ゆらゆらの上下ボブの最大量（dp）。 */
        private const val DRAG_SWAY_BOB_DP = 1.5f

        /** v3.3: バネの硬さ（1/s^2）。v3.5.1 では揺れ目標への追随に使う。 */
        private const val DRAG_TILT_SPRING_K = 90f

        /** v3.3: バネの減衰比。1未満の弱減衰で、軽い行き過ぎと揺れを許す。 */
        private const val DRAG_TILT_SPRING_ZETA = 0.35f

        /** v3.3: バネ更新ループの周期（ms）。 */
        private const val DRAG_TILT_TICK_MS = 16L

        // ---------- v3.5.9: 隅フリック（v3.6.0: 移動式へ作り直し） ----------
        /** 隅フリックの最低リリース速度（dp/s）。これ未満は通常のドラッグ
         *  終了として扱う（誤発防止の主条件）。 */
        // v3.9.6: 対角判定の緩和（subtask 688）で 500→400 へ約2割下げた
        private const val FLICK_MIN_SPEED_DP_PER_SEC = 400f

        /** 速度方向の許容下限（隅への対角方向との cos）。0.5 = 対角から
         *  60°以内なら「隅へ向かっている」とみなす。 */
        private const val FLICK_DIRECTION_MIN_COS = 0.5f

        /** v3.6.0: フリックした隅へ到達するまでのスライド時間（ms）。 */
        private const val FLICK_SLIDE_DURATION_MS = 180L

        /** 副軸が主軸のこの割合を超えたら対角操作として扱う。
         *  v3.9.6: 対角判定の緩和（subtask 688）で 0.8→0.27 へ変更。
         *  対角（45°）からの許容は約±6°→約±30°になる。主軸との競合時は
         *  角度が近い方（この境界より主軸寄りなら主軸、対角寄りなら対角）が
         *  選ばれる構造は従来どおり。 */
        private const val FLICK_MAIN_AXIS_RATIO = 0.27f

        // ---------- v3.6.1: 上部滞在時の半透明化（仕様書 §45） ----------
        /** 上部ゾーンの範囲（実画面の高さに対する割合）。実描画矩形の
         *  上端がこの範囲内にある間を「上部に滞在している」とみなす。
         *  隅フリックで上隅へ移動した直後の位置（上端マージン 24dp）は
         *  十分にこの範囲へ入る。 */
        private const val TOP_FADE_ZONE_FRACTION = 0.25f

        /** 上部滞在・アイドル時の本体アルファ（半透明）。 */
        private const val TOP_FADE_ALPHA = 0.5f

        /** 半透明化／復帰の遷移時間（ms）。状態切替フェードと同程度。 */
        private const val TOP_FADE_DURATION_MS = 250L

        // ---------- v3.0: 文頭タグ ----------
        /**
         * タグ → 種別アニメ素材（drawable リソースID）の対応表。
         * null は「専用アニメなし」＝通常メッセージプールで表示するタグ
         * （v3.5.4 で #スポットに専用アニメ anim_cat_spot を割り当てた
         * ため、現在 null のエントリはない。形式として残す）。
         * 判定は厳密マッチ: 文頭がタグと完全一致し、直後が文字列終端・
         * 半角スペース・全角スペース・改行のいずれかの場合だけ認識する
         * （前方一致だけでは不一致。例: 「#乗り換え案内」はタグではない）。
         * 認識したら表示文からタグ＋直後の区切り1つを除去する。
         * v3.4: 照合形は「#付き」に加えて「全角＃付き」「記号なし」の
         * 3形に拡張した（TAG_CANDIDATES）。通知テキスト生成の時点で
         * 文頭の「#」が見出しマーカーとして消費され、記号なしで届く
         * ことが実機で確認されたため（仕様書 §33）。区切り条件の厳密さ
         * は3形とも同一で、通常文（例: 「朝のニュース」）は誤認しない。
         */
        private val TAG_TABLE: List<Pair<String, Int?>> = listOf(
            "#乗り換え" to R.drawable.anim_cat_transfer,
            "#次発" to R.drawable.anim_cat_departure,
            "#トリビア" to R.drawable.anim_cat_trivia,
            "#起床" to R.drawable.anim_cat_wake,
            "#朝" to R.drawable.anim_cat_news,
            "#転職朝" to R.drawable.anim_cat_mail,
            "#転職夜" to R.drawable.anim_cat_cheer,
            "#訪問" to R.drawable.anim_cat_visit,
            "#バッテリー" to R.drawable.anim_cat_battery,
            "#取り込み" to R.drawable.anim_cat_delivery,
            "#スポット" to R.drawable.anim_cat_spot
        )

        /**
         * v3.4: 照合候補。TAG_TABLE の各タグを「#付き」「全角＃付き」
         * 「記号なし」の3形に展開し、長い形から先に照合できるよう
         * 長さ降順に並べたもの。長いタグ優先により、記号なし形でも
         * 「転職朝」「転職夜」が「朝」より先に判定される。
         */
        private val TAG_CANDIDATES: List<Pair<String, Int?>> =
            TAG_TABLE.flatMap { (tag, res) ->
                val word = tag.removePrefix("#")
                listOf(tag to res, "＃$word" to res, word to res)
            }.sortedByDescending { it.first.length }

        /** 文頭タグの解析結果。categoryRes=null は通常メッセージプール扱い。 */
        data class TagParse(val categoryRes: Int?, val strippedText: String)

        /**
         * v3.0: メッセージ文頭のタグを厳密マッチで解析する。
         * 認識できなければ null（タグなしの通常メッセージ）。
         * v3.4: 照合候補を TAG_CANDIDATES（3形展開・長さ降順）に変更。
         * 区切り条件（終端・半角/全角スペース・改行）と、タグ全体＋
         * 区切り1つの除去は従来どおり。
         */
        fun parseLeadingTag(text: String): TagParse? {
            // 長いタグから先に照合する（接頭辞関係の誤認防止）
            for ((tag, res) in TAG_CANDIDATES) {
                if (!text.startsWith(tag)) continue
                val rest = text.substring(tag.length)
                if (rest.isNotEmpty() &&
                    rest[0] != ' ' && rest[0] != '　' && rest[0] != '\n' && rest[0] != '\r'
                ) {
                    continue
                }
                val stripped = if (rest.isEmpty()) "" else rest.substring(1)
                return TagParse(res, stripped)
            }
            return null
        }

        /** v3.8.1: 特殊タグの解析結果（種別・要求IDやファイル名・表示本文）。 */
        data class SpecialTag(
            val kind: Int,
            val payload: String,
            val displayText: String,
            /** v3.9.22: ブラウザ対応必須タグのタスクID（他の種別では null）。 */
            val taskId: String? = null
        )

        /**
         * v3.8.1: 文頭の特殊タグを解析する（仕様書 §58、P1-2）。
         * v3.8 ではサービス側の private 関数だったものを、分類
         * （classifyNotification）と共有するため companion へ移した。
         * 通常タグと同じ文頭形式（「#語」「＃語」「語」＋空白・全角
         * 空白・改行の区切り）を、承認待ち／承認終了／ダウンロード
         * 完了の3語についてだけ判定する。本文中の語句やファイル名の
         * 中の語句では発火しない（判定は文頭の完全一致と区切りのみ）。
         * - 承認待ち: 「#承認待ち <要求ID> [本文]」。要求IDを登録する。
         *   本文があれば割り込み表示の対象になる。
         * - 承認終了: 「#承認終了 <要求ID> [本文]」。同じ要求IDを解除する。
         * - ダウンロード完了: 「#ダウンロード完了 [ファイル名]」。残り
         *   全体をファイル名（表示データ）として取り出し、「ダウン
         *   ロードが完了しました」の文面で出す。ファイル名が空でも
         *   完了文は出せる。
         * v3.8.1 の変更: 承認系は要求IDが必須。IDのない「#承認待ち」
         * 単体などは無効入力として null を返し、特殊タグ扱いにしない
         * （空IDが登録される穴の封鎖）。
         */
        fun parseSpecialTag(text: String): SpecialTag? {
            val words = listOf(
                "承認待ち" to SPECIAL_APPROVAL_START,
                "承認終了" to SPECIAL_APPROVAL_END,
                "ダウンロード完了" to SPECIAL_DOWNLOAD,
                // v3.9.22 (subtask 988): ブラウザ対応必須の開始・終了
                "ブラウザ対応必須" to SPECIAL_BROWSER_ACTION_START,
                "ブラウザ対応終了" to SPECIAL_BROWSER_ACTION_END,
                // v3.9.27 (subtask 1260): 対応待ちの開始・終了。
                // 承認系と同じ else 側の解析（先頭トークン＝ID、
                // 残り＝表示本文、IDなしは無効入力）へ流す
                "対応待ち" to SPECIAL_WAITING_START,
                "対応待ち終了" to SPECIAL_WAITING_END
            )
            for ((word, kind) in words) {
                for (form in listOf("#$word", "＃$word", word)) {
                    if (!text.startsWith(form)) continue
                    val rest = text.substring(form.length)
                    if (rest.isNotEmpty() &&
                        rest[0] != ' ' && rest[0] != '　' && rest[0] != '\n'
                    ) {
                        continue
                    }
                    val after = rest.trimStart(' ', '　', '\n')
                    return when (kind) {
                        SPECIAL_DOWNLOAD -> downloadSpecial(after.trim())
                        SPECIAL_BROWSER_ACTION_START, SPECIAL_BROWSER_ACTION_END -> {
                            // v3.9.22: 先頭2トークンが「タスクID 要求ID」、
                            // 残りが表示本文。トークンが1つだけなら要求ID
                            // のみ（タスクIDなし）として扱う。どちらも
                            // 無いタグは承認系と同じく無効入力にする。
                            val tokens = after.split(' ', '　', '\n')
                                .filter { it.isNotEmpty() }
                            when {
                                tokens.isEmpty() -> null
                                tokens.size == 1 -> SpecialTag(kind, tokens[0], "")
                                else -> {
                                    val sep1 = after.indexOfFirst {
                                        it == ' ' || it == '　' || it == '\n'
                                    }
                                    val rest1 = after.substring(sep1 + 1)
                                        .trimStart(' ', '　', '\n')
                                    val sep2 = rest1.indexOfFirst {
                                        it == ' ' || it == '　' || it == '\n'
                                    }
                                    val display = if (sep2 < 0) {
                                        ""
                                    } else {
                                        rest1.substring(sep2 + 1).trim()
                                    }
                                    SpecialTag(kind, tokens[1], display, tokens[0])
                                }
                            }
                        }
                        else -> {
                            // 先頭トークンが要求ID、残りが表示本文。
                            // 要求IDのない承認タグは無効入力として
                            // 扱い、特殊タグとは認めない
                            val sep = after.indexOfFirst {
                                it == ' ' || it == '　' || it == '\n'
                            }
                            val id = if (sep < 0) {
                                after
                            } else {
                                after.substring(0, sep)
                            }
                            if (id.isBlank()) {
                                null
                            } else if (sep < 0) {
                                SpecialTag(kind, id, "")
                            } else {
                                SpecialTag(
                                    kind,
                                    id,
                                    after.substring(sep + 1).trim()
                                )
                            }
                        }
                    }
                }
            }
            return null
        }

        private fun downloadSpecial(name: String): SpecialTag {
            val headline = "ダウンロードが完了しました"
            // v3.9.6: 長いファイル名は中間省略で表示する（subtask 278）。
            // 拡張子を含む末尾を残し、先頭と末尾の間で省略する。
            val displayName = if (name.length > 36) {
                name.substring(0, 18) + "…" + name.substring(name.length - 14)
            } else {
                name
            }
            return SpecialTag(
                SPECIAL_DOWNLOAD, name,
                if (name.isEmpty()) headline else "$headline\n$displayName"
            )
        }

        /** Museの通知は文頭ラベルとファイル名がタイトル・本文に分かれることがある。 */
        private fun parseNotificationSpecial(title: String, body: String): SpecialTag? {
            val result = parseNotificationSpecialRaw(title, body) ?: return null
            if (result.kind != SPECIAL_APPROVAL_NOTICE) return result
            // v3.9.27 レビュー修正（subtask 1264、P2-2）: 分類に使った
            // 文面と表示する本文を分ける。承認バナーで検知した場合の
            // 表示本文は、バナーの行そのものではなく元の本文（空なら
            // タイトル）全体にする。タイトル側で検知した形では元の
            // 本文にある操作依頼が、行単位で検知した形では説明文を
            // 含む本文全体が、吹き出しと呼び戻し通知に残るようにする。
            val source = (if (body.isNotBlank()) body else title).trim()
            return if (source.isNotEmpty() && source != result.displayText) {
                result.copy(displayText = source)
            } else {
                result
            }
        }

        private fun parseNotificationSpecialRaw(title: String, body: String): SpecialTag? {
            if (body.isBlank()) {
                return parseSpecialTag(title.trim())
                    ?: parseApprovalNotice(title.trim())
            }
            return parseSpecialTag(body.trim())
                ?: parseApprovalNotice(body.trim())
                // v3.9.23 (subtask 1196): 承認バナーの文面がタイトル側に
                // 載り、本文に別の文がある形でも検知する。従来は本文が
                // 空でない場合に parseApprovalNotice をタイトルへ適用
                // しておらず、承認通知が通常メッセージ扱いに落ちていた
                // （933 再調査 §1.3 の設計記述「本文またはタイトル」と
                // 実装が非対称だった）。ダウンロードのタイトル側
                // フォールバックと同じ型で、120字上限と中核句の
                // ガードは parseApprovalNotice 側にそのまま委ねる。
                ?: parseApprovalNotice(title.trim())
                ?: parseSpecialTag(title.trim())
                    ?.takeIf { it.kind == SPECIAL_DOWNLOAD }
                    ?.let { if (it.payload.isEmpty()) downloadSpecial(body.trim()) else it }
        }

        /**
         * v3.9.28 再々レビュー修正（継続P2）: 文面ベースの対応待ち
         * 補助検知の判定。従来の方式（短文に「対応待ち」を含めば
         * 立て、否定・解消の語幹を照合して除外する）では、「対応
         * 待ちの案件はまだありません。」「対応待ちではありません。
         * 対応待ちタグの説明です。」のような否定文・説明文を除外
         * しきれず黄色が立ち、逆に「対応待ちの解消には本人の入力
         * が必要です。」が語幹「解消」で誤って除外されるなど、
         * 文面の意味を機械的に読み分けること自体に無理があった
         * （先生のJVM検証で確認）。先生の処方どおり、補助検知は
         * 「確認済みの待ち開始を表す短文の全文一致」に絞る:
         * 発火するのは、待ち開始の告知として定義した定型文と
         * 全文一致した場合だけ。否定文・説明文・報告文・依頼文は
         * 一切発火しない（誤除外という概念自体が無くなる）。
         * 検知の本命はタグ方式（subtask 1260）で、文面ベースは
         * この補助に徹する。判定は handleSpeech の通常経路と
         * ブラウザ対応必須の開始分岐で共用する
         * （waitingStartMatched）。
         * 切り出しハーネス（harness3928）でこの関数をそのまま検証する。
         */
        private fun isWaitingStartText(text: String): Boolean {
            // 待ち開始を表す短文の定型（全文一致の対象）。
            // 「対応待ちが発生しました」は、タグ経路（開始タグ）で
            // 本文が無い場合のプレビュー文として本サービス自身が
            // 使う正規形（qc_v3927 にも記録）。残りの3件は、送信側
            // （みゅーちゃん）がタグなしの短文だけで待ち開始を
            // 知らせる場合の定型として定義したもの（口語形・
            // 最短形・通常口調形）。これ以外の文面では文面ベース
            // の補助検知は発火しない。
            val startTexts = listOf(
                "対応待ちが発生しました",
                "対応待ちになりました",
                "対応待ちです",
                "対応待ちだよ"
            )
            // 最小限の正規化だけを行う: 空白（半角・全角・改行）を
            // 除き、末尾の文末記号（。／！）を落とす。それ以外の
            // 加工（部分一致・語幹照合など）はしない。
            val normalized = text.replace(Regex("[\\s　]+"), "")
                .trimEnd('。', '！')
            if (normalized.isEmpty()) return false
            return normalized in startTexts
        }

        /**
         * v3.9.15: 承認待ちの通知文面の検知（subtask 895）。
         * 実機で確認された承認通知バナーの文面「みゅーちゃんさんは承認を
         * 得る必要があります」を補助シグナルとして検知する。2026-11-17
         * の記録ではこのバナーは「必ずこう出るとは限らない」ため、検知
         * の本命は従来どおりタグ方式で、こちらは補助に留める。
         * 名前部分は変わりうるため、安定した中核句「承認を得る必要が
         * あります」だけで照合する。長い通常メッセージに同句が引用
         * される誤検知を抑えるため、対象文面は 120 字以内に限る。
         * 誤検知しても次の通常メッセージ到着で解除される（v3.9.6(b)）
         * ため、影響は一時的な黄色グローに留まる。要求IDは持たない
         * ため、固定の合成IDで登録する。表示本文は通知文面そのもの。
         * v3.9.27 (subtask 1210): 行単位の照合を追加した。承認バナーの
         * 文言と説明文が同じ本文に入って合計が 120 字を超える形
         * （1196 の残候補 (b)）では、従来の全文照合が長さ上限で外れ、
         * 承認が通常通知に落ちていた。全文が上限以内で一致しない
         * 場合は、行ごとに切り分け、各行が上限以内で中核句を含む
         * 場合も承認として拾う。行単位でも上限は維持するため、
         * 長文の引用行は従来どおり対象外。
         * v3.9.27 レビュー修正（subtask 1264、P2-2）: 部分一致は
         * やめ、確認済みのバナー文型への「行全体」の一致に絞った
         * （isApprovalBannerLine）。従来の部分一致では、長文中の
         * 短い引用行（「承認を得る必要があります」は表示例です）
         * まで拾っていた。例示・疑問形の行と、引用符の外側に文が
         * 続く引用行は、文型の形をしていても要求そのものではなく
         * 会話での言及とみなして除外する（ブラウザ対応必須の定型
         * 照合と同じ考え方）。行全体が引用符で囲まれているだけの
         * 行は、囲みを外して照合する（subtask 1268、P2-2）。
         * 表示本文はこの関数の戻り値ではなく、呼び出し側
         * （parseNotificationSpecial）が元の本文全体へ差し替える
         * （分類に使う文面と表示する本文の分離）。
         */
        private fun parseApprovalNotice(text: String): SpecialTag? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            // v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-2）:
            // 全文照合でも引用符を含む文は照合対象にしない（行単位
            // 照合と扱いを揃えた）。1268 で入れた引用符剥がしは
            // 「文面全体が引用行だけ」の形を強い形として残して
            // いたが、その形は実機で確認された本物のバナー
            // （引用符なし2形式）には無く、通常返信がバナー文を
            // 1行だけ引用した形と区別がつかない（先生の指摘）。
            // 検知の本命はタグ方式で、バナー検知は補助のため、
            // 引用符で囲まれた形は言及として外す。判定の実体は
            // isApprovalBannerLine 側（引用符を含む行・文は一律に
            // 対象外）にある。
            // v3.9.77 (sub 3307): wants to 形式は操作文＋帰属文で
            // 長くなるため、全文照合の上限だけ緩める。日本語・
            // needs approval 文型は行全体一致で名前も短いため、
            // 上限を緩めても実質 wants to 形式にだけ効く
            if (trimmed.length <= APPROVAL_WANTS_TO_TEXT_MAX_CHARS &&
                isApprovalBannerLine(trimmed, allowWantsTo = true)
            ) {
                return SpecialTag(
                    SPECIAL_APPROVAL_NOTICE, APPROVAL_NOTICE_REQUEST_ID, trimmed
                )
            }
            for (line in trimmed.lineSequence()) {
                val segment = line.trim()
                if (segment.isEmpty() ||
                    segment.length > APPROVAL_NOTICE_TEXT_MAX_CHARS
                ) continue
                // v3.9.27 再々々レビュー修正（subtask 1278、P2-2）:
                // 行単位の照合では、引用符を含む行は言及・引用と
                // みなして照合対象にしない。
                // v3.9.27 再々々々レビュー修正（subtask 1283、
                // 継続P2-2）: 全文照合も同じ扱いに揃えた（上の
                // 全文照合のコメントを参照）。引用符剥がしは廃止し、
                // 引用符を含む行・文は全文・行単位のどちらでも
                // 照合対象にしない。
                if (!isApprovalBannerLine(segment)) {
                    continue
                }
                return SpecialTag(
                    SPECIAL_APPROVAL_NOTICE, APPROVAL_NOTICE_REQUEST_ID, segment
                )
            }
            return null
        }

        /**
         * v3.9.27 レビュー修正（subtask 1264、P2-2）: 1行が確認済みの
         * 承認バナー文型そのものかどうか。句読点・空白を取り除いた
         * 形で定型全体と照合する（ブラウザ対応必須の定型照合と
         * 同じ方式）。例示で始まる行、疑問形で終わる行は、言及・
         * 例文とみなして除外する。
         * v3.9.27 再レビュー修正（subtask 1268、P2-2）:
         * (1) 引用符の扱いを見直した。1264 では引用符を含む行を
         * 一律に除外していたため、バナー文面そのものが引用符で
         * 囲まれて届く形まで承認として拾えなかった。行全体が
         * 1組の引用符で囲まれているだけの行は、囲みを外して
         * 照合する。引用符の外側に文が続く行（「…」は表示例
         * です／「…」という表示 等）や、引用符が行の途中から
         * 始まる行は、引用・言及とみなして従来どおり除外する。
         * 内側に別の引用符が残る行（二重引用）も言及の可能性が
         * 高いため除外する。
         * (2) 正規化は、除去する文字を列挙する方式をやめ、文字と
         * 数字以外（句読点・全角記号・空白・改行を含む）を全て
         * 取り除く方式にした。列挙方式では「（）」「【】」等の
         * 未列挙の記号が残って文型が外れる偽陰性があった。
         * v3.9.27 再々々レビュー修正（subtask 1278、P2-2）:
         * 引用符剥がしを許すかどうかを allowQuotedLine で受ける。
         * 通知文全体への照合（強い形）では従来どおり許し、複数行
         * の行単位照合では許さない（引用符を含む行は言及として
         * 除外する）。詳細は parseApprovalNotice 側のコメントを
         * 参照。
         * v3.9.27 再々々々レビュー修正（subtask 1283、継続P2-2）:
         * 引用符剥がし自体を廃止した。全文照合・行単位照合の
         * どちらでも、引用符（「」『』）を含む行・文は言及・引用
         * として照合対象にしない。実機で確認された本物のバナー
         * 2形式はいずれも引用符なしで、引用符で囲まれた形は
         * 通常返信がバナー文を引用した形と区別がつかないため
         * （先生の指摘）。allowQuotedLine 引数もあわせて廃止した。
         * v3.9.27 再々々々々レビュー修正（subtask 1287、補足）:
         * 引用符ガードの対象に “” ‘’ と半角の " ' も加えた。
         * 正規化（文字と数字以外を全て除去）がこれらの囲みも剥が
         * してしまうため、「」『』だけでは同じ偽陽性が残っていた。
         * v3.9.27 再々々々々々レビュー修正（subtask 1291、確認
         * 事項）: Markdown の引用行（行頭の >）も言及として対象
         * 外に加えた。正規化は > も剥がすため、引用符なしの
         * Markdown 引用が文型に一致する偽陽性が残っていた。
         */
        private fun isApprovalBannerLine(
            line: String,
            allowWantsTo: Boolean = false
        ): Boolean {
            if (line.startsWith("例：") || line.startsWith("例:")) return false
            if (line.endsWith("？") || line.endsWith("?")) return false
            // v3.9.77 (sub 3307): 英語テンプレート「<名前> wants to
            // <操作内容>」は全文照合のときだけ許す。操作内容が自由文
            // のため行単位で許すと長文中の言及行で誤爆しやすい。
            // 実機文面は操作文の後にタスク帰属文（引用符を含む）が
            // 続く形のため、引用符ガードより前に判定する。絞り込み
            // は isEnglishWantsToApprovalLine 側を参照。
            if (allowWantsTo && isEnglishWantsToApprovalLine(line)) {
                return true
            }
            // v3.9.27 再々々々々レビュー修正（subtask 1287、補足）:
            // 引用符ガードの対象を「」『』以外へ広げた。下の正規化は
            // 文字と数字以外を全て取り除くため、「“…”」や半角の
            // "…" で囲まれた引用行でも、囲みが剥がれて文型に一致
            // してしまう偽陽性があった（先生の補足指摘）。引用符の
            // 類を含む行・文は言及・引用として一律に対象外にする。
            // 本物のバナー（実機確認済みの2形式）は引用符の類を
            // 含まないため、この拡張で取りこぼしは生じない。
            if (line.contains('「') || line.contains('」') ||
                line.contains('『') || line.contains('』') ||
                line.contains('“') || line.contains('”') ||
                line.contains('‘') || line.contains('’') ||
                line.contains('"') || line.contains('\'')
            ) return false
            // v3.9.27 再々々々々々レビュー修正（subtask 1291、確認
            // 事項）: Markdown の引用行（行頭の >）も言及として
            // 対象外にする。下の正規化は > も剥がしてしまうため、
            // 「> みゅーちゃんさんは承認を得る必要があります」が
            // 文型に一致して承認に化ける偽陽性があった（先生の
            // 確認事項）。引用符ガードと同じ考え方で、全文照合
            // （引数が文面全体）ではいずれかの行が引用行なら全体
            // を対象外にし、行単位照合ではその行だけを対象外に
            // する。本物のバナー（実機確認済みの2形式）は引用行
            // を含まないため、取りこぼしは生じない。
            if (line.lineSequence().any {
                    it.trimStart().startsWith(">")
                }
            ) return false
            if (APPROVAL_NEEDS_APPROVAL_REGEX.matches(line.trim())) {
                return true
            }
            val normalized = line.filter { it.isLetterOrDigit() }
            return APPROVAL_NOTICE_TEMPLATE.matches(normalized)
        }

        /**
         * v3.9.77 (sub 3307): 英語承認テンプレート「<名前> wants to
         * <操作内容>」の判定。実機文面（2026-12-13）は「みゅーちゃん
         * wants to ひろむの承認に基づき…実測する。.このタスクは
         * サイドチャット「…」」で、操作文の後に引用符を含む帰属文が
         * 続く。誤検知を抑える絞り込み:
         * - 全文照合（120字以内）のときだけ呼ぶ（呼び出し側）
         * - 行頭が「空白を含まない名前トークン（24字以内）＋
         *   wants to」で始まる形に限定する。「I think she wants
         *   to …」のような会話文は名前が複数語になるため外れる
         * - 名前と操作文の冒頭に引用符・Markdown引用を含まない
         *   （引用符は操作文より後ろの帰属文にだけ許す）
         * - 操作文は8字以上で、文字か数字を含む
         * 会話でこの形そのものを文頭に置いた通常メッセージは
         * 区別できないが、その場合は一時的な承認グローに留まり
         * 次の通常メッセージ・タップで解除される（既存方針どおり）。
         */
        private fun isEnglishWantsToApprovalLine(line: String): Boolean {
            val trimmed = line.trim()
            if (trimmed.lineSequence().any {
                    it.trimStart().startsWith(">")
                }
            ) return false
            val match = APPROVAL_WANTS_TO_REGEX.matchEntire(trimmed)
                ?: return false
            val operation = match.groupValues[1].trim()
            if (operation.length < 8) return false
            if (operation.none { it.isLetterOrDigit() }) return false
            // 操作文の冒頭（最初の句点まで）に引用符があれば言及とみなす。
            // 帰属文側の引用符は操作文の句点より後ろに来る
            val operationHead = operation
                .substringBefore('。')
                .substringBefore(". ")
            if (operationHead.contains('「') || operationHead.contains('」') ||
                operationHead.contains('『') || operationHead.contains('』') ||
                operationHead.contains('“') || operationHead.contains('”') ||
                operationHead.contains('"') || operationHead.contains('`')
            ) return false
            return true
        }

        // v3.9.77 (sub 3307): 名前は空白なしトークンに限定する
        // （isEnglishWantsToApprovalLine のコメント参照）
        private val APPROVAL_WANTS_TO_REGEX = Regex(
            """[^\s　「」『』“”‘’"'>`【】()（）《》]{1,24}[\s　]+(?i:wants[\s　]+to)[\s　]+(.+)""",
            RegexOption.DOT_MATCHES_ALL
        )

        /**
         * v3.9.27 レビュー修正（subtask 1264、P2-2）: 確認済みの
         * 承認バナー文型（句読点・空白を取り除いた形で照合）。
         * 実機で確認された文面は「みゅーちゃんさんは承認を得る
         * 必要があります」で、名前部分（〜さんは）は変わりうる
         * ため任意にし、それ以外の部分は全文一致を必須にする。
         */
        private val APPROVAL_NOTICE_TEMPLATE = Regex(
            """(?:.{1,24}さんは)?承認を得る必要があります"""
        )

        /**
         * v3.9.77 (sub 3307): 英語承認テンプレート「<名前> needs
         * approval」（実機文面「みゅーちゃん needs approval」）。
         * 生行への行全体一致で、名前は空白なしトークン24字以内を
         * 必須にする（正規化すると複数語の会話文まで通るため）。引用符・例示・疑問形・
         * Markdown引用のガードは日本語文型と共通。
         */
        private val APPROVAL_NEEDS_APPROVAL_REGEX = Regex(
            """[^\s　「」『』“”‘’"'>`【】()（）《》]{1,24}[\s　]+(?i:needs[\s　]+approval)[。.]?"""
        )

        /**
         * v3.9.22: ブラウザ対応必須の補助検知（subtask 988、Codex先生の
         * 設計）。本命は明示タグ（#ブラウザ対応必須）で、こちらは送信元
         * を変えられない場合の補助。実機で確認された引き継ぎ要求の
         * 文型（「操作を引き継ぎ」と「エージェントに戻してください」の
         * 両方を含む）だけを対象にし、単語の部分一致だけで持続する色を
         * 立てない。会話文の引用まで拾わないよう、承認通知の補助検知と
         * 同じく文面全体が短い通知文（120字以内）の場合だけに限る。
         * v3.9.22 レビュー修正（subtask 1076）: 両句を含むだけでは
         * 引用文でも立ってしまうため、実通知の定型全体への一致に絞る。
         * v3.9.22 再レビュー修正（subtask 1079、P1・988）: 定型の照合を
         * 句読点・空白を取り除いた形で行い、読点1つの有無のような揺れ
         * は吸収する（従来は導入部の読点1つで定型が外れていた）。逆に
         * 引用符（「」『』）や例示（「例：」）を含む文は、定型の形をして
         * いても要求そのものではなく会話での言及とみなして除外する
         * （従来は「例：「…」」の形が素通りしていた）。
         * v3.9.22 再々レビュー修正（subtask 1084、P1・988）: 1079 の
         * 照合は、導入・つなぎ・文末をそれぞれ文字数の予算で通す方式
         * だったため、「操作を引き継ぎ、エージェントに戻してください、
         * は例文です。」のような会話文・例文の混入（文末に説明が続く
         * 形）を通してしまった。前置き・つなぎ・文末を予算で通す方式
         * はやめ、確認済みの定型文全体への一致に寄せる。許す前置きは
         * 実例で確認済みの形だけ（「ブラウザの」「引き継ぎのために」、
         * subtask 1092 で最初の実例の前置き「このウェブサイトの管理を
         * 完了するために」を追加）で、定型の前後に余分な文が付いた
         * ものは一致しない。
         */
        fun isBrowserActionRequired(title: String, body: String): Boolean {
            val text = (if (body.isNotBlank()) body else title).trim()
            if (text.isEmpty() ||
                text.length > BROWSER_ACTION_TEXT_MAX_CHARS
            ) return false
            if (BROWSER_ACTION_QUOTE_MARKERS.any { text.contains(it) }) {
                return false
            }
            // 読点等の揺れを吸収するため、句読点と空白を除いてから
            // 定型文全体と照合する
            val normalized = text.filterNot {
                it in "、。・，,.　 \n\t：:！!？?"
            }
            return BROWSER_ACTION_TEMPLATE.matches(normalized)
        }

        /**
         * v3.9.22 再々レビュー修正（subtask 1084、P1・988）: 引き継ぎ
         * 要求の確認済み定型文（句読点・空白を取り除いた形で照合）。
         * 前置きは実例で確認済みのものだけを許す。
         * v3.9.22 レビュー4回目修正（subtask 1092、P1・988）: 最初に
         * 報告された実例「このウェブサイトの管理を完了するために、
         * 操作を引き継ぎ、エージェントに戻してください。」の前置きが
         * 定型に含まれておらず、実例そのものが normal に落ちる回帰に
         * なっていた。この実例の全文が一致するよう、前置きの選択肢へ
         * 「このウェブサイトの管理を完了するために」を追加する。
         */
        private val BROWSER_ACTION_TEMPLATE = Regex(
            """(?:ブラウザの|引き継ぎのために|このウェブサイトの管理を完了するために)?""" +
                """操作を引き継ぎエージェントに戻してください"""
        )

        /**
         * v3.9.22 レビュー修正: 引用・伝聞・例示のマーカー。これらを
         * 含む文は引き継ぎ要求そのものではなく会話での言及とみなして
         * 除外する。v3.9.22 再レビュー修正（subtask 1079）で引用符
         * （「」）と例示（「例：」）、口語の伝聞（「って言」「と言って」）
         * を追加した。
         */
        private val BROWSER_ACTION_QUOTE_MARKERS = listOf(
            "『", "』", "「", "」", "例：", "例:",
            "と表示され", "と言われ", "という表示", "とのこと",
            "って言", "と言って"
        )

        // v3.9.22 再々レビュー修正（subtask 1084、P1・988）: 導入・
        // つなぎ・文末の文字数上限（HEAD／BETWEEN／TAIL）は、定型文
        // 全体への一致に置き換えたため廃止した。
        private const val BROWSER_ACTION_TEXT_MAX_CHARS = 120

        /**
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 終端判定
         * （isBrowserSuccess／isBrowserFailure）用の先頭行。末尾の
         * 句読点と省略記号は落とす（表現揺れの吸収）。
         */
        private fun terminalFirstLine(text: String): String {
            return text.trim().lineSequence().first().trim()
                .trimEnd('.', '。', '!', '！', '…')
        }

        /**
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 終端判定用の
         * 全行。行全体が引用符で囲まれているだけの行は、囲みを外して
         * から照合する（引用符付きで届く終端行への対処）。引用符の
         * 外側に文が続く行は囲みとみなさず、そのままでは文型に
         * 一致しないため言及として扱われる。
         */
        private fun terminalStatusLines(text: String): List<String> =
            text.trim().lineSequence().map { raw ->
                var line = raw.trim()
                if (line.length >= 2) {
                    val close = when (line.first()) {
                        '「' -> '」'
                        '『' -> '』'
                        '"' -> '"'
                        '“' -> '”'
                        else -> null
                    }
                    if (close != null && line.last() == close) {
                        line = line.substring(1, line.length - 1).trim()
                    }
                }
                line.trimEnd('.', '。', '!', '！', '…')
            }.filter { it.isNotEmpty() }.toList()

        /**
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 終端判定を
         * 先頭行以外へ広げてよい「カード形」の通知かどうか。
         * v3.9.27 再々レビュー修正（subtask 1272、P2-2）: 1268 の
         * 条件（タイトルにブラウザの語を含む／本文の先頭行に
         * ブラウザの語を含む）は緩すぎた。ブラウザが話題の会話
         * タイトルや、ブラウザに触れる文で始まる通常の返信まで
         * カード形になり、全行照合＋引用符剥がしによって、返信の
         * 途中行にある引用された完了語（ユーザーの入力内容の
         * 「作業完了」等）まで終端に化ける経路があった。そのため
         * カード形は「強い形」だけに限る: タイトル／本文の先頭行が
         * ブラウザラベルそのもの、またはラベル付きの状態行
         * （成功／失敗ヘッダー）であること。実カードはタイトルが
         * 状態名（Browser／ブラウザ）であり、この形に収まる。
         * 強い形でない通知は従来どおり先頭行だけを見る（親版の
         * 挙動そのもの）ため、途中行の引用が終端に化ける経路は
         * 塞がれる。引用符剥がし（terminalStatusLines）も強い形の
         * 展開時にだけ効く。
         */
        private fun isTerminalCardShaped(
            title: String,
            firstTitleLine: String,
            firstBodyLine: String
        ): Boolean {
            if (BROWSER_LABEL.matches(firstTitleLine)) return true
            if (BROWSER_LABEL.matches(firstBodyLine)) return true
            if (BROWSER_SUCCESS_HEADER.matches(firstTitleLine) ||
                BROWSER_FAILURE_HEADER_STRICT.matches(firstTitleLine) ||
                BROWSER_SUCCESS_HEADER.matches(firstBodyLine) ||
                BROWSER_FAILURE_HEADER_STRICT.matches(firstBodyLine)
            ) return true
            return false
        }

        /**
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: ブラウザ
         * ラベル行と失敗ステータス行の組み合わせ判定。タイトル／
         * 本文に分かれている形に加え、同じフィールド内で行が
         * 分かれている形（例: 本文1行目「Browser」・2行目
         * 「Failed」）も含める。片方だけでは一致しない。
         */
        private fun terminalFailureCombo(
            tLines: List<String>,
            bLines: List<String>
        ): Boolean {
            val labelT = tLines.any { BROWSER_LABEL.matches(it) }
            val labelB = bLines.any { BROWSER_LABEL.matches(it) }
            val statusT = tLines.any {
                BROWSER_FAILURE_STATUS_ONLY.matches(it)
            }
            val statusB = bLines.any {
                BROWSER_FAILURE_STATUS_ONLY.matches(it)
            }
            return (labelT && statusB) || (labelB && statusT) ||
                (labelT && statusT) || (labelB && statusB)
        }

        /**
         * v3.9.22: ブラウザタスクの失敗・キャンセル・タイムアウトの
         * 検知（subtask 989）。成功判定（isBrowserSuccess）と同じく
         * タイトル・本文の先頭行だけを照合する。用途は同じタスクの
         * ブラウザ対応必須の解除だけで、表示には使わない。
         * v3.9.22 レビュー修正（subtask 1076）: 従来の失敗ヘッダ文型は
         * ブラウザラベル部分が任意だったため、通常の返信
         * （タイトル「チャット」・本文「失敗しました。あとで試して
         * みます。」）まで失敗カードに落ちていた。ブラウザラベルを
         * 必須とする厳格ヘッダーに限定し、ブラウザ固有の通知と
         * 確認できる場合だけを失敗とみなす。
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 先頭行だけ
         * では、失敗行が最終行などにあるカードで終端（墓標）を
         * 取りこぼす。カード形の通知では全行を対象に広げる。
         * 照合は厳格ヘッダー（行頭ラベル必須）と組み合わせ判定
         * だけに限るため、文中の言及では一致しない。
         */
        fun isBrowserFailure(title: String, body: String): Boolean {
            val tFirst = terminalFirstLine(title)
            val bFirst = terminalFirstLine(body)
            val cardShaped = isTerminalCardShaped(title, tFirst, bFirst)
            val tLines = if (cardShaped) {
                terminalStatusLines(title)
            } else {
                listOf(tFirst)
            }
            val bLines = if (cardShaped) {
                terminalStatusLines(body)
            } else {
                listOf(bFirst)
            }
            if (tLines.any { BROWSER_FAILURE_HEADER_STRICT.matches(it) } ||
                bLines.any { BROWSER_FAILURE_HEADER_STRICT.matches(it) }
            ) return true
            // v3.9.22 再レビュー修正（subtask 1079、P1・989）: ブラウザ
            // ラベルと失敗ステータスがタイトル／本文に分かれている形
            // （タイトル「Browser」・本文「Failed」）も、組み合わせで
            // 失敗と判定する。片方だけ（ラベルだけ・失敗の語だけ）では
            // 従来どおり失敗にしない。同じフィールド内で行が分かれて
            // いる形も組み合わせに含める（subtask 1268）。
            return terminalFailureCombo(tLines, bLines)
        }

        /**
         * v3.9.22 再レビュー修正: 失敗ステータスだけの行（ブラウザ
         * ラベルとの組み合わせ判定専用）。行全体が失敗・キャンセル・
         * タイムアウトの語だけでできている場合だけ一致する。
         */
        private val BROWSER_FAILURE_STATUS_ONLY = Regex(
            """(?:failed|cancell?ed|timed\s?out|失敗(?:しました)?|キャンセル(?:しました)?|タイムアウト(?:しました)?)""",
            RegexOption.IGNORE_CASE
        )

        // v3.9.22 レビュー修正: 失敗判定専用の厳格ヘッダーは
        // BROWSER_STATUS_LABEL の定義より後ろ（BROWSER_FAILURE_HEADER
        // の隣）に置く。初期化順の都合でここでは宣言しない。

        /**
         * ブラウザ通知カードかどうか。対象アプリのブラウザ操作カードは
         * 「状態」であって「メッセージ」ではないため、通常の状態判定
         * （isStatusNotification）より先に振り分ける。
         * v3.0〜v3.4 は「タイトルまたは本文に『ブラウザ』を含む」で判定して
         * いたが、通常メッセージの本文に「ブラウザ」という単語が入っただけ
         * でブラウザ状態へ切り替わる誤検知が実機で確認された（本人の指摘）。
         * v3.5 で厳格化し、カード固有の形にだけ反応させる:
         * - タイトルに「ブラウザ」を含む場合（カードのタイトルは状態名で、
         *   通常メッセージのタイトル＝会話名等には入らない）。実カードの
         *   アクション文（例:「食べログの口コミ一覧を開く」）は本文側に
         *   入り、「ブラウザ」はタイトル側で確認されている。
         * - 本文が短い状態文の形をしている場合（STATUS_TEXT_MAX_CHARS 字
         *   以内で「ブラウザ」を含み、状態フレーズ文型に一致するか、
         *   ブラウザ操作の文型に一致する場合）。
         * 長い本文に「ブラウザ」が含まれるだけの通常メッセージは、どちら
         * にも一致しないためブラウザ扱いしない。
         * v3.6.5: 英語のブラウザカードへの対応を追加した（仕様書 §49）。
         * 対象アプリのブラウザカードは英語で届くことがあり（タイトル
         * 「Browser」、本文「Navigating to …」）、従来の「ブラウザ」の語を
         * 必須とする判定では通常メッセージに落ちていた。追加したのは:
         * - タイトルに「Browser」を含む場合（日本語側と対称）。リスナーは
         *   設定で選ばれた対象アプリの通知だけをここへ渡す（SpeechListener
         *   の packageName 照合）ため、タイトル判定の対象は対象アプリの
         *   通知に限られ、日本語側と前提・粒度は同じである。
         * - 本文が短文（STATUS_TEXT_MAX_CHARS 字以内）で、英語のブラウザ
         *   アクション文の文型（BROWSER_BODY_PATTERNS_EN）に全文一致する
         *   場合。タイトルが「Muse」等でアクション文だけのカードも拾う。
         * 日本語側の判定順序・条件は従来どおりで、英語文型は「ブラウザ」
         * を含まない本文に対してだけ追加で評価する。長文の通常メッセージ
         * は長さ制限で従来どおり対象外になる。
         */
        fun isBrowserNotification(title: String, body: String): Boolean {
            if (title.contains("ブラウザ")) return true
            // v3.6.5: 英語カードのタイトル（例: "Browser"）。日本語側と対称。
            if (title.contains("Browser")) return true
            val text = body.replace('\n', ' ').trim()
            if (text.isEmpty()) return false
            if (text.length > STATUS_TEXT_MAX_CHARS) return false
            if (text.contains("ブラウザ")) {
                return isStatusText(text) || BROWSER_BODY_PATTERNS.any { it.matches(text) }
            }
            // v3.6.5: 英語のアクション文・状態文（短文＋文型の全文一致のみ）
            return BROWSER_BODY_PATTERNS_EN.any { it.matches(text) }
        }

        private const val BROWSER_STATUS_LABEL =
            """(?:Browser\b(?:\s+(?:task|work|operation)\b)?|ブラウザー?(?:の?(?:作業|操作|タスク))?)"""
        // v3.9.27 再レビュー修正（subtask 1268、P2-1）: 成功ステータスの
        // 表現揺れを広げた（complete／done／完了いたしました／作業完了／
        // タスク完了）。いずれも行全体一致とブラウザラベルの文脈が前提で、
        // 文中の言及では一致しない。incomplete は complete の代替には
        // 当たらない（照合位置の先頭文字が異なる）ため誤検知しない。
        private const val SUCCESS_STATUS =
            """(?:(?:successfully\s+)?completed?(?:\s+(?:the\s+)?task)?(?:\s+successfully)?|succeeded|done|(?:正常に)?完了(?:しました|いたしました)?|(?:作業|タスク)完了(?:しました|いたしました)?)"""
        private val BROWSER_LABEL = Regex(BROWSER_STATUS_LABEL, RegexOption.IGNORE_CASE)
        private val BROWSER_SUCCESS_STATUS = Regex(SUCCESS_STATUS, RegexOption.IGNORE_CASE)
        private val BROWSER_SUCCESS_HEADER = Regex(
            """$BROWSER_STATUS_LABEL\s*(?:が|は|の|[:：・—–-])?\s*$SUCCESS_STATUS""",
            RegexOption.IGNORE_CASE
        )
        private val BROWSER_FAILURE_HEADER = Regex(
            """(?:$BROWSER_STATUS_LABEL\s*(?:が|は|の|に|[:：・—–-])?\s*)?(?:failed\b|cancell?ed\b|timed out\b|失敗|キャンセル|タイムアウト).*""",
            RegexOption.IGNORE_CASE
        )
        /**
         * v3.9.22 レビュー修正: 失敗判定（isBrowserFailure）専用の
         * 厳格ヘッダー。先頭にブラウザラベルを必須とし、その後に
         * 失敗・キャンセル・タイムアウトの語が続く形だけを認める。
         * 上の BROWSER_FAILURE_HEADER（ラベル任意）は isBrowserSuccess
         * 側の失敗除外に使い、ブラウザカードと確認済みの文面にだけ
         * 適用されるため変えない。
         */
        private val BROWSER_FAILURE_HEADER_STRICT = Regex(
            """$BROWSER_STATUS_LABEL\s*(?:が|は|の|に|[:：・—–-])?\s*(?:failed\b|cancell?ed\b|timed out\b|失敗|キャンセル|タイムアウト).*""",
            RegexOption.IGNORE_CASE
        )
        private val BROWSER_FAILURE_DETAIL = Regex(
            """(?i)(?:partially\b|with\s+(?:an?\s+)?errors?\b|一部失敗|エラー).*"""
        )

        /**
         * 成功の状態行を検出する。通常の本文中の語句やブラウザの
         * 消滅は成功に含めない。
         * v3.9.27 再レビュー修正（subtask 1268、P2-1）: 終端の成功行
         * も先頭行とは限らないため、カード形の通知では全行を対象に
         * する（isBrowserFailure と同じ広げ方）。先頭行への失敗除外
         * （ラベル任意の広い文型）は従来どおり維持し、加えて厳格な
         * 失敗判定に一致する文面は成功にしない（失敗優先）。
         */
        private fun isBrowserSuccess(title: String, body: String): Boolean {
            fun matchesSuccess(line: String, pattern: Regex): Boolean {
                if (pattern.matches(line)) return true
                // 完了ラベルの区切りだけを探す。長い返答の本文は走査しない。
                for (i in 0 until minOf(line.length, 80)) {
                    if (line[i] !in ":：・·•") continue
                    if (!pattern.matches(line.substring(0, i).trim())) continue
                    val detail = line.substring(i + 1).trimStart()
                    return !BROWSER_FAILURE_HEADER.matches(detail) && !BROWSER_FAILURE_DETAIL.matches(detail)
                }
                return false
            }
            val tFirst = terminalFirstLine(title)
            val bFirst = terminalFirstLine(body)
            if (BROWSER_FAILURE_HEADER.matches(tFirst) ||
                BROWSER_FAILURE_HEADER.matches(bFirst)
            ) return false
            if (isBrowserFailure(title, body)) return false
            val cardShaped = isTerminalCardShaped(title, tFirst, bFirst)
            val tLines = if (cardShaped) {
                terminalStatusLines(title)
            } else {
                listOf(tFirst)
            }
            val bLines = if (cardShaped) {
                terminalStatusLines(body)
            } else {
                listOf(bFirst)
            }
            val browserTitle = BROWSER_LABEL.matches(tFirst) ||
                isBrowserNotification(tFirst, "")
            return tLines.any { matchesSuccess(it, BROWSER_SUCCESS_HEADER) } ||
                bLines.any { matchesSuccess(it, BROWSER_SUCCESS_HEADER) } ||
                (browserTitle && bLines.any {
                    matchesSuccess(it, BROWSER_SUCCESS_STATUS)
                }) ||
                (bLines.any { BROWSER_LABEL.matches(it) } &&
                    tLines.any {
                        matchesSuccess(it, BROWSER_SUCCESS_STATUS)
                    }) ||
                (tLines.any { BROWSER_LABEL.matches(it) } &&
                    tLines.any {
                        matchesSuccess(it, BROWSER_SUCCESS_STATUS)
                    }) ||
                (bLines.any { BROWSER_LABEL.matches(it) } &&
                    bLines.any {
                        matchesSuccess(it, BROWSER_SUCCESS_STATUS)
                    })
        }

        /** 同じ通知枠を再利用するアプリでは、明示的な実行中通知を次の作業の開始として扱う。 */
        fun isBrowserProgress(body: String): Boolean {
            val text = body.trim().trimEnd('.', '。', '…')
            return text.equals("Running", ignoreCase = true) || text == "実行中" || text == "作業中" ||
                isStatusText(text) || BROWSER_BODY_PATTERNS.any { it.matches(text) } ||
                BROWSER_ACTION_PATTERN_EN.matches(text)
        }

        /**
         * v3.9.22 レビュー修正（subtask 1076）: ブラウザ対応必須の解除に
         * 使う「明示的な再開信号」かどうか。従来は isBrowserProgress
         * （"Browser" や "Waiting for user input" のような状態文でも
         * 一致する）で再開扱いにしていたため、対応必須が立った直後の
         * 状態文で誤って解除されていた。
         * v3.9.22 再レビュー修正（subtask 1079、P1・989）: 「再開」を
         * 含むだけでは「操作の再開待ち」（まだ再開していない状態）まで
         * 再開扱いになっていた。再開済みを示す文型（再開しました／
         * 再開済み／再開された／resumed）だけに限る。
         * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
         * 部分一致（containsMatchIn）では「再開したら教えてください」
         * （「再開した」が部分文字列として含まれる）と「Not resumed」
         * （否定文）が再開信号になっていた。再開は肯定の完了形を
         * 行全体で照合する（文末の句読点だけは落とす）。対象は
         * 先頭行のみ。
         * v3.9.22 レビュー4回目修正（subtask 1092、P1・989）:
         * 疑問符付きの行は照合前に除外する。タイトル Browser・本文
         * 「Resumed?」が、末尾の「?」を取り除く処理で肯定文に化けて
         * 再開信号になっていた（疑問・確認の文は再開の事実では
         * ない）。疑問符が行のどこかにある時点で信号にしない。
         */
        fun isBrowserResumeSignal(title: String, body: String): Boolean {
            val line = (if (body.isNotBlank()) body else title)
                .trim().lineSequence().first().trim()
            if (line.contains('？') || line.contains('?')) return false
            val text = line.trimEnd('.', '。', '!', '！', '…')
            if (text.isEmpty() || text.length > STATUS_TEXT_MAX_CHARS) {
                return false
            }
            return BROWSER_RESUME_PATTERNS.any { it.matches(text) }
        }

        /**
         * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
         * 再開済みを示す肯定の完了形（行全体）。「再開したら…」の
         * ような条件形・依頼文や「Not resumed」のような否定文は
         * 一致しない。英語は主体（Browser／task 等）があってもなく
         * てもよいが、行全体が再開の完了形でなければならない。
         */
        private val BROWSER_RESUME_PATTERNS: List<Regex> = listOf(
            Regex("""(?:.{1,20}を)?再開(?:しました|した|済み|されました|された)"""),
            Regex("""(?i)(?:browser(?:\s+(?:task|work|operation))?\s+|task\s+)?resumed""")
        )

        /**
         * v3.9.22 レビュー修正（subtask 1076）: ブラウザ対応必須の
         * 終了タグだけを取り出す（リスナー再接続時の状態復元の照合用）。
         * parseNotificationSpecial は非公開のため、終了タグに限って
         * 公開する。
         */
        fun parseBrowserActionEnd(title: String, body: String): SpecialTag? {
            val sp = parseNotificationSpecial(title, body) ?: return null
            return sp.takeIf { it.kind == SPECIAL_BROWSER_ACTION_END }
        }

        /**
         * v3.9.22 再レビュー修正（subtask 1079、P2・988）: ブラウザ
         * 対応必須の開始タグだけを取り出す（リスナー再接続時の状態
         * 復元用）。従来の復元は文型検知分しか読んでおらず、切断中に
         * 届いた明示タグの開始が通知欄に残っていても登録されなかった。
         */
        fun parseBrowserActionStart(title: String, body: String): SpecialTag? {
            val sp = parseNotificationSpecial(title, body) ?: return null
            return sp.takeIf { it.kind == SPECIAL_BROWSER_ACTION_START }
        }

        /** v3.5: ブラウザカード本文の文型（短い状態文だけを対象にする）。 */
        private val BROWSER_BODY_PATTERNS: List<Regex> = listOf(
            // 「ブラウザを操作しています」「ブラウザで開いています」形式
            Regex(""".{0,24}ブラウザ.{0,16}(操作しています|操作中|開いています|実行しています|実行中)[。…]*"""),
            // 「ブラウザで〜を開く」のようなアクション文そのものが短文で来た場合
            Regex("""ブラウザで.{1,20}(開く|開いています|表示しています)[。…]*""")
        )

        /**
         * v3.6.5: 英語ブラウザカード本文の文型（短い状態文だけを対象にする）。
         * 呼び出し側（isBrowserNotification）で STATUS_TEXT_MAX_CHARS 字以内
         * に絞ってから全文一致で評価する。実カードのアクション文は
         * 「Navigating to museinvite.site」のような「動詞（句）＋対象」の
         * 短文で、完了時の要約文は「Browser …」で始まる短文になる。
         * 動詞単体だけの文（例: "Loading"）は従来どおりステータス判定
         * （STATUS_TEXT_PATTERNS）側に残すため、ここでは後続の対象を必須にする。
         */
        private val BROWSER_ACTION_PATTERN_EN =
            Regex("""(?i)(navigating to|opening|loading|waiting for|clicking|typing|scrolling|searching|reading|pressing|selecting|submitting|visiting)\s+.{1,40}""")
        private val BROWSER_BODY_PATTERNS_EN: List<Regex> = listOf(
            BROWSER_ACTION_PATTERN_EN,
            // 「Browser completed ...」のような、Browser で始まる短い状態・要約文
            Regex("""(?i)browser\s+.{1,40}""")
        )

        /** v3.0: ブラウザカードのアクション文（キャラの下に表示する文）。本文優先。 */
        fun browserActionText(title: String, body: String): String {
            val text = if (body.isNotBlank()) body else title
            return text.replace('\n', ' ').trim().take(60)
        }

        /**
         * v2.4.2: 対象アプリの「状態」通知とみなす文面の文型パターン（正規表現、全文一致）。
         *
         * v2.4 までは「キーワードを含むか」だけで判定していたため、通常メッセージの本文に
         * 「作業中」等の語が含まれるとステータスと誤判定し、吹き出しに出ない事象が
         * 実機で発生した（例: 本文中の「作業中っぽさ」）。v2.4.2 では厳格化し、
         * 「短い文面（STATUS_TEXT_MAX_CHARS 字以内）」かつ「文面全体がここの文型の
         * いずれかに一致する」場合だけをステータス扱いにする。それ以外は通常メッセージ。
         * パターンは実通知の文面に基づく: 「リクエストを処理中です」
         * 「〜がリクエストを処理中です」「処理中です…」「ページを開いています」等。
         * SpeechListener の存在確認（アクティブ通知の走査）からも共用される。
         */
        private val STATUS_TEXT_PATTERNS: List<Regex> = listOf(
            // 「処理中」「考え中…」などキーワード単体（＋末尾の句読点・省略記号のみ）
            Regex("""(処理中|考え中|生成中|応答中|入力中|作業中|実行中|読み込み中|接続中)[。…・]*"""),
            // 「処理中です」「生成中です」形式
            Regex("""(処理中|考え中|生成中|応答中|入力中|作業中|実行中|読み込み中|接続中)です[。…]*"""),
            // 「処理中です…アシスタントからのリクエストを処理中です」のような連結形式
            Regex("""(処理中|考え中|生成中|応答中|入力中|作業中|実行中|読み込み中|接続中)です[。…].*"""),
            // 「リクエストを処理中です」「〜を処理中です」形式
            Regex(""".{1,24}を(処理中|実行中)です[。…]*"""),
            // 「みゅーちゃんがリクエストを処理中です」形式（主語＋目的語）
            Regex(""".{1,16}が.{1,16}を(処理中|実行中)です[。…]*"""),
            // 「ページを開いています」形式
            Regex(""".{0,24}(開いています|読み込んでいます|接続しています|実行しています|考えています|生成しています)[。…]*"""),
            // 英語の状態文（単体／短い文末）
            Regex("""(?i)(thinking|processing|working|loading|opening)[.…]*"""),
            Regex("""(?i).{1,24}\b(thinking|processing|working|loading|opening)\b[.…]*""")
        )

        /** v2.4.2: 1つの文面が状態フレーズかどうか（短文＋文型の全文一致）。 */
        private fun isStatusText(raw: String): Boolean {
            val text = raw.replace('\n', ' ').trim()
            if (text.isEmpty() || text.length > STATUS_TEXT_MAX_CHARS) return false
            return STATUS_TEXT_PATTERNS.any { it.matches(text) }
        }

        /**
         * v2.4.2: 通知が「状態」通知かどうか。本文があれば本文だけで判定し、
         * 本文が空の場合だけタイトルで判定する（v2.4 までの抽出優先順位を踏襲）。
         * これにより、長い通常メッセージはタイトルに何が入っていても吹き出しへ回る。
         * v3.9.27 (subtask 1210): 本文が短いカード形
         * （STATUS_TEXT_MAX_CHARS 字以内）の場合だけ、タイトルの
         * 状態文もあわせて見るよう緩めた。本文優先の原則は維持し、
         * 長い本文は従来どおりタイトルを見ない。従来はタイトル
         * 「作業中」・本文「内容を確認しています」のような、状態名が
         * タイトル側に分かれたカードが本文だけの判定で normal に
         * 落ちていた（先生の指摘）。本文が短い通知はチャット返信の
         * 長文ではなくカード形とみなせるため、この範囲では
         * タイトル側の状態文も拾う。
         */
        fun isStatusNotification(title: String, body: String): Boolean {
            if (body.isNotBlank()) {
                if (isStatusText(body)) return true
                val bodyText = body.replace('\n', ' ').trim()
                if (bodyText.length <= STATUS_TEXT_MAX_CHARS) {
                    return isStatusText(title)
                }
                return false
            }
            return isStatusText(title)
        }

        /** v3.7.1: 自動消去の安全ガードに使うタスクカードらしい語（§54）。 */
        private val TASK_CARD_GUARD_WORDS =
            listOf("ブラウザ", "処理中", "リクエスト")

        /** v3.7.1: 同上（英語の語。大文字小文字を区別せずに照合する）。 */
        private val TASK_CARD_GUARD_WORDS_EN =
            listOf("Browser", "Running", "Completed", "Failed")

        /**
         * タスクカードらしい語をタイトルか本文に含むか（語の照合だけ）。
         * v3.9.19 で looksLikeTaskCard から分離した（subtask 936）。
         * 英語の語は大文字小文字を区別しない。
         */
        private fun containsTaskCardWord(title: String, body: String): Boolean {
            if (TASK_CARD_GUARD_WORDS.any { title.contains(it) || body.contains(it) }) {
                return true
            }
            return TASK_CARD_GUARD_WORDS_EN.any {
                title.contains(it, ignoreCase = true) ||
                    body.contains(it, ignoreCase = true)
            }
        }

        /**
         * タスクカードらしい通知かどうか。
         * v3.7.1 では SpeechListener 側の自動消去ガードとして導入し、
         * v3.7.2 で分類の一元化のためこちらへ移した（仕様書 §55）。
         * ブラウザ／ステータスの分類に一致しない実行中・完了カードを
         * 取りこぼさないための判定。
         *
         * v3.9.19（subtask 936、933 の再調査 §1.6／§6.1 の是正）:
         * 従来は語の一致だけでカード扱いにしていたため、「リクエスト」
         * 「Completed」等の語を含むだけの通常のチャット返信まで
         * KIND_UNKNOWN_TASK に落ち、未読（紫）・吹き出し・対応待ち
         * 判定ごと捨てられていた。是正後は語の一致に加えて
         * 「カードらしい構造」を必須にする。判定対象の文面（本文、
         * 空の場合だけタイトル。isStatusNotification と同じ優先
         * 順位）が STATUS_TEXT_MAX_CHARS 字以内の短文であること。
         * 状態カードは短い状態文の形で届くという、ブラウザ／
         * ステータス分類の短文ゲートと同じ前提に揃えた。長文は語を
         * 含んでいてもカード扱いせず、通常メッセージ（KIND_NORMAL）
         * として未読・吹き出しへ流す。
         * なお、タイトルに「ブラウザ／Browser」を含むカードと
         * ブラウザ完了ヘッダー（isBrowserSuccess）は本判定より前に
         * 振り分け済みのため、ここで長さで落としても状態カードの
         * 取りこぼしにはならない。
         */
        fun looksLikeTaskCard(title: String, body: String): Boolean {
            if (!containsTaskCardWord(title, body)) return false
            val text = (if (body.isNotBlank()) body else title)
                .replace('\n', ' ').trim()
            return text.length <= STATUS_TEXT_MAX_CHARS
        }

        /**
         * v3.7.2: 通知の4状態分類（仕様書 §55）。判定順は従来どおり
         * ブラウザ→ステータス→（タスクらしい語があれば）UNKNOWN_TASK
         * →通常。投稿イベント・存在確認・削除イベントのすべてが
         * この関数に一元化され、判定の食い違いを防ぐ。
         * （訂正: v3.7.2 時点で実際に一元化されていたのは投稿経路だけで、
         * 存在確認・削除経路には isBrowserNotification／
         * isStatusNotification の独立判定が残っていた。v3.7.3 で
         * SpeechListener の走査（scanActiveStateCards）と削除分岐も
         * 本関数ベースに統一し、全経路の一元化が完了した。仕様書 §56）
         * 注意: UNKNOWN_TASK は「現状態を壊さない」ための分類であり、
         * Completed／Failed のカードが来ても作業中状態を ON にはしない。
         * v3.8.1: 判定順の先頭に特殊タグを追加した（仕様書 §58、
         * P1-2）。v3.8 では特殊タグの解析がサービス側の処理内に
         * あり、分類が先に UNKNOWN_TASK／BROWSER へ振り分けた通知は
         * 特殊タグ処理へ届かなかった（開始だけ通って終了が落ちると
         * 承認印が残る）。有効な文頭タグは文面分類より先に判定し、
         * 投稿・存在確認・削除の全経路でこの分類を共有する。
         * v3.9.19: UNKNOWN_TASK の条件を「語の一致＋短文の構造」へ
         * 変更した（subtask 936。looksLikeTaskCard のコメント参照）。
         * 語を含むだけの長文は KIND_NORMAL に落ちる。
         */
        fun classifyNotification(title: String, body: String): Int {
            // 文頭タグとダウンロード通知はサービス側と同じ入口で判定する。
            if (parseNotificationSpecial(title, body) != null) return KIND_SPECIAL
            // v3.9.22 (subtask 988): ブラウザ対応必須は汎用のブラウザ
            // カード判定より前に置く専用カテゴリ（タイトルに Browser が
            // あるだけでも通る isBrowserNotification へ先に渡すと、青の
            // 作業中として拾ってしまうため）。
            if (isBrowserActionRequired(title, body)) return KIND_BROWSER_ACTION
            if (isBrowserSuccess(title, body)) return KIND_BROWSER_COMPLETED
            // v3.9.22 (subtask 989): 失敗・キャンセル・タイムアウトは
            // ブラウザカード（作業中）として拾わず、対応必須の解除
            // 信号専用の分類にする
            if (isBrowserFailure(title, body)) return KIND_BROWSER_FAILED
            if (isBrowserNotification(title, body)) return KIND_BROWSER
            if (isStatusNotification(title, body)) return KIND_WORKING
            if (looksLikeTaskCard(title, body)) return KIND_UNKNOWN_TASK
            return KIND_NORMAL
        }

        /** v3.7.2: 分類結果のログ用名称（診断ログのメタデータ）。 */
        fun kindName(kind: Int): String = when (kind) {
            KIND_BROWSER -> "browser"
            KIND_BROWSER_COMPLETED -> "browser_completed"
            KIND_BROWSER_ACTION -> "browser_action"
            KIND_BROWSER_FAILED -> "browser_failed"
            KIND_WORKING -> "working"
            KIND_UNKNOWN_TASK -> "unknown_task"
            KIND_SPECIAL -> "special"
            else -> "normal"
        }

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 抑制中（対象アプリ前面のため一時的に非表示）かどうか。設定画面の状態表示用。 */
        @Volatile
        var isSuppressed: Boolean = false
            private set

        /** 本体ウィンドウが画面に出ているか（フェードアウト中は false として扱う）。 */
        @Volatile
        var isOverlayShown: Boolean = false
            private set

        @Volatile
        var pendingApprovalIds: List<String> = emptyList()
            private set

        /** v3.9.22: 設定画面の解除一覧用（ブラウザ対応必須の要求ID）。 */
        @Volatile
        var pendingBrowserActionIds: List<String> = emptyList()
            private set

        /**
         * v3.9.22 レビュー修正（subtask 1076）: 手動解除は対象の種別
         * （承認／ブラウザ対応必須）も一緒に渡す。同じ要求IDが両種別に
         * ある場合でも、選んだ側だけが解除される。
         */
        fun clearLocalApproval(
            context: Context, id: String, browserAction: Boolean = false
        ) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_CLEAR_LOCAL_APPROVAL
                putExtra(EXTRA_APPROVAL_ID, id)
                putExtra(
                    EXTRA_CLEAR_KIND,
                    if (browserAction) CLEAR_KIND_BROWSER_ACTION
                    else CLEAR_KIND_APPROVAL
                )
            }
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to clear approval display", e)
            }
        }

        /**
         * v3.9.22 レビュー修正（subtask 1076）: リスナー再接続時に
         * 残っていた対応必須通知を、再生演出なしで状態だけ復元する。
         * v3.9.22 再レビュー修正（subtask 1079）: 通知の投稿時刻も渡し、
         * サービス側で解決済みの墓標と時系列照合できるようにする。
         */
        fun notifyBrowserActionRestored(
            context: Context, requestId: String, taskId: String?,
            postTimeMs: Long = 0L,
            // v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
            // 復元元の通知のキー（回の同一性判定用）
            notificationKey: String? = null
        ) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_BROWSER_ACTION_RESTORED
                putExtra(EXTRA_REQUEST_ID, requestId)
                if (taskId != null) putExtra(EXTRA_TASK_ID, taskId)
                if (postTimeMs > 0L) putExtra(EXTRA_POST_TIME, postTimeMs)
                if (notificationKey != null) {
                    putExtra(EXTRA_NOTIFICATION_KEY, notificationKey)
                }
            }
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to restore browser action", e)
            }
        }

        /**
         * v3.9.22 レビュー7回目修正（subtask 1111、P1-2・988/989）:
         * 対応必須の開始通知が削除されたことをサービスへ伝える。
         * 同じ通知枠（キー）が別の回に再利用された場合に、キーと
         * 投稿時刻だけでは「同じ通知の更新」と区別できないため、
         * 削除→再投稿という事実を回の区切りとして記録させる。
         * v3.9.22 レビュー9回目修正（subtask 1124、P1・988/989）:
         * 削除された版の投稿時刻（postTimeMs）も渡す。サービス側
         * はこの時刻より新しい投稿だけを再投稿として扱い、削除
         * 前に取得した古い版の復元では記録を消費しない。
         */
        fun notifyBrowserActionNotificationRemoved(
            context: Context, notificationKey: String,
            postTimeMs: Long = 0L
        ) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_BROWSER_ACTION_KEY_REMOVED
                putExtra(EXTRA_NOTIFICATION_KEY, notificationKey)
                if (postTimeMs > 0L) putExtra(EXTRA_POST_TIME, postTimeMs)
            }
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w(
                    "MascotService",
                    "Unable to note browser action removal", e
                )
            }
        }

        /**
         * v3.9.22 レビュー修正（subtask 1076）: リスナー再接続時に
         * 残っていた明示的な終了タグを照合して解除する。
         * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）: 終了
         * タグ通知の投稿時刻も渡す（その時刻より後に始まった要求は
         * サービス側で解除しない）。
         */
        fun notifyBrowserActionEndTag(
            context: Context, requestId: String, taskId: String?,
            postTimeMs: Long = 0L
        ) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_BROWSER_ACTION_END_TAG
                putExtra(EXTRA_REQUEST_ID, requestId)
                if (taskId != null) putExtra(EXTRA_TASK_ID, taskId)
                if (postTimeMs > 0L) putExtra(EXTRA_POST_TIME, postTimeMs)
            }
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to apply browser action end tag", e)
            }
        }

        /**
         * v2.4 機能2: 通知を自動消去してよい状態かどうか（SpeechListener が判定に使う）。
         * 顕現中のみ true。退避中・抑制中・停止中は false（消去しない）。
         */
        fun shouldAutoDismiss(context: Context): Boolean =
            isRunning && isOverlayShown && !isSuppressed && !Prefs.isHidden(context)

        fun start(context: Context) {
            Prefs.setResidentEnabled(context, true)
            // 設定画面からの明示的な開始は「表示する」操作なので、退避状態も解除する
            Prefs.setHidden(context, false)
            launchResident(context)
            // v3.9.19: 明示的な開始操作のついでに通知リスナーの
            // 健全性も確認する（subtask 936）。未接続なら再バインド
            // を要求する（本体の起動時チェックと同じ入口）。
            SpeechListener.ensureListenerConnection(context)
        }

        /** APK 更新や端末の再起動後は保存されている退避状態を引き継ぐ。 */
        fun restoreResident(context: Context) {
            if (Prefs.isResidentEnabled(context)) launchResident(context)
        }

        private fun launchResident(context: Context) {
            try {
                context.startForegroundService(Intent(context, MascotService::class.java))
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to start resident service", e)
            }
        }

        fun stop(context: Context) {
            Prefs.setResidentEnabled(context, false)
            Prefs.setHidden(context, false)
            try {
                context.getSystemService(NotificationManager::class.java)
                    ?.cancel(NOTIF_RECALL_ID)
            } catch (_: Exception) {
            }
            try {
                context.stopService(Intent(context, MascotService::class.java))
            } catch (_: Exception) {
            }
        }

        /** 退避する（サービスは生かしたままオーバーレイだけ消す）。 */
        fun hide(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply { action = ACTION_HIDE }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /** 退避中なら再表示する。サービスが止まっていれば開始する。 */
        fun show(context: Context) {
            if (!isRunning) {
                start(context)
                return
            }
            val intent = Intent(context, MascotService::class.java).apply { action = ACTION_SHOW }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /** 保存位置を消去し、表示中ならその場で右下へ戻す。 */
        fun resetPosition(context: Context) {
            if (!isRunning) {
                Prefs.setCornerId(context, Prefs.homeCorner(context))
                return
            }
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_RESET_POSITION
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun notifyIntercomSettingsChanged(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).setAction(ACTION_REFRESH_INTERCOM)
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to refresh intercom settings", e)
            }
        }

        fun notifyGlowRelaySettingsChanged(context: Context) {
            if (!isRunning) {
                // v4.0.5 P2-4: サービス停止中に設定が変わったら
                // 保持中の宛先を消す。古い宛先へ送らない。
                RelayCredentials.activeGlowConfig = null
                RelayCredentials.drainGlowConfig = null
                return
            }
            val intent = Intent(context, MascotService::class.java).setAction(ACTION_REFRESH_GLOW_RELAY)
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to refresh glow relay settings", e)
            }
        }

        /** 設定画面の「声を一時停止」スイッチから (sub 4845)。 */
        fun setVoiceManualPaused(context: Context, paused: Boolean) {
            // サービス停止中でも希望は保存し、次回開始時に効かせる。
            Prefs.setVoiceManualPaused(context, paused)
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java)
                .setAction(ACTION_VOICE_PAUSE_TOGGLE)
                .putExtra(EXTRA_VOICE_PAUSED, paused)
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to set voice pause", e)
            }
        }

        /** v3.9.80 (sub 3352): 設定画面で音声自動再生トグルが変わったことを伝える。 */
        fun notifyVoiceAutoplayChanged(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java)
                .setAction(ACTION_REFRESH_VOICE_AUTOPLAY)
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to refresh voice autoplay settings", e)
            }
        }

        fun notifySizeChanged(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_UPDATE_SIZE
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        // v3.9.63 (sub 2206): 仮置きの吹き出し操作設定を常駐サービスへ通知する。
        fun notifyBubbleTouchChanged(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_REFRESH_BUBBLE_TOUCH
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /** v3.6.1: 設定画面で「上部の半透明化」トグルが変わったことを伝える。 */
        fun notifyTopFadeChanged(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_REFRESH_TOP_FADE
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /** v3.7.0: 設定画面で「画面のボタン等を避ける」トグルが変わったことを伝える。 */
        fun notifyAvoidanceChanged(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_REFRESH_AVOIDANCE
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /**
         * v3.7.0: ユーザー補助サービス（ScreenAvoidanceService）が
         * システム設定で有効化されているか（設定画面の状態表示用）。
         * Settings.Secure の有効サービス一覧に自コンポーネントが
         * 含まれているかで判定する。
         */
        fun isAvoidanceServiceEnabled(context: Context): Boolean {
            return try {
                val flat = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val expected = "${context.packageName}/" +
                    ScreenAvoidanceService::class.java.name
                flat.split(':').any { it.equals(expected, ignoreCase = true) }
            } catch (_: Exception) {
                false
            }
        }

        /**
         * 通知テキストを吹き出し表示のためにサービスへ渡す。
         * ★v2.1: 常駐が無効（完全停止中）の場合はサービスを起動しない（勝手な復活の防止）。
         * 退避中の扱い（再表示しない）はサービス側 handleSpeech で担保する。
         */
        /** テスト表示など、分類を伴わない呼び出し用（内部で分類する）。 */
        fun showSpeech(context: Context, title: String, body: String) {
            showSpeech(context, title, body, classifyNotification(title, body))
        }

        /**
         * v3.7.2: 分類結果（KIND_*）付きで通知テキストをサービスへ渡す。
         * SpeechListener が投稿時に classifyNotification で分類し、
         * その結果を extra で伝える（仕様書 §55）。サービス側は
         * UNKNOWN_TASK を状態・吹き出しのどちらにも触れずに捨てる。
         */
        fun showSpeech(
            context: Context, title: String, body: String, kind: Int,
            taskId: String? = null, postTimeMs: Long = 0L,
            // v3.9.22 レビュー6回目修正（subtask 1103、P1・988/989）:
            // 元通知のキー（回の同一性判定用）
            notificationKey: String? = null,
            // v3.9.27 レビュー修正（subtask 1264、P2-2）: 分類に
            // 使った文面が表示本文と別の場合の分類専用文面
            classifyBody: String? = null,
            // v3.9.76 (sub 3295): 通知タップ時の飛び先。吹き出し
            // タップでそのメッセージのチャットへ行くために運ぶ
            contentIntent: PendingIntent? = null
        ) {
            if (!Prefs.isResidentEnabled(context)) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_SHOW_SPEECH
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_BODY, body)
                putExtra(EXTRA_KIND, kind)
                if (classifyBody != null) putExtra(EXTRA_CLASSIFY_BODY, classifyBody)
                if (contentIntent != null) {
                    putExtra(EXTRA_CONTENT_INTENT, contentIntent)
                }
                // v3.9.22 (subtask 988): ブラウザ対応必須の要求をタスクへ
                // ひもづけるため、通知から読めたタスクIDも渡す
                if (taskId != null) putExtra(EXTRA_TASK_ID, taskId)
                // v3.9.22 レビュー4回目修正（subtask 1092、P1・988）:
                // 元通知の投稿時刻も渡す。ライブ登録でも開始時刻が
                // 投稿時刻になり、再接続の走査と同じ時系列で照合できる
                if (postTimeMs > 0L) putExtra(EXTRA_POST_TIME, postTimeMs)
                if (notificationKey != null) {
                    putExtra(EXTRA_NOTIFICATION_KEY, notificationKey)
                }
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // バックグラウンド開始制限などで失敗した場合は諦める
            }
        }

        /** 対象アプリの通知が削除されたことをサービスへ伝える（作業中表示の解除用）。 */
        fun notifyNotificationRemoved(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_NOTIFICATION_REMOVED
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /**
         * v3.6.4: ステータス通知が消え、他のステータス通知も残っていない
         * ことを伝える（作業中状態だけの解除用。種別ごとの独立解除）。
         */
        fun notifyWorkingRemoved(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_WORKING_REMOVED
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /**
         * v3.6.4: ブラウザカードが消え、他のブラウザカードも残っていない
         * ことを伝える（ブラウザ状態だけの解除用。種別ごとの独立解除）。
         */
        fun notifyBrowserRemoved(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_BROWSER_REMOVED
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /** null は残存状況が未確定、空文字は実行中カードが残っていないことを表す。
         *  v3.9.6: taskKey は既読化（subtask 666）の照合キー。 */
        /**
         * v3.9.22 (subtask 989): 同じタスクの失敗・再開が確認できたため、
         * そのタスクのブラウザ対応必須を解除する（完了演出は出さない）。
         * taskKey は完了通知と同じ形式（"task:<pkg>:<タスクID>"）。
         * v3.9.22 再々レビュー修正（subtask 1084、P1・988/989）:
         * postTimeMs は解決通知の投稿時刻。渡された場合、サービス側
         * ではその時刻より後に始まった要求を解除しない。
         * v3.9.22 レビュー4回目修正（subtask 1092、P1/P2・989）:
         * ライブ経路（失敗・再開・完了の重複時）でも投稿時刻を渡す
         * ようにした。省略時は現在時刻で従来どおり解除する。
         */
        fun notifyBrowserActionResolved(
            context: Context, taskKey: String, postTimeMs: Long = 0L
        ) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_BROWSER_ACTION_RESOLVED
                putExtra(EXTRA_TASK_KEY, taskKey)
                if (postTimeMs > 0L) putExtra(EXTRA_POST_TIME, postTimeMs)
            }
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to deliver browser action resolution", e)
            }
        }

        /**
         * v3.9.22 レビュー4回目修正（subtask 1092、P2・989）:
         * postTimeMs は完了通知の投稿時刻。サービス側の要求解除は
         * この時刻で照合する（投稿後に始まった要求を巻き込まない）。
         * 省略時は従来どおり処理時刻で照合する。
         */
        fun notifyBrowserCompleted(
            context: Context, remainingBrowserText: String?, taskKey: String? = null,
            postTimeMs: Long = 0L
        ) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_BROWSER_COMPLETED
                if (remainingBrowserText != null) putExtra(EXTRA_BROWSER_TEXT, remainingBrowserText)
                if (taskKey != null) putExtra(EXTRA_TASK_KEY, taskKey)
                if (postTimeMs > 0L) putExtra(EXTRA_POST_TIME, postTimeMs)
            }
            try {
                context.startService(intent)
            } catch (e: RuntimeException) {
                Log.w("MascotService", "Unable to deliver browser completion", e)
            }
        }

        /**
         * v2.4.2: アクティブ通知の中に処理中系の通知が存在することをサービスへ伝える
         * （存在ベースの維持）。SpeechListener がリスナー接続時と通知削除時に確認し、
         * 残っている場合に呼ぶ。サービス側では作業中状態を最新化し、解除タイマーを
         * 張り直す（作業中表示が長作業の途中で消えないようにする）。
         */
        fun notifyWorkingAlive(context: Context) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_WORKING_ALIVE
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /**
         * v3.0: アクティブ通知の中にブラウザカードが存在することをサービスへ
         * 伝える（存在ベースの維持。作業中の notifyWorkingAlive と対）。
         * SpeechListener がリスナー接続時と通知削除時に確認し、残っている場合に
         * アクション文とともに呼ぶ。サービス側ではブラウザ状態を最新化し、
         * 解除タイマーを張り直す。
         */
        fun notifyBrowserAlive(context: Context, actionText: String) {
            if (!isRunning) return
            val intent = Intent(context, MascotService::class.java).apply {
                action = ACTION_BROWSER_ALIVE
                putExtra(EXTRA_BROWSER_TEXT, actionText)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        // （v2.6: 診断トグルの通知・透明度チェーン読み出しは診断セクションと共に削除した）

    }
}
