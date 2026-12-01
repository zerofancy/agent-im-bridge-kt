package top.ntutn.agent.bridge.remote

import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.future.await
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*
import top.ntutn.agent.bridge.desktop.DesktopApi
import top.ntutn.agent.bridge.desktop.DesktopHistory
import top.ntutn.agent.bridge.storage.SessionKey
import top.ntutn.agent.bridge.storage.SessionStore

class RemoteDeviceHttpTest {
    @TempDir lateinit var root: Path

    @Test
    fun `durable endpoints gate activation validate bodies and separate token purposes`(): Unit =
        runBlocking {
            val environment = RuntimeEnvironment(root, "dev", "test")
            val directory = environment.directory
            val runner =
                object : AgentRunner {
                    override suspend fun run(
                        prompt: String,
                        sessionId: String?,
                        workspace: Path,
                        sandboxMode: SandboxMode,
                        onSession: suspend (String) -> Unit,
                    ): AgentResult = error("No model execution")

                    override fun close() = Unit
                }
            val history = DesktopHistory(directory.resolve("history.json"))
            ChatService(
                    runner,
                    SessionStore(directory.resolve("sessions.json")),
                    { chat, _ ->
                        SessionKey("test", chat, root.toString(), root.resolve("model").toString())
                    },
                    localReplies = history,
                    sender = ReplySender { _, _ -> error("No IM sends") },
                )
                .use { service ->
                    DesktopApi(history, service, json("apiVersion" to 1, "environment" to "dev"))
                        .use { desktop ->
                            writeRemoteAuthFixture(directory)
                            val auth =
                                RemoteAuth(checkNotNull(RemoteAccessStore.load(directory))) {
                                    REMOTE_FIXTURE_TIME
                                }
                            RemoteClientServer(0, "dev", auth, desktop, { REMOTE_FIXTURE_TIME })
                                .use { server ->
                                    HttpClient.newHttpClient().use { client ->
                                        val base = "http://127.0.0.1:${server.port}"
                                        suspend fun request(
                                            route: String,
                                            body: String? = null,
                                            token: String? = null,
                                        ): HttpResponse<String> {
                                            val builder =
                                                HttpRequest.newBuilder(URI.create(base + route))
                                            if (body != null) {
                                                builder
                                                    .header("Content-Type", "application/json")
                                                    .POST(HttpRequest.BodyPublishers.ofString(body))
                                            }
                                            if (token != null) {
                                                builder.header("Authorization", "Bearer $token")
                                            }
                                            return client
                                                .sendAsync(
                                                    builder.build(),
                                                    HttpResponse.BodyHandlers.ofString(),
                                                )
                                                .await()
                                        }
                                        val refreshRoute = "/api/v1/auth/refresh"
                                        val revokeRoute = "/api/v1/auth/revoke"
                                        val loginRoute = "/api/v1/auth/login"
                                        val sessionRoute = "/api/v1/auth/session"
                                        assertEquals(503, request(refreshRoute, "{}").statusCode())
                                        assertEquals(503, request(revokeRoute, "{}").statusCode())
                                        server.activate()
                                        val credentials =
                                            json(
                                                "username" to "zero",
                                                "password" to REMOTE_FIXTURE_PASSWORD,
                                                "totp" to REMOTE_FIXTURE_CODE,
                                            )
                                        credentials.addProperty("rememberDevice", "true")
                                        assertEquals(
                                            400,
                                            request(loginRoute, credentials.toString()).statusCode(),
                                        )
                                        credentials.addProperty("rememberDevice", true)
                                        val login = request(loginRoute, credentials.toString())
                                        assertEquals(200, login.statusCode())
                                        val initial =
                                            JsonParser.parseString(login.body()).asJsonObject
                                        assertEquals("dev", initial["environment"].asString)
                                        val access = initial["token"].asString
                                        val refresh = initial["refreshToken"].asString
                                        assertEquals(
                                            401,
                                            request(sessionRoute, token = refresh).statusCode(),
                                        )
                                        assertEquals(
                                            401,
                                            request("/desktop/snapshot", token = refresh)
                                                .statusCode(),
                                        )
                                        assertEquals(400, request(refreshRoute, "{}").statusCode())
                                        assertEquals(
                                            400,
                                            request(
                                                    refreshRoute,
                                                    json(
                                                            "refreshToken" to refresh,
                                                            "requestId" to "wrong",
                                                        )
                                                        .toString(),
                                                )
                                                .statusCode(),
                                        )
                                        val id = UUID.randomUUID().toString()
                                        val body =
                                            json("refreshToken" to refresh, "requestId" to id)
                                                .toString()
                                        val duplicate =
                                            """{"refreshToken":"$refresh","refreshToken":"$refresh","requestId":"$id"}"""
                                        assertEquals(
                                            400,
                                            request(refreshRoute, duplicate).statusCode(),
                                        )
                                        assertEquals(
                                            400,
                                            request("$refreshRoute?refreshToken=$refresh", body)
                                                .statusCode(),
                                        )
                                        assertEquals(
                                            401,
                                            request(
                                                    refreshRoute,
                                                    json(
                                                            "refreshToken" to access,
                                                            "requestId" to id,
                                                        )
                                                        .toString(),
                                                )
                                                .statusCode(),
                                        )
                                        val renewed = request(refreshRoute, body)
                                        assertEquals(200, renewed.statusCode())
                                        assertEquals(
                                            "no-store",
                                            renewed
                                                .headers()
                                                .firstValue("Cache-Control")
                                                .orElseThrow(),
                                        )
                                        val replay = request(refreshRoute, body)
                                        assertEquals(200, replay.statusCode())
                                        assertEquals(renewed.body(), replay.body())
                                        val token =
                                            JsonParser.parseString(renewed.body())
                                                .asJsonObject["token"]
                                                .asString
                                        assertEquals(
                                            401,
                                            request(sessionRoute, token = access).statusCode(),
                                        )
                                        assertEquals(
                                            200,
                                            request(sessionRoute, token = token).statusCode(),
                                        )
                                        assertEquals(
                                            204,
                                            request(
                                                    revokeRoute,
                                                    json("refreshToken" to refresh).toString(),
                                                )
                                                .statusCode(),
                                        )
                                        assertEquals(
                                            401,
                                            request(sessionRoute, token = token).statusCode(),
                                        )
                                        assertEquals(
                                            401,
                                            request(
                                                    revokeRoute,
                                                    json("refreshToken" to refresh).toString(),
                                                )
                                                .statusCode(),
                                        )
                                    }
                                }
                        }
                }
        }
}
