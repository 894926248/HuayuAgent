package com.huayu.agent.debugapi

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Settings calls onVersionTap on the main thread. Never persist the returned session token. */
object DebugSession {
    const val HEADER = "X-HuayuAgent-Debug-Token"
    private var taps = 0
    private var previous = 0L
    private var pending: CancellationSignal? = null
    private var token: String? = null
    private var expires = 0L

    @Synchronized
    fun revoke() {
        token = null
        taps = 0
        val signal = pending
        pending = null
        signal?.cancel()
    }

    @Synchronized
    internal fun accepts(value: String?): Boolean {
        if (SystemClock.elapsedRealtime() >= expires) token = null
        val expected = token ?: return false
        return value != null && MessageDigest.isEqual(expected.toByteArray(), value.toByteArray())
    }

    /** Older platforms cannot enforce the requested authenticator combination. Fail closed. */
    @Synchronized
    fun onVersionTap(activity: Activity, title: String, result: (Result<String>) -> Unit) {
        val now = SystemClock.elapsedRealtime()
        taps = if (now - previous <= 1.5.seconds.inWholeMilliseconds) taps + 1 else 1
        previous = now
        if (taps < 5) return
        revoke()
        if (Build.VERSION.SDK_INT < 30 || !activity.getSystemService(KeyguardManager::class.java).isDeviceSecure) {
            result(Result.failure(SecurityException("DEVICE_CREDENTIAL_UNAVAILABLE")))
            return
        }
        val signal = CancellationSignal()
        pending = signal
        BiometricPrompt.Builder(activity).setTitle(title)
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .build().authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) {
                    synchronized(DebugSession) {
                        if (pending !== signal) return
                        pending = null
                        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
                        val value = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                        token = value
                        expires = SystemClock.elapsedRealtime() + 30.minutes.inWholeMilliseconds
                        result(Result.success(value))
                    }
                }

                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    synchronized(DebugSession) {
                        if (pending !== signal) return
                        pending = null
                        result(Result.failure(SecurityException("AUTH_ERROR_$code")))
                    }
                }
            })
    }
}
