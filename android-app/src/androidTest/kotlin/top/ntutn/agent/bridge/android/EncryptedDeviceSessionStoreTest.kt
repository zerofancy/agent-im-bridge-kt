package top.ntutn.agent.bridge.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncryptedDeviceSessionStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun encryptedRecordRestoresPendingRotationAndRejectsTampering(): Unit = runBlocking {
        val directory = temporary.newFolder()
        val context =
            object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
                override fun getNoBackupFilesDir(): File = directory
            }
        val origin = checkNotNull(parseServerAddress("https://example.com"))
        val device = "11111111-1111-1111-1111-111111111111"
        val original =
            DeviceSession(
                origin,
                LoginResult(
                    "a".repeat(43),
                    SessionInfo("dev", Instant.parse("2027-01-01T00:00:00Z")),
                    "b".repeat(43),
                    Instant.parse("2027-01-30T00:00:00Z"),
                    device,
                ),
                device,
            )
        val first = EncryptedDeviceSessionStore(context)
        first.save(original)
        val ciphertext = File(directory, "device-session").readBytes()
        assertFalse(ciphertext.toString(Charsets.ISO_8859_1).contains(original.login.token))
        assertFalse(
            ciphertext.toString(Charsets.ISO_8859_1).contains(original.login.refreshToken!!)
        )
        val next = EncryptedDeviceSessionStore(context)
        val restored = next.load()!!
        assertEquals(origin, restored.origin)
        assertEquals(original.login.token, restored.login.token)
        assertEquals(original.login.refreshToken, restored.login.refreshToken)
        assertEquals(device, restored.pendingRequestId)
        ciphertext[ciphertext.lastIndex] = (ciphertext.last().toInt() xor 1).toByte()
        File(directory, "device-session").writeBytes(ciphertext)
        assertThrows(IOException::class.java) { runBlocking { next.load() } }
        // Explicit local logout remains possible even when the record cannot be decrypted.
        next.save(null)
        assertNull(EncryptedDeviceSessionStore(context).load())
    }
}
