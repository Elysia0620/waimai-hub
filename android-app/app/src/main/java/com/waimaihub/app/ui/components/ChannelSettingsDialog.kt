package com.waimaihub.app.ui.components

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.waimaihub.app.privileged.ChannelCapabilities
import com.waimaihub.app.privileged.ChannelCapabilityManager
import com.waimaihub.app.privileged.ChannelPreferenceStore
import com.waimaihub.app.privileged.ChannelTier
import com.waimaihub.app.privileged.VirtualDisplayCollector
import com.waimaihub.app.privileged.WirelessAdbManager
import com.waimaihub.app.ui.theme.WaimaiColors
import kotlinx.coroutines.launch

/**
 * v1.3.0 五档权限自动检测与通道择优中心弹窗：
 * 支持自动择优或手动锁定任意档位，内置无线调试 ADB 配对直连、Shizuku 授权与开机自恢复配置。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChannelCenterDialog(
    caps: ChannelCapabilities,
    onSelectMode: (String) -> Unit,
    onToggleBootRecover: (Boolean) -> Unit,
    onRefreshCaps: () -> Unit,
    onPairWirelessAdb: suspend (code: String, port: Int) -> Result<String>,
    onConnectWirelessAdb: suspend () -> Result<String>,
    onRequestShizuku: () -> Unit,
    onEnableCompanionRoot: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pairingPortText by remember { mutableStateOf("") }
    var pairingCodeText by remember { mutableStateOf("") }
    var adbBusy by remember { mutableStateOf(false) }
    var adbMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        containerColor = WaimaiColors.SurfaceCard,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("五档采集通道中心", style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = onRefreshCaps) {
                    Text("刷新检测", style = MaterialTheme.typography.labelMedium, color = WaimaiColors.BrandOrange)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // 当前生效档位摘要
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = WaimaiColors.DealGreenSoft,
                    border = BorderStroke(0.8.dp, WaimaiColors.DealGreenBorder)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "当前生效：${caps.effectiveTier.title}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = WaimaiColors.DealGreenDark
                        )
                        Text(
                            text = caps.effectiveTier.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.TextSecondary
                        )
                    }
                }

                // 自动择优 / 手动锁定选择器
                Text("通道策略（自动择优或手动锁定）", style = MaterialTheme.typography.labelLarge, color = WaimaiColors.TextPrimary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val modeOptions = listOf(ChannelCapabilities.MODE_AUTO to "自动择优") +
                        ChannelTier.entries.map { it.id to it.shortBadge }
                    modeOptions.forEach { (id, label) ->
                        val selected = caps.selectedMode == id
                        Surface(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .clickable { onSelectMode(id) },
                            shape = RoundedCornerShape(99.dp),
                            color = if (selected) WaimaiColors.BrandOrange else WaimaiColors.BgCanvas,
                            border = BorderStroke(
                                0.8.dp,
                                if (selected) WaimaiColors.BrandOrange else WaimaiColors.BorderHairline
                            )
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) WaimaiColors.SurfaceCard else WaimaiColors.TextPrimary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(color = WaimaiColors.BorderHairline, thickness = 0.6.dp)

                // Tier 4 · LSPosed
                TierStatusRow(
                    title = "Tier 4 · LSPosed 旗舰直读",
                    ready = caps.lsposedActive && caps.canRunVirtualDisplay,
                    statusText = when {
                        caps.lsposedActive && caps.canRunVirtualDisplay -> "已激活"
                        caps.lsposedActive -> "已激活·待授Root/ADB"
                        else -> "未检测到激活"
                    },
                    detail = when {
                        caps.lsposedActive && caps.canRunVirtualDisplay ->
                            "仅作用于 6 个官方外卖 App，后台虚拟屏进店自动直读全量菜单 JSON（0 划屏、0 风控）"
                        caps.lsposedActive ->
                            "已收到 LSPosed 模块心跳，但 WaimaiHub 本体尚未取得 Root / 无线ADB / Shizuku 权限来创建后台虚拟屏，请在 KernelSU/Magisk 中授予 WaimaiHub Root 权限后点右上角「刷新检测」"
                        else ->
                            "在 LSPosed 管理器启用 WaimaiHub 并勾选美团/饿了么/淘宝/京东 6 个作用域后重启目标 App 即可生效"
                    }
                )

                // Tier 3 · 单 Root
                TierStatusRow(
                    title = "Tier 3 · 单 Root 后台虚拟屏",
                    ready = caps.hasRoot,
                    statusText = if (caps.hasRoot) caps.rootInfo.ifBlank { "已授权" } else "未检测到 Root",
                    detail = if (caps.hasRoot) {
                        "已具备 Root 权限，可直接后台离屏自动翻页抄价"
                    } else {
                        "若为 KernelSU / Magisk，请在管理器中授予 WaimaiHub Root 权限"
                    },
                    actionLabel = if (caps.hasRoot && !caps.companionEnabled) "Root一键开伴侣" else null,
                    onAction = if (caps.hasRoot && !caps.companionEnabled) onEnableCompanionRoot else null
                )

                // Tier 2 · 内置无线调试 ADB（免 Root、免装 Shizuku）
                Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Tier 2 · 内置无线 ADB 虚拟屏", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = when {
                                    caps.wirelessAdbConnected -> "已连通"
                                    caps.wirelessAdbPaired -> "已配对·待连"
                                    else -> "未配对"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (caps.wirelessAdbConnected) WaimaiColors.DealGreenDark else WaimaiColors.TextSecondary
                            )
                        }
                        Text(
                            text = "免 Root、免装 Shizuku：打开系统「开发者选项 → 无线调试 → 使用配对码配对设备」，填 6 位配对码即可一次配对永久本地密钥直连。",
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.TextSecondary
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = pairingPortText,
                                onValueChange = { pairingPortText = it.filter { ch -> ch.isDigit() }.take(5) },
                                label = { Text("端口(可留空)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp)
                            )
                            OutlinedTextField(
                                value = pairingCodeText,
                                onValueChange = { pairingCodeText = it.filter { ch -> ch.isDigit() }.take(6) },
                                label = { Text("6位配对码") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp)
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                enabled = !adbBusy && pairingCodeText.length >= 4,
                                onClick = {
                                    adbBusy = true
                                    adbMessage = "正在配对并连接..."
                                    scope.launch {
                                        val res = onPairWirelessAdb(pairingCodeText, pairingPortText.toIntOrNull() ?: 0)
                                        adbMessage = res.fold({ it }, { it.message ?: "配对失败" })
                                        adbBusy = false
                                        onRefreshCaps()
                                    }
                                },
                                shape = RoundedCornerShape(9.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("配对并连接", style = MaterialTheme.typography.labelSmall)
                            }
                            OutlinedButton(
                                enabled = !adbBusy,
                                onClick = {
                                    adbBusy = true
                                    adbMessage = "正在自动重连..."
                                    scope.launch {
                                        val res = onConnectWirelessAdb()
                                        adbMessage = res.fold({ it }, { it.message ?: "连接失败" })
                                        adbBusy = false
                                        onRefreshCaps()
                                    }
                                },
                                shape = RoundedCornerShape(9.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text("一键重连", style = MaterialTheme.typography.labelSmall)
                            }
                            OutlinedButton(
                                enabled = !adbBusy,
                                onClick = {
                                    scope.launch {
                                        adbBusy = true
                                        adbMessage = "正在 mDNS 扫描配对端口..."
                                        val ep = WirelessAdbManager.discoverPairingEndpoint(context)
                                        if (ep != null) {
                                            pairingPortText = ep.second.toString()
                                            adbMessage = "已自动发现配对端口：${ep.second}"
                                        } else {
                                            adbMessage = "未发现配对弹窗，请先打开无线调试配对界面"
                                        }
                                        adbBusy = false
                                    }
                                },
                                shape = RoundedCornerShape(9.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text("扫端口", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                    )
                                }
                            },
                            shape = RoundedCornerShape(9.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text("打开系统「开发者选项 / 无线调试」", style = MaterialTheme.typography.labelSmall)
                        }
                        if (!adbMessage.isNullOrBlank()) {
                            Text(
                                text = adbMessage!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = WaimaiColors.BrandOrange
                            )
                        }
                    }
                }

                // Tier 1 · Shizuku
                TierStatusRow(
                    title = "Tier 1 · Shizuku 虚拟屏",
                    ready = caps.shizukuRunning && caps.shizukuAuthorized,
                    statusText = when {
                        caps.shizukuRunning && caps.shizukuAuthorized -> "已授权运行中"
                        caps.shizukuRunning -> "运行中·待授权"
                        caps.shizukuInstalled -> "已安装·未启动"
                        else -> "未安装"
                    },
                    detail = "免 Root 并行备选通道，与内置无线 ADB 共享同一套后台虚拟屏采集引擎",
                    actionLabel = if (caps.shizukuRunning && !caps.shizukuAuthorized) "授权 Shizuku" else null,
                    onAction = if (caps.shizukuRunning && !caps.shizukuAuthorized) onRequestShizuku else null
                )

                // 全链路无头虚拟屏优先（搜店+进店免 H5 登录；无权限或 ROM 自检失败自动回落 WebView 兜底）
                var vdPrimary by remember(caps.vdPrimaryEnabled) {
                    mutableStateOf(ChannelPreferenceStore.isVirtualDisplayPrimaryEnabled(context))
                }
                var selfTestBusy by remember { mutableStateOf(false) }
                Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("全链路虚拟屏优先（免 H5 登录）", style = MaterialTheme.typography.titleSmall)
                            Switch(
                                checked = vdPrimary,
                                onCheckedChange = {
                                    vdPrimary = it
                                    ChannelPreferenceStore.setVirtualDisplayPrimaryEnabled(context, it)
                                    onRefreshCaps()
                                }
                            )
                        }
                        val testBadge = when (caps.vdSelfTestStatus) {
                            ChannelCapabilities.VD_TEST_PASSED -> "ROM 虚拟屏自检：已通过（主屏安全隔离）"
                            ChannelCapabilities.VD_TEST_FAILED -> "ROM 虚拟屏自检：暂不兼容，已自动回落 WebView 兜底"
                            else -> if (caps.canRunVirtualDisplay) "ROM 虚拟屏自检：待检测" else "无虚拟屏权限，当前使用 WebView 兜底"
                        }
                        Text(
                            text = "开启后（Tier 1~4）：搜店与进店优先在不可见虚拟屏直采已登录的官方 App（退出原地销毁绝不抢前台），彻底免 WaimaiHub 外部 H5 登录；无权限或异常自动回落 WebView。",
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.TextSecondary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = testBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = when (caps.vdSelfTestStatus) {
                                    ChannelCapabilities.VD_TEST_PASSED -> WaimaiColors.DealGreenDark
                                    ChannelCapabilities.VD_TEST_FAILED -> WaimaiColors.WarnAmber
                                    else -> WaimaiColors.TextTertiary
                                },
                                modifier = Modifier.weight(1f)
                            )
                            if (caps.canRunVirtualDisplay) {
                                OutlinedButton(
                                    enabled = !selfTestBusy,
                                    onClick = {
                                        scope.launch {
                                            selfTestBusy = true
                                            val backend = ChannelCapabilityManager.resolvePreferredShellBackend(caps)
                                            if (backend != null) {
                                                VirtualDisplayCollector.runSafetySelfTest(context, backend)
                                            }
                                            selfTestBusy = false
                                            onRefreshCaps()
                                        }
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(if (selfTestBusy) "自检中..." else "重跑自检", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }

                // 开机自动恢复 ADB
                Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("开机自动拉起 ADB / 伴侣", style = MaterialTheme.typography.titleSmall)
                            Switch(
                                checked = caps.bootAutoRecover,
                                onCheckedChange = onToggleBootRecover
                            )
                        }
                        Text(
                            text = if (caps.hasRoot) {
                                "Root 模式：重启后通过 su 静默保活无障碍伴侣与系统设置授权（不开放任何网络 ADB 端口，公共 Wi-Fi 安全隔离）。"
                            } else {
                                val wssText = if (caps.writeSecureSettingsGranted) "已获 WRITE_SECURE_SETTINGS" else "连上无线 ADB/Shizuku 后自动授 WRITE_SECURE_SETTINGS"
                                "无 Root 模式（$wssText）：重启连 Wi-Fi 后尝试自动开启无线调试并静默重连，受限时弹一键直达通知。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = WaimaiColors.TextSecondary
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = WaimaiColors.BrandOrange)
            ) {
                Text("完成")
            }
        }
    )
}

@Composable
private fun TierStatusRow(
    title: String,
    ready: Boolean,
    statusText: String,
    detail: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(shape = RoundedCornerShape(12.dp), color = WaimaiColors.BgCanvas) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = WaimaiColors.TextPrimary)
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (ready) WaimaiColors.DealGreenDark else WaimaiColors.TextTertiary
                )
            }
            Text(detail, style = MaterialTheme.typography.bodySmall, color = WaimaiColors.TextSecondary)
            if (actionLabel != null && onAction != null) {
                OutlinedButton(
                    onClick = onAction,
                    shape = RoundedCornerShape(9.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}
