package top.ntutn.agent.bridge.android

import android.graphics.Bitmap
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.HttpUrl
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatImageUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun loadsPreviewOnlyByDefaultRetriesFailureAndLoadsOriginalOnDemand() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cacheDir = File(context.cacheDir, "ui-test-images-${System.nanoTime()}")
        val previewBytes = bitmapBytes(Bitmap.CompressFormat.JPEG, 64, 48, 0xFF2288CC.toInt())
        val originalBytes = bitmapBytes(Bitmap.CompressFormat.PNG, 128, 96, 0xFFCC4422.toInt())
        val variantsRequested = CopyOnWriteArrayList<ChatImageVariant>()
        val previewAttempts = AtomicInteger(0)

        val transport =
            object : ChatImageTransport {
                override suspend fun fetchImage(
                    origin: HttpUrl,
                    token: String,
                    imageId: String,
                    variant: ChatImageVariant,
                    sink: BufferedSink,
                ): String {
                    variantsRequested += variant
                    return when (variant) {
                        ChatImageVariant.PREVIEW -> {
                            if (previewAttempts.incrementAndGet() == 1) {
                                throw ChatHttpFailure(503)
                            }
                            sink.write(previewBytes)
                            sink.flush()
                            "image/jpeg"
                        }
                        ChatImageVariant.ORIGINAL -> {
                            sink.write(originalBytes)
                            sink.flush()
                            "image/png"
                        }
                    }
                }
            }
        val bridgeLoader = BridgeImageLoader(context, transport, onUnauthorized = {}, cacheDir)
        val origin = checkNotNull(parseServerAddress("https://example.com"))
        val session = ChatImageSession(origin, "dev", "device-ui-test")
        val request =
            ChatRequest(
                id = "req-1",
                prompt = "给我画一张图",
                state = "已完成",
                answer = "已完成生成",
                process = "",
                notes = emptyList(),
                images = listOf(ChatImage(IMAGE_ID, "image/png", 128, 96, 2_097_152L)),
                legacyAttachmentCount = 1,
            )

        try {
            compose.setContent {
                CompositionLocalProvider(
                    LocalBridgeImageLoader provides bridgeLoader.imageLoader,
                    LocalChatImageSession provides session,
                ) {
                    MaterialTheme { ChatMessage(request) }
                }
            }

            // Legacy fallback text appears alongside structured thumbnail.
            compose.onNodeWithText("图片附件 1 张，请升级服务端或在桌面端查看。").assertExists()

            // First preview attempt fails -> shows error & retry button; no original requested.
            compose.waitUntil(timeoutMillis = 5_000) {
                runCatching {
                        compose.onNodeWithTag("bridge_chat_image_retry_$IMAGE_ID").assertExists()
                    }
                    .isSuccess
            }
            assertEquals(listOf(ChatImageVariant.PREVIEW), variantsRequested.toList())

            // Tap retry -> preview succeeds, still no original requested.
            compose.onNodeWithTag("bridge_chat_image_retry_$IMAGE_ID").performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                runCatching {
                        compose
                            .onNodeWithTag("bridge_chat_image_retry_$IMAGE_ID")
                            .assertDoesNotExist()
                    }
                    .isSuccess
            }
            assertEquals(
                listOf(ChatImageVariant.PREVIEW, ChatImageVariant.PREVIEW),
                variantsRequested.toList(),
            )

            // Tap thumbnail -> opens full-screen viewer with "查看原图" button; still no original.
            compose.onNodeWithTag("bridge_chat_image_$IMAGE_ID").performClick()
            compose.onNodeWithTag("bridge_image_viewer").assertExists()
            compose.onNodeWithTag("bridge_image_viewer_original").assertExists()
            assertEquals(
                listOf(ChatImageVariant.PREVIEW, ChatImageVariant.PREVIEW),
                variantsRequested.toList(),
            )

            // Tap "查看原图" -> requests ORIGINAL and transitions to "已是原图".
            compose.onNodeWithTag("bridge_image_viewer_original").performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                runCatching {
                        compose
                            .onNodeWithTag("bridge_image_viewer_original_loaded")
                            .assertExists()
                    }
                    .isSuccess
            }
            assertEquals(
                listOf(
                    ChatImageVariant.PREVIEW,
                    ChatImageVariant.PREVIEW,
                    ChatImageVariant.ORIGINAL,
                ),
                variantsRequested.toList(),
            )

            compose.onNodeWithTag("bridge_image_viewer_close").performClick()
            compose.onNodeWithTag("bridge_image_viewer").assertDoesNotExist()
        } finally {
            bridgeLoader.shutdown()
            cacheDir.deleteRecursively()
        }
    }

    private fun bitmapBytes(
        format: Bitmap.CompressFormat,
        width: Int,
        height: Int,
        color: Int,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return try {
            ByteArrayOutputStream()
                .also { bitmap.compress(format, 90, it) }
                .toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val IMAGE_ID = "55555555-5555-5555-5555-555555555555"
    }
}
