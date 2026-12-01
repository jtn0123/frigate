package com.jtn.frigateviewer.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class StorageState { READY, TEMPORARY, UNREADABLE }

/** Aborts a DataStore edit before any replacement preferences can be committed. */
class StorageFailure(val state: StorageState) : IOException("Saved session: ${state.name}")

/**
 * Encrypts the saved JWT with AES-GCM, so a copy of the app's files alone
 * does not give a working session. On a phone the key stays in the Android
 * Keystore ([androidKeystore]).
 *
 * The key is looked up, or made, once and kept, rather than on every read of
 * the settings. A Keystore that fails, as some phones' do after an update or
 * while locked, reports a storage failure without replacing the credential, and the
 * key is looked up again next time.
 */
class TokenCipher(private val deleteKey: () -> Unit = {}, private val loadKey: () -> SecretKey) {
    /** Only called when the user chooses to replace the saved session. */
    fun regenerate() = keystore {
        synchronized(lock) {
            cached = null
            deleteKey()
            cached = loadKey()
        }
    }

    @Volatile private var cached: SecretKey? = null
    private val lock = Any()

    /** The key, from [loadKey] the first time only; two callers at once still load it once. */
    private fun key(): SecretKey = cached ?: synchronized(lock) { cached ?: loadKey().also { cached = it } }

    /** [token] encrypted, or [StorageFailure] when the Keystore cannot encrypt it. */
    fun encrypt(token: String): String {
        if (token.isEmpty()) return ""
        return keystore {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
            PREFIX + Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(token.toByteArray()))
        }
    }

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    /** Non-session callers can treat an unreadable value as unavailable. */
    fun decrypt(stored: String): String? = try {
        readToken(stored)
    } catch (_: StorageFailure) {
        null
    }

    /** A legacy plaintext token, or the decrypted token with an explicit failure reason. */
    fun readToken(stored: String): String {
        if (!isEncrypted(stored)) return stored
        val bytes = try {
            Base64.getDecoder().decode(stored.removePrefix(PREFIX))
        } catch (_: IllegalArgumentException) {
            throw StorageFailure(StorageState.UNREADABLE)
        }
        if (bytes.size <= IV_BYTES) throw StorageFailure(StorageState.UNREADABLE)
        return keystore {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            }
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES))
        }
    }

    private inline fun <T> keystore(block: () -> T): T = try {
        block()
    } catch (_: AEADBadTagException) {
        throw StorageFailure(StorageState.UNREADABLE)
    } catch (_: KeyPermanentlyInvalidatedException) {
        cached = null
        throw StorageFailure(StorageState.UNREADABLE)
    } catch (_: GeneralSecurityException) {
        unavailable()
    } catch (_: ProviderException) {
        unavailable()
    } catch (_: IllegalStateException) {
        unavailable()
    } catch (_: IOException) {
        unavailable()
    }

    private fun unavailable(): Nothing {
        cached = null
        throw StorageFailure(StorageState.TEMPORARY)
    }

    companion object {
        private const val PREFIX = "v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val KEY_ALIAS = "frigate_token"
        private const val KEY_BITS = 256

        /** Across ciphers too, so the key is never made twice, each replacing the other's. */
        private val keystoreLock = Any()

        /** A cipher whose key is created in, and never leaves, the Android Keystore. */
        private fun androidCipher(alias: String) = TokenCipher(
            deleteKey = { synchronized(keystoreLock) { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) } },
            loadKey = { synchronized(keystoreLock) { keystoreKey(alias) } },
        )

        private val legacy by lazy { androidCipher(KEY_ALIAS) }
        val spareSession by lazy { androidCipher("frigate_session_spare") }
        val recoveredSession by lazy { androidCipher("frigate_session") }
        fun androidKeystore() = legacy

        private fun keystoreKey(alias: String): SecretKey {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            return (keyStore.getKey(alias, null) as? SecretKey) ?: KeyGenerator
                .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply {
                    init(
                        KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(KEY_BITS)
                            .build(),
                    )
                }
                .generateKey()
        }
    }
}
