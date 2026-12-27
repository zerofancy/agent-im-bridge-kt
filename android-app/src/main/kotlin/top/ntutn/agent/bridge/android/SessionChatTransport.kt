package top.ntutn.agent.bridge.android

import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import okhttp3.HttpUrl
import okio.BufferedSink

/** The controller's token is a device identity; actual bearers are fetched for every request. */
internal class SessionChatTransport(
    private val sessions: DeviceSessionManager,
    private val delegate: ChatTransport = ChatClient(),
    private val imageDelegate: ChatImageTransport? = delegate as? ChatImageTransport,
    private val directoryDelegate: DirectoryTransport? = delegate as? DirectoryTransport,
) : ChatTransport, ChatImageTransport, DirectoryTransport {
    override suspend fun snapshot(
        origin: HttpUrl,
        token: String,
        conversationId: String?,
    ): ChatSnapshot =
        authenticated(origin, token, replayRead = true) {
            delegate.snapshot(origin, it, conversationId)
        }

    override fun events(
        origin: HttpUrl,
        token: String,
        conversationId: String,
    ): Flow<ChatSnapshot> = flow {
        val access = access(origin, token)
        try {
            emitAll(delegate.events(origin, access, conversationId))
        } catch (failure: ChatHttpFailure) {
            if (failure.status != 401) {
                throw failure
            }
            val renewed = access(origin, token, access)
            try {
                emitAll(delegate.events(origin, renewed, conversationId))
            } catch (second: ChatHttpFailure) {
                if (second.status == 401) {
                    throw IOException("Renewed access rejected")
                }
                throw second
            }
        }
    }

    override suspend fun create(origin: HttpUrl, token: String, id: String) {
        authenticated(origin, token, replayRead = false) { delegate.create(origin, it, id) }
    }

    override suspend fun send(
        origin: HttpUrl,
        token: String,
        conversationId: String,
        requestId: String,
        prompt: String,
    ) {
        authenticated(origin, token, replayRead = false) {
            delegate.send(origin, it, conversationId, requestId, prompt)
        }
    }

    override suspend fun fetchImage(
        origin: HttpUrl,
        token: String,
        imageId: String,
        variant: ChatImageVariant,
        sink: BufferedSink,
    ): String {
        val loader = checkNotNull(imageDelegate) { "Image transport is not configured" }
        return authenticated(origin, token, replayRead = true) {
            loader.fetchImage(origin, it, imageId, variant, sink)
        }
    }

    override suspend fun listDirectories(
        origin: HttpUrl,
        token: String,
        path: String?,
        showHidden: Boolean,
    ): DirectoryListing {
        val browser = checkNotNull(directoryDelegate) { "Directory transport is not configured" }
        return authenticated(origin, token, replayRead = true) {
            browser.listDirectories(origin, it, path, showHidden)
        }
    }

    private suspend fun <T> authenticated(
        origin: HttpUrl,
        device: String,
        replayRead: Boolean,
        block: suspend (String) -> T,
    ): T {
        val token = access(origin, device)
        return try {
            block(token)
        } catch (failure: ChatHttpFailure) {
            if (failure.status != 401) {
                throw failure
            }
            val renewed = access(origin, device, token)
            if (!replayRead) {
                // Keep the existing pending journal; the user can confirm/retry the same ID.
                throw IOException("Authentication renewed; submission not replayed")
            }
            try {
                block(renewed)
            } catch (second: ChatHttpFailure) {
                if (second.status == 401) {
                    throw IOException("Renewed access rejected")
                }
                throw second
            }
        }
    }

    private suspend fun access(origin: HttpUrl, device: String, rejected: String? = null): String =
        try {
            sessions.access(origin, device, rejected)
        } catch (_: LoginExpired) {
            throw ChatHttpFailure(401)
        } catch (failure: AuthHttpFailure) {
            // A refresh conflict or outage must never be interpreted as a revoked login.
            throw ChatHttpFailure(failure.status, failure.retryAfter)
        }
}
