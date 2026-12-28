package yabrp.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.google.android.libraries.navigation.NavigationApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import yabrp.android.drive.Driving
import yabrp.android.drive.LiveService
import yabrp.shared.share.ShareParser
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume

/** Holds the state that the phone and the car screen share. */
open class App : Application() {
    lateinit var model: Model
        private set
    lateinit var driving: Driving
        private set

    override fun onCreate() {
        super.onCreate()
        // The model sets the stored Google key at once, before any map can start (design 7.4).
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        model = Model(newStore(), scope, ::useGoogleKey, ::locate, ShareParser::expand)
        driving = Driving(this, scope)
        model.refresh()
    }

    /** The tests run without Android Keystore. */
    protected open fun newStore(): Store = EncryptedStore(this)

    private var googleKey: String? = null

    /** The SDK takes one key per run of the app. */
    private fun useGoogleKey(key: String?): MapKey {
        if (googleKey != null) return if (key == googleKey) MapKey.READY else MapKey.RESTART
        if (key == null) return MapKey.NONE
        return try {
            NavigationApi.setApiKey(key)
            // The driver sees one notification for guidance and live battery (design 11.3).
            NavigationApi.initForegroundServiceManagerProvider(this, LiveService.ID) { LiveService.ongoing(this) }
            NavigationApi.setBluetoothLocationSnappingEnabled(false)
            googleKey = key
            MapKey.READY
        } catch (e: RuntimeException) {
            Log.e(TAG, "The Navigation SDK did not take the key: ${e.javaClass.simpleName}")
            MapKey.NONE
        }
    }

    /** Android allows it, and so does the user in yabrp (design 10.3). */
    val mayLocate get() = model.state.value.location == true && LOCATION.any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("MissingPermission") // mayLocate checks it
    private suspend fun locate(): Pair<Double, Double>? {
        if (!mayLocate) return null
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = manager.getProviders(true)
        val source = listOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).firstOrNull { it in providers } ?: return null
        val fresh = withTimeoutOrNull(20_000) {
            suspendCancellableCoroutine<Location?> { waiting ->
                val listener = LocationListenerCompat { if (waiting.isActive) waiting.resume(it) }
                waiting.invokeOnCancellation { LocationManagerCompat.removeUpdates(manager, listener) }
                // With less than high accuracy Android may leave GPS off and never answer.
                val request = LocationRequestCompat.Builder(1000).setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY).setMaxUpdates(1).build()
                LocationManagerCompat.requestLocationUpdates(manager, source, request, listener, Looper.getMainLooper())
            }
        }
        val found = fresh ?: providers.mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.time }
            ?.takeIf { System.currentTimeMillis() - it.time < 5 * 60_000 }
        return found?.let { it.latitude to it.longitude }
    }

    companion object {
        val LOCATION = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }
}

const val TAG = "yabrp"
val Context.model get() = (applicationContext as App).model

/** Private app storage, encrypted with a key that Android Keystore does not give out. It holds the access code, the Google key and the plan. */
private class EncryptedStore(context: Context) : Store {
    private val prefs = context.getSharedPreferences("yabrp", Context.MODE_PRIVATE)
    private val key: SecretKey by lazy {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("yabrp", null) as SecretKey?
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder("yabrp", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build(),
                )
                generateKey()
            }
    }

    override fun get(name: String): String? {
        val (iv, text) = prefs.getString(name, null)?.split(' ')?.map { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        return try {
            val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }
            cipher.doFinal(text).decodeToString()
        } catch (e: GeneralSecurityException) {
            // Android lost the key. The user connects again.
            Log.e(TAG, "Cannot read the saved $name: ${e.javaClass.simpleName}")
            null
        }
    }

    override fun set(name: String, value: String?) {
        if (value == null) return prefs.edit { remove(name) }
        val cipher = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, key) }
        val text = cipher.doFinal(value.toByteArray())
        prefs.edit { putString(name, listOf(cipher.iv, text).joinToString(" ") { Base64.encodeToString(it, Base64.NO_WRAP) }) }
    }

    private companion object {
        const val CIPHER = "AES/GCM/NoPadding"
    }
}
