package top.ntutn.agent.bridge.remote

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.io.TempDir
import top.ntutn.agent.bridge.JsonFiles
import top.ntutn.agent.bridge.PlatformFiles

class RemoteDeviceAuthTest {
    @TempDir lateinit var directory: Path
    private var time = REMOTE_FIXTURE_TIME
    private val devicePath
        get() = directory.resolve("remote-devices.json")

    private fun load() = RemoteAuth(checkNotNull(RemoteAccessStore.load(directory))) { time }

    private suspend fun login(auth: RemoteAuth, code: String = REMOTE_FIXTURE_CODE) =
        assertIs<RemoteLogin.Success>(
            auth.login("source", "zero", REMOTE_FIXTURE_PASSWORD, code, true)
        )

    @Test
    fun `device login survives restart and stores no raw credentials`(): Unit = runBlocking {
        writeRemoteAuthFixture(directory)
        val issued = login(load())
        val refresh = assertNotNull(issued.refreshToken)
        assertEquals(time + DEVICE_IDLE_MS, issued.refreshExpiresAt)
        assertNotNull(issued.deviceId)
        val persisted = Files.readString(devicePath)
        assertFalse(persisted.contains(refresh))
        assertFalse(persisted.contains(issued.token))
        assertFalse(persisted.contains(REMOTE_FIXTURE_PASSWORD))
        if (!PlatformFiles.isWindows) {
            assertEquals(
                PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(devicePath),
            )
        }
        val restarted = load()
        assertNotNull(restarted.session(issued.token))
        assertNull(restarted.session(refresh))
        time = issued.expiresAt + 1
        assertNull(restarted.session(issued.token))
        val renewed =
            assertIs<RemoteLogin.Success>(
                restarted.refresh("source", refresh, UUID.randomUUID().toString())
            )
        assertNotNull(restarted.session(renewed.token))
        assertEquals(time + DEVICE_IDLE_MS, renewed.refreshExpiresAt)
    }

    @Test
    fun `lost refresh response is replayable across restart without extending expiry`(): Unit =
        runBlocking {
            writeRemoteAuthFixture(directory)
            val auth = load()
            val initial = login(auth)
            val original = assertNotNull(initial.refreshToken)
            val id = UUID.randomUUID().toString()
            val stream = Job()
            assertNotNull(auth.attachStream(initial.token, stream))
            val first = assertIs<RemoteLogin.Success>(auth.refresh("source", original, id))
            assertTrue(stream.isCancelled)
            assertNull(auth.session(initial.token))
            time += 1000
            val replay = assertIs<RemoteLogin.Success>(load().refresh("source", original, id))
            assertEquals(first.token, replay.token)
            assertEquals(first.refreshToken, replay.refreshToken)
            assertEquals(first.expiresAt, replay.expiresAt)
            assertEquals(first.refreshExpiresAt, replay.refreshExpiresAt)
            assertEquals(first.deviceId, replay.deviceId)
            assertEquals(
                RemoteLogin.Conflict,
                load().refresh("source", original, UUID.randomUUID().toString()),
            )
            val next =
                assertIs<RemoteLogin.Success>(
                    load()
                        .refresh(
                            "source",
                            assertNotNull(first.refreshToken),
                            UUID.randomUUID().toString(),
                        )
                )
            assertEquals(RemoteLogin.Invalid, load().refresh("source", original, id))
            assertNotNull(load().session(next.token))
        }

    @Test
    fun `concurrent identical rotations issue one generation and different ids conflict`(): Unit =
        runBlocking {
            writeRemoteAuthFixture(directory)
            val auth = load()
            val initial = login(auth)
            val original = assertNotNull(initial.refreshToken)
            val id = UUID.randomUUID().toString()
            val results =
                List(2) { index ->
                        async(Dispatchers.Default) {
                            assertIs<RemoteLogin.Success>(
                                auth.refresh("source-$index", original, id)
                            )
                        }
                    }
                    .awaitAll()
            assertEquals(results[0].token, results[1].token)
            assertEquals(results[0].refreshToken, results[1].refreshToken)
            val current = assertNotNull(results[0].refreshToken)
            val racing =
                List(2) { index ->
                        async(Dispatchers.Default) {
                            auth.refresh("racer-$index", current, UUID.randomUUID().toString())
                        }
                    }
                    .awaitAll()
            assertEquals(1, racing.count { it is RemoteLogin.Success })
            assertEquals(1, racing.count { it == RemoteLogin.Conflict })
        }

