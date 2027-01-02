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
            PrivilegedShell.enableAccessibilityComponent(ShellBackend.SHIZUKU, comp, timeoutMs = 5000L)
        }
    }

    /**
     * 通过 Shizuku 13.1.5 内部 newProcess 执行特权 shell 命令（并发排空 stdout/stderr，根治 >64KB 管道死锁）。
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
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val outThread = Thread({
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val tmp = CharArray(2048)
                        while (true) {
                            val n = r.read(tmp)
                            if (n < 0) break
                            if (outBuf.length < 512_000) outBuf.append(tmp, 0, n)
                        }
                    }
                }
            }, "shizuku-out-drain").apply { isDaemon = true; start() }
            val errThread = Thread({
                runCatching {
                    proc.errorStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val tmp = CharArray(1024)
                        while (true) {
                            val n = r.read(tmp)
                            if (n < 0) break
                            if (errBuf.length < 128_000) errBuf.append(tmp, 0, n)
                        }
                    }
                }
            }, "shizuku-err-drain").apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { outThread.join(200L); errThread.join(200L) }
                return ShellResult(-1, "shizuku command timeout")
            }
            runCatching { outThread.join(400L); errThread.join(400L) }
            val combined = listOf(outBuf.toString(), errBuf.toString())
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .trim()
            ShellResult(proc.exitValue(), combined)
        }.getOrElse { e ->
            Log.w(TAG, "shizuku execShell failed: ${e.message}")
            ShellResult(-1, e.message ?: "shizuku exec failed")
        }
    }
}
