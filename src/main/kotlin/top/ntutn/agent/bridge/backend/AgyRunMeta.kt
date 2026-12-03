package top.ntutn.agent.bridge.backend

import com.google.gson.JsonElement
import top.ntutn.agent.bridge.*

internal data class AgySelection(val model: String, val thoughtLevel: String?)

internal fun agyChoice(options: JsonElement?, id: String): String? {
    val option =
        options
            ?.arrayOrNull()
            ?.mapNotNull { it.objectOrNull() }
            ?.singleOrNull { it.string("id") == id && it.string("type") == "select" } ?: return null
    val value = option.string("currentValue") ?: return null
    if (value.isBlank() || value.length > 256 || value.any(Char::isISOControl)) {
        return null
    }
    return value.takeIf {
        option["options"]?.arrayOrNull()?.any { choice ->
            choice.objectOrNull()?.string("value") == value
        } == true
    }
}

internal fun agySelection(options: JsonElement?): AgySelection? =
    agyChoice(options, "model")?.let { AgySelection(it, agyChoice(options, "thought_level")) }

internal fun agyRunMeta(options: JsonElement?): RunMeta? =
    agySelection(options)?.let {
        RunMeta(model = it.model, effort = it.thoughtLevel, source = RunMetaSource.THREAD)
    }
