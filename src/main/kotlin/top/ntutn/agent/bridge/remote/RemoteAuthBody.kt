package top.ntutn.agent.bridge.remote

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.sun.net.httpserver.HttpExchange
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.runInterruptible

internal class LoginCredentials(
    val username: String,
    val password: String,
    val totp: String,
    val rememberDevice: Boolean,
)

internal suspend fun loginBody(exchange: HttpExchange): LoginCredentials? {
    val fields =
        authBody(exchange, setOf("username", "password", "totp", "rememberDevice")) ?: return null
    val username = fields["username"] ?: return null
    val password = fields["password"] ?: return null
    val totp = fields["totp"] ?: return null
    if (
        username.isBlank() ||
            username.toByteArray(Charsets.UTF_8).size > 256 ||
            password.toByteArray(Charsets.UTF_8).size !in 1..1024 ||
            totp.length != 6 ||
            totp.any { it !in '0'..'9' }
    ) {
        return null
    }
    return LoginCredentials(username, password, totp, fields["rememberDevice"] == "true")
}

internal suspend fun authBody(exchange: HttpExchange, allowed: Set<String>): Map<String, String>? {
    val mediaType = exchange.requestHeaders["Content-Type"]?.singleOrNull()?.substringBefore(';')
    if (mediaType?.trim()?.equals("application/json", ignoreCase = true) != true) {
        return null
    }
    val limit = 8 * 1024
    val bytes = runInterruptible { exchange.requestBody.readNBytes(limit + 1) }
    if (bytes.size > limit) {
        return null
    }
    val input =
        try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return null
        }
    return try {
        JsonReader(input.reader()).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.beginObject()
            val fields = mutableMapOf<String, String>()
            while (reader.hasNext()) {
                val name = reader.nextName()
                if (name !in allowed || name in fields) {
                    return null
                }
                if (name == "rememberDevice") {
                    if (reader.peek() != JsonToken.BOOLEAN) {
                        return null
                    }
                    fields[name] = reader.nextBoolean().toString()
                } else {
                    if (reader.peek() != JsonToken.STRING) {
                        return null
                    }
                    fields[name] = reader.nextString()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                return null
            }
            fields
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}
