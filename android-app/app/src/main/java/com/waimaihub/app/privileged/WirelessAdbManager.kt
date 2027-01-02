package com.waimaihub.app.privileged

import android.content.Context
import android.os.Build
import android.util.Log
import com.waimaihub.app.companion.WaimaiCompanionService
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.security.PrivateKey
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Tier 2: 内置无线调试 ADB 客户端管理器（免 Root、免装 Shizuku）：
 * - 基于 libadb-android 3.1.1 + Conscrypt TLSv1.3 + AdbMdns；
 * - App 内直接输入系统「无线调试」6 位配对码完成一次 SPAKE2 配对并本地持久化 RSA 密钥；
 * - 连通后自动为自身授予 WRITE_SECURE_SETTINGS 并拉起无障碍伴侣。
 */
object WirelessAdbManager {
    private const val TAG = "WirelessAdbManager"

    @Volatile
    private var manager: LocalAdbConnectionManager? = null
    @Volatile
    private var lastEndpoint: String = ""
    private val lock = Any()

    private class LocalAdbConnectionManager(
        private val privKey: PrivateKey,
        private val cert: Certificate
    ) : AbsAdbConnectionManager() {
        init {
            setApi(Build.VERSION.SDK_INT)
        }

        override fun getPrivateKey(): PrivateKey = privKey
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "WaimaiHub"
    }

    fun init(context: Context) {
        AdbKeyStoreHelper.ensureConscrypt()
        if (manager != null) return
        synchronized(lock) {
            if (manager != null) return
            runCatching {
                val (pk, cert) = AdbKeyStoreHelper.loadOrCreate(context.applicationContext)
                manager = LocalAdbConnectionManager(pk, cert)
            }.onFailure {
                Log.w(TAG, "init wireless adb manager failed: ${it.message}")
            }
        }
    }

    private fun getOrCreateManager(context: Context): LocalAdbConnectionManager {
        init(context)
        return manager ?: synchronized(lock) {
            val (pk, cert) = AdbKeyStoreHelper.loadOrCreate(context.applicationContext)
            LocalAdbConnectionManager(pk, cert).also { manager = it }
        }
    }

    fun hasSavedIdentity(context: Context): Boolean = AdbKeyStoreHelper.hasSavedIdentity(context)

    fun isConnected(): Boolean = runCatching { manager?.isConnected == true }.getOrDefault(false)

    fun connectedEndpoint(): String = if (isConnected()) lastEndpoint else ""

    /**
     * 通过 mDNS 自动探测当前系统「无线调试」配对端口（_adb-tls-pairing._tcp）。
     */
    suspend fun discoverPairingEndpoint(context: Context, timeoutMs: Long = 5000L): Pair<String, Int>? {
        return withContext(Dispatchers.IO) {
            val latch = CountDownLatch(1)
            val hostRef = AtomicReference<String?>(null)
            val portRef = AtomicInteger(-1)
            val mdns = AdbMdns(context.applicationContext, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host: InetAddress?, port: Int ->
                if (host != null && port > 0 && portRef.compareAndSet(-1, port)) {
                    hostRef.set(host.hostAddress ?: "127.0.0.1")
                    latch.countDown()
                }
            }
            runCatching {
                mdns.start()
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            }
            runCatching { mdns.stop() }
            val p = portRef.get()
            if (p > 0) (hostRef.get() ?: "127.0.0.1") to p else null
        }
    }

    /**
     * 输入系统「无线调试」配对码（与可选配对端口）完成配对并自动连接。
     */
    suspend fun pairAndConnect(
        context: Context,
        pairingCode: String,
        pairingPort: Int = 0,
        pairingHost: String = "127.0.0.1"
    ): Result<String> = withContext(Dispatchers.IO) {
        val code = pairingCode.trim()
        if (code.length < 4) {
            return@withContext Result.failure(IllegalArgumentException("请输入 6 位无线调试配对码"))
        }
        val appCtx = context.applicationContext
        val mgr = getOrCreateManager(appCtx)

        val resolved = if (pairingPort > 0) {
            pairingHost.ifBlank { "127.0.0.1" } to pairingPort
        } else {
            discoverPairingEndpoint(appCtx, timeoutMs = 6000L)
                ?: return@withContext Result.failure(
                    IllegalStateException("未自动发现配对端口，请保持系统「使用配对码配对设备」弹窗打开，或手动填写端口号")
                )
        }

        val paired = runCatching {
            mgr.pair(resolved.first, resolved.second, code)
        }.getOrElse { e ->
            return@withContext Result.failure(IllegalStateException("配对失败：${e.message}"))
        }
        if (!paired) {
            return@withContext Result.failure(IllegalStateException("配对码校验未通过，请确认配对码和端口有效"))
        }

        val connected = tryAutoConnectBlocking(appCtx, timeoutMs = 7000L)
        if (!connected) {
            return@withContext Result.failure(
                IllegalStateException("配对成功，但暂未连上无线调试服务；请确认已打开「无线调试」总开关后点「一键重连」")
            )
        }
        postConnectBootstrap(appCtx)
        Result.success("无线调试已配对并连通（$lastEndpoint）")
    }

