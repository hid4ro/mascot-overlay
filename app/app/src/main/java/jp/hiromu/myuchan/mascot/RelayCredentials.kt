package jp.hiromu.myuchan.mascot

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 宛先と鍵をまとめて暗号化する。保存ファイルは端末のバックアップ対象外。 */
internal object RelayCredentials {
    private const val FILE = "relay_credentials"
    private const val KEY_ALIAS = "myuchan_relay_credentials"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    enum class Purpose { GLOW, INTERCOM }

    /**
     * url は主中継の .../state。standbyUrl は予備中継の .../state
     * （任意、sub3770）。鍵は主と共用する。autoFailover=false は
     * 手動固定で、url の宛先だけを使う（手動切替はこの形で残す）。
     * 旧形式（standby_url / auto_failover なし）は standbyUrl=null、
     * autoFailover=true として読める。
     * standbyOptOut=true は「予備URL欄を空にして保存した」明示の
     * オプトアウトで、既知ペアの自動補完をしない（v4.0.5 P3）。
     * 旧形式にはこの印が無いため、移行時の補完は従来どおり効く。
     */
    class Config(
        val url: URL,
        val key: String,
        val standbyUrl: URL? = null,
        val autoFailover: Boolean = true,
        val standbyOptOut: Boolean = false
    ) {
        /** 予備だけを宛先にした設定。自動切替オフ・未設定・
         *  オプトアウト・主と同URLなら null（同URLでは切替も
         *  drain も意味が無く、両 pass が同じ一覧を二重に捌く）。
         *  戻り値自体は手動固定扱いにして再正規化で主へ戻らない
         *  ようにする。 */
        fun standbyConfig(): Config? =
            if (!autoFailover || standbyOptOut) null
            else standbyUrl
                ?.takeIf { it.toExternalForm() != url.toExternalForm() }
                ?.let { Config(it, key, null, false) }

        /** 接頭辞つき宛先でも通る API URL 組み立て。 */
        fun resolve(apiPath: String): URL =
            RelayFallbackLogic.resolve(url, apiPath)

        /**
         * 既知ペアの補完と手動切替状態からの移行（sub3770）。
         * GLOW 設定専用（v4.0.5 レビュー P1-5）。インカム記録の
         * 設定（INTERCOM）は切替対象外で、宛先を手動で予備ホストに
         * 変えていても読み取りのたびに主へ組み替えない。
         * - 主が既知の主で予備未設定: 既知の予備を補う。
         * - 宛先が既知の予備で予備未設定: 手動で予備へ切り替えた
         *   状態とみなし、主=既知の主・予備=現在の宛先へ組み替える。
         *   これで手動切替した端末も更新だけで自動切替へ移る。
         * - それ以外（自前中継など）や手動固定・オプトアウトでは
         *   何もしない。鍵を未知のホストへ送らないため。
         */
        fun normalized(purpose: Purpose): Config {
            if (purpose != Purpose.GLOW) return this
            if (!autoFailover || standbyOptOut || standbyUrl != null) {
                return this
            }
            return when (url.host) {
                RelayFallbackLogic.KNOWN_PRIMARY_HOST -> Config(
                    url, key,
                    httpsUrl(RelayFallbackLogic.KNOWN_STANDBY_STATE_URL),
                    true
                )
                RelayFallbackLogic.KNOWN_STANDBY_HOST -> Config(
                    httpsUrl(RelayFallbackLogic.KNOWN_PRIMARY_STATE_URL)
                        ?: url,
                    key, url, true
                )
                else -> this
            }
        }
    }

    /**
     * 現在使っている宛先（主／予備）の共有。MascotService が
     * 切替のたびに書き、通知送信（NotificationVoiceRelay）が読む。
     * drainGlowConfig は主へ戻った直後・起動直後に予備の残りを
     * 捌く間だけ立つ予備宛先。null の間は保存済み設定を使う。
     */
    @Volatile
    var activeGlowConfig: Config? = null

