package top.ntutn.agent.bridge

import com.lark.oapi.channel.exception.LarkChannelException
import com.lark.oapi.scene.registration.RegisterAppException
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import top.ntutn.agent.bridge.desktop.DesktopApi
import top.ntutn.agent.bridge.desktop.DesktopHistory
import top.ntutn.agent.bridge.feishu.ConnectionWatchdog
import top.ntutn.agent.bridge.feishu.FeishuConnection
import top.ntutn.agent.bridge.feishu.createAgentChannel
import top.ntutn.agent.bridge.remote.RemoteAccessStore
import top.ntutn.agent.bridge.remote.RemoteAuth
import top.ntutn.agent.bridge.remote.RemoteClientServer
import top.ntutn.agent.bridge.storage.ConfigStore
import top.ntutn.agent.bridge.storage.InstanceLock
import top.ntutn.agent.bridge.storage.SessionStore
import top.ntutn.agent.bridge.telegram.TelegramClient
import top.ntutn.agent.bridge.telegram.createTelegramChannel

// Do not render exception messages, payloads or stacks from external SDKs: they can contain
// credentials.
fun safeError(error: Throwable): String {
    val cause = generateSequence(error) { it.cause }.take(10).last()
    return when (cause) {
        is RegisterAppException -> {
            when (cause.code) {
                "expired_token" -> {
                    "授权链接已过期，请重新运行。"
                }
                "access_denied" -> {
                    "用户拒绝了授权，请重新运行后完成授权。"
                }
                "abort" -> {
                    "授权已取消。"
                }
                "network_error" -> {
                    "授权网络请求失败，请检查网络后重试。"
                }
                else -> {
                    "授权失败（${cause.code.filter { it.isLetterOrDigit() || it == '_' }.take(60)}），请重试或检查应用权限。"
                }
            }
        }
        is LarkChannelException -> {
            "飞书通道失败（${cause.code}），请检查凭证、长连接和收发消息权限；参见 README。"
        }
        else -> {
            "${cause.javaClass.simpleName}：请检查网络、配置及应用权限；参见 README。"
        }
    }
}

