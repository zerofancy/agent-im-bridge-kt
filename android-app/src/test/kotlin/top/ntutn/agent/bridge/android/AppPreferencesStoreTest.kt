package top.ntutn.agent.bridge.android

import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppPreferencesStoreTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun persistsThemeModeAndServerAddressAcrossInstances() = runBlocking {
        val file = File(directory.root, "app_settings.preferences_pb")

        val firstJob = SupervisorJob()
        val firstScope = CoroutineScope(firstJob + Dispatchers.IO)
        try {
            val firstStore = AppPreferencesStore(createDataStore(file, firstScope))
            assertEquals(ThemeMode.SYSTEM, firstStore.themeMode.first())
            assertEquals(DEFAULT_ADDRESS, firstStore.serverAddress.first())

            firstStore.setThemeMode(ThemeMode.DARK)
            firstStore.setServerAddress("https://zp-agent-dev.ntutn.top")
            assertEquals(ThemeMode.DARK, firstStore.themeMode.first())
            assertEquals("https://zp-agent-dev.ntutn.top", firstStore.serverAddress.first())
        } finally {
            firstJob.cancelAndJoin()
        }

        val secondJob = SupervisorJob()
        val secondScope = CoroutineScope(secondJob + Dispatchers.IO)
        try {
            val secondStore = AppPreferencesStore(createDataStore(file, secondScope))
            assertEquals(ThemeMode.DARK, secondStore.themeMode.first())
            assertEquals("https://zp-agent-dev.ntutn.top", secondStore.serverAddress.first())
        } finally {
            secondJob.cancelAndJoin()
        }
    }

    @Test
    fun recoversToDefaultsWhenPreferencesFileIsCorrupted() = runBlocking {
        val file = File(directory.root, "corrupted.preferences_pb")
        file.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x7F, 0x55, 0x2A))

        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        try {
            val store = AppPreferencesStore(createDataStore(file, scope))
            assertEquals(ThemeMode.SYSTEM, store.themeMode.first())
            assertEquals(DEFAULT_ADDRESS, store.serverAddress.first())
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun createDataStore(file: File, scope: CoroutineScope) =
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
            scope = scope,
            produceFile = { file },
        )
}
