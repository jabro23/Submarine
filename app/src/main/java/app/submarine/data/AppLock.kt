package app.submarine.data

import android.content.*
import android.os.*
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal fun passwordKey(password: String,salt: ByteArray): ByteArray {
    val spec = PBEKeySpec(password.toCharArray(),salt,600_000,256)
    return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
}

data class LockStatus(val ready: Boolean = false,val enabled: Boolean = false,val locked: Boolean = true,val covered: Boolean = false,val biometric: Boolean = false,val autoBiometric: Boolean = false,val timeout: Long = 0,val error: String? = null,val pinLength:Int=0)

internal fun LockStatus.hideNotificationContent(appVisible:Boolean):Boolean =
    !ready || locked || covered || (enabled && !appVisible)

/** UI access lock; background encrypted delivery continues independently. */
class AppLock(private val context: Context,private val record: String = "app-lock") {
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(LockStatus())
    val state = mutable.asStateFlow()
    private var config = JSONObject()
    private val files by lazy { EncryptedFiles(context) }
    private var offAt: Long? = null
    private var expiry: Job? = null
    private var signal: CancellationSignal? = null
    private var generation = 0
    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes,Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value,Base64.NO_WRAP)
    suspend fun load() = withContext(Dispatchers.IO) { mutex.withLock {
        try {
            config = if(files.exists(record)) JSONObject(String(files.read(record),Charsets.UTF_8)) else JSONObject()
            val enabled = config.has("hash")
            mutable.value = LockStatus(true,enabled,enabled,biometric = config.optBoolean("biometric"),autoBiometric = config.optBoolean("autoBiometric"),timeout = config.optLong("timeout"),
                pinLength=config.optInt("pinLength").takeIf { enabled && it in 4..6 } ?: 0)
        } catch(_: Exception) { mutable.value = LockStatus(error = "Не удалось прочитать настройки защиты. Доступ закрыт; перезапустите приложение.") }
    } }
    fun start() {
        scope.launch { load(); resume() }
        val receiver = object: BroadcastReceiver() {
            override fun onReceive(c: Context,i: Intent) { if(i.action == Intent.ACTION_SCREEN_OFF) screenOff() else screenOn() }
        }
        androidx.core.content.ContextCompat.registerReceiver(context,receiver,IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) },androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    fun screenOff() {
        if(!mutable.value.enabled) return
        generation++; signal?.cancel()
        if(offAt == null) offAt = SystemClock.elapsedRealtime()
        mutable.value = mutable.value.copy(covered = true)
        expiry?.cancel()
        expiry = scope.launch { delay((mutable.value.timeout-(SystemClock.elapsedRealtime()-(offAt ?: SystemClock.elapsedRealtime()))).coerceAtLeast(0)); lockNow() }
    }
    fun screenOn() {
        val elapsed = offAt?.let { SystemClock.elapsedRealtime()-it }
        if(elapsed != null && elapsed >= mutable.value.timeout) lockNow()
        offAt = null; expiry?.cancel()
        mutable.value = mutable.value.copy(covered = false)
    }
    fun resume() { if(context.getSystemService(PowerManager::class.java).isInteractive) screenOn() else screenOff() }
    fun lockNow() { generation++; signal?.cancel(); mutable.value = mutable.value.copy(locked = mutable.value.enabled) }
    private fun save() { files.write(record,config.toString().toByteArray(Charsets.UTF_8)) }
    private fun verify(password: String) {
        require(config.has("hash")) { "Пароль не установлен" }
        val remaining = config.optLong("retryUntil")-System.currentTimeMillis()
        require(remaining <= 0) { "Слишком много попыток. Подождите ${(remaining+999)/1000} сек." }
        val correct = MessageDigest.isEqual(passwordKey(password,decode(config.getString("salt"))),decode(config.getString("hash")))
        if(!correct) {
            val failures = config.optInt("failures")+1
            config.put("failures",failures)
            if(failures >= 5) config.put("retryUntil",System.currentTimeMillis()+30_000L*(failures-4).coerceAtMost(10))
            save(); error(if(mutable.value.pinLength>0) "Неверный PIN-код" else "Неверный пароль")
        }
        config.put("failures",0).put("retryUntil",0); save()
    }
    suspend fun unlock(password: String) {
        val attempt = generation
        withContext(Dispatchers.IO) { mutex.withLock { verify(password) } }
        if(attempt == generation && !mutable.value.covered) mutable.value = mutable.value.copy(locked = false)
    }
    suspend fun setPassword(current:String,new:String) = setCredential(current,new,0)
    suspend fun setPin(current:String,new:String) {
        require(new.length in 4..6 && new.all { it in '0'..'9' }) { "PIN-код должен содержать от 4 до 6 цифр" }
        setCredential(current,new,new.length)
    }
    private suspend fun setCredential(current:String,new:String,pinLength:Int) = withContext(Dispatchers.IO) { mutex.withLock {
        if(pinLength==0) require(new.length in 6..128) { "Пароль должен содержать от 6 до 128 символов" }
        if(mutable.value.enabled) verify(current)
        val salt = ByteArray(32).also { SecureRandom().nextBytes(it) }
        config.put("salt",encode(salt)).put("hash",encode(passwordKey(new,salt))).put("failures",0).put("retryUntil",0).put("pinLength",pinLength)
        save(); mutable.value = mutable.value.copy(enabled = true,pinLength=pinLength,locked = mutable.value.locked || !context.getSystemService(PowerManager::class.java).isInteractive)
    } }
    suspend fun disable(password: String) = withContext(Dispatchers.IO) { mutex.withLock {
        verify(password); config = JSONObject(); save()
        mutable.value = LockStatus(ready = true,locked = false)
    } }
    suspend fun timeout(value: Long) = withContext(Dispatchers.IO) { mutex.withLock {
        require(value in listOf(0L,30_000L,60_000L,300_000L)); check(!mutable.value.locked)
        config.put("timeout",value); save(); mutable.value = mutable.value.copy(timeout = value)
    } }
    suspend fun checkPassword(password: String) = withContext(Dispatchers.IO) { mutex.withLock { verify(password) } }
    suspend fun biometricEnabled(value: Boolean) = withContext(Dispatchers.IO) { mutex.withLock {
        check(mutable.value.enabled && !mutable.value.locked)
        config.put("biometric",value); save(); mutable.value = mutable.value.copy(biometric = value)
    } }
    suspend fun autoBiometric(value: Boolean) = withContext(Dispatchers.IO) { mutex.withLock {
        check(mutable.value.enabled && !mutable.value.locked && mutable.value.biometric)
        config.put("autoBiometric",value); save(); mutable.value = mutable.value.copy(autoBiometric = value)
    } }
    fun biometricAvailable(): Boolean {
        if(Build.VERSION.SDK_INT < 29) return false
        val manager = context.getSystemService(BiometricManager::class.java)
        return (if(Build.VERSION.SDK_INT >= 30) manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) else manager.canAuthenticate()) == BiometricManager.BIOMETRIC_SUCCESS
    }
    fun cancelBiometric() { signal?.cancel(); signal = null }
    fun biometric(activity: android.app.Activity,enrolling: Boolean = false,result: (String?)->Unit) {
        if(Build.VERSION.SDK_INT<29 || !biometricAvailable()) { result("Настройте отпечаток или другую сильную биометрию в настройках Android."); return }
        val attempt = generation
        try {
            val alias = "submarine-biometric-v1"
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if(enrolling) store.deleteEntry(alias)
            val key = (store.getKey(alias,null) as? SecretKey) ?: run {
                check(enrolling) { "Биометрия изменилась. Войдите по паролю и включите её заново." }
                KeyGenerator.getInstance("AES","AndroidKeyStore").run {
                    val builder = KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true)
                    if(Build.VERSION.SDK_INT >= 30) builder.setUserAuthenticationParameters(0,KeyProperties.AUTH_BIOMETRIC_STRONG) else builder.setUserAuthenticationValidityDurationSeconds(-1)
                    init(builder.build()); generateKey()
                }
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE,key) }
            val cancellation = CancellationSignal(); signal = cancellation
            val builder = BiometricPrompt.Builder(activity).setTitle("Разблокировать Submarine").setSubtitle("Подтвердите биометрию устройства").setNegativeButton("Отмена",activity.mainExecutor) { _,_ -> result(null) }
            if(Build.VERSION.SDK_INT >= 30) builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            builder.build().authenticate(BiometricPrompt.CryptoObject(cipher),cancellation,activity.mainExecutor,object: BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) {
                    if(attempt != generation || mutable.value.covered) return
                    try {
                        val proof = requireNotNull(auth.cryptoObject?.cipher).doFinal(ByteArray(32).also { SecureRandom().nextBytes(it) }); proof.fill(0)
                        if(enrolling) scope.launch { try { biometricEnabled(true); result(null) } catch(_: Exception) { result("Не удалось сохранить настройку") } }
                        else { mutable.value = mutable.value.copy(locked = false); result(null) }
                    } catch(_: Exception) { result("Не удалось подтвердить биометрию. Используйте пароль.") }
                }
                override fun onAuthenticationError(code: Int,message: CharSequence) { result(if(code in listOf(BiometricPrompt.BIOMETRIC_ERROR_CANCELED,BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED)) null else message.toString()) }
            })
        } catch(_: Exception) { result("Биометрия недоступна или изменилась. Войдите по паролю и включите её заново.") }
    }
}
