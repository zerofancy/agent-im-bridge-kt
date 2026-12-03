package top.ntutn.agent.bridge.backend

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.ntutn.agent.bridge.*

internal data class AgyRecord(val workspace: String, val selection: AgySelection)

/** AGY accepts a different cwd on resume; this durable registry supplies the missing provenance. */
internal class AgySessionRegistry(directory: Path) {
    private val path = directory.resolve("agy-sessions.json")
    private val mutex = Mutex()
    private val records = linkedMapOf<String, AgyRecord>()
    private val pending = linkedMapOf<String, AgySelection>()
    private val gson = GsonBuilder().setPrettyPrinting().create()

    init {
        if (Files.exists(path, NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(path)) { "AGY 会话登记不能是符号链接" }
            val root = JsonFiles.read(path) ?: error("AGY 会话登记损坏")
            require(root["version"]?.asInt == 1) { "AGY 会话登记版本无效" }
            for ((id, item) in root.getAsJsonObject("sessions").entrySet()) {
                require(agyId(id))
                val value = item.objectOrNull() ?: error("AGY 会话登记格式无效")
                val workspace = value.string("workspace") ?: error("AGY 会话登记缺少工作目录")
                val choice = value.objectValue("selection") ?: error("AGY 会话登记缺少模型选择")
                val model = choice.string("model") ?: error("AGY 会话登记缺少模型")
                val thought = choice.string("thoughtLevel")
                require(Path.of(workspace).isAbsolute && model.isNotBlank())
                records[id] = AgyRecord(workspace, AgySelection(model, thought))
            }
        }
    }

    suspend fun get(id: String): AgyRecord? {
        while (true) {
            val (record, retry) = mutex.withLock { records[id] to pending[id] }
            if (retry == null) {
                return record
            }
            commit { next ->
                if (pending[id] == retry) {
                    next[id]?.let { next[id] = it.copy(selection = retry) }
                }
            }
        }
    }

    suspend fun record(id: String, workspace: Path, options: JsonElement?) {
        val selection = agySelection(options) ?: throw AgyProtocolFailure()
        commit { next ->
            val previous = next[id]
            require(previous == null || previous.workspace == workspace.toString())
            next[id] = AgyRecord(workspace.toString(), selection)
        }
    }

    suspend fun update(id: String, options: JsonElement) {
        val selection = agySelection(options) ?: return
        try {
            commit { next -> next[id]?.let { next[id] = it.copy(selection = selection) } }
        } catch (error: AgyStorageFailure) {
            withContext(NonCancellable) { mutex.withLock { pending[id] = selection } }
            throw error
        }
    }

    private suspend fun commit(update: (LinkedHashMap<String, AgyRecord>) -> Unit) {
        try {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    val next = LinkedHashMap(records)
                    update(next)
                    if (next == records) {
                        pending.entries.removeIf { (id, selection) ->
                            records[id]?.selection == selection
                        }
                        return@withLock
                    }
                    PlatformFiles.createDirectories(path.parent)
                    require(!Files.isSymbolicLink(path))
                    val temporary =
                        PlatformFiles.createTempFile(path.parent, ".agy-sessions-", ".tmp")
                    try {
                        Files.writeString(
                            temporary,
                            gson.toJson(mapOf("version" to 1, "sessions" to next)),
                        )
                        withContext(NonCancellable) {
                            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
                            records.clear()
                            records.putAll(next)
                            pending.entries.removeIf { (id, selection) ->
                                next[id]?.selection == selection
                            }
                        }
                    } finally {
                        Files.deleteIfExists(temporary)
                    }
                }
            }
        } catch (_: IOException) {
            throw AgyStorageFailure()
        }
    }
}
