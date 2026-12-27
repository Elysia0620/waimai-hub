package com.waimaihub.app.privileged

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Looper
import android.view.Surface
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * 100% 不可见无头离屏虚拟屏守护进程（通过 app_process64 以 UID 0 / UID 2000 独立拉起）：
 * - 彻底摒弃可见悬浮窗 overlay_display_devices；
 * - 使用内存 ImageReader Surface + DisplayManager.createVirtualDisplay 创建真·不可见虚拟屏；
 * - 附带 VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP | OWN_CONTENT_ONLY | TRUSTED | SUPPORTS_TOUCH | ALWAYS_UNLOCKED，
 *   与主屏 displayId=0 物理隔离，屏幕零弹窗、零闪烁；
 * - 向 stdout 打印 VD_ID=<id>，收到 stdin 的 STOP / EOF 或超时 35s 后自动 release 并退出。
 */
object HeadlessDisplayDaemon {
    // android.hardware.display.DisplayManager hidden & public flags
    private const val VIRTUAL_DISPLAY_FLAG_PUBLIC = 1 shl 0
    private const val VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY = 1 shl 3
    private const val VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 shl 6
    private const val VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT = 1 shl 7
    private const val VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
    private const val VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 11
    private const val VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 shl 12

    @JvmStatic
    fun main(args: Array<String>) {
        val width = args.getOrNull(0)?.toIntOrNull()?.coerceIn(720, 1440) ?: 1080
        val height = args.getOrNull(1)?.toIntOrNull()?.coerceIn(1280, 3200) ?: 2340
        val dpi = args.getOrNull(2)?.toIntOrNull()?.coerceIn(240, 600) ?: 420
        val maxLifeSec = args.getOrNull(3)?.toLongOrNull()?.coerceIn(2L, 45L) ?: 20L

        // 硬性看门狗守护线程：无论 Binder 线程是否残留，超时必强制释放退出，绝不卡死任何 ROM 的电源/显示管理
        var vdRef: VirtualDisplay? = null
        var readerRef: ImageReader? = null
        Thread({
            runCatching { Thread.sleep((maxLifeSec + 2L) * 1000L) }
            runCatching { vdRef?.release() }
            runCatching { readerRef?.close() }
            kotlin.system.exitProcess(0)
        }, "vd-watchdog").apply { isDaemon = true }.start()

        @Suppress("DEPRECATION")
        if (Looper.myLooper() == null) {
            Looper.prepareMainLooper()
        }

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        readerRef = imageReader
        imageReader.setOnImageAvailableListener({ reader ->
            runCatching { reader.acquireLatestImage()?.close() }
        }, null)

        var vd: VirtualDisplay? = null
        try {
            vd = createHeadlessVirtualDisplay(width, height, dpi, imageReader.surface)
            vdRef = vd
            val displayId = vd?.display?.displayId ?: -1
            if (displayId <= 0) {
                println("VD_ERR=invalid_display_id:$displayId")
                System.out.flush()
                return
            }
            println("VD_ID=$displayId")
            System.out.flush()

            // 等待控制端发送 STOP / EOF 或达到安全超时自动销毁
            val deadline = System.currentTimeMillis() + maxLifeSec * 1000L
            val reader = BufferedReader(InputStreamReader(System.`in`))
            while (System.currentTimeMillis() < deadline) {
                if (reader.ready()) {
                    val line = reader.readLine() ?: break
                    if (line.trim().equals("STOP", ignoreCase = true)) break
                }
                Thread.sleep(150L)
            }
        } catch (t: Throwable) {
            println("VD_ERR=${t.javaClass.simpleName}:${t.message}")
            System.out.flush()
        } finally {
            runCatching { vd?.release() }
            runCatching { imageReader.close() }
            // 必须显式退出进程，防止 ActivityThread/Binder 非守护线程挂住 app_process64 导致虚拟屏残留
            kotlin.system.exitProcess(0)
        }
    }

    private fun createHeadlessVirtualDisplay(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): VirtualDisplay? {
        // 1. 必须带 DESTROY_CONTENT_ON_REMOVAL：销毁虚拟屏时原地销毁副屏任务，彻底杜绝任务回迁顶到主屏 Display 0！
        // 2. OWN_DISPLAY_GROUP 仅在小米/HyperOS 开启：隔离 display group 后，美团 singleTask Yoda/Search 任务不会跨组迁回主屏 Display 0，
        //    窗口焦点与 IME 焦点也独立于主屏；红魔 RedMagicOS / Android 17 曾因该 flag 假死（v1.3.7），其他品牌继续关闭。
        val isXiaomi = android.os.Build.MANUFACTURER.equals("xiaomi", ignoreCase = true)
        var safeFlags = VIRTUAL_DISPLAY_FLAG_PUBLIC or
            VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
            VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL or
            VIRTUAL_DISPLAY_FLAG_TRUSTED
        if (isXiaomi) {
            safeFlags = safeFlags or VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP
        }

        val created = tryCreateViaDisplayManagerGlobal(width, height, dpi, surface, safeFlags)
        if (created != null && created.display.displayId > 0) return created

        return null
    }

    private fun tryCreateViaDisplayManagerGlobal(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int
    ): VirtualDisplay? {
        return runCatching {
            val cfgBuilderCls = Class.forName("android.hardware.display.VirtualDisplayConfig\$Builder")
            val builder = cfgBuilderCls
                .getConstructor(String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance("WaimaiHubHeadless", width, height, dpi)
            cfgBuilderCls.getMethod("setSurface", Surface::class.java).invoke(builder, surface)
            cfgBuilderCls.getMethod("setFlags", Int::class.javaPrimitiveType).invoke(builder, flags)
            val cfg = cfgBuilderCls.getMethod("build").invoke(builder)

            val dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgCls.getMethod("getInstance").invoke(null)

            val atCls = Class.forName("android.app.ActivityThread")
            val systemContext = runCatching {
                val at = atCls.getMethod("systemMain").invoke(null)
                atCls.getMethod("getSystemContext").invoke(at)
            }.getOrNull()

            // 遍历所有名为 createVirtualDisplay 的重载，精准匹配 VirtualDisplayConfig 签名
            val cfgCls = Class.forName("android.hardware.display.VirtualDisplayConfig")
            val methods = dmgCls.methods.filter { it.name == "createVirtualDisplay" }
            for (m in methods) {
                val pTypes = m.parameterTypes
                val cfgIdx = pTypes.indexOfFirst { it == cfgCls }
                if (cfgIdx < 0) continue
                val args = arrayOfNulls<Any>(pTypes.size)
                for (i in pTypes.indices) {
                    args[i] = when {
                        i == cfgIdx -> cfg
                        pTypes[i].name == "android.content.Context" -> systemContext
                        pTypes[i].name == "java.lang.String" -> "com.android.shell"
                        else -> null
                    }
                }
                val res = runCatching { m.invoke(dmg, *args) as? VirtualDisplay }.getOrNull()
                if (res != null && res.display.displayId > 0) return@runCatching res
            }
            null
        }.getOrNull()
    }
}
