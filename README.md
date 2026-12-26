# WaimaiHub — 外卖三平台全网比价助手

开源的跨平台外卖实付比价工具（Android 原生独立运行 + 可选 PC 辅助引擎）。

复用用户本人在本地登录的**美团外卖 / 饿了么（淘宝闪购） / 京东秒送**会话，搜索同一门店并自动对齐商品与杯型规格，一键核算**真实到手价**（商品价 + 打包费 + 配送费 - 满减 - 可用神券/红包 + 凑单省钱建议），并一键跳转最便宜平台完成下单。

> **双模式按需选择**：默认 **模式 A（低频隐身 WebView）** **无需 Root 权限、无需 ADB 调试、无需无障碍权限、无需连接电脑**，普通 Android 手机（Android 8.0+）直接前往 [Releases 页面](https://github.com/Elysia0620/waimai-hub/releases/latest) 下载 APK 安装即可使用；同时提供可选 **模式 B（官方 App 白名单伴侣抄价）**，仅在用户主动开启时通过 `android:packageNames` 严格限定监听美团 / 饿了么 / 京东官方外卖 App，彻底绕开 H5 风控滑块。

## 核心特性

- **五档权限自动检测与择优（单 APK 全兼容，支持手动锁定）**：
  - `Tier 4 · LSPosed 旗舰直读`：内嵌标准 Xposed 模块（`xposedscope` 严格限定美团/饿了么/淘宝/京东 6 包名），0 划屏直读官方 App 门店与全量菜单明文 JSON，经本地白名单 `ContentProvider` 推送；
  - `Tier 3 · 单 Root 后台虚拟屏`：`su` 后台离屏启动门店并自动翻页抄价，主屏全程停留在 WaimaiHub 不打断；
  - `Tier 2 · 内置无线调试 ADB`：免 Root、免装 Shizuku，内置 `libadb-android` + `Conscrypt` + `AdbMdns`，App 内输入 6 位配对码一次配对本地密钥直连后台虚拟屏；
  - `Tier 1 · Shizuku 虚拟屏`：免 Root 并行备选通道，随仓附 `scripts/adb-activate.ps1` / `.sh` 一键授权 `WRITE_SECURE_SETTINGS` 并开启伴侣；
  - `Tier 0 · 零权限隐身兜底`：低频隐身 WebView + 30 分钟本地磁盘缓存 + 无障碍手动伴侣，普通手机即装即用。
- **开机自动恢复 ADB（`BOOT_COMPLETED`）**：Root 设备开机静默拉起本地 `adbd:5555` 并保活伴侣；无 Root 设备借助 `WRITE_SECURE_SETTINGS` 尝试自动开启无线调试并静默重连，受系统限制时发送一键直达通知。
- **跨平台门店与菜品对齐**：流式并发搜店与 0ms 菜单秒开，支持杯型/规格识别与手动微调分店绑定；可选接入兼容 OpenAI 格式的大模型 API（如 DeepSeek）辅助后台静默精排。
- **真实到手价核算**：综合计算商品价、打包费、配送费、满减门槛、红包神券与逐品单价对照表，并自动给出「再凑 X 元省 Y 元」的凑单策略。
- **云端免配置出包**：集成 GitHub Actions 工作流，Fork 后即可自动签名构建 Release APK 并随 `v*` 标签自动发布 GitHub Release。

## 目录结构

```text
waimai-hub/
├── android-app/        # Android 客户端（Kotlin + Jetpack Compose + 离屏 WebView 实采引擎）
├── pc-engine/          # 可选 PC 辅助引擎（Node.js + TypeScript + Playwright + Fastify）
├── shared-protocol/    # 共享通信协议类型定义
├── start-pc-engine.ps1 # Windows PC 引擎启动脚本
└── .github/workflows/  # GitHub Actions 自动构建 APK 工作流
```

## 快速开始

### 方式一：直接下载 Release APK（推荐）

1. 前往 [GitHub Releases](https://github.com/Elysia0620/waimai-hub/releases/latest) 直接下载最新 `WaimaiHub-v*.apk`（免登录 GitHub、无需编译）。
2. 在 Android 手机（Android 8.0+，无需 Root / 无需 ADB）直接安装即可使用。

### 方式二：通过 GitHub Actions 云端自行构建 APK

1. Fork 本仓库。
2. 在 GitHub 仓库的 **Actions** 页面运行 `Build WaimaiHub Android APK` 工作流（或推送任意改动到 `android-app/`；推送 `v*` 标签会自动发布带 APK 的 GitHub Release）。
3. 构建完成后下载 Artifact 中的 `WaimaiHub-release-apk` 并安装到手机。

> 如需在多次云端构建之间保持固定签名（便于覆盖安装保留登录态），可将本地 `debug.keystore` 进行 Base64 编码后配置为仓库 Secret `ANDROID_DEBUG_KEYSTORE_B64`；未配置时工作流会自动生成临时 Keystore。

### 方式三：本地构建 Android APK

准备 JDK 17 与 Android SDK，使用 Android Studio 打开 `android-app/` 目录，或先在 `android-app/app/` 下生成 `debug.keystore` 后执行：

```bash
cd android-app
gradle assembleRelease
```

### 使用流程（Android 端）

1. 打开 App 后授予位置权限（用于搜索你附近的真实门店）。
2. 在顶部依次点击 **美团 / 饿了么 / 京东秒送** 卡片完成各自账号登录与收货地址确认。
3. 输入店名搜索，选择门店进入统一菜单加购商品，点击底部 **一键全网比价** 查看各平台真实到手价并直达下单。
4. （可选）点击右上角 AI 图标，填入你自己的 DeepSeek / OpenAI 兼容中转站地址与 API Key（仅保存在手机本地 SharedPreferences，不会写入代码或上传第三方）。

### 可选：启动 PC 辅助引擎

```powershell
# Mock 演示模式（无需登录）
.\start-pc-engine.ps1 -Mock

# 真实会话模式（默认监听 http://127.0.0.1:3721）
.\start-pc-engine.ps1
```

## 免责声明

本项目仅供个人学习、研究与自用比价参考，请勿用于高频抓取或任何违反各平台服务协议的用途。项目不包含任何第三方平台内置账号、Cookie 或 API Key，所有数据均由用户本人在本地设备发起并仅留存在本地。

## License

[MIT](./LICENSE)
