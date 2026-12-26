package com.waimaihub.app.privileged

import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val output: String
) {
    val isSuccess: Boolean get() = exitCode == 0
}

enum class ShellBackend {
    ROOT,
    WIRELESS_ADB,
    SHIZUKU
}

object PrivilegedShell {
    @Volatile
    private var cachedRootCheckAt: Long = 0L
    @Volatile
    private var cachedHasRoot: Boolean = false
    @Volatile
    private var cachedRootInfo: String = ""

    fun detectRoot(forceRefresh: Boolean = false): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && now - cachedRootCheckAt < 15_000L) {
            return cachedHasRoot to cachedRootInfo
        }
        val res = runRootCommand("id; su -v 2>/dev/null || true", timeoutMs = 4000L)
        val ok = res.isSuccess && res.output.contains("uid=0")
        val info = if (ok) {
            res.output.lines()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() && !it.startsWith("uid=") }
                ?.take(36)
                ?: "su (uid=0)"
        } else {
            ""
        }
        cachedHasRoot = ok
        cachedRootInfo = info
        cachedRootCheckAt = now
        return ok to info
    }

    fun runRootCommand(command: String, timeoutMs: Long = 10_000L): ShellResult {
        return runCatching {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ShellResult(-1, "root command timeout")
            }
            val text = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
            ShellResult(proc.exitValue(), text)
        }.getOrElse {
            ShellResult(-1, it.message ?: "su failed")
        }
    }

    fun runWithBackend(
        backend: ShellBackend,
        command: String,
        timeoutMs: Long = 10_000L
    ): ShellResult {
        return when (backend) {
            ShellBackend.ROOT -> runRootCommand(command, timeoutMs)
            ShellBackend.WIRELESS_ADB -> WirelessAdbManager.execShell(command, timeoutMs)
            ShellBackend.SHIZUKU -> ShizukuShellBridge.execShell(command, timeoutMs)
        }
    }
}
