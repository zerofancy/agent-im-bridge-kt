package top.ntutn.agent.bridge.backend

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import top.ntutn.agent.bridge.*

internal data class AgyGeneratedImage(val sourceId: String, val uri: String, val mime: String)

internal data class AgySubagentBaseline(val stepBySubagent: Map<String, Int>)

/**
 * Reads structured image-generator subagent transcript media produced during the current AGY turn.
 */
internal object AgySubagentImages {
    private const val MAX_DESCRIPTOR_FILES = 256
    private const val MAX_DESCRIPTOR_BYTES = 64L * 1024L
    private const val MAX_TRANSCRIPT_BYTES = 8L * 1024L * 1024L
    private const val SUBAGENT_TYPE = "image-generator"
    private const val TOOL_NAME = "generate_image"

    private data class SubagentRecord(val id: String, val spawnStep: Int)

    fun brainRoot(runtimeRoot: Path): Path =
        runtimeRoot.resolve("gemini").resolve("agent-im-bridge").resolve("brain")

    fun snapshot(runtimeRoot: Path, sessionId: String): AgySubagentBaseline {
        if (!agyId(sessionId)) {
            return AgySubagentBaseline(emptyMap())
        }
        val brain = brainRoot(runtimeRoot)
        val records = readImageGeneratorSubagents(brain, sessionId)
        val steps = linkedMapOf<String, Int>()
        for (record in records) {
            steps[record.id] = latestStepIndex(brain, record.id)
        }
        return AgySubagentBaseline(steps)
    }

    fun collectNew(
        runtimeRoot: Path,
        sessionId: String,
        baseline: AgySubagentBaseline,
    ): List<AgyGeneratedImage> {
        if (!agyId(sessionId)) {
            return emptyList()
        }
        val brain = brainRoot(runtimeRoot)
        val records = readImageGeneratorSubagents(brain, sessionId)
        val collected = mutableListOf<AgyGeneratedImage>()
        for (record in records) {
            val sinceStep = baseline.stepBySubagent[record.id] ?: -1
            collectTranscriptMedia(brain, record.id, sinceStep, collected)
        }
        return collected
    }

    private fun readImageGeneratorSubagents(brain: Path, sessionId: String): List<SubagentRecord> {
        val directory = brain.resolve(sessionId).resolve(".system_generated").resolve("subagents")
        if (!isSafeDirectory(directory)) {
            return emptyList()
        }
        val results = mutableListOf<SubagentRecord>()
        try {
            Files.newDirectoryStream(directory, "*.json").use { entries ->
                var count = 0
                for (entry in entries) {
                    if (++count > MAX_DESCRIPTOR_FILES) {
                        break
                    }
                    val parsed = readJsonFile(entry, MAX_DESCRIPTOR_BYTES) ?: continue
                    val id = parsed.string("conversationId") ?: continue
                    if (!agyId(id)) {
                        continue
                    }
                    val typeName = parsed.objectValue("subagentDescriptor")?.string("typeName")
                    if (typeName != SUBAGENT_TYPE) {
                        continue
                    }
                    val spawnStep =
                        parsed["spawnStepIndex"]
                            ?.takeIf { it.isJsonPrimitive }
                            ?.asString
                            ?.toIntOrNull() ?: Int.MAX_VALUE
                    results += SubagentRecord(id, spawnStep)
                }
            }
        } catch (_: IOException) {
            return emptyList()
        }
        return results.sortedWith(compareBy<SubagentRecord> { it.spawnStep }.thenBy { it.id })
    }

    private fun latestStepIndex(brain: Path, subagentId: String): Int {
        var latest = -1
        forEachTranscriptStep(brain, subagentId) { step ->
            val index = stepIndex(step)
            if (index != null && index > latest) {
                latest = index
            }
        }
        return latest
    }

    private fun collectTranscriptMedia(
        brain: Path,
        subagentId: String,
        sinceStep: Int,
        out: MutableList<AgyGeneratedImage>,
    ) {
        var generatedByLastPlanner = false
        forEachTranscriptStep(brain, subagentId) { step ->
            val index = stepIndex(step) ?: return@forEachTranscriptStep
            val type = step.string("type")
            val status = step.string("status")
            when (type) {
                "PLANNER_RESPONSE" -> {
                    generatedByLastPlanner = hasGenerateImageCall(step)
                }
                "GENERIC" -> {
                    if (generatedByLastPlanner && status == "DONE" && index > sinceStep) {
                        val media = step["media"]?.arrayOrNull()?.toList().orEmpty()
                        for ((mediaIndex, raw) in media.withIndex()) {
                            val item = raw.objectOrNull() ?: continue
                            val mime = item.string("mime_type") ?: continue
                            val uri = item.string("uri") ?: continue
                            if (
                                mime.startsWith("image/") &&
                                    !uri.contains("/.system_generated/logs/media/")
                            ) {
                                out +=
                                    AgyGeneratedImage(
                                        "subagent:$subagentId:$index:$mediaIndex",
                                        uri,
                                        mime,
                                    )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun hasGenerateImageCall(step: JsonObject): Boolean {
        val calls = step["tool_calls"]?.arrayOrNull()?.toList().orEmpty()
        for (raw in calls) {
            val call = raw.objectOrNull() ?: continue
            if (call.string("name") == TOOL_NAME) {
                return true
            }
        }
        return false
    }

    private fun stepIndex(step: JsonObject): Int? =
        step["step_index"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()

    private fun forEachTranscriptStep(
        brain: Path,
        subagentId: String,
        visitor: (JsonObject) -> Unit,
    ) {
        val transcript =
            brain
                .resolve(subagentId)
                .resolve(".system_generated")
                .resolve("logs")
                .resolve("transcript.jsonl")
        if (!isSafeRegularFile(transcript, MAX_TRANSCRIPT_BYTES)) {
            return
        }
        try {
            Files.newBufferedReader(transcript, Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) {
                        continue
                    }
                    val parsed =
                        try {
                            JsonParser.parseString(line).objectOrNull()
                        } catch (_: JsonParseException) {
                            null
                        }
                    if (parsed != null) {
                        visitor(parsed)
                    }
                }
            }
        } catch (_: IOException) {
            // Transcript reading is best-effort; unreadable files never abort the turn.
        }
    }

    private fun readJsonFile(path: Path, maxBytes: Long): JsonObject? {
        if (!isSafeRegularFile(path, maxBytes)) {
            return null
        }
        return try {
            JsonParser.parseString(Files.readString(path, Charsets.UTF_8)).objectOrNull()
        } catch (_: IOException) {
            null
        } catch (_: JsonParseException) {
            null
        }
    }

    private fun isSafeDirectory(path: Path): Boolean =
        try {
            Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(path) &&
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            false
        }

    private fun isSafeRegularFile(path: Path, maxBytes: Long): Boolean =
        try {
            Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(path) &&
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                Files.size(path) in 1L..maxBytes
        } catch (_: IOException) {
            false
        }
}
