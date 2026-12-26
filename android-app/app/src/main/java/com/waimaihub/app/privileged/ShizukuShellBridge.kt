package com.waimaihub.app.privileged

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.waimaihub.app.companion.WaimaiCompanionService
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Tier 1: Shizuku 并行支持桥接器（免 Root，与内置无线 ADB 并列可选）。
 */
object ShizukuShellBridge {
    private const val TAG = "ShizukuBridge"
    const val PERMISSION_REQUEST_CODE = 13101

    @Volatile
    private var initialized = false
    @Volatile
    private var onStateChanged: (() -> Unit)? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        onStateChanged?.invoke()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        onStateChanged?.invoke()
    }

    private val permResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == PERMISSION_REQUEST_CODE) {
            onStateChanged?.invoke()
        }
    }

    fun init(context: Context, listener: (() -> Unit)? = null) {
        if (listener != null) onStateChanged = listener
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permResultListener)
            }
            initialized = true
        }
    }

    fun setStateListener(listener: (() -> Unit)?) {
        onStateChanged = listener
    }

    fun isInstalled(context: Context): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)
    }

    fun isBinderAlive(): Boolean {
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    fun hasPermission(): Boolean {
        return runCatching {
            isBinderAlive() && !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestPermission(): Boolean {
        return runCatching {
            if (!isBinderAlive()) return false
            if (hasPermission()) return true
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    fun bootstrapAfterAuthorized(context: Context) {
        if (!hasPermission()) return
        BootRecoveryReceiver.ensureSelfWriteSecureSettings(context, ShellBackend.SHIZUKU)
        if (!WaimaiCompanionService.isServiceEnabled(context)) {
            val comp = WaimaiCompanionService.componentName(context)
            val cmd = """
                cur=${'$'}(settings get secure enabled_accessibility_services 2>/dev/null)
                if [ "${'$'}cur" = "null" ] || [ -z "${'$'}cur" ]; then
                  next="$comp"
                else
                  case ":${'$'}cur:" in
                    *":$comp:"*) next="${'$'}cur" ;;
                    *) next="${'$'}cur:$comp" ;;
                  esac
                fi
                settings put secure enabled_accessibility_services "${'$'}next"
                settings put secure accessibility_enabled 1
            """.trimIndent()
            execShell(cmd, timeoutMs = 5000L)
        }
    }

    /**
     * 通过 Shizuku 13.1.5 内部 newProcess 执行特权 shell 命令（兼容 UID 2000 虚拟屏与 input 注入）。
     */
    fun execShell(command: String, timeoutMs: Long = 10_000L): ShellResult {
        if (!hasPermission()) return ShellResult(-1, "shizuku permission not granted")
        return runCatching {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            val proc = method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return ShellResult(-1, "shizuku command timeout")
            }
            val stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val stderr = proc.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val combined = listOf(stdout, stderr).filter { it.isNotBlank() }.joinToString("\n").trim()
            ShellResult(proc.exitValue(), combined)
        }.getOrElse { e ->
            Log.w(TAG, "shizuku execShell failed: ${e.message}")
            ShellResult(-1, e.message ?: "shizuku exec failed")
        }
    }
}
