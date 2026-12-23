package top.ntutn.agent.bridge

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory

/** Runs inside the chat task; completion includes all uploads and staged-file cleanup. */
internal class ReplyDelivery(
    private val outgoingImages: OutgoingImages?,
    private val backendName: String,
    private val send: suspend (ReplyRoute, String) -> Unit,
    private val localReplies: LocalReplies?,
) {
    private val log = LoggerFactory.getLogger("top.ntutn.agent.bridge")

    suspend fun deliver(
        route: ReplyRoute,
        handle: AgentRunHandle,
        result: AgentResult,
        presentation: ReplyPresentation?,
    ) {
        if (
            result is AgentResult.Success &&
                (result.images.isNotEmpty() || result.deliveryIssues.isNotEmpty())
        ) {
            deliverImages(route, handle, result, presentation)
            return
        }
        val answer =
            when (result) {
                is AgentResult.Success -> {
                    result.text
                }
                is AgentResult.Failure -> {
                    log.warn(
                        "${backendName} 失败 chatId={} messageId={} sessionId={} kind={} exitCode={} diagnostic={} detail={}",
                        route.chatId,
                        route.messageId,
                        result.sessionId,
                        result.kind,
                        result.exitCode,
                        result.diagnostic,
                        result.detail ?: "-",
                    )
                    when (result.kind) {
                        AgentResult.Kind.START -> {
                            "无法启动 ${backendName}，请检查 CLI 版本、配置或重启 Bridge。"
                        }
                        AgentResult.Kind.STOPPED -> {
                            "${backendName} 当前轮已中断，会话保留。"
                        }
                        AgentResult.Kind.EXECUTION -> {
                            executionFailureText(result)
                        }
                        AgentResult.Kind.EMPTY -> {
                            "${backendName} 未返回有效答案，已保留会话。"
                        }
                        AgentResult.Kind.PROTOCOL -> {
                            if (
                                backendName == "Doubao" &&
                                    result.diagnostic == "legacy_session_unmapped"
                            ) {
                                "旧 Doubao 会话未出现在 ACP 列表，无法自动恢复；旧绑定和历史已保留。请发送 /new 新建 ACP 上下文，再重发原请求。"
                            } else {
                                "${backendName} 会话请求或响应异常，未自动重跑。请查看 Bridge 日志中的错误码和诊断分类。"
                            }
                        }
                        AgentResult.Kind.STORAGE -> {
                            "会话保存失败，当前聊天已暂停执行，请修复本机存储后重启。"
                        }
                        AgentResult.Kind.SESSION_MISSING -> {
                            "${backendName} 会话不可用，新建重试失败，请检查本机状态目录。"
                        }
                    }
                }
            }
        deliverAnswer(
            route,
            handle,
            answer,
            if (result is AgentResult.Success) {
                "已完成"
            } else {
                "执行失败"
            },
            presentation,
        )
    }

    /**
     * 执行阶段失败的文案：区分“模型繁忙”和真正的执行失败，避免把限流误导成本机登录或网络问题。
     *
     * 原始错误只进日志；这里只按稳定诊断码分类，并附上失败前已产出的内容。
     */
    private fun executionFailureText(result: AgentResult.Failure): String {
        val busy = result.diagnostic == "model_overloaded"
        val head =
            if (busy) {
                "${backendName} 模型当前繁忙，本轮未完成"
            } else {
                "${backendName} 执行失败"
            }
        val tail =
            if (busy) {
                "已完成的步骤、会话和目录均已保留，稍后可重发原请求。"
            } else {
                "已完成的步骤、会话和目录均已保留，请检查本机登录、网络及配置。"
            }
        val partial = result.partialAnswer?.trim()?.takeIf { it.isNotEmpty() }
        return buildString {
            append(head).append("。").append(tail)
            if (partial != null) {
                val excerpt =
                    if (partial.length > MAX_PARTIAL_CHARS) {
                        partial.take(MAX_PARTIAL_CHARS) + "…"
                    } else {
                        partial
                    }
                append("\n\n本轮已完成的部分输出：\n").append(excerpt)
            }
        }
    }

    private suspend fun deliverAnswer(
        route: ReplyRoute,
        handle: AgentRunHandle,
        answer: String,
        status: String,
        presentation: ReplyPresentation?,
    ) {
        val meta = (handle.runMeta ?: RunMeta()).withBackend(backendName)
        val delivery =
            withTimeout(30_000) {
                presentation?.finishDeliveryWithMeta(answer, status, meta = meta)
                    ?: CardDelivery.FALLBACK_REQUIRED
            }
        var confirmedChunks = 0
        for (chunk in
            if (delivery == CardDelivery.DELIVERED) {
                emptyList()
            } else {
                splitAnswer(presentation?.fallbackText(answer) ?: answer)
            }) {
            if (handle.stopRequested) {
                return
            }
            presentation?.fallbackStarting(confirmedChunks + 1)
            send(route, chunk)
            presentation?.fallbackProgress(++confirmedChunks, false)
        }
        if (delivery == CardDelivery.FALLBACK_REQUIRED) {
            presentation?.fallbackProgress(confirmedChunks, true)
        }
    }

    private suspend fun deliverImages(
        route: ReplyRoute,
        handle: AgentRunHandle,
        result: AgentResult.Success,
        presentation: ReplyPresentation?,
    ) {
        val media =
            when {
                route.origin == ReplyOrigin.DESKTOP -> {
                    localReplies?.outgoingImages
                }
                route.documentComment == null -> {
                    outgoingImages
                }
                else -> {
                    null
                }
            }
        var preparationFailed = false
        val prepared =
            try {
                if (media != null && result.images.isNotEmpty()) {
                    media.prepare(result.images)
                } else {
                    null
                }
            } catch (_: java.io.IOException) {
                preparationFailed = true
                null
            }
        try {
            // Presentations may retain the answer until media delivery settles. Other
            // channels keep their existing text-before-images flow.
            val answerInCard = presentation?.imageAnswerInResultCard == true
            if (result.text.isNotBlank() && route.origin == ReplyOrigin.DESKTOP) {
                localReplies?.imageAnswer(route, result.text)
            } else if (result.text.isNotBlank() && !answerInCard) {
                for (chunk in splitAnswer(presentation?.fallbackText(result.text) ?: result.text)) {
                    if (handle.stopRequested) {
                        return
                    }
                    send(route, chunk)
                }
            }
            var sent = 0
            var rejected = 0
            var uncertain = 0
            val pictures = prepared?.images.orEmpty()
            for ((index, image) in pictures.withIndex()) {
                if (handle.stopRequested) {
                    return
                }
                if (
                    route.origin == ReplyOrigin.IM &&
                        (index > 0 || (result.text.isNotBlank() && !answerInCard))
                ) {
                    delay(1100)
                }
                if (handle.stopRequested) {
                    return
                }
                presentation?.progress(
                    AgentProgress("正在发送图片 ${sent + rejected + uncertain + 1}/${pictures.size}", "")
                )
                when (media!!.send(route, image)) {
                    ImageSendResult.SENT -> {
                        sent++
                    }
                    ImageSendResult.REJECTED -> {
                        rejected++
                    }
                    ImageSendResult.UNCERTAIN -> {
                        uncertain++
                    }
                }
            }
            val issues =
                result.deliveryIssues +
                    prepared?.issues.orEmpty() +
                    if (preparationFailed) {
                        listOf(ImageIssue.UNREADABLE)
                    } else {
                        emptyList()
                    }
            val notes = mutableListOf<String>()
            if (sent > 0) {
                notes += "已发送 $sent 张图片。"
            }
            if (media == null && result.images.isNotEmpty()) {
                notes += "当前通道暂不支持发送图片，共 ${result.images.size} 张未发送。"
            }
            if (ImageIssue.UNKNOWN_OUTPUT in issues) {
                notes += "本轮存在图片附件，但无法确认其为输出产物，未自动发送。"
            }
            if (issues.any { it != ImageIssue.UNKNOWN_OUTPUT }) {
                notes += "部分图片结果无法读取或发送（格式、路径或大小限制）。"
            }
            if (rejected > 0) {
                notes += "$rejected 张图片发送失败。"
            }
            if (uncertain > 0) {
                notes += "$uncertain 张图片交付未确认，未自动重发。"
            }
            val complete = issues.isEmpty() && rejected == 0 && uncertain == 0 && sent > 0
            val status =
                if (complete) {
                    "已完成"
                } else if (uncertain > 0) {
                    "交付未确认"
                } else {
                    "图片未全部发送"
                }
            log.info(
                "图片交付结束 chatId={} messageId={} sent={} rejected={} uncertain={} issues={}",
                route.chatId,
                route.messageId,
                sent,
                rejected,
                uncertain,
                issues.size,
            )
            val summary = notes.joinToString("\n").ifBlank { "未获得可发送的图片。" }
            val answer =
                if (answerInCard && result.text.isNotBlank()) {
                    "${result.text}\n\n$summary"
                } else {
                    summary
                }
            deliverAnswer(route, handle, answer, status, presentation)
        } finally {
            prepared?.release()
        }
    }
}

/** 失败文案里附带的已完成输出上限。 */
private const val MAX_PARTIAL_CHARS = 800
