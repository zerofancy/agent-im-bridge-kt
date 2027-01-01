package top.ntutn.agent.bridge.android

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.ImageLoader
import coil3.compose.SubcomposeAsyncImage
import coil3.compose.SubcomposeAsyncImageContent
import coil3.request.ImageRequest

private enum class OriginalLoadState {
    IDLE,
    LOADING,
    LOADED,
    FAILED,
}

@Composable
internal fun ChatImageViewerDialog(
    images: List<ChatImage>,
    initialIndex: Int,
    session: ChatImageSession,
    imageLoader: ImageLoader,
    onDismiss: () -> Unit,
) {
    if (images.isEmpty()) {
        onDismiss()
        return
    }
    var currentIndex by rememberSaveable(initialIndex) {
        mutableIntStateOf(initialIndex.coerceIn(0, images.lastIndex))
    }
    var originalStates by remember { mutableStateOf<Map<String, OriginalLoadState>>(emptyMap()) }
    var originalRetry by remember { mutableIntStateOf(0) }
    val image = images[currentIndex.coerceIn(0, images.lastIndex)]
    val originalState = originalStates[image.id] ?: OriginalLoadState.IDLE
    val context = LocalContext.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        var scale by remember(image.id) { mutableFloatStateOf(1f) }
        var offset by remember(image.id) { mutableStateOf(Offset.Zero) }
        var viewport by remember { mutableStateOf(IntSize.Zero) }

        Column(
            modifier =
                Modifier.fillMaxSize()
                    .background(Color.Black)
                    .safeDrawingPadding()
                    .testTag("bridge_image_viewer")
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val title = buildString {
                    if (images.size > 1) {
                        append("${currentIndex + 1} / ${images.size}")
                    }
                    if (image.width != null && image.height != null) {
                        if (isNotEmpty()) {
                            append(" · ")
                        }
                        append("${image.width}×${image.height}")
                    }
                }
                Text(
                    title.ifEmpty { "图片预览" },
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("bridge_image_viewer_close"),
                ) {
                    Text("关闭", color = Color.White)
                }
            }

            Box(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxWidth()
                        .onSizeChanged { viewport = it }
                        .pointerInput(image.id) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.05f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        scale = 2.5f
                                    }
                                }
                            )
                        }
                        .pointerInput(image.id, viewport) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val nextScale = (scale * zoom).coerceIn(1f, 5f)
                                if (nextScale <= 1.01f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    val maxX = viewport.width * (nextScale - 1f) / 2f
                                    val maxY = viewport.height * (nextScale - 1f) / 2f
                                    scale = nextScale
                                    offset =
                                        Offset(
                                            (offset.x + pan.x).coerceIn(-maxX, maxX),
                                            (offset.y + pan.y).coerceIn(-maxY, maxY),
                                        )
                                }
                            }
                        },
                contentAlignment = Alignment.Center,
            ) {
                val transformModifier =
                    Modifier.fillMaxSize().graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
                val previewData =
                    remember(session, image.id) {
                        ChatImageRequest(session, image.id, ChatImageVariant.PREVIEW)
                    }
                val previewKey = remember(previewData) { chatImageCacheKey(previewData) }
                val previewRequest =
                    remember(context, previewData, previewKey) {
                        ImageRequest.Builder(context)
                            .data(previewData)
                            .memoryCacheKey(previewKey)
                            .diskCacheKey(previewKey)
                            .build()
                    }
                SubcomposeAsyncImage(
                    model = previewRequest,
                    imageLoader = imageLoader,
                    contentDescription = "图片预览",
                    modifier = transformModifier,
                    contentScale = ContentScale.Fit,
                    loading = {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(32.dp),
                                color = Color.White,
                                strokeWidth = 2.dp,
                            )
                        }
                    },
                    error = {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("预览图无法加载", color = Color.White)
                        }
                    },
                    success = { SubcomposeAsyncImageContent() },
                )

                if (originalState != OriginalLoadState.IDLE) {
                    val originalData =
                        remember(session, image.id) {
                            ChatImageRequest(session, image.id, ChatImageVariant.ORIGINAL)
                        }
                    val originalKey = remember(originalData) { chatImageCacheKey(originalData) }
                    key(image.id, originalRetry) {
                        val originalRequest =
                            remember(context, originalData, originalKey, originalRetry) {
                                ImageRequest.Builder(context)
                                    .data(originalData)
                                    .memoryCacheKey(originalKey)
                                    .diskCacheKey(originalKey)
                                    .build()
                            }
                        SubcomposeAsyncImage(
                            model = originalRequest,
                            imageLoader = imageLoader,
                            contentDescription = "原图",
                            modifier = transformModifier,
                            contentScale = ContentScale.Fit,
                            onSuccess = {
                                originalStates =
                                    originalStates + (image.id to OriginalLoadState.LOADED)
                            },
                            onError = {
                                originalStates =
                                    originalStates + (image.id to OriginalLoadState.FAILED)
                            },
                            loading = {},
                            error = {},
                            success = { SubcomposeAsyncImageContent() },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (images.size > 1) {
                    TextButton(
                        onClick = { currentIndex-- },
                        enabled = currentIndex > 0,
                    ) {
                        Text(
                            "上一张",
                            color =
                                if (currentIndex > 0) {
                                    Color.White
                                } else {
                                    Color.Gray
                                },
                        )
                    }
                    TextButton(
                        onClick = { currentIndex++ },
                        enabled = currentIndex < images.lastIndex,
                    ) {
                        Text(
                            "下一张",
                            color =
                                if (currentIndex < images.lastIndex) {
                                    Color.White
                                } else {
                                    Color.Gray
                                },
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                val sizeSuffix = formatImageSize(image.size)?.let { "（$it）" }.orEmpty()
                when (originalState) {
                    OriginalLoadState.IDLE -> {
                        TextButton(
                            onClick = {
                                originalStates =
                                    originalStates + (image.id to OriginalLoadState.LOADING)
                            },
                            modifier = Modifier.testTag("bridge_image_viewer_original"),
                        ) {
                            Text("查看原图$sizeSuffix", color = Color.White)
                        }
                    }
                    OriginalLoadState.LOADING -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = Color.White,
                                strokeWidth = 2.dp,
                            )
                            Text(
                                "原图加载中…",
                                color = Color.White,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    OriginalLoadState.LOADED -> {
                        Text(
                            "已是原图",
                            color = Color.LightGray,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("bridge_image_viewer_original_loaded"),
                        )
                    }
                    OriginalLoadState.FAILED -> {
                        TextButton(
                            onClick = {
                                originalRetry++
                                originalStates =
                                    originalStates + (image.id to OriginalLoadState.LOADING)
                            },
                            modifier = Modifier.testTag("bridge_image_viewer_original_retry"),
                        ) {
                            Text("原图加载失败，重试", color = BridgeDarkColorScheme.error)
                        }
                    }
                }
            }
        }
    }
}
