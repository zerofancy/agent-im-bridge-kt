package top.ntutn.agent.bridge.android

import com.google.gson.JsonObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink

internal enum class ChatImageVariant(val wireValue: String) {
    PREVIEW("preview"),
    ORIGINAL("original"),
}

internal interface ChatImageTransport {
    suspend fun fetchImage(
        origin: HttpUrl,
        token: String,
        imageId: String,
        variant: ChatImageVariant,
        sink: BufferedSink,
    ): String
}

internal interface DirectoryTransport {
    suspend fun listDirectories(
        origin: HttpUrl,
        token: String,
        path: String? = null,
        showHidden: Boolean = false,
    ): DirectoryListing
}

internal interface ChatTransport {
    suspend fun snapshot(origin: HttpUrl, token: String, conversationId: String?): ChatSnapshot

    fun events(origin: HttpUrl, token: String, conversationId: String): Flow<ChatSnapshot>

    suspend fun create(origin: HttpUrl, token: String, id: String)

    suspend fun send(
        origin: HttpUrl,
        token: String,
        conversationId: String,
        requestId: String,
        prompt: String,
    )
}

internal class ChatHttpFailure(
    val status: Int,
    val retryAfter: Int? = null,
    val errorCode: String? = null,
    val serverMessage: String? = null,
) : IOException()

internal class ChatPayloadTooLarge : IOException("Chat response exceeds 8 MiB")

internal class ChatInputFailure(message: String = "Invalid chat input") : IOException(message)

private const val MAX_SNAPSHOT_BYTES = 8L * 1024 * 1024
private const val MAX_DIRECTORY_BYTES = 1024L * 1024
private const val MAX_ERROR_BODY_BYTES = 4L * 1024
private const val MAX_PREVIEW_IMAGE_BYTES = 2L * 1024 * 1024
private const val MAX_ORIGINAL_IMAGE_BYTES = 10L * 1024 * 1024
private const val MAX_REQUEST_BYTES = 128 * 1024
private const val MAX_PROMPT_LENGTH = 32_000
private val acceptedImageMimes = setOf("image/jpeg", "image/png", "image/webp")

internal class ChatClient(baseClient: OkHttpClient = OkHttpClient()) :
    ChatTransport, ChatImageTransport, DirectoryTransport {
    private val http = baseClient.bridgeClientBuilder().callTimeout(15, TimeUnit.SECONDS).build()
    private val streaming =
        http
            .newBuilder()
            .readTimeout(40, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
    private val previewImages =
        baseClient.bridgeClientBuilder().callTimeout(30, TimeUnit.SECONDS).build()
    private val originalImages =
        baseClient.bridgeClientBuilder().callTimeout(90, TimeUnit.SECONDS).build()

    override suspend fun snapshot(
        origin: HttpUrl,
        token: String,
        conversationId: String?,
    ): ChatSnapshot {
        val request = request(origin, token, "snapshot", conversationId).build()
        return http.executeBridgeCall(request) { response ->
            response.requireSuccess()
            decodeSelection(response.readChatBytes(), conversationId)
        }
    }

    override fun events(
        origin: HttpUrl,
        token: String,
        conversationId: String,
    ): Flow<ChatSnapshot> =
        callbackFlow {
                val request =
                    request(origin, token, "events", conversationId)
                        .header("Accept", "text/event-stream")
                        .build()
                val call = streaming.newCall(request)
                call.enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            close(e)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            try {
                                response.use {
                                    it.requireSuccess()
                                    val body = it.body ?: throw ChatProtocolFailure()
                                    val type = body.contentType()
                                    if (type?.type != "text" || type.subtype != "event-stream") {
                                        throw ChatProtocolFailure()
                                    }
                                    readSnapshots(body.source(), MAX_SNAPSHOT_BYTES) { bytes ->
                                        trySend(decodeSelection(bytes, conversationId)).isSuccess
                                    }
                                }
                                close()
                            } catch (e: IOException) {
                                close(e)
                            }
                        }
                    }
                )
                awaitClose { call.cancel() }
            }
            .buffer(Channel.CONFLATED)

    override suspend fun create(origin: HttpUrl, token: String, id: String) {
        requireInputId(id)
        val bytes = JsonObject().apply { addProperty("id", id) }.toString().toByteArray()
        post(origin, token, "conversations", bytes, "id", id)
    }

    override suspend fun send(
        origin: HttpUrl,
        token: String,
        conversationId: String,
        requestId: String,
        prompt: String,
    ) {
        post(
            origin,
            token,
            "messages",
            encodeChatMessage(conversationId, requestId, prompt),
            "requestId",
            requestId,
        )
    }

    override suspend fun listDirectories(
        origin: HttpUrl,
        token: String,
        path: String?,
        showHidden: Boolean,
    ): DirectoryListing {
        require(origin.isHttps)
        val url = origin.newBuilder().encodedPath("/desktop/directories").query(null).fragment(null)
        if (path != null) {
            url.addQueryParameter("path", path)
        }
        if (showHidden) {
            url.addQueryParameter("showHidden", "true")
        }
        val request =
            Request.Builder()
                .url(url.build())
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .build()
        return http.executeBridgeCall(request) { response ->
            response.requireDirectorySuccess()
            decodeDirectoryListing(response.readBoundedBytes(MAX_DIRECTORY_BYTES))
        }
    }

    override suspend fun fetchImage(
        origin: HttpUrl,
        token: String,
        imageId: String,
        variant: ChatImageVariant,
        sink: BufferedSink,
    ): String {
        require(origin.isHttps)
        if (!validChatImageId(imageId)) {
            throw ChatInputFailure("Invalid image id")
        }
        val url =
            origin
                .newBuilder()
                .encodedPath("/desktop/images/$imageId")
                .query(null)
                .fragment(null)
                .addQueryParameter("variant", variant.wireValue)
                .build()
        val request =
            Request.Builder()
                .url(url)
                .header("Accept", "image/jpeg, image/png, image/webp")
                .header("Authorization", "Bearer $token")
                .build()
        val client =
            when (variant) {
                ChatImageVariant.PREVIEW -> {
                    previewImages
                }
                ChatImageVariant.ORIGINAL -> {
                    originalImages
                }
            }
        val maxBytes =
            when (variant) {
                ChatImageVariant.PREVIEW -> {
                    MAX_PREVIEW_IMAGE_BYTES
                }
                ChatImageVariant.ORIGINAL -> {
                    MAX_ORIGINAL_IMAGE_BYTES
                }
            }
        return client.executeBridgeCall(request) { response ->
            response.requireSuccess()
            val body = response.body
            val type = body.contentType() ?: throw ChatProtocolFailure()
            val mime = "${type.type}/${type.subtype}".lowercase()
            if (mime !in acceptedImageMimes) {
                throw ChatProtocolFailure()
            }
            val declaredLength = body.contentLength()
            if (declaredLength > maxBytes) {
                throw ChatPayloadTooLarge()
            }
            val source = body.source()
            val scratch = Buffer()
            var total = 0L
            while (true) {
                val read = source.read(scratch, 8_192L)
                if (read == -1L) {
                    break
                }
                total += read
                if (total > maxBytes) {
                    throw ChatPayloadTooLarge()
                }
                sink.write(scratch, read)
            }
            if (total == 0L) {
                throw ChatProtocolFailure()
            }
            sink.flush()
            mime
        }
    }

    private suspend fun post(
        origin: HttpUrl,
        token: String,
        route: String,
        bytes: ByteArray,
        idField: String,
        expectedId: String,
    ) {
        val request = request(origin, token, route).post(bytes.oneShotJsonBody()).build()
        http.executeBridgeCall(request) { response ->
            response.requireSuccess()
            val result = decodeChatObject(response.readChatBytes())
            if (result.requiredId(idField) != expectedId) {
                throw ChatProtocolFailure()
            }
        }
    }

    private fun request(
        origin: HttpUrl,
        token: String,
        route: String,
        conversationId: String? = null,
    ): Request.Builder {
        require(origin.isHttps)
        val url = origin.newBuilder().encodedPath("/desktop/$route").query(null).fragment(null)
        if (conversationId != null) {
            requireInputId(conversationId)
            url.addQueryParameter("conversationId", conversationId)
        }
        return Request.Builder()
            .url(url.build())
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $token")
    }
}

