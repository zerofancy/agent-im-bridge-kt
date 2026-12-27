package top.ntutn.agent.bridge.desktop

import com.google.gson.JsonParser
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.test.*
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.*
import top.ntutn.agent.bridge.storage.SessionKey
import top.ntutn.agent.bridge.storage.SessionStore

class DesktopDirectoriesTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `lists subdirectories sorted case-insensitively and filters hidden by default`(): Unit =
        runBlocking {
            val home = Files.createDirectory(temp.resolve("home")).toRealPath()
            Files.createDirectory(home.resolve("zeta"))
            Files.createDirectory(home.resolve("Alpha"))
            Files.createDirectory(home.resolve("beta work"))
            Files.createDirectory(home.resolve("c++ 目录"))
            Files.createDirectory(home.resolve(".hidden-dir"))
            Files.writeString(home.resolve("plain.txt"), "not a dir")

            val browser = DesktopDirectories(homeDirectory = { home }, rootDirectories = { listOf(temp.root) })
            val defaultResult = browser.browse(null)
            assertIs<DirectoryBrowseResult.Success>(defaultResult)
            val body = defaultResult.body
            assertEquals(home.toString(), body["path"].asString)
            assertEquals(home.parent.toString(), body["parent"].asString)
            assertEquals(home.toString(), body["home"].asString)
            assertFalse(body["truncated"].asBoolean)
            val names =
                body.getAsJsonArray("entries").map { it.asJsonObject["name"].asString }
            assertEquals(listOf("Alpha", "beta work", "c++ 目录", "zeta"), names)

            val hiddenResult = browser.browse("showHidden=true")
            assertIs<DirectoryBrowseResult.Success>(hiddenResult)
            val hiddenNames =
                hiddenResult.body.getAsJsonArray("entries").map { it.asJsonObject["name"].asString }
            assertEquals(listOf(".hidden-dir", "Alpha", "beta work", "c++ 目录", "zeta"), hiddenNames)
            val hiddenEntry =
                hiddenResult.body.getAsJsonArray("entries")[0].asJsonObject
            assertTrue(hiddenEntry["hidden"].asBoolean)
            assertTrue(hiddenEntry["readable"].asBoolean)
        }

    @Test
    fun `expands tilde and decodes percent-encoded special characters without turning plus into space`():
        Unit = runBlocking {
        val home = Files.createDirectory(temp.resolve("home")).toRealPath()
        val special = Files.createDirectory(home.resolve("c++ 工作%dir")).toRealPath()
        Files.createDirectory(special.resolve("nested"))

        val browser = DesktopDirectories(homeDirectory = { home })
        val tilde = browser.browse("path=~")
        assertIs<DirectoryBrowseResult.Success>(tilde)
        assertEquals(home.toString(), tilde.body["path"].asString)

        val encodedSpecial =
            "path=" +
                URLEncoder.encode(special.toString(), Charsets.UTF_8).replace("+", "%20")
        val direct = browser.browse(encodedSpecial)
        assertIs<DirectoryBrowseResult.Success>(direct)
        assertEquals(special.toString(), direct.body["path"].asString)
        assertEquals(
            listOf("nested"),
            direct.body.getAsJsonArray("entries").map { it.asJsonObject["name"].asString },
        )

        val tildeSub = browser.browse("path=~%2Fc++%20%E5%B7%A5%E4%BD%9C%25dir")
        assertIs<DirectoryBrowseResult.Success>(tildeSub)
        assertEquals(special.toString(), tildeSub.body["path"].asString)
    }

    @Test
    fun `rejects relative paths, files, missing directories, and malformed queries`(): Unit =
        runBlocking {
            val home = Files.createDirectory(temp.resolve("home")).toRealPath()
            val file = Files.writeString(home.resolve("doc.txt"), "hello")
            val browser = DesktopDirectories(homeDirectory = { home })

            val relative = browser.browse("path=relative/dir")
            assertIs<DirectoryBrowseResult.Error>(relative)
            assertEquals(400, relative.status)
            assertEquals("invalid_path", relative.code)

            val notDir =
                browser.browse(
                    "path=" + URLEncoder.encode(file.toString(), Charsets.UTF_8).replace("+", "%20")
                )
            assertIs<DirectoryBrowseResult.Error>(notDir)
            assertEquals(400, notDir.status)
            assertEquals("not_a_directory", notDir.code)

            val missing =
                browser.browse(
                    "path=" +
                        URLEncoder.encode(home.resolve("missing").toString(), Charsets.UTF_8)
                            .replace("+", "%20")
                )
            assertIs<DirectoryBrowseResult.Error>(missing)
            assertEquals(404, missing.status)
            assertEquals("directory_not_found", missing.code)

            for (badQuery in listOf("unknown=1", "showHidden=yes", "path=%ZZ", "path=a&path=b")) {
                val invalid = browser.browse(badQuery)
                assertIs<DirectoryBrowseResult.Error>(invalid)
                assertEquals(400, invalid.status)
                assertEquals("invalid_query", invalid.code)
            }
        }

    @Test
    fun `caps returned entries and marks response truncated`(): Unit = runBlocking {
        val home = Files.createDirectory(temp.resolve("home")).toRealPath()
        for (i in 1..6) {
            Files.createDirectory(home.resolve("dir-$i"))
        }
        val browser = DesktopDirectories(homeDirectory = { home }, maxEntries = 3, maxScan = 20)
        val result = browser.browse(null)
        assertIs<DirectoryBrowseResult.Success>(result)
        assertTrue(result.body["truncated"].asBoolean)
        assertEquals(
            listOf("dir-1", "dir-2", "dir-3"),
            result.body.getAsJsonArray("entries").map { it.asJsonObject["name"].asString },
        )
    }

    @Test
    fun `desktop http endpoint serves directories and returns structured error codes`(): Unit =
        runBlocking {
            val home = Files.createDirectory(temp.resolve("home")).toRealPath()
            val child = Files.createDirectory(home.resolve("repo")).toRealPath()
            val history = DesktopHistory(temp.resolve("history.json"))
            val runner =
                object : AgentRunner {
                    override suspend fun run(
                        prompt: String,
                        sessionId: String?,
                        workspace: Path,
                        sandboxMode: SandboxMode,
                        onSession: suspend (String) -> Unit,
                    ): AgentResult = error("unused")

                    override fun close() = Unit
                }
            val service =
                ChatService(
                    runner,
                    SessionStore(temp.resolve("sessions.json")),
                    { chat, _ ->
                        SessionKey("test-app", chat, home.toString(), temp.resolve("model").toString())
                    },
                    localReplies = history,
                    sender = ReplySender { _, _ -> CompletableFuture.completedFuture(Unit) },
                )
            val lifecycle = RuntimeLifecycle(RuntimeEnvironment(temp, "dev", "test"))
            val api =
                DesktopApi(
                    history,
                    service,
                    json("apiVersion" to 1, "bootId" to lifecycle.bootId, "environment" to "dev"),
                    DesktopDirectories(homeDirectory = { home }),
                )
            val control = RuntimeControl(lifecycle, service, api)
            try {
                val endpoint = JsonFiles.read(temp.resolve("environments/dev/control/endpoint.json"))!!
                val port = endpoint["port"].asInt
                val token = endpoint["token"].asString
                val http = HttpClient.newHttpClient()

                val ok =
                    http
                        .sendAsync(
                            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/desktop/directories"))
                                .header("Authorization", "Bearer $token")
                                .GET()
                                .build(),
                            HttpResponse.BodyHandlers.ofString(),
                        )
                        .await()
                assertEquals(200, ok.statusCode())
                val okJson = JsonParser.parseString(ok.body()).asJsonObject
                assertEquals(home.toString(), okJson["path"].asString)
                assertEquals(
                    listOf(child.toString()),
                    okJson.getAsJsonArray("entries").map { it.asJsonObject["path"].asString },
                )

                val missing =
                    http
                        .sendAsync(
                            HttpRequest.newBuilder(
                                    URI(
                                        "http://127.0.0.1:$port/desktop/directories?path=" +
                                            URLEncoder.encode(
                                                home.resolve("nope").toString(),
                                                Charsets.UTF_8,
                                            )
                                    )
                                )
                                .header("Authorization", "Bearer $token")
                                .GET()
                                .build(),
                            HttpResponse.BodyHandlers.ofString(),
                        )
                        .await()
                assertEquals(404, missing.statusCode())
                val errJson = JsonParser.parseString(missing.body()).asJsonObject
                assertEquals("directory_not_found", errJson["error"].asString)
            } finally {
                closeBridgeResources({ control.close() }, { api.close() }, { service.close() })
            }
        }
}
