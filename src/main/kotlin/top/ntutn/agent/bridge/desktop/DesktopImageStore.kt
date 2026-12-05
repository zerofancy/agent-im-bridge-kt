package top.ntutn.agent.bridge.desktop

import com.sun.net.httpserver.HttpExchange
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import top.ntutn.agent.bridge.OutgoingImages
import top.ntutn.agent.bridge.PlatformFiles

internal enum class DesktopImageVariant(val wireValue: String) {
    PREVIEW("preview"),
    ORIGINAL("original"),
}

internal data class StoredImageFile(val path: Path, val mime: String, val size: Long)

private val desktopImageIdPattern =
    Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal fun validDesktopImageId(value: String): Boolean = desktopImageIdPattern.matches(value)

internal fun deriveDesktopImageId(imageDirectory: Path, rawPath: String?): String? {
    if (rawPath.isNullOrBlank()) {
        return null
    }
    val parsed =
        try {
            Path.of(rawPath).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            return null
        }
    val expectedDir = imageDirectory.toAbsolutePath().normalize()
    if (parsed.parent != expectedDir) {
        return null
    }
    val fileName = parsed.fileName?.toString() ?: return null
    if (!fileName.endsWith(".png")) {
        return null
    }
    val id = fileName.removeSuffix(".png")
    return if (validDesktopImageId(id)) {
        id
    } else {
        null
    }
}

