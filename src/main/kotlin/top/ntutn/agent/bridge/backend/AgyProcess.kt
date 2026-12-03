package top.ntutn.agent.bridge.backend

import top.ntutn.agent.bridge.*

private val agyEnvironmentKeys =
    setOf(
        "PATH",
        "HOME",
        "USER",
        "LOGNAME",
        "USERPROFILE",
        "PATHEXT",
        "COMSPEC",
        "WINDIR",
        "APPDATA",
        "LOCALAPPDATA",
        "DBUS_SESSION_BUS_ADDRESS",
        "XDG_RUNTIME_DIR",
        "SHELL",
        "LANG",
        "LC_ALL",
        "LC_CTYPE",
        "SYSTEMROOT",
        "SystemRoot",
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "http_proxy",
        "https_proxy",
        "all_proxy",
        "no_proxy",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
    )

internal fun startAgyProcess(backend: BackendSpec): Process {
    val directory = backend.agyLaunchDirectory ?: backend.runtimeRoot.resolveSibling("agy-launch")
    val temporary = backend.temporaryRoot ?: backend.runtimeRoot.resolve("tmp")
    for (path in listOf(directory, temporary, backend.runtimeRoot.resolve("gemini"))) {
        PlatformFiles.createDirectories(path)
    }
    val process =
        ProcessBuilder(
                listOf(backend.binary) +
                    backend.binaryArguments +
                    listOf(
                        "acp",
                        "--stdio",
                        "--process-per-session",
                        "--gemini-dir",
                        backend.runtimeRoot.resolve("gemini").toString(),
                        "--app-data-dir",
                        "agent-im-bridge",
                        "--disable-telemetry",
                        "--include-default-customizations=false",
                        "--dangerously-skip-permissions",
                        "--log-file",
                        backend.runtimeRoot.resolve("agy.log").toString(),
                    )
            )
            .directory(directory.toFile())
            .apply {
                environment().keys.retainAll(agyEnvironmentKeys)
                for (key in listOf("TMPDIR", "TMP", "TEMP")) {
                    environment()[key] = temporary.toString()
                }
            }
            .start()
    return process
}