    @Test
    fun `logout revokes device persistently without affecting another device`(): Unit =
        runBlocking {
            writeRemoteAuthFixture(directory)
            val auth = load()
            val first = login(auth)
            time = 60_000
            val second = login(auth, "359152")
            val stream = Job()
            assertNotNull(auth.attachStream(first.token, stream))
            assertTrue(auth.logout(first.token))
            assertTrue(stream.isCancelled)
            val restarted = load()
            assertNull(restarted.session(first.token))
            assertEquals(
                RemoteLogin.Invalid,
                restarted.refresh(
                    "source",
                    assertNotNull(first.refreshToken),
                    UUID.randomUUID().toString(),
                ),
            )
            assertNotNull(restarted.session(second.token))
            time = second.expiresAt + 1
            assertTrue(restarted.revokeDevice(assertNotNull(second.refreshToken)))
            assertEquals(
                RemoteLogin.Invalid,
                load().refresh("source", second.refreshToken, UUID.randomUUID().toString()),
            )
        }

    @Test
    fun `previous credential can revoke after an uncertain rotation`(): Unit = runBlocking {
        writeRemoteAuthFixture(directory)
        val auth = load()
        val original = assertNotNull(login(auth).refreshToken)
        val next =
            assertIs<RemoteLogin.Success>(
                auth.refresh("source", original, UUID.randomUUID().toString())
            )
        val stream = Job()
        assertNotNull(auth.attachStream(next.token, stream))
        assertTrue(auth.revokeDevice(original))
        assertTrue(stream.isCancelled)
        assertNull(load().session(next.token))
        assertEquals(
            RemoteLogin.Invalid,
            load().refresh("source", original, UUID.randomUUID().toString()),
        )
    }

    @Test
    fun `idle devices expire but successful use slides the deadline`(): Unit = runBlocking {
        writeRemoteAuthFixture(directory)
        val original = assertNotNull(login(load()).refreshToken)
        time += DEVICE_IDLE_MS - 1
        val next =
            assertIs<RemoteLogin.Success>(
                load().refresh("source", original, UUID.randomUUID().toString())
            )
        time = checkNotNull(next.refreshExpiresAt)
        assertEquals(
            RemoteLogin.Invalid,
            load().refresh("source", assertNotNull(next.refreshToken), UUID.randomUUID().toString()),
        )
        assertFalse(load().revokeDevice(next.refreshToken))
    }

    @Test
    fun `credential reset and environment copies cannot restore device authentication`(): Unit =
        runBlocking {
            writeRemoteAuthFixture(directory)
            val original = login(load())
            val other = directory.resolve("other-environment")
            Files.createDirectories(other)
            writeRemoteAuthFixture(other)
            Files.copy(devicePath, other.resolve("remote-devices.json"))
            val copied = RemoteAuth(checkNotNull(RemoteAccessStore.load(other))) { time }
            assertEquals(
                RemoteLogin.Invalid,
                copied.refresh(
                    "source",
                    assertNotNull(original.refreshToken),
                    UUID.randomUUID().toString(),
                ),
            )
            val configPath = directory.resolve("remote-access.json")
            val config = checkNotNull(JsonFiles.read(configPath))
            config.addProperty("username", "changed")
            JsonFiles.write(configPath, config)
            assertNull(load().session(original.token))
            assertEquals(
                RemoteLogin.Invalid,
                load().refresh("source", original.refreshToken, UUID.randomUUID().toString()),
            )
        }

    @Test
    fun `failed rotation or revocation preserves prior credential and streams`(): Unit =
        runBlocking {
            writeRemoteAuthFixture(directory)
            val auth = load()
            val initial = login(auth)
            val original = assertNotNull(initial.refreshToken)
            val stream = Job()
            assertNotNull(auth.attachStream(initial.token, stream))
            val saved = Files.readString(devicePath)
            Files.delete(devicePath)
            Files.createDirectory(devicePath)
            val id = UUID.randomUUID().toString()
            assertEquals(RemoteLogin.Unavailable, auth.refresh("source", original, id))
            assertFailsWith<java.io.IOException> { auth.logout(initial.token) }
            assertTrue(stream.isActive)
            assertNotNull(auth.session(initial.token))
            Files.delete(devicePath)
            JsonFiles.write(devicePath, com.google.gson.JsonParser.parseString(saved).asJsonObject)
            val recovered = assertIs<RemoteLogin.Success>(auth.refresh("source", original, id))
            assertTrue(stream.isCancelled)
            assertNotNull(load().session(recovered.token))
        }

    @Test
    fun `corrupt or public device store fails closed without overwriting`(): Unit = runBlocking {
        writeRemoteAuthFixture(directory)
        login(load())
        val original = Files.readString(devicePath)
        Files.writeString(devicePath, """{"version":1,"version":1}""")
        assertFailsWith<IllegalArgumentException> { load() }
        assertEquals("""{"version":1,"version":1}""", Files.readString(devicePath))
        Files.writeString(devicePath, original)
        if (!PlatformFiles.isWindows) {
            Files.setPosixFilePermissions(devicePath, PosixFilePermissions.fromString("rw-r--r--"))
            assertFailsWith<IllegalArgumentException> { load() }
        }
    }
}
