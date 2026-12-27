package top.ntutn.agent.bridge.desktop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import top.ntutn.agent.bridge.json

internal sealed interface DirectoryBrowseResult {
    data class Success(val body: JsonObject) : DirectoryBrowseResult

    data class Error(val status: Int, val code: String, val message: String) : DirectoryBrowseResult
}

internal data class DirectoryBrowseQuery(val path: String?, val showHidden: Boolean)

private data class ListedDirectory(
    val name: String,
    val path: String,
    val readable: Boolean,
    val hidden: Boolean,
)

internal class DesktopDirectories(
    private val homeDirectory: () -> Path = { Path.of(System.getProperty("user.home")) },
    private val rootDirectories: () -> List<Path> = {
        FileSystems.getDefault().rootDirectories.toList()
    },
    private val maxEntries: Int = MAX_DIRECTORY_ENTRIES,
    private val maxScan: Int = MAX_DIRECTORY_SCAN,
) {
    suspend fun browse(rawQuery: String?): DirectoryBrowseResult {
        val query =
            parseDirectoryQuery(rawQuery)
                ?: return DirectoryBrowseResult.Error(400, "invalid_query", "查询参数无效。")
        return runInterruptible(Dispatchers.IO) { browseSync(query) }
    }

    private fun browseSync(query: DirectoryBrowseQuery): DirectoryBrowseResult {
        val roots =
            rootDirectories()
                .map { it.toAbsolutePath().normalize().toString() }
                .distinct()
                .sorted()
        val home = resolveHome()
        val target =
            when (val resolved = resolveTarget(query.path, home, roots)) {
                is TargetResult.Valid -> {
                    resolved.path
                }
                is TargetResult.Error -> {
                    return resolved.error
                }
            }
        val real =
            try {
                if (!Files.exists(target)) {
                    return DirectoryBrowseResult.Error(404, "directory_not_found", "目录不存在。")
                }
                if (!Files.isDirectory(target)) {
                    return DirectoryBrowseResult.Error(400, "not_a_directory", "目标路径不是目录。")
                }
                if (!Files.isReadable(target)) {
                    return DirectoryBrowseResult.Error(403, "permission_denied", "没有权限读取该目录。")
                }
                target.toRealPath()
            } catch (_: AccessDeniedException) {
                return DirectoryBrowseResult.Error(403, "permission_denied", "没有权限读取该目录。")
            } catch (_: NoSuchFileException) {
                return DirectoryBrowseResult.Error(404, "directory_not_found", "目录不存在。")
            } catch (_: SecurityException) {
                return DirectoryBrowseResult.Error(403, "permission_denied", "没有权限读取该目录。")
            } catch (_: IOException) {
                return DirectoryBrowseResult.Error(400, "invalid_path", "无法读取目标目录。")
            }

        val collected = mutableListOf<ListedDirectory>()
        var truncated = false
        try {
            Files.newDirectoryStream(real).use { stream ->
                var scanned = 0
                for (entry in stream) {
                    if (scanned >= maxScan) {
                        truncated = true
                        break
                    }
                    scanned++
                    if (!Files.isDirectory(entry)) {
                        continue
                    }
                    val name = entry.fileName?.toString() ?: continue
                    val hidden = isHiddenDirectory(name, entry)
                    if (!query.showHidden && hidden) {
                        continue
                    }
                    val readable =
                        try {
                            Files.isReadable(entry)
                        } catch (_: SecurityException) {
                            false
                        }
                    collected.add(
                        ListedDirectory(
                            name = name,
                            path = entry.toAbsolutePath().normalize().toString(),
                            readable = readable,
                            hidden = hidden,
                        )
                    )
                }
            }
        } catch (_: AccessDeniedException) {
            return DirectoryBrowseResult.Error(403, "permission_denied", "没有权限读取该目录。")
        } catch (_: NotDirectoryException) {
            return DirectoryBrowseResult.Error(400, "not_a_directory", "目标路径不是目录。")
        } catch (_: NoSuchFileException) {
            return DirectoryBrowseResult.Error(404, "directory_not_found", "目录不存在。")
        } catch (_: SecurityException) {
            return DirectoryBrowseResult.Error(403, "permission_denied", "没有权限读取该目录。")
        } catch (_: IOException) {
            return DirectoryBrowseResult.Error(500, "io_error", "读取目录列表失败。")
        }

        collected.sortWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.name }))
        val visible =
            if (collected.size > maxEntries) {
                truncated = true
                collected.subList(0, maxEntries)
            } else {
                collected
            }
        val entriesArray = JsonArray()
        for (item in visible) {
            entriesArray.add(
                json(
                    "name" to item.name,
                    "path" to item.path,
                    "readable" to item.readable,
                    "hidden" to item.hidden,
                )
            )
        }
        val rootsArray = JsonArray()
        for (root in roots) {
            rootsArray.add(root)
        }
        val body =
            json(
                "path" to real.toString(),
                "parent" to real.parent?.toString(),
                "home" to (home?.toString() ?: ""),
                "roots" to rootsArray,
                "separator" to real.fileSystem.separator,
                "truncated" to truncated,
                "entries" to entriesArray,
            )
        return DirectoryBrowseResult.Success(body)
    }

    private fun resolveHome(): Path? {
        val candidate =
            try {
                homeDirectory()
            } catch (_: InvalidPathException) {
                return null
            }
        return try {
            if (Files.isDirectory(candidate) && Files.isReadable(candidate)) {
                candidate.toRealPath()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveTarget(rawPath: String?, home: Path?, roots: List<String>): TargetResult {
        val trimmed = rawPath?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            if (home != null) {
                return TargetResult.Valid(home)
            }
            val fallback =
                roots.firstNotNullOfOrNull { root ->
                    try {
                        val candidate = Path.of(root)
                        if (Files.isDirectory(candidate) && Files.isReadable(candidate)) {
                            candidate
                        } else {
                            null
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
            return if (fallback != null) {
                TargetResult.Valid(fallback)
            } else {
                TargetResult.Error(
                    DirectoryBrowseResult.Error(404, "directory_not_found", "未找到可读取的起始目录。")
                )
            }
        }
        if (
            trimmed.length > MAX_PATH_LENGTH ||
                trimmed.any { it == '\u0000' || it == '\r' || it == '\n' }
        ) {
            return TargetResult.Error(
                DirectoryBrowseResult.Error(400, "invalid_path", "路径格式无效。")
            )
        }
        val expanded =
            when {
                trimmed == "~" -> {
                    home?.toString()
                        ?: return TargetResult.Error(
                            DirectoryBrowseResult.Error(404, "directory_not_found", "服务端主目录不可读取。")
                        )
                }
                trimmed.startsWith("~/") || trimmed.startsWith("~\\") -> {
                    val base =
                        home
                            ?: return TargetResult.Error(
                                DirectoryBrowseResult.Error(
                                    404,
                                    "directory_not_found",
                                    "服务端主目录不可读取。",
                                )
                            )
                    val relative = trimmed.substring(2)
                    try {
                        return TargetResult.Valid(base.resolve(relative))
                    } catch (_: InvalidPathException) {
                        return TargetResult.Error(
                            DirectoryBrowseResult.Error(400, "invalid_path", "路径格式无效。")
                        )
                    }
                }
                else -> {
                    trimmed
                }
            }
        val path =
            try {
                Path.of(expanded)
            } catch (_: InvalidPathException) {
                return TargetResult.Error(
                    DirectoryBrowseResult.Error(400, "invalid_path", "路径格式无效。")
                )
            }
        if (!path.isAbsolute) {
            return TargetResult.Error(
                DirectoryBrowseResult.Error(400, "invalid_path", "请提供绝对路径或以 ~ 开头的路径。")
            )
        }
        return TargetResult.Valid(path)
    }

    private fun isHiddenDirectory(name: String, entry: Path): Boolean {
        if (name.startsWith(".")) {
            return true
        }
        return try {
            Files.isHidden(entry)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private sealed interface TargetResult {
        data class Valid(val path: Path) : TargetResult

        data class Error(val error: DirectoryBrowseResult.Error) : TargetResult
    }

    companion object {
        const val MAX_DIRECTORY_ENTRIES = 500
        const val MAX_DIRECTORY_SCAN = 5_000
        const val MAX_PATH_LENGTH = 4_096
    }
}

internal fun parseDirectoryQuery(rawQuery: String?): DirectoryBrowseQuery? {
    if (rawQuery.isNullOrEmpty()) {
        return DirectoryBrowseQuery(path = null, showHidden = false)
    }
    var path: String? = null
    var showHidden: Boolean? = null
    for (part in rawQuery.split('&')) {
        val separator = part.indexOf('=')
        if (separator <= 0) {
            return null
        }
        val key = decodePercentUtf8(part.substring(0, separator)) ?: return null
        val value = decodePercentUtf8(part.substring(separator + 1)) ?: return null
        when (key) {
            "path" -> {
                if (path != null) {
                    return null
                }
                path = value
            }
            "showHidden" -> {
                if (showHidden != null) {
                    return null
                }
                showHidden =
                    when (value) {
                        "true" -> {
                            true
                        }
                        "false" -> {
                            false
                        }
                        else -> {
                            return null
                        }
                    }
            }
            else -> {
                return null
            }
        }
    }
    return DirectoryBrowseQuery(path = path, showHidden = showHidden ?: false)
}

internal fun decodePercentUtf8(raw: String): String? {
    val bytes = ByteArrayOutputStream(raw.length)
    var index = 0
    while (index < raw.length) {
        val ch = raw[index]
        if (ch == '%') {
            if (index + 2 >= raw.length) {
                return null
            }
            val hi = hexDigit(raw[index + 1])
            val lo = hexDigit(raw[index + 2])
            if (hi < 0 || lo < 0) {
                return null
            }
            bytes.write((hi shl 4) or lo)
            index += 3
        } else {
            val encoded = ch.toString().toByteArray(Charsets.UTF_8)
            bytes.write(encoded)
            index++
        }
    }
    return try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray()))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}

private fun hexDigit(ch: Char): Int =
    when (ch) {
        in '0'..'9' -> {
            ch - '0'
        }
        in 'a'..'f' -> {
            ch - 'a' + 10
        }
        in 'A'..'F' -> {
            ch - 'A' + 10
        }
        else -> {
            -1
        }
    }
