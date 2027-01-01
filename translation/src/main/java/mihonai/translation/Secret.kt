package mihonai.translation

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 加密一小段文字（雲端 API 的金鑰）再存進設定。加密用的鑰匙放在 Android Keystore，拿不出這支手機：
 * 設定檔被備份、複製到別支手機，金鑰也解不開，到時候要重新輸入。
 */
internal object Secret {
    private const val TAG = "MihonAI"
    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "mihonai_secret"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        val spec = KeyGenParameterSpec.Builder(ALIAS, purposes)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply { init(spec) }.generateKey()
    }

    /** 加密不了（這支手機的 Keystore 有問題）回傳 null：寧可不存，也不存沒加密的。 */
    fun seal(text: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        Base64.encodeToString(cipher.iv + cipher.doFinal(text.toByteArray()), Base64.NO_WRAP)
    } catch (e: GeneralSecurityException) {
        Log.w(TAG, "Cannot protect the secret", e)
        null
    } catch (e: ProviderException) {
        // Keystore 自己出錯時丟的是這個，不是上面那一種
        Log.w(TAG, "Cannot protect the secret", e)
        null
    } catch (e: IOException) {
        Log.w(TAG, "Cannot protect the secret", e)
        null
    }

    /** 解不開（換了手機、存檔壞了）就當作沒有。 */
    fun open(sealed: String?): String {
        if (sealed.isNullOrEmpty()) return ""
        return try {
            val bytes = Base64.decode(sealed, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES).toString(Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "Cannot read the secret", e)
            ""
        } catch (e: ProviderException) {
            Log.w(TAG, "Cannot read the secret", e)
            ""
        } catch (e: IOException) {
            Log.w(TAG, "Cannot read the secret", e)
            ""
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Cannot read the secret", e)
            ""
        }
    }
}