fun main(args: Array<String>) {
    if (args.contains("--help")) {
        println(
            "使用 bridgectl dev 调试；bridgectl start/status/stop --env prod 管理正式环境；bridgectl --help 查看部署命令。"
        )
        return
    }
    FatalErrorHandler.install()
    val log = LoggerFactory.getLogger("top.ntutn.agent.bridge")
    var larkChannel: FeishuConnection? = null
    var telegramClient: TelegramClient? = null
    var runner: ManagedAgentRunner? = null
    var service: ChatService? = null
    var instance: InstanceLock? = null
    var control: RuntimeControl? = null
    var desktop: DesktopApi? = null
    var remote: RemoteClientServer? = null
    var fileLinks: top.ntutn.agent.bridge.localfiles.LocalFileServer? = null
    var lifecycle: RuntimeLifecycle? = null
    var watchdog: top.ntutn.agent.bridge.feishu.ConnectionWatchdog? = null
    val processExit = ProcessExitRequest()
    val startupStartedAt = System.nanoTime()
    // Startup-only diagnostic state: written on the connecting thread, then detached after connect
    // so watchdog reconnects cannot mutate it from an IO thread.
    var startupPhase = "init"
    var startupHost = "open.feishu.cn"
    var startupPlatform = "unknown"
    try {
        // Preserve only the legacy stop operation for migration. New environments use bridgectl
        // stop.
        if (args.contentEquals(arrayOf("--stop"))) {
            println(
                InstanceLock.stop(Path.of(System.getProperty("user.home"), ".agent-im-bridge-kt"))
            )
            return
        }
        require(args.isEmpty()) { "使用 bridgectl 管理环境，不再直接传入运行参数" }
        val environment = RuntimeEnvironment.current()
        environment.verifyClasspath()
        instance = InstanceLock.acquire(environment.directory)
        lifecycle = RuntimeLifecycle(environment)
        FatalErrorHandler.attach(lifecycle)
        val config =
            ConfigStore(environment.directory.resolve("config.json")).load()
                ?: throw IllegalArgumentException("环境尚未绑定机器人，请使用 bridgectl init")
        startupPlatform = config.platform
        environment.validate(config)
        val remoteAccess =
            try {
                RemoteAccessStore.load(environment.directory)
            } catch (error: IllegalArgumentException) {
                log.error("远程访问配置无效 environment={} file=remote-access.json", environment.name)
                throw error
            }
        val options = environment.options()
        val sessions =
            SessionStore(
                environment.directory.resolve("sessions.json"),
                environment::validateDefaultWorkspace,
            )
        val backend = environment.backend(BackendId.parse(config.backend), options)
        // Changing bot, backend or model state root creates a separate desktop history namespace.
        val desktopNamespace =
            MessageDigest.getInstance("SHA-256")
                .digest(
                    "${config.appId}\u0000${backend.id.configValue}\u0000${backend.runtimeRoot}"
                        .toByteArray()
                )
                .joinToString("") { "%02x".format(it) }
        val desktopHistory =
            DesktopHistory(environment.directory.resolve("desktop/$desktopNamespace/history.json"))
        runner =
            createAgentRunner(
                backend,
                SandboxMode.parse(config.sandboxMode),
                traexQueueStatus = config.traexQueueStatus,
                deepseekProvider = config.deepseekProvider,
                deepseekModel = config.deepseekModel,
                deepseekCodexEnabled = config.deepseekCodexEnabled,
                deepseekCodexModel = config.deepseekCodexModel,
                agyModel = config.agyModel,
                agyThoughtLevel = config.agyThoughtLevel,
            )
        runner.checkAvailable()
        val held = System.getenv("BRIDGE_HOLD") == "1"
        var onInboundActivity: (() -> Unit)? = null
        when (config.platform) {
            "feishu" -> {
                fileLinks = top.ntutn.agent.bridge.localfiles.LocalFileServer()
                val bridge =
                    createAgentChannel(
                        config,
                        runner,
                        sessions,
                        options,
                        backend,
                        lifecycle,
                        held,
                        desktopHistory,
                        fileLinks = fileLinks,
                        onInboundActivity = { onInboundActivity?.invoke() },
                    )
                val connection = bridge.first
                larkChannel = connection
                startupHost = connection.endpointHost
                connection.phaseChanged = { startupPhase = it }
                service = bridge.second
            }
            "telegram" -> {
                fileLinks = top.ntutn.agent.bridge.localfiles.LocalFileServer()
                val bridge =
                    createTelegramChannel(
                        config,
                        runner,
                        sessions,
                        options,
                        backend,
                        lifecycle,
                        held,
                        desktopHistory,
                        fileLinks,
                    )
                telegramClient = bridge.first
                service = bridge.second
            }
            else -> {
                error("不支持的平台: ${config.platform}")
            }
        }
        val monitoredRunner = runner
        val desktopApi =
            DesktopApi(
                desktopHistory,
                service,
                json(
                    "apiVersion" to 1,
                    "environment" to environment.name,
                    "backend" to backend.displayName,
                    "sandboxMode" to config.sandboxMode,
                    "release" to environment.release,
                    "bootId" to lifecycle.bootId,
                ),
            )
        desktop = desktopApi
        val remoteClient =
            remoteAccess?.let {
                RemoteClientServer(it.port, environment.name, RemoteAuth(it), desktopApi)
            }
        remote = remoteClient
        control =
            RuntimeControl(
                lifecycle,
                service,
                desktopApi,
                onActivate = { remoteClient?.activate() },
            ) {
                monitoredRunner.healthy()
            }
        val activeLarkChannel = larkChannel
        val activeTelegramClient = telegramClient
        val activeService = service
        val activeRunner = runner
        val activeInstance = instance
        val activeFileLinks = fileLinks
        val activeControl = control
        val activeLifecycle = lifecycle
        if (config.platform == "feishu") {
            val channel = activeLarkChannel!!
            val created =
                ConnectionWatchdog(
                    reconnect = { channel.reconnect() },
                    transportHealthy = channel::healthy,
                    autoStart = false,
                    status = { activeService.deploymentStatus() },
                    escalate = {
                        activeLifecycle.stopReason = "飞书连接长时间不可恢复"
                        activeLifecycle.finish("飞书连接长时间不可恢复", 1)
                        processExit.request(1)
                    },
                    recovered = { activeControl.connected(true) },
                )
            watchdog = created
            onInboundActivity = created::noteActivity
            channel.connectionChanged = { connected ->
                created.onConnectionChanged(connected)
                activeControl.connected(connected)
                log.info("飞书连接状态 connected={}", connected)
            }
        }
        Runtime.getRuntime()
            .addShutdownHook(
                Thread {
                    closeBridgeResources(
                        { activeTelegramClient?.stopPolling() },
                        { watchdog?.close() },
                        { remoteClient?.close() },
                        { activeControl.close() },
                        { desktopApi.close() },
                        { activeFileLinks?.close() },
                        { activeService.close() },
                        { activeRunner.close() },
                        { runBlocking { withTimeout(5_000) { activeLarkChannel?.disconnect() } } },
                        { activeTelegramClient?.close() },
                        { activeLifecycle.finish(activeLifecycle.stopReason, 0) },
                        { activeInstance.close() },
                    )
                }
            )
        if (config.platform == "feishu") {
            val channel = activeLarkChannel!!
            startupPhase = "sdk-connect"
            log.info(
                "正在连接飞书…… environment={} release={} host={} elapsedMs={}",
                environment.name,
                environment.release,
                startupHost,
                (System.nanoTime() - startupStartedAt) / 1_000_000,
            )
            runBlocking { withTimeout(45_000) { channel.connect() } }
            startupPhase = "connected"
            // Runtime reconnects are not startup failures; stop cross-thread writes to the
            // startup-only diagnostic state.
            channel.phaseChanged = {}
            log.info("飞书连接已建立 elapsedMs={}", (System.nanoTime() - startupStartedAt) / 1_000_000)
        } else {
            log.info(
                "正在连接 Telegram…… environment={} release={}",
                environment.name,
                environment.release,
            )
            val client = telegramClient!!
            val bot = runBlocking { client.getMe() }
            log.info("Telegram Bot 已连接: @{}", bot.username ?: bot.displayName)
        }
        control.connected(true)
        if (!held) {
            remoteClient?.activate()
        }
        watchdog?.start()
        val notice =
            StartupNotice(
                activeLifecycle.startedAt,
                previousReason = activeLifecycle.previous?.string("reason") ?: "无上次退出记录",
            )
        val startupLark = activeLarkChannel
        val startupTelegram = telegramClient
        service.launchManaged {
            notice.send { text ->
                if (startupLark != null) {
                    startupLark.sendStartupNotice(text)
                } else {
                    checkNotNull(startupTelegram).sendMessage(config.allowedUserId, text)
                }
            }
        }
        log.info(
            "{} Bridge 已连接 environment={} release={}",
            backend.displayName,
            environment.name,
            environment.release,
        )
        processExit.awaitAndExit()
    } catch (e: Exception) {
        val elapsedMs = (System.nanoTime() - startupStartedAt) / 1_000_000
        val shouldProbe = larkChannel != null && startupPhase != "connected"
        val probe = if (shouldProbe) StartupNetworkProbe.probe(startupHost) else "n/a"
        val diagnostic =
            if (shouldProbe) {
                "phase=$startupPhase elapsedMs=$elapsedMs $probe"
            } else {
                "phase=$startupPhase elapsedMs=$elapsedMs platform=$startupPlatform"
            }
        lifecycle?.diagnostic = diagnostic
        log.error(
            "启动失败 phase={} elapsedMs={} type={} diagnostic={}",
            startupPhase,
            elapsedMs,
            e.javaClass.simpleName,
            diagnostic,
        )
        FatalErrorHandler.rethrowProgrammingError(e)
        closeBridgeResources(
            { telegramClient?.stopPolling() },
            { watchdog?.close() },
            { remote?.close() },
            { control?.close() },
            { desktop?.close() },
            { fileLinks?.close() },
            { service?.close() },
            { runner?.close() },
            { runBlocking { withTimeout(5_000) { larkChannel?.disconnect() } } },
            { telegramClient?.close() },
            { lifecycle?.finish("启动失败 ${e.javaClass.simpleName}", 1) },
            { instance?.close() },
        )
        exitProcess(1)
    }
}

// Shutdown is best-effort for every resource, including after a JVM linkage error.
internal fun closeBridgeResources(vararg actions: () -> Unit) {
    fun closeAt(index: Int) {
        if (index == actions.size) {
            return
        }
        try {
            actions[index]()
        } catch (error: Throwable) {
            FatalErrorHandler.rethrowProgrammingError(error)
            LoggerFactory.getLogger("top.ntutn.agent.bridge")
                .warn("退出清理失败 type={}", error.javaClass.simpleName)
        } finally {
            closeAt(index + 1)
        }
    }
    closeAt(0)
}
