package top.ntutn.agent.bridge.android

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal val Context.appPreferencesDataStore: DataStore<Preferences> by
    preferencesDataStore(
        name = "app_settings",
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    )

internal class AppPreferencesStore(private val dataStore: DataStore<Preferences>) {
    private val safeData: Flow<Preferences> =
        dataStore.data.catch { cause ->
            if (cause is IOException) {
                emit(emptyPreferences())
            } else {
                throw cause
            }
        }

    val themeMode: Flow<ThemeMode> =
        safeData.map { preferences -> ThemeMode.fromStorageValue(preferences[KEY_THEME_MODE]) }

    val serverAddress: Flow<String> =
        safeData.map { preferences -> preferences[KEY_SERVER_ADDRESS] ?: DEFAULT_ADDRESS }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { preferences -> preferences[KEY_THEME_MODE] = mode.storageValue }
    }

    suspend fun setServerAddress(address: String) {
        dataStore.edit { preferences -> preferences[KEY_SERVER_ADDRESS] = address }
    }

    internal companion object {
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_SERVER_ADDRESS = stringPreferencesKey("server_address")
    }
}
