package top.ntutn.agent.bridge.remote

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import top.ntutn.agent.bridge.JsonFiles
import top.ntutn.agent.bridge.PlatformFiles
import top.ntutn.agent.bridge.json

internal const val ACCESS_LIFETIME_MS = 8 * 3_600_000L
internal const val DEVICE_IDLE_MS = 30 * 24 * 3_600_000L

/** No bearer secrets are stored. Only the immediately preceding rotation can be replayed. */
internal data class RemoteDevice(
    val id: String,
    val refreshDigest: String,
    val accessDigest: String,
    val accessExpiresAt: Long,
    val refreshExpiresAt: Long,
    val previousDigest: String? = null,
    val requestId: String? = null,
)

internal object RemoteTokens {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
    val requestPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val random = SecureRandom()

    fun random(): String = encoder.encodeToString(ByteArray(32).also(random::nextBytes))

    fun digest(token: String): String? {
        if (!tokenPattern.matches(token)) {
            return null
        }
        return hash(token)
    }

    fun hash(value: String): String =
        encoder.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        )

    // Domain-separated PRF lets an identical retry reproduce the response without storing secrets.
    fun derive(token: String, requestId: String, purpose: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        return encoder.encodeToString(
            mac.doFinal("bridge-device-v1:$purpose:$requestId".toByteArray(Charsets.US_ASCII))
        )
    }
}

/** RemoteAuth owns the transaction mutex. Configuration changes take effect on restart. */
internal class RemoteDeviceStore(private val path: Path, private val binding: String) {
    var devices: List<RemoteDevice> = load()
        private set

    suspend fun commit(next: List<RemoteDevice>) =
        withContext(NonCancellable + Dispatchers.IO) {
            require(next.size <= 100)
            val entries = JsonArray()
            next.forEach { device ->
                entries.add(
                    json(
                        "id" to device.id,
                        "refreshDigest" to device.refreshDigest,
                        "accessDigest" to device.accessDigest,
                        "accessExpiresAt" to device.accessExpiresAt,
                        "refreshExpiresAt" to device.refreshExpiresAt,
                        "previousDigest" to device.previousDigest,
                        "requestId" to device.requestId,
                    )
                )
            }
            JsonFiles.write(
                path,
                json("version" to 1, "binding" to binding).apply { add("devices", entries) },
            )
            devices = next.toList()
        }

    private fun load(): List<RemoteDevice> {
        try {
            val attributes =
                try {
                    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    return emptyList()
                }
            require(attributes.isRegularFile && attributes.size() in 1..131_072)
            if (PlatformFiles.isWindows) {
                PlatformFiles.setPrivatePermissions(path, directory = false)
            } else {
                require(
                    Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) ==
                        PosixFilePermissions.fromString("rw-------")
                )
            }
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(131_073) }
            require(bytes.size <= 131_072)
            val text =
                Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            // Reject duplicate members as well as malformed/unknown fields.
            JsonReader(text.reader()).use { reader ->
                reader.strictness = Strictness.STRICT
                validateJson(reader)
                require(reader.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT)
            }
            val root = JsonParser.parseString(text).asJsonObject
            require(root.keySet() == setOf("version", "binding", "devices"))
            require(root.number("version") == 1L)
            val storedBinding = root.text("binding")
            require(RemoteTokens.digest(storedBinding) != null)
            val rawDevices = requireNotNull(root.get("devices"))
            require(rawDevices.isJsonArray)
            val array = rawDevices.asJsonArray
            require(array.size() <= 100)
            val result =
                array.map { element ->
                    val item = element.asJsonObject
                    require(
                        item
                            .keySet()
                            .containsAll(
                                setOf(
                                    "id",
                                    "refreshDigest",
                                    "accessDigest",
                                    "accessExpiresAt",
                                    "refreshExpiresAt",
                                )
                            )
                    )
                    require(
                        item.keySet().all {
                            it in
                                setOf(
                                    "id",
                                    "refreshDigest",
                                    "accessDigest",
                                    "accessExpiresAt",
                                    "refreshExpiresAt",
                                    "previousDigest",
                                    "requestId",
                                )
                        }
                    )
                    RemoteDevice(
                            item.text("id"),
                            item.text("refreshDigest"),
                            item.text("accessDigest"),
                            item.number("accessExpiresAt"),
                            item.number("refreshExpiresAt"),
                            item.optionalText("previousDigest"),
                            item.optionalText("requestId"),
                        )
                        .also { device ->
                            require(RemoteTokens.requestPattern.matches(device.id))
                            require(
                                RemoteTokens.digest(device.refreshDigest) != null &&
                                    RemoteTokens.digest(device.accessDigest) != null
                            )
                            require(
                                device.accessExpiresAt > 0 &&
                                    device.refreshExpiresAt >= device.accessExpiresAt
                            )
                            require((device.previousDigest == null) == (device.requestId == null))
                            require(
                                device.previousDigest == null ||
                                    RemoteTokens.digest(device.previousDigest) != null
                            )
                            require(
                                device.requestId == null ||
                                    RemoteTokens.requestPattern.matches(device.requestId)
                            )
                        }
                }
            require(result.map { it.id }.distinct().size == result.size)
            require(result.map { it.accessDigest }.distinct().size == result.size)
            val refreshDigests =
                result.flatMap { listOfNotNull(it.refreshDigest, it.previousDigest) }
            require(refreshDigests.distinct().size == refreshDigests.size)
            return if (storedBinding == binding) {
                result
            } else {
                // Persist revocation so later restoring an old configuration cannot resurrect
                // devices.
                JsonFiles.write(
                    path,
                    json("version" to 1, "binding" to binding).apply { add("devices", JsonArray()) },
                )
                emptyList()
            }
        } catch (_: IOException) {
            throw invalid()
        } catch (_: IllegalArgumentException) {
            throw invalid()
        } catch (_: IllegalStateException) {
            throw invalid()
        } catch (_: com.google.gson.JsonParseException) {
            throw invalid()
        }
    }

    private fun JsonObject.text(key: String): String {
        val value = requireNotNull(get(key))
        require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }

    private fun JsonObject.optionalText(key: String): String? =
        if (get(key) == null || get(key).isJsonNull) {
            null
        } else {
            text(key)
        }

    private fun JsonObject.number(key: String): Long {
        val value = requireNotNull(get(key))
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return requireNotNull(value.asString.toLongOrNull())
    }

    private fun validateJson(reader: JsonReader, depth: Int = 0) {
        require(depth < 5)
        when (reader.peek()) {
            com.google.gson.stream.JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                val keys = mutableSetOf<String>()
                while (reader.hasNext()) {
                    require(keys.add(reader.nextName()))
                    validateJson(reader, depth + 1)
                }
                reader.endObject()
            }
            com.google.gson.stream.JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                while (reader.hasNext()) {
                    validateJson(reader, depth + 1)
                }
                reader.endArray()
            }
            else -> {
                reader.skipValue()
            }
        }
    }

    private fun invalid() = IllegalArgumentException("远程设备会话无效或不可读取，请检查当前环境的 remote-devices.json。")
}