internal class DesktopImageStore(
    private val imageDirectory: Path,
    private val scope: CoroutineScope,
) {
    private val previewsDirectory: Path = imageDirectory.resolve("previews")
    private val inFlightMutex = Mutex()
    private val inFlight = mutableMapOf<String, Deferred<StoredImageFile?>>()
    private val transcodeSemaphore = Semaphore(2)

    init {
        cleanupStaleTempFiles()
    }

    suspend fun resolve(
        imageId: String,
        sourcePath: Path,
        variant: DesktopImageVariant,
    ): StoredImageFile? {
        if (!validDesktopImageId(imageId)) {
            return null
        }
        val source =
            withContext(Dispatchers.IO) {
                validateRegularFile(imageDirectory, "$imageId.png", OutgoingImages.MAX_IMAGE_BYTES)
            } ?: return null
        if (source.path != sourcePath.toAbsolutePath().normalize()) {
            return null
        }
        return when (variant) {
            DesktopImageVariant.ORIGINAL -> {
                source
            }
            DesktopImageVariant.PREVIEW -> {
                resolvePreview(imageId, source)
            }
        }
    }

    suspend fun streamTo(file: StoredImageFile, exchange: HttpExchange) {
        val maxBytes =
            if (file.mime == "image/jpeg") {
                MAX_PREVIEW_BYTES
            } else {
                OutgoingImages.MAX_IMAGE_BYTES
            }
        val channel =
            runInterruptible(Dispatchers.IO) {
                FileChannel.open(file.path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            }
        channel.use { open ->
            val size = runInterruptible(Dispatchers.IO) { open.size() }
            if (size <= 0L || size > maxBytes) {
                throw IOException("Invalid image file size")
            }
            exchange.responseHeaders.set("Content-Type", file.mime)
            exchange.responseHeaders.set("Content-Disposition", "inline")
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
            runInterruptible(Dispatchers.IO) { exchange.sendResponseHeaders(200, size) }
            val input = Channels.newInputStream(open)
            val output = exchange.responseBody
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var remaining = size
            while (remaining > 0L) {
                currentCoroutineContext().ensureActive()
                val read =
                    runInterruptible(Dispatchers.IO) {
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val count = input.read(buffer, 0, toRead)
                        if (count > 0) {
                            output.write(buffer, 0, count)
                        }
                        count
                    }
                if (read < 0) {
                    throw IOException("Unexpected end of image file")
                }
                remaining -= read.toLong()
            }
            runInterruptible(Dispatchers.IO) { output.flush() }
        }
    }

    private suspend fun resolvePreview(
        imageId: String,
        source: StoredImageFile,
    ): StoredImageFile? {
        withContext(Dispatchers.IO) { cachedPreview(imageId) }
            ?.let {
                return it
            }
        val fastPath =
            withContext(Dispatchers.IO) {
                val dimensions = readDimensions(source.path) ?: return@withContext null
                if (
                    maxOf(dimensions.first, dimensions.second) <= MAX_PREVIEW_EDGE &&
                        source.size <= FAST_PATH_MAX_BYTES
                ) {
                    source
                } else {
                    null
                }
            }
        if (fastPath != null) {
            return fastPath
        }
        val deferred =
            inFlightMutex.withLock {
                inFlight[imageId]
                    ?: run {
                        lateinit var created: Deferred<StoredImageFile?>
                        created =
                            scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                                try {
                                    transcodeSemaphore.withPermit {
                                        generatePreview(imageId, source)
                                    }
                                } finally {
                                    withContext(NonCancellable) {
                                        inFlightMutex.withLock {
                                            if (inFlight[imageId] === created) {
                                                inFlight.remove(imageId)
                                            }
                                        }
                                    }
                                }
                            }
                        inFlight[imageId] = created
                        created
                    }
            }
        return deferred.await()
    }

    private suspend fun generatePreview(
        imageId: String,
        source: StoredImageFile,
    ): StoredImageFile? {
        cachedPreview(imageId)?.let {
            return it
        }
        val encoded =
            runInterruptible(Dispatchers.IO) { encodePreviewJpeg(source.path) } ?: return null
        return withContext(NonCancellable + Dispatchers.IO) {
            Files.createDirectories(previewsDirectory)
            PlatformFiles.setPrivatePermissions(previewsDirectory, directory = true)
            val temp = previewsDirectory.resolve("preview-${UUID.randomUUID()}.tmp")
            val target = previewsDirectory.resolve("$imageId.jpg")
            try {
                Files.write(
                    temp,
                    encoded,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                )
                PlatformFiles.setPrivatePermissions(temp, directory = false)
                Files.move(
                    temp,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
                PlatformFiles.setPrivatePermissions(target, directory = false)
                StoredImageFile(target, "image/jpeg", encoded.size.toLong())
            } catch (_: IOException) {
                Files.deleteIfExists(temp)
                null
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }

    private fun cachedPreview(imageId: String): StoredImageFile? =
        validateRegularFile(previewsDirectory, "$imageId.jpg", MAX_PREVIEW_BYTES, "image/jpeg")

    private fun validateRegularFile(
        directory: Path,
        fileName: String,
        maxBytes: Int,
        mime: String = "image/png",
    ): StoredImageFile? {
        try {
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                return null
            }
            if (
                Files.isSymbolicLink(directory) ||
                    !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
            ) {
                return null
            }
            val normalizedDir = directory.toAbsolutePath().normalize()
            val candidate = normalizedDir.resolve(fileName).normalize()
            if (candidate.parent != normalizedDir) {
                return null
            }
            if (
                Files.isSymbolicLink(candidate) ||
                    !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
            ) {
                return null
            }
            val realDir = normalizedDir.toRealPath()
            val realFile = candidate.toRealPath()
            if (realFile.parent != realDir || realFile.fileName.toString() != fileName) {
                return null
            }
            val size = Files.size(realFile)
            if (size <= 0L || size > maxBytes.toLong()) {
                return null
            }
            return StoredImageFile(candidate, mime, size)
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
    }

    private fun readDimensions(path: Path): Pair<Int, Int>? =
        try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
                channel ->
                MemoryCacheImageInputStream(Channels.newInputStream(channel)).use { input ->
                    val readers = ImageIO.getImageReaders(input)
                    if (!readers.hasNext()) {
                        return null
                    }
                    val reader = readers.next()
                    try {
                        reader.input = input
                        val width = reader.getWidth(0)
                        val height = reader.getHeight(0)
                        if (!validDimensions(width, height)) {
                            null
                        } else {
                            width to height
                        }
                    } finally {
                        reader.dispose()
                    }
                }
            }
        } catch (_: IOException) {
            null
        }

    private fun encodePreviewJpeg(path: Path): ByteArray? {
        var decoded: BufferedImage? = null
        var rendered: BufferedImage? = null
        return try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
                channel ->
                MemoryCacheImageInputStream(Channels.newInputStream(channel)).use { input ->
                    val readers = ImageIO.getImageReaders(input)
                    if (!readers.hasNext()) {
                        return null
                    }
                    val reader = readers.next()
                    try {
                        reader.input = input
                        val width = reader.getWidth(0)
                        val height = reader.getHeight(0)
                        if (!validDimensions(width, height)) {
                            return null
                        }
                        decoded = reader.read(0) ?: return null
                    } finally {
                        reader.dispose()
                    }
                }
            }
            val source = decoded ?: return null
            val maxEdge = maxOf(source.width, source.height)
            val targetWidth: Int
            val targetHeight: Int
            if (maxEdge > MAX_PREVIEW_EDGE) {
                val scale = MAX_PREVIEW_EDGE.toDouble() / maxEdge.toDouble()
                targetWidth = maxOf(1, (source.width * scale).roundToInt())
                targetHeight = maxOf(1, (source.height * scale).roundToInt())
            } else {
                targetWidth = source.width
                targetHeight = source.height
            }
            val rgb = BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB)
            rendered = rgb
            val graphics = rgb.createGraphics()
            try {
                graphics.color = Color.WHITE
                graphics.fillRect(0, 0, targetWidth, targetHeight)
                graphics.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC,
                )
                graphics.setRenderingHint(
                    RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY,
                )
                graphics.setRenderingHint(
                    RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON,
                )
                graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null)
            } finally {
                graphics.dispose()
            }
            writeJpeg(rgb, DEFAULT_JPEG_QUALITY) ?: writeJpeg(rgb, FALLBACK_JPEG_QUALITY)
        } catch (_: IOException) {
            null
        } finally {
            rendered?.flush()
            decoded?.flush()
        }
    }

    private fun writeJpeg(image: BufferedImage, quality: Float): ByteArray? {
        val writers = ImageIO.getImageWritersByFormatName("jpeg")
        if (!writers.hasNext()) {
            return null
        }
        val writer = writers.next()
        val output = ByteArrayOutputStream()
        val limited =
            object : FilterOutputStream(output) {
                var count = 0

                override fun write(b: Int) {
                    if (++count > MAX_PREVIEW_BYTES) {
                        throw PreviewTooLarge()
                    }
                    out.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (len > MAX_PREVIEW_BYTES - count) {
                        throw PreviewTooLarge()
                    }
                    count += len
                    out.write(b, off, len)
                }
            }
        return try {
            val param =
                writer.defaultWriteParam.apply {
                    if (canWriteCompressed()) {
                        compressionMode = ImageWriteParam.MODE_EXPLICIT
                        compressionQuality = quality
                    }
                }
            MemoryCacheImageOutputStream(limited).use { target ->
                writer.output = target
                writer.write(null, IIOImage(image, null, null), param)
                target.flush()
            }
            output.toByteArray()
        } catch (_: PreviewTooLarge) {
            null
        } finally {
            writer.dispose()
        }
    }

    private fun validDimensions(width: Int, height: Int): Boolean =
        width > 0 &&
            height > 0 &&
            width.toLong() * height <= MAX_DECODE_PIXELS &&
            width.toLong() + height <= MAX_DIMENSION_SUM

    private fun cleanupStaleTempFiles() {
        try {
            if (
                !Files.exists(previewsDirectory, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(previewsDirectory) ||
                    !Files.isDirectory(previewsDirectory, LinkOption.NOFOLLOW_LINKS)
            ) {
                return
            }
            Files.newDirectoryStream(previewsDirectory, "preview-*.tmp").use { entries ->
                for (entry in entries) {
                    if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        Files.deleteIfExists(entry)
                    }
                }
            }
        } catch (_: IOException) {
            // Startup cleanup is best-effort.
        }
    }

    private class PreviewTooLarge : IOException()

    companion object {
        const val MAX_PREVIEW_EDGE = 1080
        const val MAX_PREVIEW_BYTES = 2 * 1024 * 1024
        const val FAST_PATH_MAX_BYTES = 100L * 1024L
        private const val DEFAULT_JPEG_QUALITY = 0.82f
        private const val FALLBACK_JPEG_QUALITY = 0.65f
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MAX_DECODE_PIXELS = 40_000_000L
        private const val MAX_DIMENSION_SUM = 10_000L
    }
}
