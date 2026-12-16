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
    class Config(val url: URL, val key: String)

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
            Config(url, contents.getString("key"))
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
        val ciphertext = cipher.doFinal(contents.toString().toByteArray(Charsets.UTF_8))
        val envelope = JSONObject()
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
        prefs(context).edit().putString(purpose.name, envelope.toString()).commit()
    } catch (e: Exception) {
        Log.w("RelayCredentials", "Unable to save relay settings: ${e.javaClass.simpleName}")
        false
    }

    @Synchronized
    fun clear(context: Context, purpose: Purpose): Boolean =
        prefs(context).edit().remove(purpose.name).commit()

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
