package top.ntutn.agent.bridge.android

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.io.IOException
import kotlin.time.Instant

internal object DeviceSessionCodec {
    fun encode(value: DeviceSession): ByteArray =
        JsonObject()
            .apply {
                addProperty("version", 1)
                addProperty("origin", value.origin.toString())
                addProperty("environment", value.login.session.environment)
                addProperty("token", value.login.token)
                addProperty("expiresAt", value.login.session.expiresAt.toString())
                addProperty("refreshToken", value.login.refreshToken)
                addProperty("refreshExpiresAt", value.login.refreshExpiresAt.toString())
                addProperty("deviceId", value.login.deviceId)
                value.pendingRequestId?.let { addProperty("pendingRequestId", it) }
            }
            .toString()
            .toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): DeviceSession {
        try {
            val root = JsonParser.parseString(bytes.toString(Charsets.UTF_8))
            require(root.isJsonObject)
            val json = root.asJsonObject
            require(json["version"]?.toString() == "1")
            val origin = requireNotNull(parseServerAddress(json.text("origin")))
            val environment = json.text("environment")
            require(environment in setOf("dev", "prod"))
            val token = json.text("token")
            val refresh = json.text("refreshToken")
            require(Regex("[A-Za-z0-9_-]{43}").matches(token))
            require(Regex("[A-Za-z0-9_-]{43}").matches(refresh))
            val device = json.text("deviceId")
            val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
            require(uuid.matches(device))
            val pending =
                if (json.has("pendingRequestId")) {
                    json.text("pendingRequestId")
                } else {
                    null
                }
            require(pending == null || uuid.matches(pending))
            val accessExpiry = Instant.parse(json.text("expiresAt"))
            val refreshExpiry = Instant.parse(json.text("refreshExpiresAt"))
            require(refreshExpiry >= accessExpiry)
            return DeviceSession(
                origin,
                LoginResult(
                    token,
                    SessionInfo(environment, accessExpiry),
                    refresh,
                    refreshExpiry,
                    device,
                ),
                pending,
            )
        } catch (_: JsonParseException) {
            throw IOException("Invalid saved login")
        } catch (_: IllegalArgumentException) {
            throw IOException("Invalid saved login")
        }
    }

    private fun JsonObject.text(name: String): String {
        val value = get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }
}
