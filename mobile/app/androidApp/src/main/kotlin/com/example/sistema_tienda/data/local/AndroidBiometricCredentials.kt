package com.example.sistema_tienda.data.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.example.sistema_tienda.erp.BiometricCredentials
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The key requires a strong biometric for each encrypt/decrypt operation. No plaintext on disk. */
class AndroidBiometricCredentials(private val activity: FragmentActivity, private val local: UserPreferencesManager) : BiometricCredentials {
    private val alias = "erp_elevation_credential"
    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    override fun available() = BiometricManager.from(activity).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    override fun enabled() = local.read("biometric_cipher") != null && keyStore().containsAlias(alias)
    override fun clear() {
        local.write("biometric_cipher", null)
        local.write("biometric_iv", null)
        local.write("biometric_identity", null)
        keyStore().deleteEntry(alias)
    }
    private fun identity() = local.read("server_v2").orEmpty() + "\n" + local.read("session_v2")?.let {
        com.google.gson.JsonParser.parseString(it).asJsonObject.getAsJsonObject("login").getAsJsonObject("user").get("id").asString
    }.orEmpty()
    override suspend fun save(password: String) {
        clear()
        try {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true).build())
            val key = generator.generateKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            val unlocked = authenticate(cipher)
            val bytes = password.toByteArray(Charsets.UTF_8)
            try {
                local.write("biometric_iv", Base64.encodeToString(unlocked.iv, Base64.NO_WRAP))
                local.write("biometric_identity", identity())
                local.write("biometric_cipher", Base64.encodeToString(unlocked.doFinal(bytes), Base64.NO_WRAP))
            } finally { bytes.fill(0) }
        } catch (e: Exception) { clear(); throw e }
    }
    override suspend fun unlock(): String {
        check(local.read("biometric_identity") == identity()) { "Activa nuevamente la huella en tu perfil" }
        try {
            val key = keyStore().getKey(alias, null) as SecretKey
            val iv = Base64.decode(local.read("biometric_iv"), Base64.NO_WRAP)
            val encrypted = Base64.decode(local.read("biometric_cipher"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }
            val bytes = authenticate(cipher).doFinal(encrypted)
            return try { String(bytes, Charsets.UTF_8) } finally { bytes.fill(0) }
        } catch (e: java.security.GeneralSecurityException) { clear(); throw IllegalStateException("Confirma con tu contraseña y vuelve a activar la huella", e) }
    }
    private suspend fun authenticate(cipher: Cipher): Cipher = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            lateinit var prompt: BiometricPrompt
            prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (continuation.isActive) {
                        val unlocked = result.cryptoObject?.cipher
                        if (unlocked != null) continuation.resume(unlocked)
                        else continuation.resumeWithException(IllegalStateException("No se pudo confirmar la huella"))
                    }
                }
                override fun onAuthenticationFailed() {
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Confirma con tu contraseña para continuar"))
                    prompt.cancelAuthentication()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Usa tu contraseña para continuar"))
                }
            })
            continuation.invokeOnCancellation { prompt.cancelAuthentication() }
            prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle("Confirma tu identidad")
                .setSubtitle("Usa tu huella digital")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                .setNegativeButtonText("Usar contraseña").build(), BiometricPrompt.CryptoObject(cipher))
        }
    }
}
