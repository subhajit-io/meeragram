package com.meeragram.app

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object BiometricHelper {
    private const val KEY_ALIAS = "meeragram_bio_aes"
    private const val PREFS = "meeragram_bio"

    fun isAvailable(context: Context): Boolean {
        val mgr = BiometricManager.from(context)
        return mgr.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }

    fun isEnrolled(context: Context): Boolean {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.contains("bio_cipher") && sp.contains("bio_iv")
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setInvalidatedByBiometricEnrollment(true)
        }
        kg.init(builder.build())
        return kg.generateKey()
    }

    fun enroll(
        activity: AppCompatActivity,
        privPkcs8B64: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val prompt = BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        val c = result.cryptoObject?.cipher ?: return onError("No crypto object")
                        val enc = c.doFinal(privPkcs8B64.toByteArray(Charsets.UTF_8))
                        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                            .putString("bio_iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
                            .putString("bio_cipher", Base64.encodeToString(enc, Base64.NO_WRAP))
                            .apply()
                        onSuccess()
                    }

                    override fun onAuthenticationError(code: Int, errString: CharSequence) {
                        onError(errString.toString())
                    }
                }
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Enable Biometric Unlock")
                .setSubtitle("Bind your meeragram key to device biometrics")
                .setNegativeButtonText("Cancel")
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
        } catch (e: Exception) {
            onError(e.message ?: "Biometric setup failed")
        }
    }

    fun unlock(
        activity: AppCompatActivity,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            val sp = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val iv = Base64.decode(sp.getString("bio_iv", "") ?: "", Base64.NO_WRAP)
            val enc = Base64.decode(sp.getString("bio_cipher", "") ?: "", Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val prompt = BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        val c = result.cryptoObject?.cipher ?: return onError("No crypto object")
                        val plain = c.doFinal(enc).toString(Charsets.UTF_8)
                        onSuccess(plain)
                    }

                    override fun onAuthenticationError(code: Int, errString: CharSequence) {
                        onError(errString.toString())
                    }
                }
            )
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock meeragram")
                .setSubtitle("Verify fingerprint or face")
                .setNegativeButtonText("Use Password")
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
        } catch (e: Exception) {
            onError(e.message ?: "Biometric unlock failed")
        }
    }
}
