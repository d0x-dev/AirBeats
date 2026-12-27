package com.darkxvenom.airbeats.utils

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import com.darkxvenom.airbeats.extensions.toEnum
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.properties.ReadOnlyProperty

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

// Cache for DataStore values to avoid blocking calls
@PublishedApi internal val dataStoreCache = ConcurrentHashMap<String, Any?>()
@PublishedApi internal val dataStoreScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
@PublishedApi internal val SENSITIVE_PREFERENCE_KEYS = setOf(
    "discordToken",
    "innerTubeCookie",
    "accountEmail",
    "spotifyCookie",
)

fun Preferences.getDecrypted(key: Preferences.Key<String>): String? {
    val raw = this[key] ?: return null
    return if (key.name in SENSITIVE_PREFERENCE_KEYS) CryptoManager.decrypt(raw) else raw
}

suspend fun DataStore<Preferences>.setSensitiveString(
    key: Preferences.Key<String>,
    value: String,
) {
    dataStoreCache[key.name] = value
    val storedValue = if (value.isNotEmpty() && key.name in SENSITIVE_PREFERENCE_KEYS) {
        CryptoManager.encrypt(value)
    } else {
        value
    }
    edit { prefs ->
        prefs[key] = storedValue
    }
}

operator fun <T> DataStore<Preferences>.get(key: Preferences.Key<T>): T? {
    val cacheKey = key.name
    @Suppress("UNCHECKED_CAST")
    if (dataStoreCache.containsKey(cacheKey)) return dataStoreCache[cacheKey] as? T
    return null
}

fun <T> DataStore<Preferences>.get(
    key: Preferences.Key<T>,
    defaultValue: T,
): T {
    val cached = get(key)
    if (cached != null) return cached
    val diskVal = runCatching {
        kotlinx.coroutines.runBlocking {
            data.first()[key]
        }
    }.getOrNull()
    if (diskVal != null) {
        @Suppress("UNCHECKED_CAST")
        val finalValue = if (diskVal is String && key.name in SENSITIVE_PREFERENCE_KEYS) {
            CryptoManager.decrypt(diskVal) as T
        } else {
            diskVal
        }
        dataStoreCache[key.name] = finalValue
        return finalValue
    }
    return defaultValue
}

// Suspend version for critical paths
suspend fun <T> DataStore<Preferences>.getSuspend(key: Preferences.Key<T>): T? {
    val cacheKey = key.name
    @Suppress("UNCHECKED_CAST")
    if (dataStoreCache.containsKey(cacheKey)) return dataStoreCache[cacheKey] as? T
    val value = data.first()[key]
    @Suppress("UNCHECKED_CAST")
    val finalValue = if (value is String && cacheKey in SENSITIVE_PREFERENCE_KEYS) {
        CryptoManager.decrypt(value) as T
    } else {
        value
    }
    dataStoreCache[cacheKey] = finalValue
    return finalValue
}

suspend fun <T> DataStore<Preferences>.getSuspend(
    key: Preferences.Key<T>,
    defaultValue: T,
): T = getSuspend(key) ?: defaultValue

// Initialize cache - call this from App.onCreate()
suspend fun DataStore<Preferences>.initializeCache() {
    val prefs = data.first()
    val keysToEncrypt = mutableListOf<Pair<Preferences.Key<String>, String>>()
    prefs.asMap().forEach { (key, value) ->
        val cacheKey = key.name
        val decryptedValue = if (value is String && cacheKey in SENSITIVE_PREFERENCE_KEYS) {
            if (value.isNotEmpty() && !value.startsWith(CryptoManager.ENC_PREFIX)) {
                @Suppress("UNCHECKED_CAST")
                (key as? Preferences.Key<String>)?.let { keysToEncrypt.add(kotlin.Pair(it, value)) }
            }
            CryptoManager.decrypt(value)
        } else {
            value
        }
        dataStoreCache[cacheKey] = decryptedValue
    }
    if (keysToEncrypt.isNotEmpty()) {
        dataStoreScope.launch {
            runCatching {
                edit { mutablePrefs ->
                    keysToEncrypt.forEach { (prefKey, plainValue) ->
                        val encrypted = CryptoManager.encrypt(plainValue)
                        if (encrypted.startsWith(CryptoManager.ENC_PREFIX)) {
                            mutablePrefs[prefKey] = encrypted
                        }
                    }
                }
            }
        }
    }
    dataStoreScope.launch {
        data.collect { updatedPrefs ->
            updatedPrefs.asMap().forEach { (key, value) ->
                val cacheKey = key.name
                val decryptedValue = if (value is String && cacheKey in SENSITIVE_PREFERENCE_KEYS) {
                    CryptoManager.decrypt(value)
                } else {
                    value
                }
                dataStoreCache[cacheKey] = decryptedValue
            }
        }
    }
}