/** Validate before saving a pending request and reuse precisely the same encoding when sending. */
internal fun validateChatMessage(conversationId: String, requestId: String, prompt: String) {
    encodeChatMessage(conversationId, requestId, prompt)
}

private fun encodeChatMessage(
    conversationId: String,
    requestId: String,
    prompt: String,
): ByteArray {
    requireInputId(conversationId)
    requireInputId(requestId)
    if (
        prompt.length > MAX_PROMPT_LENGTH ||
            prompt.isBlank() ||
            !Charsets.UTF_8.newEncoder().canEncode(prompt)
    ) {
        throw ChatInputFailure()
    }
    val bytes =
        JsonObject()
            .apply {
                addProperty("conversationId", conversationId)
                addProperty("requestId", requestId)
                addProperty("prompt", prompt)
            }
            .toString()
            .toByteArray(Charsets.UTF_8)
    if (bytes.size > MAX_REQUEST_BYTES) {
        throw ChatInputFailure()
    }
    return bytes
}

private fun requireInputId(value: String) {
    if (!validChatId(value)) {
        throw ChatInputFailure()
    }
}

private fun Response.requireSuccess() {
    if (code != 200) {
        throw ChatHttpFailure(code, header("Retry-After")?.toIntOrNull()?.takeIf { it > 0 })
    }
}

private fun Response.requireDirectorySuccess() {
    if (code == 200) {
        return
    }
    val retryAfter = header("Retry-After")?.toIntOrNull()?.takeIf { it > 0 }
    var errorCode: String? = null
    var serverMessage: String? = null
    try {
        val source = body.source()
        if (!source.request(MAX_ERROR_BODY_BYTES + 1)) {
            val parsed = decodeChatObject(source.readByteArray())
            errorCode =
                parsed["error"]
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString
            serverMessage =
                parsed["message"]
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString
        }
    } catch (_: IOException) {
        // Ignore unparseable error bodies and fall back to HTTP status handling.
    }
    throw ChatHttpFailure(code, retryAfter, errorCode, serverMessage)
}

private fun Response.readChatBytes(): ByteArray = readBoundedBytes(MAX_SNAPSHOT_BYTES)

private fun Response.readBoundedBytes(limit: Long): ByteArray {
    val source = body.source()
    if (source.request(limit + 1)) {
        throw ChatPayloadTooLarge()
    }
    return source.readByteArray()
}

private fun decodeSelection(bytes: ByteArray, conversationId: String?): ChatSnapshot {
    val snapshot = decodeChatSnapshot(bytes)
    val selected = snapshot.selected
    if (selected != null && selected.id != conversationId) {
        throw ChatProtocolFailure()
    }
    return snapshot
}
