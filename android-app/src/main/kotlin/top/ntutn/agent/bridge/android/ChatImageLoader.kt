package top.ntutn.agent.bridge.android

import android.content.Context
import androidx.compose.runtime.staticCompositionLocalOf
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.request.Options
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okio.Buffer
import okio.Path.Companion.toOkioPath
import okio.buffer

internal data class ChatImageSession(
    val origin: HttpUrl,
    val environment: String,
    val deviceId: String,
)

internal data class ChatImageRequest(
    val session: ChatImageSession,
    val imageId: String,
    val variant: ChatImageVariant,
)

internal fun chatImageCacheKey(request: ChatImageRequest): String =
    "${request.session.origin}|${request.session.environment}|${request.imageId}|${request.variant.wireValue}"

internal object ChatImageKeyer : Keyer<ChatImageRequest> {
    override fun key(data: ChatImageRequest, options: Options): String = chatImageCacheKey(data)
}

internal class ChatImageFetcherFactory(
    private val transport: ChatImageTransport,
    private val onUnauthorized: () -> Unit,
    private val diskCacheProvider: () -> DiskCache?,
) : Fetcher.Factory<ChatImageRequest> {
    override fun create(
        data: ChatImageRequest,
        options: Options,
        imageLoader: ImageLoader,
    ): Fetcher =
        ChatImageFetcher(
            data,
            options,
            transport,
            onUnauthorized,
            diskCacheProvider() ?: imageLoader.diskCache,
        )
}

internal class ChatImageFetcher(
    private val request: ChatImageRequest,
    private val options: Options,
    private val transport: ChatImageTransport,
    private val onUnauthorized: () -> Unit,
    private val diskCache: DiskCache?,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val cacheKey = options.diskCacheKey ?: chatImageCacheKey(request)
        if (options.diskCachePolicy.readEnabled && diskCache != null) {
            val snapshot =
                withContext(Dispatchers.IO) { diskCache.openSnapshot(cacheKey) }
            if (snapshot != null) {
                val mime =
                    withContext(Dispatchers.IO) { readMetadata(diskCache, snapshot) }
                return SourceFetchResult(
                    source =
                        ImageSource(
                            file = snapshot.data,
                            fileSystem = diskCache.fileSystem,
                            diskCacheKey = cacheKey,
                            closeable = snapshot,
                        ),
                    mimeType = mime,
                    dataSource = DataSource.DISK,
                )
            }
        }
        return try {
            fetchNetwork(cacheKey)
        } catch (failure: ChatHttpFailure) {
            if (failure.status == 401) {
                onUnauthorized()
            }
            throw failure
        }
    }

    private suspend fun fetchNetwork(cacheKey: String): SourceFetchResult {
        if (options.diskCachePolicy.writeEnabled && diskCache != null) {
            val editor = withContext(Dispatchers.IO) { diskCache.openEditor(cacheKey) }
            if (editor != null) {
                return try {
                    val mime =
                        withContext(Dispatchers.IO) {
                            diskCache.fileSystem.sink(editor.data).buffer().use { sink ->
                                transport.fetchImage(
                                    request.session.origin,
                                    request.session.deviceId,
                                    request.imageId,
                                    request.variant,
                                    sink,
                                )
                            }
                        }
                    val snapshot =
                        withContext(NonCancellable + Dispatchers.IO) {
                            diskCache.fileSystem.sink(editor.metadata).buffer().use { meta ->
                                meta.writeUtf8(mime)
                            }
                            editor.commitAndOpenSnapshot()
                        }
                    if (snapshot != null) {
                        SourceFetchResult(
                            source =
                                ImageSource(
                                    file = snapshot.data,
                                    fileSystem = diskCache.fileSystem,
                                    diskCacheKey = cacheKey,
                                    closeable = snapshot,
                                ),
                            mimeType = mime,
                            dataSource = DataSource.NETWORK,
                        )
                    } else {
                        fetchIntoMemory()
                    }
                } catch (error: Throwable) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try {
                            editor.abort()
                        } catch (_: Exception) {
                            // Best-effort abort.
                        }
                    }
                    throw error
                }
            }
        }
        return fetchIntoMemory()
    }

    private suspend fun fetchIntoMemory(): SourceFetchResult {
        val buffer = Buffer()
        val mime =
            transport.fetchImage(
                request.session.origin,
                request.session.deviceId,
                request.imageId,
                request.variant,
                buffer,
            )
        return SourceFetchResult(
            source = ImageSource(source = buffer, fileSystem = options.fileSystem),
            mimeType = mime,
            dataSource = DataSource.NETWORK,
        )
    }

    private fun readMetadata(cache: DiskCache, snapshot: DiskCache.Snapshot): String? =
        try {
            cache.fileSystem.source(snapshot.metadata).buffer().use { source ->
                source.readUtf8().trim().takeIf { it.isNotEmpty() }
            }
        } catch (_: IOException) {
            null
        }
}

internal class BridgeImageLoader(
    context: Context,
    transport: ChatImageTransport,
    onUnauthorized: () -> Unit,
    private val cacheDirectory: File = File(context.cacheDir, "chat-images"),
) {
    private val diskCache: DiskCache =
        DiskCache.Builder()
            .directory(cacheDirectory.toOkioPath())
            .maxSizeBytes(MAX_DISK_CACHE_BYTES)
            .build()

    val imageLoader: ImageLoader =
        ImageLoader.Builder(context.applicationContext)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context.applicationContext, 0.20)
                    .build()
            }
            .diskCache { diskCache }
            .components {
                add(ChatImageKeyer)
                add(ChatImageFetcherFactory(transport, onUnauthorized) { diskCache })
            }
            .build()

    suspend fun clearCache() {
        imageLoader.memoryCache?.clear()
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                diskCache.clear()
            } catch (_: IOException) {
                // Best-effort cache clear.
            }
        }
    }

    fun shutdown() {
        imageLoader.memoryCache?.clear()
        imageLoader.shutdown()
    }

    companion object {
        private const val MAX_DISK_CACHE_BYTES = 64L * 1024 * 1024
    }
}

internal val LocalBridgeImageLoader = staticCompositionLocalOf<ImageLoader?> { null }
internal val LocalChatImageSession = staticCompositionLocalOf<ChatImageSession?> { null }