    /**
     * 静默自动连接：优先 mDNS TLS 自动发现，失败则尝试本机 127.0.0.1:5555。
     */
    suspend fun autoConnect(context: Context, timeoutMs: Long = 6000L): Result<String> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val ok = tryAutoConnectBlocking(appCtx, timeoutMs)
        if (ok) {
            postConnectBootstrap(appCtx)
            Result.success("内置无线 ADB 已连通（$lastEndpoint）")
        } else {
            Result.failure(IllegalStateException("未发现可用无线调试端口，请确认已开启系统「无线调试」并连上 Wi-Fi"))
        }
    }

    private val streamWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "adb-stream-watchdog").apply { isDaemon = true }
    }

    fun tryAutoConnectBlocking(context: Context, timeoutMs: Long = 6000L): Boolean {
        val appCtx = context.applicationContext
        if (!hasSavedIdentity(appCtx)) return false
        val mgr = runCatching { getOrCreateManager(appCtx) }.getOrNull() ?: return false
        if (runCatching { mgr.isConnected }.getOrDefault(false)) return true

        // 仅使用已配对本地密钥走 Android 11+ mDNS TLS 无线调试连接（彻底移除无鉴权 5555 TCP 兜底）
        val tlsOk = runCatching {
            mgr.autoConnect(appCtx, timeoutMs)
        }.getOrDefault(false)
        if (tlsOk && runCatching { mgr.isConnected }.getOrDefault(false)) {
            lastEndpoint = "127.0.0.1 (TLS)"
            return true
        }
        return false
    }

    fun runPostConnectBootstrap(context: Context) {
        postConnectBootstrap(context.applicationContext)
    }

    private fun postConnectBootstrap(context: Context) {
        BootRecoveryReceiver.ensureSelfWriteSecureSettings(context, ShellBackend.WIRELESS_ADB)
        if (!WaimaiCompanionService.isServiceEnabled(context)) {
            val comp = WaimaiCompanionService.componentName(context)
            PrivilegedShell.enableAccessibilityComponent(ShellBackend.WIRELESS_ADB, comp, timeoutMs = 5000L)
        }
    }

    fun execShell(command: String, timeoutMs: Long = 10_000L): ShellResult {
        val mgr = manager ?: return ShellResult(-1, "wireless adb not initialized")
        if (!runCatching { mgr.isConnected }.getOrDefault(false)) {
            return ShellResult(-1, "wireless adb not connected")
        }
        return runCatching {
            val wrapped = "$command; echo __WM_RC__=\$?"
            val stream = mgr.openStream("shell:$wrapped")
            val buf = ByteArrayOutputStream()
            val timedOut = AtomicBoolean(false)
            val killer = streamWatchdog.schedule({
                timedOut.set(true)
                runCatching { stream.close() }
            }, timeoutMs.coerceAtLeast(500L), TimeUnit.MILLISECONDS)
            try {
                stream.use { st ->
                    val input = st.openInputStream()
                    val tmp = ByteArray(2048)
                    while (!timedOut.get()) {
                        val n = runCatching { input.read(tmp) }.getOrDefault(-1)
                        if (n <= 0) break
                        if (buf.size() < 512_000) {
                            buf.write(tmp, 0, n)
                        }
                    }
                }
            } finally {
                killer.cancel(false)
            }
            if (timedOut.get()) {
                return ShellResult(-1, "wireless adb command timeout")
            }
            val raw = buf.toString("UTF-8").trim()
            val markerIdx = raw.lastIndexOf("__WM_RC__=")
            if (markerIdx >= 0) {
                val rc = raw.substring(markerIdx + "__WM_RC__=".length).trim().toIntOrNull() ?: 0
                val clean = raw.substring(0, markerIdx).trim()
                ShellResult(rc, clean)
            } else {
                ShellResult(0, raw)
            }
        }.getOrElse { e ->
            Log.w(TAG, "wireless adb execShell error: ${e.message}")
            ShellResult(-1, e.message ?: "adb shell error")
        }
    }

    fun disconnect() {
        runCatching { manager?.close() }
        lastEndpoint = ""
    }
}