    @Volatile
    var drainGlowConfig: Config? = null

    fun httpsUrl(value: String): URL? = try {
        val uri = URI(value.trim())
        if (uri.scheme.equals("https", ignoreCase = true) && uri.host != null &&
            uri.rawUserInfo == null && uri.rawFragment == null
        ) uri.toURL() else null
    } catch (_: Exception) {
        null
    }

    fun validKey(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '!'..'~' }

    // 中継の設定が保存されているかだけを見る（復号しない）。
    fun hasSavedGlow(context: Context): Boolean = prefs(context).contains(Purpose.GLOW.name)

    @Synchronized
    fun read(context: Context, purpose: Purpose): Config? {
        val encrypted = prefs(context).getString(purpose.name, null) ?: return null
        return try {
            val envelope = JSONObject(encrypted)
            val key = keyStore().getKey(KEY_ALIAS, null) as? SecretKey ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(purpose.name.toByteArray(Charsets.UTF_8))
            val contents = JSONObject(cipher.doFinal(
                Base64.decode(envelope.getString("ciphertext"), Base64.NO_WRAP)
            ).toString(Charsets.UTF_8))
            val url = httpsUrl(contents.getString("url")) ?: return null
            val standbyUrl = contents.optString("standby_url")
                .takeIf { it.isNotEmpty() }?.let { httpsUrl(it) }
            Config(
                url, contents.getString("key"), standbyUrl,
                contents.optBoolean("auto_failover", true),
                contents.optBoolean("standby_opt_out", false)
            ).normalized(purpose)
        } catch (e: Exception) {
            Log.w("RelayCredentials", "Unable to read relay settings: ${e.javaClass.simpleName}")
            null
        }
    }

    @Synchronized
    fun save(context: Context, purpose: Purpose, config: Config): Boolean = try {
        val key = keyStore().getKey(KEY_ALIAS, null) as? SecretKey ?: createKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(purpose.name.toByteArray(Charsets.UTF_8))
        val contents = JSONObject().put("url", config.url.toExternalForm()).put("key", config.key)
        config.standbyUrl?.let { contents.put("standby_url", it.toExternalForm()) }
        contents.put("auto_failover", config.autoFailover)
        contents.put("standby_opt_out", config.standbyOptOut)
        val ciphertext = cipher.doFinal(contents.toString().toByteArray(Charsets.UTF_8))
        val envelope = JSONObject()
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
        val saved = prefs(context).edit()
            .putString(purpose.name, envelope.toString()).commit()
        if (saved && purpose == Purpose.GLOW) {
            DeviceTts.shutdown(context)
            // v4.0.5 P2-4: 保存済み設定と合わない保持中の宛先は
            // その場で落とす。サービスが動いていなくても、消した・
            // 替えたはずの宛先へ鍵と通知本文を送らない。サービス
            // 側の再読込で正しい宛先が入り直す。
            val normalized = config.normalized(purpose)
            if (!RelayFallbackLogic.isActiveConfigCurrent(
                    normalized.url.toExternalForm(), normalized.key,
                    normalized.standbyUrl?.toExternalForm(),
                    activeGlowConfig?.url?.toExternalForm(),
                    activeGlowConfig?.key
                )
            ) {
                activeGlowConfig = null
                drainGlowConfig = null
            }
        }
        saved
    } catch (e: Exception) {
        Log.w("RelayCredentials", "Unable to save relay settings: ${e.javaClass.simpleName}")
        false
    }

    @Synchronized
    fun clear(context: Context, purpose: Purpose): Boolean {
        val cleared = prefs(context).edit().remove(purpose.name).commit()
        if (cleared && purpose == Purpose.GLOW) {
            // v4.0.5 P2-4: 設定を消したら保持中の宛先も消す。
            activeGlowConfig = null
            drainGlowConfig = null
        }
        return cleared
    }

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun createKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
}
