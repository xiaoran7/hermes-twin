package dev.hermeskotlin.android.security

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.hermeskotlin.android.HermesApplication
import dev.hermeskotlin.core.vscreen.BiometricProof
import dev.hermeskotlin.core.vscreen.GuardResult
import dev.hermeskotlin.core.vscreen.PhoneControlGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Hardware-backed [PhoneControlGuard] using an AndroidKeyStore EC P-256 signing key ([KEY_ALIAS]).
 *
 * Security properties:
 * - Prefers StrongBox Keymaster on API 28+ devices that advertise `FEATURE_STRONGBOX_KEYSTORE`,
 *   falling back cleanly to TEE when StrongBox is unavailable.
 * - Requires per-use user authentication (`timeout = 0` with `AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL`
 *   on API 30+, or per-use strong biometric CryptoObject on API 26–29) and invalidates the key on new
 *   biometric enrollment (`setInvalidatedByBiometricEnrollment(true)`), automatically regenerating on recovery.
 * - Runs all AndroidKeyStore / StrongBox IPC on [Dispatchers.IO], never blocking the Main Thread.
 * - Signs `"<action>\n<detail>\n<epochSec>"` sampled right after biometric unlock via
 *   `BiometricPrompt.CryptoObject(Signature)` and returns the Base64-encoded ASN.1 DER ECDSA signature proof.
 * - Serializes concurrent prompts with [authMutex] and cancels cleanly on Activity destruction/rotation.
 */
