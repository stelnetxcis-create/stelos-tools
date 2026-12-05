package dev.ii.tools.link

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import dev.ii.tools.R

/**
 * Prompts the phone's native biometric dialog so the user can unlock the PC's lock screen
 * directly over ii link without typing the shell password.
 */
object UnlockVault {
    /** True when the device has biometrics enrolled and ready. */
    fun canUseBiometric(ctx: Context): Boolean = runCatching {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                ctx.getSystemService(BiometricManager::class.java)
                    ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                    BiometricManager.BIOMETRIC_SUCCESS
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                @Suppress("DEPRECATION")
                ctx.getSystemService(BiometricManager::class.java)?.canAuthenticate() ==
                    BiometricManager.BIOMETRIC_SUCCESS
            }
            else -> ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)
        }
    }.getOrDefault(false)

    fun authenticate(
        ctx: Context,
        onSuccess: () -> Unit,
        onCancel: () -> Unit,
        onError: (String) -> Unit,
    ) {
        val builder = BiometricPrompt.Builder(ctx)
            .setTitle(ctx.getString(R.string.home_unlock_title))
            .setSubtitle(ctx.getString(R.string.home_unlock_bio_prompt_body))
            .setNegativeButton(ctx.getString(R.string.cancel), ctx.mainExecutor) { _, _ -> onCancel() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        }
        builder.build().authenticate(
            CancellationSignal(),
            ctx.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                    ) {
                        onCancel()
                    } else {
                        onError("bio_failed")
                    }
                }
            },
        )
    }
}
