package com.waimaihub.app.privileged

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.waimaihub.app.companion.WaimaiCompanionService
import java.util.concurrent.Executors

/**
 * 开机自动拉起 ADB 与保活无障碍伴侣：
 * - 有 Root：su 启 5555 端口 adbd + 自动恢复无障碍伴侣，100% 无感恢复；
 * - 无 Root：若已获 WRITE_SECURE_SETTINGS 且连上 Wi-Fi，尝试写入 adb_wifi_enabled=1 并静默重连内置无线 ADB；
 *   若受 Android 16/17 安全策略限制无法自动开启，则发送一键直达「开发者选项/无线调试」的通知。
 */
class BootRecoveryReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootRecovery"
        private const val CHANNEL_ID = "waimaihub_adb_recovery"
        private const val NOTIF_ID = 13001
        private val executor = Executors.newSingleThreadExecutor()

        fun ensureSelfWriteSecureSettings(context: Context, backend: ShellBackend) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_SECURE_SETTINGS
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) return
            runCatching {
                PrivilegedShell.runWithBackend(
                    backend,
                    "pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS",
                    timeoutMs = 5000L
                )
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        val appCtx = context.applicationContext
        if (!ChannelPreferenceStore.isBootAutoRecoverEnabled(appCtx)) return

        val pendingResult = goAsync()
        executor.execute {
            try {
                // 等待网络与系统服务就绪
                Thread.sleep(2500L)
                val (hasRoot, _) = PrivilegedShell.detectRoot(forceRefresh = true)
                if (hasRoot) {
                    if (action != Intent.ACTION_MY_PACKAGE_REPLACED) {
                        Log.i(TAG, "Root detected on boot; enabling local adbd:5555 and companion service")
                        PrivilegedShell.runRootCommand(
                            "setprop service.adb.tcp.port 5555; stop adbd; start adbd",
                            timeoutMs = 6000L
                        )
                    }
                    WaimaiCompanionService.tryEnableViaRoot(appCtx)
                    ensureSelfWriteSecureSettings(appCtx, ShellBackend.ROOT)
                    return@execute
                }

                // 无 Root 路径：若此前配对过内置无线 ADB，尝试用 WRITE_SECURE_SETTINGS 自动打开无线调试并静默重连
                WirelessAdbManager.init(appCtx)
                if (!WirelessAdbManager.hasSavedIdentity(appCtx)) {
                    return@execute
                }
                val hasWss = ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.WRITE_SECURE_SETTINGS
                ) == PackageManager.PERMISSION_GRANTED

                var enabledWifiAdb = false
                if (hasWss && isWifiConnected(appCtx)) {
                    enabledWifiAdb = runCatching {
                        Settings.Global.putInt(appCtx.contentResolver, "adb_wifi_enabled", 1)
                    }.getOrDefault(false)
                }

                if (enabledWifiAdb) {
                    Thread.sleep(1800L)
                    val reconnected = WirelessAdbManager.tryAutoConnectBlocking(appCtx, timeoutMs = 6000L)
                    if (reconnected) {
                        Log.i(TAG, "Wireless ADB silently reconnected after boot")
                        return@execute
                    }
                }

                // 被 Android 16/17 安全补丁拦截或 Wi-Fi 尚未就绪：发一键直达通知
                postWirelessAdbReminder(appCtx)
            } catch (t: Throwable) {
                Log.w(TAG, "Boot recovery error: ${t.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun postWirelessAdbReminder(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "无线调试快捷恢复",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "手机重启后提醒一键打开系统无线调试以秒连 WaimaiHub 后台虚拟屏"
            }
            nm.createNotificationChannel(ch)
        }
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            context,
            0,
            devIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("WaimaiHub · 一键恢复无线调试")
            .setContentText("重启后点此打开「无线调试」开关，WaimaiHub 将使用本地密钥自动秒连")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(NOTIF_ID, notif)
    }
}