fun <T> preference(
    context: Context,
    key: Preferences.Key<T>,
    defaultValue: T,
) = ReadOnlyProperty<Any?, T> { _, _ -> context.dataStore[key] ?: defaultValue }

inline fun <reified T : Enum<T>> enumPreference(
    context: Context,
    key: Preferences.Key<String>,
    defaultValue: T,
) = ReadOnlyProperty<Any?, T> { _, _ -> context.dataStore[key].toEnum(defaultValue) }

@Composable
fun <T> rememberPreference(
    key: Preferences.Key<T>,
    defaultValue: T,
): MutableState<T> {
    val context = LocalContext.current

    val state =
        remember(key) {
            context.dataStore.data
                .map { prefs ->
                    val raw = prefs[key] ?: defaultValue
                    @Suppress("UNCHECKED_CAST")
                    if (raw is String && key.name in SENSITIVE_PREFERENCE_KEYS) {
                        CryptoManager.decrypt(raw) as T
                    } else {
                        raw
                    }
                }
                .distinctUntilChanged()
        }.collectAsState(context.dataStore[key] ?: defaultValue)

    return remember(key) {
        object : MutableState<T> {
            override var value: T
                get() = state.value
                set(value) {
                    // Update cache immediately
                    dataStoreCache[key.name] = value
                    val valueToPersist = if (value is String && value.isNotEmpty() && key.name in SENSITIVE_PREFERENCE_KEYS) {
                        @Suppress("UNCHECKED_CAST")
                        CryptoManager.encrypt(value) as T
                    } else {
                        value
                    }
                    dataStoreScope.launch {
                        context.dataStore.edit {
                            it[key] = valueToPersist
                        }
                    }
                }

            override fun component1() = value

            override fun component2(): (T) -> Unit = { value = it }
        }
    }
}

@Composable
inline fun <reified T : Enum<T>> rememberEnumPreference(
    key: Preferences.Key<String>,
    defaultValue: T,
): MutableState<T> {
    val context = LocalContext.current

    val initialValue = context.dataStore[key].toEnum(defaultValue = defaultValue)
    val state =
        remember(key) {
            context.dataStore.data
                .map { it[key].toEnum(defaultValue = defaultValue) }
                .distinctUntilChanged()
        }.collectAsState(initialValue)

    return remember(key) {
        object : MutableState<T> {
            override var value: T
                get() = state.value
                set(value) {
                    // Update cache immediately
                    dataStoreCache[key.name] = value.name
                    dataStoreScope.launch {
                        context.dataStore.edit {
                            it[key] = value.name
                        }
                    }
                }

            override fun component1() = value

            override fun component2(): (T) -> Unit = { value = it }
        }
    }
}

@Composable
fun isLiteModeActive(): Boolean {
    val (appMode) = rememberPreference(
        key = com.darkxvenom.airbeats.constants.AppModeKey,
        defaultValue = com.darkxvenom.airbeats.constants.APP_MODE_LITE
    )
    return appMode == com.darkxvenom.airbeats.constants.APP_MODE_LITE
}

fun Context.isLiteMode(): Boolean {
    return (this.dataStore[com.darkxvenom.airbeats.constants.AppModeKey] ?: com.darkxvenom.airbeats.constants.APP_MODE_LITE) == com.darkxvenom.airbeats.constants.APP_MODE_LITE
}

@Composable
fun isBlurDisabled(): Boolean {
    val isLite = isLiteModeActive()
    val (disableBlur) = rememberPreference(
        key = com.darkxvenom.airbeats.constants.DisableBlurKey,
        defaultValue = false
    )
    return isLite || disableBlur
}

fun Context.isBlurDisabled(): Boolean {
    return isLiteMode() || (this.dataStore[com.darkxvenom.airbeats.constants.DisableBlurKey] ?: false)
}
