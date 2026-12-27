package top.ntutn.agent.bridge.android

import com.google.gson.JsonElement
import com.google.gson.JsonObject

internal data class DirectoryEntry(
    val name: String,
    val path: String,
    val readable: Boolean,
    val hidden: Boolean,
)

internal data class DirectoryListing(
    val path: String,
    val parent: String?,
    val home: String,
    val roots: List<String>,
    val separator: String,
    val truncated: Boolean,
    val entries: List<DirectoryEntry>,
)

internal data class PathBreadcrumb(val label: String, val path: String)

internal fun decodeDirectoryListing(bytes: ByteArray): DirectoryListing {
    val root = decodeChatObject(bytes)
    val path = root.dirRequiredString("path")
    if (path.isBlank()) {
        throw ChatProtocolFailure()
    }
    val parent = root.dirOptionalString("parent")?.takeIf { it.isNotBlank() }
    val home = root.dirOptionalString("home").orEmpty()
    val separator = root.dirRequiredString("separator")
    if (separator.isEmpty()) {
        throw ChatProtocolFailure()
    }
    val truncated = root.dirRequiredBoolean("truncated")
    val roots = root.dirRequiredArray("roots").map { it.dirString() }
    val entries =
        root.dirRequiredArray("entries").map { raw ->
            val obj = raw.dirObject()
            DirectoryEntry(
                name = obj.dirRequiredString("name"),
                path = obj.dirRequiredString("path"),
                readable = obj.dirRequiredBoolean("readable"),
                hidden = obj.dirRequiredBoolean("hidden"),
            )
        }
    return DirectoryListing(
        path = path,
        parent = parent,
        home = home,
        roots = roots,
        separator = separator,
        truncated = truncated,
        entries = entries,
    )
}

internal fun pathBreadcrumbs(path: String, separator: String): List<PathBreadcrumb> {
    if (path.isBlank()) {
        return emptyList()
    }
    if (separator == "\\" && path.startsWith("\\\\")) {
        val trimmed = path.removePrefix("\\\\").trimEnd('\\')
        val parts = trimmed.split('\\').filter { it.isNotEmpty() }
        if (parts.size < 2) {
            return listOf(PathBreadcrumb(path, path))
        }
        val shareRoot = "\\\\${parts[0]}\\${parts[1]}"
        val result = mutableListOf(PathBreadcrumb(shareRoot, shareRoot))
        var current = shareRoot
        for (index in 2 until parts.size) {
            current = "$current\\${parts[index]}"
            result.add(PathBreadcrumb(parts[index], current))
        }
        return result
    }
    if (separator == "\\" && path.length >= 2 && path[0].isLetter() && path[1] == ':') {
        val driveRoot = "${path.substring(0, 2)}\\"
        val remainder = path.substring(2).trimStart('\\').trimEnd('\\')
        val result = mutableListOf(PathBreadcrumb(driveRoot, driveRoot))
        if (remainder.isNotEmpty()) {
            var current = path.substring(0, 2)
            for (part in remainder.split('\\').filter { it.isNotEmpty() }) {
                current = "$current\\$part"
                result.add(PathBreadcrumb(part, current))
            }
        }
        return result
    }
    if (path.startsWith("/")) {
        val result = mutableListOf(PathBreadcrumb("/", "/"))
        val remainder = path.trimStart('/').trimEnd('/')
        if (remainder.isNotEmpty()) {
            var current = ""
            for (part in remainder.split('/').filter { it.isNotEmpty() }) {
                current = "$current/$part"
                result.add(PathBreadcrumb(part, current))
            }
        }
        return result
    }
    return listOf(PathBreadcrumb(path, path))
}

internal fun resolveUserInputPath(
    input: String,
    currentPath: String,
    parentPath: String?,
    separator: String,
): String {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) {
        return currentPath
    }
    if (trimmed == "..") {
        return parentPath ?: currentPath
    }
    if (
        trimmed == "~" ||
            trimmed.startsWith("~/") ||
            trimmed.startsWith("~\\") ||
            trimmed.startsWith("/") ||
            trimmed.startsWith("\\")
    ) {
        return trimmed
    }
    if (trimmed.length >= 2 && trimmed[0].isLetter() && trimmed[1] == ':') {
        return if (trimmed.length == 2) {
            "$trimmed\\"
        } else {
            trimmed
        }
    }
    if (currentPath.isBlank()) {
        return trimmed
    }
    val sep = separator.ifEmpty { "/" }
    val normalizedBase =
        if (currentPath.endsWith(sep)) {
            currentPath
        } else {
            currentPath + sep
        }
    return normalizedBase + trimmed
}

internal fun formatCdCommand(path: String): String {
    val needsQuotes =
        path.firstOrNull()?.isWhitespace() == true ||
            path.lastOrNull()?.isWhitespace() == true ||
            path.firstOrNull() in listOf('\'', '"')
    if (!needsQuotes) {
        return "/cd $path"
    }
    return when {
        '"' !in path -> {
            "/cd \"$path\""
        }
        '\'' !in path -> {
            "/cd '$path'"
        }
        else -> {
            "/cd $path"
        }
    }
}

private fun JsonObject.dirPresent(key: String): JsonElement? =
    get(key)?.takeUnless { it.isJsonNull }

private fun JsonObject.dirRequiredString(key: String): String =
    dirOptionalString(key) ?: throw ChatProtocolFailure()

private fun JsonObject.dirOptionalString(key: String): String? = dirPresent(key)?.dirString()

private fun JsonObject.dirRequiredBoolean(key: String): Boolean {
    val value = dirPresent(key)
    if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isBoolean) {
        throw ChatProtocolFailure()
    }
    return value.asBoolean
}

private fun JsonObject.dirRequiredArray(key: String) =
    dirPresent(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: throw ChatProtocolFailure()

private fun JsonElement.dirObject(): JsonObject {
    if (!isJsonObject) {
        throw ChatProtocolFailure()
    }
    return asJsonObject
}

private fun JsonElement.dirString(): String {
    if (!isJsonPrimitive || !asJsonPrimitive.isString) {
        throw ChatProtocolFailure()
    }
    return asString
}
