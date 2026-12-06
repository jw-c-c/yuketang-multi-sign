package cn.yuketang.multisign

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecureStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readAccountsBlob(): String? {
        val encrypted = prefs.getString(KEY_ACCOUNTS, null) ?: return null
        return decrypt(encrypted)
    }

    fun writeAccountsBlob(plain: String) {
        check(prefs.edit().putString(KEY_ACCOUNTS, encrypt(plain)).commit()) {
            "Could not persist encrypted account data"
        }
    }

    fun checkOnLaunch(): Boolean = prefs.getBoolean(KEY_CHECK_ON_LAUNCH, true)

    fun setCheckOnLaunch(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CHECK_ON_LAUNCH, enabled).apply()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        val packed = ByteArray(1 + cipher.iv.size + ciphertext.size)
        packed[0] = FORMAT_VERSION
        cipher.iv.copyInto(packed, destinationOffset = 1)
        ciphertext.copyInto(packed, destinationOffset = 1 + cipher.iv.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val packed = Base64.decode(encoded, Base64.NO_WRAP)
        require(packed.isNotEmpty() && packed[0] == FORMAT_VERSION) { "Unsupported secure store format" }
        require(packed.size > 1 + IV_SIZE) { "Invalid secure store payload" }
        val iv = packed.copyOfRange(1, 1 + IV_SIZE)
        val ciphertext = packed.copyOfRange(1 + IV_SIZE, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private companion object {
        const val PREFS_NAME = "secure_accounts"
        const val KEY_ACCOUNTS = "accounts_v1"
        const val KEY_CHECK_ON_LAUNCH = "auto_login_on_launch" // Preserve the existing on/off preference.
        const val KEY_ALIAS = "yuketang_multi_accounts_key"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT_VERSION: Byte = 1
        const val IV_SIZE = 12
    }
}

