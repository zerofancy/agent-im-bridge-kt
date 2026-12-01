package top.ntutn.agent.bridge.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** No passwords/TOTP. Never backed up; the encryption key remains in Android Keystore. */
internal class EncryptedDeviceSessionStore(context: Context) : DeviceSessionStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "device-session"))
    private val mutex = Mutex()
    private val alias = "agent-bridge-device-session-v1"
    private val aad = "${context.packageName}:device-session:v1".toByteArray(Charsets.UTF_8)

    override suspend fun load(): DeviceSession? =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val bytes =
                    try {
                        file.openRead().use { input ->
                            val buffer = ByteArray(16_385)
                            var size = 0
                            while (size < buffer.size) {
                                val read = input.read(buffer, size, buffer.size - size)
                                if (read < 0) {
                                    break
                                }
                                size += read
                            }
                            buffer.copyOf(size)
                        }
                    } catch (_: FileNotFoundException) {
                        if (file.baseFile.exists()) {
                            throw IOException("Cannot read saved login")
                        }
                        return@withContext null
                    }
                if (bytes.contentEquals(byteArrayOf(0))) {
                    return@withContext null
                }
                if (bytes.size !in 30..16_384 || bytes[0] != 1.toByte()) {
                    throw IOException("Invalid encrypted login")
                }
                val plain = crypto {
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        key(create = false),
                        GCMParameterSpec(128, bytes.copyOfRange(1, 13)),
                    )
                    cipher.updateAAD(aad)
                    cipher.doFinal(bytes.copyOfRange(13, bytes.size))
                }
                try {
                    DeviceSessionCodec.decode(plain)
                } finally {
                    plain.fill(0)
                }
            }
        }

    override suspend fun save(session: DeviceSession?) =
        mutex.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                val bytes =
                    if (session == null) {
                        // A durable tombstone also permits logout if a Keystore key became
                        // unusable.
                        byteArrayOf(0)
                    } else {
                        val plain = DeviceSessionCodec.encode(session)
                        try {
                            crypto {
                                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                                cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
                                cipher.updateAAD(aad)
                                byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
                            }
                        } finally {
                            plain.fill(0)
                        }
                    }
                val output = file.startWrite()
                try {
                    output.write(bytes)
                    file.finishWrite(output)
                } catch (failure: IOException) {
                    file.failWrite(output)
                    throw failure
                }
            }
        }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let {
            return it
        }
        if (!create) {
            throw IOException("Saved login key unavailable")
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
            }
            .generateKey()
    }

    private fun <T> crypto(block: () -> T): T =
        try {
            block()
        } catch (_: GeneralSecurityException) {
            throw IOException("Saved login key unavailable")
        }
}