class BiometricGuard(
    private val application: Application,
    private val activityProvider: (() -> FragmentActivity?)? = null,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
) : PhoneControlGuard {

    @Volatile
    private var currentActivityRef: WeakReference<FragmentActivity>? = null

    @Volatile
    private var generatedStrongBox: Boolean = false

    private val keyLock = Any()
    private val authMutex = Mutex()

    init {
        if (activityProvider == null) {
            application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    if (activity is FragmentActivity) currentActivityRef = WeakReference(activity)
                }

                override fun onActivityStarted(activity: Activity) {
                    if (activity is FragmentActivity) currentActivityRef = WeakReference(activity)
                }

                override fun onActivityResumed(activity: Activity) {
                    if (activity is FragmentActivity) currentActivityRef = WeakReference(activity)
                }

                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivityStopped(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) {
                    if (currentActivityRef?.get() === activity) {
                        currentActivityRef = null
                    }
                }
            })
        }
    }

    override fun isAvailable(): Boolean {
        val keyguard = application.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isDeviceSecure != true) return false
        val manager = BiometricManager.from(application)
        val status = manager.canAuthenticate(allowedAuthenticators())
        if (status == BiometricManager.BIOMETRIC_SUCCESS) return true
        // On API 28-29, AndroidX BiometricManager may report BIOMETRIC_STATUS_UNKNOWN when strong
        // hardware/biometric classification cannot be queried ahead of time; allow prompt to arbitrate.
        return Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.Q &&
            status == BiometricManager.BIOMETRIC_STATUS_UNKNOWN
    }

    private sealed interface PromptOutcome {
        data class Unlocked(val signature: Signature, val epochSec: Long) : PromptOutcome
        data class Failed(val result: GuardResult) : PromptOutcome
    }

    override suspend fun authorize(action: String, detail: String, title: String?): GuardResult =
        authMutex.withLock { authorizeLocked(action, detail, title) }

    private suspend fun authorizeLocked(action: String, detail: String, title: String?): GuardResult {
        if (!isAvailable()) {
            return GuardResult.Unavailable("请先在系统设置中启用指纹/面容或锁屏密码。")
        }
        if (isAppLocked()) {
            return GuardResult.Unavailable("应用已锁定，请先解锁 Hermes Twin。")
        }
        val activity = resolveActiveActivity()
            ?: return GuardResult.Unavailable("当前没有前台界面，无法弹出生物识别确认窗口。")

        val prepared = try {
            withContext(Dispatchers.IO) { prepareSigningSession() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize AndroidKeyStore EC P-256 key", e)
            return GuardResult.Error("硬件密钥初始化失败：${e.message ?: e::class.simpleName}")
        }

        val promptOutcome = withContext<PromptOutcome>(Dispatchers.Main.immediate) {
            if (!isActivityPromptSafe(activity)) {
                return@withContext PromptOutcome.Failed(
                    GuardResult.Unavailable("页面已关闭或切入后台，无法完成生物识别确认。"),
                )
            }
            suspendCancellableCoroutine<PromptOutcome> { continuation ->
                val executor = ContextCompat.getMainExecutor(activity)
                val resumed = AtomicBoolean(false)
                var promptRef: BiometricPrompt? = null
                lateinit var destroyObserver: LifecycleEventObserver

                fun finish(outcome: PromptOutcome) {
                    if (!resumed.compareAndSet(false, true)) return
                    runCatching { activity.lifecycle.removeObserver(destroyObserver) }
                    if (continuation.isActive) {
                        continuation.resume(outcome)
                    }
                }

                destroyObserver = LifecycleEventObserver { _, event ->
                    val backgrounded = event == Lifecycle.Event.ON_STOP && !activity.isChangingConfigurations
                    if (event == Lifecycle.Event.ON_DESTROY || backgrounded) {
                        runCatching { promptRef?.cancelAuthentication() }
                        finish(PromptOutcome.Failed(GuardResult.Cancelled("页面已关闭或切入后台，生物识别确认已取消。")))
                    }
                }

                val prompt = BiometricPrompt(
                    activity,
                    executor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            val unlockedSig = result.cryptoObject?.signature
                            if (unlockedSig == null) {
                                finish(PromptOutcome.Failed(GuardResult.Error("系统未返回签名对象，已拒绝授权。")))
                                return
                            }
                            // Sample timestamp right at biometric unlock, then offload StrongBox/TEE signing to IO.
                            val unlockedAtSec = nowEpochSec()
                            finish(PromptOutcome.Unlocked(unlockedSig, unlockedAtSec))
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                            val reason = errString.toString().ifBlank { "身份验证未通过 ($errorCode)" }
                            val cancelled = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                errorCode == BiometricPrompt.ERROR_CANCELED ||
                                errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                            finish(
                                PromptOutcome.Failed(
                                    if (cancelled) GuardResult.Cancelled(reason) else GuardResult.Error(reason),
                                ),
                            )
                        }
                    },
                )
                promptRef = prompt
                activity.lifecycle.addObserver(destroyObserver)

                continuation.invokeOnCancellation {
                    resumed.set(true)
                    executor.execute {
                        runCatching { activity.lifecycle.removeObserver(destroyObserver) }
                        runCatching { prompt.cancelAuthentication() }
                    }
                }

                val promptInfo = buildPromptInfo(
                    title = title?.takeIf { it.isNotBlank() } ?: DEFAULT_TITLE,
                    subtitle = detail.take(140),
                )
                try {
                    prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(prepared.signature))
                } catch (e: Exception) {
                    Log.w(TAG, "BiometricPrompt.authenticate failed", e)
                    finish(PromptOutcome.Failed(GuardResult.Error("无法调起生物识别：${e.message ?: e::class.simpleName}")))
                }
            }
        }

        return when (promptOutcome) {
            is PromptOutcome.Failed -> promptOutcome.result
            is PromptOutcome.Unlocked -> withContext(Dispatchers.IO) {
                signUnlockedPayload(
                    unlockedSig = promptOutcome.signature,
                    action = action,
                    detail = detail,
                    epochSec = promptOutcome.epochSec,
                    prepared = prepared,
                )
            }
        }
    }

    private fun signUnlockedPayload(
        unlockedSig: Signature,
        action: String,
        detail: String,
        epochSec: Long,
        prepared: PreparedSigning,
    ): GuardResult {
        val payloadBytes = "$action\n$detail\n$epochSec".toByteArray(Charsets.UTF_8)
        return try {
            unlockedSig.update(payloadBytes)
            val derSignature = unlockedSig.sign()
            GuardResult.Approved(
                BiometricProof(
                    action = action,
                    detail = detail,
                    epochSec = epochSec,
                    signatureBase64 = Base64.encodeToString(derSignature, Base64.NO_WRAP),
                    publicKeyBase64 = prepared.publicKeyBase64,
                    strongBoxBacked = prepared.strongBoxBacked,
                ),
            )
        } catch (e: UserNotAuthenticatedException) {
            Log.w(TAG, "ECDSA signing rejected as unauthenticated; resetting key", e)
            runCatching { resetKey() }
            GuardResult.Error("硬件密钥认证已失效，已重置密钥，请重新确认。")
        } catch (e: KeyPermanentlyInvalidatedException) {
            Log.w(TAG, "ECDSA key permanently invalidated during signing; resetting key", e)
            runCatching { resetKey() }
            GuardResult.Error("系统生物识别信息已变更，已重置硬件密钥，请重新确认。")
        } catch (e: Exception) {
            Log.w(TAG, "ECDSA signing failed after biometric unlock", e)
            GuardResult.Error("硬件签名失败：${e.message ?: e::class.simpleName}")
        }
    }

    /** Returns the Base64 SPKI public key if [KEY_ALIAS] already exists in AndroidKeyStore. */
    fun publicKeyBase64(): String? = synchronized(keyLock) {
        val ks = openKeyStore()
        val cert = ks.getCertificate(KEY_ALIAS) ?: return null
        Base64.encodeToString(cert.publicKey.encoded, Base64.NO_WRAP)
    }

    /** Deletes [KEY_ALIAS] so the next [authorize] generates a fresh hardware keypair. */
    fun resetKey() = synchronized(keyLock) {
        val ks = openKeyStore()
        if (ks.containsAlias(KEY_ALIAS)) {
            ks.deleteEntry(KEY_ALIAS)
        }
        generatedStrongBox = false
    }

    private data class PreparedSigning(
        val signature: Signature,
        val publicKeyBase64: String?,
        val strongBoxBacked: Boolean,
    )

    private fun prepareSigningSession(): PreparedSigning = synchronized(keyLock) {
        val ks = openKeyStore()
        if (!ks.containsAlias(KEY_ALIAS)) {
            generateKeyPair()
        }
        return try {
            initSignature(ks)
        } catch (e: Exception) {
            if (!isRecoverableKeyStoreFailure(e)) throw e
            // Biometric enrollment, lock screen reset, or keystore corruption invalidated the key: regenerate once.
            Log.w(TAG, "Recovering AndroidKeyStore key $KEY_ALIAS after ${e::class.simpleName}", e)
            runCatching {
                if (ks.containsAlias(KEY_ALIAS)) {
                    ks.deleteEntry(KEY_ALIAS)
                }
            }
            generatedStrongBox = false
            generateKeyPair()
            initSignature(openKeyStore())
        }
    }

    private fun isRecoverableKeyStoreFailure(e: Exception): Boolean =
        e is KeyPermanentlyInvalidatedException ||
            e is UnrecoverableKeyException ||
            e is InvalidKeyException ||
            e is KeyStoreException ||
            e is ProviderException ||
            e is IllegalStateException

    private fun initSignature(ks: KeyStore): PreparedSigning {
        val privateKey = ks.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("KeyStore entry $KEY_ALIAS is missing a private key.")
        val sig = Signature.getInstance(SIGN_ALGORITHM).apply { initSign(privateKey) }
        val pubB64 = ks.getCertificate(KEY_ALIAS)?.publicKey?.encoded?.let {
            Base64.encodeToString(it, Base64.NO_WRAP)
        }
        val isStrongBox = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            isKeyStrongBoxBackedApi31(privateKey)
        } else {
            generatedStrongBox
        }
        return PreparedSigning(sig, pubB64, isStrongBox)
    }

    private fun generateKeyPair() {
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && hasStrongBoxFeature()) {
            if (tryGenerateStrongBoxKeyApi28(generator)) {
                generatedStrongBox = true
                return
            }
        }
        generator.initialize(buildKeySpec(strongBox = false))
        generator.generateKeyPair()
        generatedStrongBox = false
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun tryGenerateStrongBoxKeyApi28(generator: KeyPairGenerator): Boolean {
        return try {
            generator.initialize(buildKeySpec(strongBox = true))
            generator.generateKeyPair()
            true
        } catch (e: StrongBoxUnavailableException) {
            Log.i(TAG, "StrongBox unavailable on this device; falling back to TEE", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "StrongBox key generation failed; falling back to TEE", e)
            false
        }
    }

    private fun buildKeySpec(strongBox: Boolean): KeyGenParameterSpec {
        val builder = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec(EC_CURVE))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(
                0,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }

        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun isKeyStrongBoxBackedApi31(privateKey: PrivateKey): Boolean = try {
        val factory = KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE)
        val info = factory.getKeySpec(privateKey, KeyInfo::class.java)
        info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
    } catch (_: Exception) {
        generatedStrongBox
    }

    private fun hasStrongBoxFeature(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            application.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    private fun buildPromptInfo(title: String, subtitle: String): BiometricPrompt.PromptInfo {
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(allowedAuthenticators())
        if (subtitle.isNotBlank()) builder.setSubtitle(subtitle)
        // Prior to API 30, CryptoObject only pairs with BIOMETRIC_STRONG and requires a negative button.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            builder.setNegativeButtonText("取消")
        }
        return builder.build()
    }

    private fun allowedAuthenticators(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL
    } else {
        Authenticators.BIOMETRIC_STRONG
    }

    private fun isAppLocked(): Boolean =
        (application as? HermesApplication)?.appLock?.locked?.value == true

    private fun isActivityPromptSafe(activity: FragmentActivity): Boolean =
        !isAppLocked() &&
            !activity.isFinishing &&
            !activity.isDestroyed &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            !activity.supportFragmentManager.isStateSaved

    private fun resolveActiveActivity(): FragmentActivity? {
        if (isAppLocked()) return null
        val candidate = activityProvider?.invoke() ?: currentActivityRef?.get() ?: return null
        if (candidate.isFinishing || candidate.isDestroyed) return null
        if (!candidate.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return null
        return candidate
    }

    private fun openKeyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        const val KEY_ALIAS = "hermes_twin_apr"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val EC_CURVE = "secp256r1"
        private const val SIGN_ALGORITHM = "SHA256withECDSA"
        private const val DEFAULT_TITLE = "确认开启后台副屏操控"
        private const val TAG = "BiometricGuard"
    }
}
