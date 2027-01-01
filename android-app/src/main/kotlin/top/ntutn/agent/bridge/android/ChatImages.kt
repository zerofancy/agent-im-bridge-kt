package top.ntutn.agent.bridge.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import coil3.request.ImageRequest

@Composable
internal fun ChatImageAttachments(images: List<ChatImage>, legacyCount: Int) {
    var viewerIndex by rememberSaveable { mutableStateOf<Int?>(null) }
    val imageLoader = LocalBridgeImageLoader.current
    val session = LocalChatImageSession.current

    if (images.isNotEmpty()) {
        if (imageLoader == null || session == null) {
            Text(
                "图片附件 ${images.size} 张",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (images.size == 1) {
            ChatImageThumbnail(
                image = images[0],
                session = session,
                imageLoader = imageLoader,
                single = true,
                onOpen = { viewerIndex = 0 },
            )
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val rows = images.chunked(2)
                for ((rowIndex, pair) in rows.withIndex()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for ((colIndex, item) in pair.withIndex()) {
                            val index = rowIndex * 2 + colIndex
                            Box(Modifier.weight(1f)) {
                                ChatImageThumbnail(
                                    image = item,
                                    session = session,
                                    imageLoader = imageLoader,
                                    single = false,
                                    onOpen = { viewerIndex = index },
                                )
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    if (legacyCount > 0) {
        Text(
            "图片附件 $legacyCount 张，请升级服务端或在桌面端查看。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    val activeIndex = viewerIndex
    if (
        activeIndex != null &&
            activeIndex in images.indices &&
            imageLoader != null &&
            session != null
    ) {
        ChatImageViewerDialog(
            images = images,
            initialIndex = activeIndex,
            session = session,
            imageLoader = imageLoader,
            onDismiss = { viewerIndex = null },
        )
    }
}

@Composable
private fun ChatImageThumbnail(
    image: ChatImage,
    session: ChatImageSession,
    imageLoader: ImageLoader,
    single: Boolean,
    onOpen: () -> Unit,
) {
    val context = LocalContext.current
    var retryCount by remember(image.id) { mutableIntStateOf(0) }
    val shape = RoundedCornerShape(8.dp)
    val boxModifier =
        if (single) {
            val ratio = clampedAspectRatio(image.width, image.height)
            if (ratio != null) {
                Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp).aspectRatio(ratio)
            } else {
                Modifier.fillMaxWidth().height(200.dp)
            }
        } else {
            Modifier.fillMaxWidth().aspectRatio(4f / 3f)
        }
    val data = remember(session, image.id) {
        ChatImageRequest(session, image.id, ChatImageVariant.PREVIEW)
    }
    val cacheKey = remember(data) { chatImageCacheKey(data) }

    Surface(
        modifier = boxModifier.clip(shape).testTag("bridge_chat_image_${image.id}"),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        key(image.id, retryCount) {
            val request =
                remember(context, data, cacheKey, retryCount) {
                    ImageRequest.Builder(context)
                        .data(data)
                        .memoryCacheKey(cacheKey)
                        .diskCacheKey(cacheKey)
                        .build()
                }
            SubcomposeAsyncImage(
                model = request,
                imageLoader = imageLoader,
                contentDescription = "Agent 输出的图片",
                modifier = Modifier.fillMaxSize(),
                contentScale =
                    if (single) {
                        ContentScale.Fit
                    } else {
                        ContentScale.Crop
                    },
                loading = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                "图片加载中…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                error = { state ->
                    val status = (state.result.throwable as? ChatHttpFailure)?.status
                    val message =
                        if (status == 404) {
                            "图片已不可用"
                        } else {
                            "图片加载失败"
                        }
                    Box(
                        Modifier.fillMaxSize()
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .padding(8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            TextButton(
                                onClick = { retryCount++ },
                                modifier = Modifier.testTag("bridge_chat_image_retry_${image.id}"),
                            ) {
                                Text("重试")
                            }
                        }
                    }
                },
                success = {
                    SubcomposeAsyncImageContent(
                        modifier =
                            Modifier.fillMaxSize().clickable(role = Role.Image, onClick = onOpen)
                    )
                },
            )
        }
    }
}

internal fun clampedAspectRatio(width: Int?, height: Int?): Float? {
    if (width == null || height == null || width <= 0 || height <= 0) {
        return null
    }
    return (width.toFloat() / height.toFloat()).coerceIn(0.5f, 2.5f)
}

internal fun formatImageSize(bytes: Long?): String? {
    if (bytes == null || bytes <= 0L) {
        return null
    }
    return when {
        bytes >= 1024L * 1024L -> {
            String.format(java.util.Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
        }
        bytes >= 1024L -> {
            "${(bytes + 512L) / 1024L} KB"
        }
        else -> {
            "$bytes B"
        }
    }
}
