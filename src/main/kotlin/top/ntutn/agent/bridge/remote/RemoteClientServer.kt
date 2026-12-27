package top.ntutn.agent.bridge.remote

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import top.ntutn.agent.bridge.FatalErrorHandler
import top.ntutn.agent.bridge.desktop.DesktopApi
import top.ntutn.agent.bridge.desktop.validDesktopImageId
import top.ntutn.agent.bridge.json

/** Dedicated client listener. Even a peer on loopback needs a remote session. */
internal class RemoteClientServer(
    port: Int,
    private val environment: String,
    private val auth: RemoteAuth,
    private val desktop: DesktopApi,
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val active = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val server =
        try {
            HttpServer.create(InetSocketAddress("127.0.0.1", port), 16)
        } catch (error: BindException) {
            LoggerFactory.getLogger(RemoteClientServer::class.java)
                .error("无法绑定远程客户端端口 environment={} port={}", environment, port)
            throw error
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + FatalErrorHandler.context)

    val port: Int
        get() = server.address.port

    init {
        server.createContext("/") { exchange ->
            scope
                .launch {
                    val deadlineMs =
                        if (
                            isOriginalImageRequest(
                                exchange.requestMethod,
                                exchange.requestURI.rawPath,
                                exchange.requestURI.rawQuery,
                            )
                        ) {
                            ORIGINAL_IMAGE_DEADLINE_MS
                        } else {
                            DEFAULT_DEADLINE_MS
                        }
                    val deadline =
                        scope.launch {
                            delay(deadlineMs)
                            exchange.close()
                        }
                    try {
                        handle(exchange)
                    } catch (_: IOException) {
                        // The client or HTTPS proxy may disconnect at any point.
                    } finally {
                        deadline.cancel()
                        exchange.close()
                    }
                }
                .invokeOnCompletion { exchange.close() }
        }
        server.start()
    }

    fun activate() {
        active.set(true)
    }

    private suspend fun handle(exchange: HttpExchange) {
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
        val route = exchange.requestMethod to exchange.requestURI.rawPath
        if (
            exchange.requestURI.rawPath.startsWith("/api/v1/auth/") &&
                exchange.requestURI.rawQuery != null
        ) {
            error(exchange, 400, "invalid_request")
            return
        }
        if (route in setOf("POST" to "/api/v1/auth/refresh", "POST" to "/api/v1/auth/revoke")) {
            if (!active.get()) {
                error(exchange, 503, "unavailable")
            } else {
                deviceRequest(exchange, route.second.endsWith("/refresh"))
            }
            return
        }
        if (route == ("POST" to "/api/v1/auth/login")) {
            if (!active.get()) {
                error(exchange, 503, "unavailable")
            } else {
                login(exchange)
            }
            return
        }
        if (!isProtectedRoute(route.first, route.second)) {
            error(exchange, 404, "not_found")
            return
        }
        val token =
            exchange.requestHeaders["Authorization"]
                ?.singleOrNull()
                ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                ?.substring(7)
        if (token == null) {
            unauthorized(exchange)
            return
        }
        val session = auth.session(token)
        if (session == null) {
            unauthorized(exchange)
            return
        }
        if (!active.get()) {
            error(exchange, 503, "unavailable")
            return
        }
        when (route) {
            "GET" to "/api/v1/auth/session" -> {
                sendSession(exchange, session.expiresAt)
            }
            "POST" to "/api/v1/auth/logout" -> {
                val revoked =
                    try {
                        auth.logout(token)
                    } catch (_: IOException) {
                        error(exchange, 503, "unavailable")
                        return
                    }
                if (revoked) {
                    exchange.sendResponseHeaders(204, -1)
                } else {
                    unauthorized(exchange)
                }
            }
            "GET" to "/desktop/events" -> {
                events(exchange, token)
            }
            else -> {
                desktop.handle(exchange, remote = true)
            }
        }
    }

    private suspend fun login(exchange: HttpExchange) {
        val credentials = loginBody(exchange)
        if (credentials == null) {
            error(exchange, 400, "invalid_request")
            return
        }
        sendLoginResult(
            exchange,
            auth.login(
                exchange.remoteAddress.address.hostAddress,
                credentials.username,
                credentials.password,
                credentials.totp,
                credentials.rememberDevice,
            ),
        )
    }

    private suspend fun deviceRequest(exchange: HttpExchange, refresh: Boolean) {
        val fields =
            authBody(
                exchange,
                if (refresh) {
                    setOf("refreshToken", "requestId")
                } else {
                    setOf("refreshToken")
                },
            )
        val token = fields?.get("refreshToken")
        val requestId = fields?.get("requestId")
        if (
            token == null ||
                RemoteTokens.digest(token) == null ||
                (refresh && (requestId == null || !RemoteTokens.requestPattern.matches(requestId)))
        ) {
            error(exchange, 400, "invalid_request")
            return
        }
        if (refresh) {
            sendLoginResult(
                exchange,
                auth.refresh(
                    exchange.remoteAddress.address.hostAddress,
                    token,
                    checkNotNull(requestId),
                ),
            )
        } else {
            try {
                if (auth.revokeDevice(token)) {
                    exchange.sendResponseHeaders(204, -1)
                } else {
                    unauthorized(exchange)
                }
            } catch (_: IOException) {
                error(exchange, 503, "unavailable")
            }
        }
    }

    private fun sendLoginResult(exchange: HttpExchange, result: RemoteLogin) {
        when (result) {
            is RemoteLogin.Success -> {
                val body =
                    json(
                        "environment" to environment,
                        "token" to result.token,
                        "expiresAt" to Instant.ofEpochMilli(result.expiresAt).toString(),
                    )
                if (result.refreshToken != null) {
                    body.addProperty("refreshToken", result.refreshToken)
                    body.addProperty(
                        "refreshExpiresAt",
                        Instant.ofEpochMilli(checkNotNull(result.refreshExpiresAt)).toString(),
                    )
                    body.addProperty("deviceId", result.deviceId)
                }
                sendJson(exchange, 200, body.toString())
            }
            RemoteLogin.Invalid -> {
                unauthorized(exchange)
            }
            RemoteLogin.Conflict -> {
                error(exchange, 409, "refresh_conflict")
            }
            is RemoteLogin.Limited -> {
                exchange.responseHeaders.set("Retry-After", result.retryAfterSeconds.toString())
                error(exchange, 429, "rate_limited")
            }
            RemoteLogin.Unavailable -> {
                error(exchange, 503, "unavailable")
            }
        }
    }

    private suspend fun events(exchange: HttpExchange, token: String) = coroutineScope {
        val stream = coroutineContext.job
        val session = auth.attachStream(token, stream)
        if (session == null) {
            unauthorized(exchange)
            return@coroutineScope
        }
        // Close the socket from a separate coroutine even if a slow peer is blocking a write.
        val closeOnEnd =
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    delay((session.expiresAt - now()).coerceAtLeast(0))
                    stream.cancel()
                } finally {
                    exchange.close()
                }
            }
        try {
            currentCoroutineContext().ensureActive()
            desktop.handle(exchange, remote = true)
        } finally {
            closeOnEnd.cancel()
            withContext(NonCancellable) { auth.detachStream(token, stream) }
        }
    }

    private fun sendSession(exchange: HttpExchange, expiresAt: Long, token: String? = null) {
        val body =
            json(
                "environment" to environment,
                "expiresAt" to Instant.ofEpochMilli(expiresAt).toString(),
            )
        if (token != null) {
            body.addProperty("token", token)
        }
        sendJson(exchange, 200, body.toString())
    }

    private fun unauthorized(exchange: HttpExchange) {
        exchange.responseHeaders.set("WWW-Authenticate", "Bearer")
        error(exchange, 401, "unauthorized")
    }

    private fun error(exchange: HttpExchange, status: Int, code: String) {
        sendJson(exchange, status, json("error" to code).toString())
    }

    private fun sendJson(exchange: HttpExchange, status: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                server.stop(0)
            } finally {
                runBlocking { scope.coroutineContext.job.cancelAndJoin() }
            }
        }
    }

    companion object {
        private const val DEFAULT_DEADLINE_MS = 35_000L
        private const val ORIGINAL_IMAGE_DEADLINE_MS = 90_000L
        private val protectedRoutes =
            setOf(
                "GET" to "/api/v1/auth/session",
                "POST" to "/api/v1/auth/logout",
                "GET" to "/desktop/snapshot",
                "GET" to "/desktop/events",
                "GET" to "/desktop/directories",
                "POST" to "/desktop/conversations",
                "POST" to "/desktop/messages",
            )

        private fun isDesktopImagePath(rawPath: String): Boolean =
            rawPath.startsWith("/desktop/images/") &&
                validDesktopImageId(rawPath.removePrefix("/desktop/images/"))

        private fun isProtectedRoute(method: String, rawPath: String): Boolean =
            (method to rawPath) in protectedRoutes ||
                (method == "GET" && isDesktopImagePath(rawPath))

        private fun isOriginalImageRequest(
            method: String,
            rawPath: String,
            rawQuery: String?,
        ): Boolean =
            method == "GET" && isDesktopImagePath(rawPath) && rawQuery != "variant=preview"
    }
}
