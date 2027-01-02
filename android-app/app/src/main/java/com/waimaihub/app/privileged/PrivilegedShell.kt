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
            val outBuf = StringBuilder()
            val readerThread = Thread({
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val tmp = CharArray(2048)
                        while (true) {
                            val n = reader.read(tmp)
                            if (n < 0) break
                            if (outBuf.length < 512_000) {
                                outBuf.append(tmp, 0, n)
                            }
                        }
                    }
                }
            }, "su-stdout-drain").apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { readerThread.join(250L) }
                return ShellResult(-1, "root command timeout")
            }
            runCatching { readerThread.join(500L) }
            ShellResult(proc.exitValue(), outBuf.toString().trim())
        }.getOrElse {
            ShellResult(-1, it.message ?: "su failed")
        }
    }

    private val a11yEnableLock = Any()

    /**
     * 统一且串行保护的无障碍伴侣启用指令（收敛三处重复 shell 脚本，防止并发读改写覆盖其他无障碍服务）。
     */
    fun enableAccessibilityComponent(
        backend: ShellBackend,
        componentName: String,
        timeoutMs: Long = 5000L
    ): ShellResult = synchronized(a11yEnableLock) {
        val safeComp = componentName.trim()
        if (safeComp.isBlank()) return ShellResult(-1, "blank component")
        val cmd = """
            cur=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
            if [ "${'$'}cur" = "null" ] || [ -z "${'$'}cur" ]; then
              next="$safeComp"
            else
              case ":${'$'}cur:" in
                *":$safeComp:"*) next="${'$'}cur" ;;
                *) next="${'$'}cur:$safeComp" ;;
              esac
            fi
            settings put secure enabled_accessibility_services "${'$'}next"
            settings put secure accessibility_enabled 1
        """.trimIndent()
        runWithBackend(backend, cmd, timeoutMs)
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
