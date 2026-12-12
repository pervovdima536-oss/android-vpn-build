package com.vpnaggregator.client.vpn

import android.content.Context
import android.net.VpnService
import com.vpnaggregator.client.data.ServerNode
import com.vpnaggregator.client.util.LogStore
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.util.UUID

/**
 * Wrapper around libv2ray (AndroidLibXrayLite AAR).
 *
 * Tested API shape (2dust/AndroidLibXrayLite v26.11.9):
 *   - Seq.setContext(context)
 *   - Libv2ray.initCoreEnv(filesDir, xudpKey)
 *   - Libv2ray.newCoreController(CoreCallbackHandler)
 *   - CoreController.startLoop(configJson, tunFd)
 *   - CoreController.stopLoop()
 *   - CoreController.isRunning
 *   - CoreController.measureDelay(url)
 *
 * If you use a different AAR version and signatures differ, adjust this file only.
 */
class XrayCoreManager(
    private val vpnService: VpnService,
) {

    interface StateListener {
        fun onCoreStateChanged(running: Boolean, message: String)
    }

    private var coreController: CoreController? = null
    private var stateListener: StateListener? = null

    @Volatile
    private var running: Boolean = false

    fun setStateListener(listener: StateListener?) {
        stateListener = listener
    }

    @Synchronized
    fun start(node: ServerNode, tunFd: Int): Boolean {
        stopInternal(notify = false)

        val config = try {
            XrayConfigBuilder.build(node, tunFd).configJson
        } catch (e: Throwable) {
            LogStore.log("Ошибка сборки конфига: ${e.message}")
            notify(false, "Ошибка конфига: ${e.message}")
            return false
        }

        return try {
            // gomobile init (required by libv2ray)
            Seq.setContext(vpnService.applicationContext)
            Libv2ray.initCoreEnv(vpnService.filesDir.absolutePath, getOrCreateXudpKey(vpnService))

            val callback = object : CoreCallbackHandler {
                override fun startup(): Long {
                    LogStore.log("Xray core: startup")
                    running = true
                    notify(true, "Ядро запущено")
                    return 0L
                }

                override fun shutdown(): Long {
                    LogStore.log("Xray core: shutdown")
                    running = false
                    notify(false, "Ядро остановлено")
                    return 0L
                }

                override fun onEmitStatus(code: Long, message: String?): Long {
                    val msg = message?.trim().orEmpty()
                    if (msg.isNotEmpty() && shouldLogStatus(msg)) {
                        LogStore.log("Xray: $msg")
                    }
                    return 0L
                }
            }

            val controller = Libv2ray.newCoreController(callback)
            coreController = controller

            // v26.11.9 API: startLoop(config, tunFd)
            controller.startLoop(config, tunFd)

            val isRunning = try {
                controller.isRunning
            } catch (_: Throwable) {
                true
            }
            running = isRunning
            if (isRunning) {
                LogStore.log("Ядро Xray запущено для ${node.displayName()}")
                notify(true, "Подключено")
            } else {
                LogStore.log("Ядро Xray не подтвердило запуск")
                notify(false, "Ядро не запустилось")
            }
            isRunning
        } catch (e: Throwable) {
            LogStore.log("Ошибка запуска Xray: ${e.javaClass.simpleName}: ${e.message}")
            running = false
            coreController = null
            notify(false, "Ошибка запуска: ${e.message}")
            false
        }
    }

    @Synchronized
    fun stop() {
        stopInternal(notify = true)
    }

    @Synchronized
    private fun stopInternal(notify: Boolean) {
        val controller = coreController
        coreController = null
        if (controller != null) {
            try {
                val isRunning = try { controller.isRunning } catch (_: Throwable) { running }
                if (isRunning) {
                    controller.stopLoop()
                    LogStore.log("Ядро Xray остановлено")
                }
            } catch (e: Throwable) {
                LogStore.log("Ошибка остановки Xray: ${e.message}")
            }
        }
        running = false
        if (notify) notify(false, "Отключено")
    }

    fun isRunning(): Boolean {
        val controller = coreController ?: return false
        return try {
            controller.isRunning
        } catch (_: Throwable) {
            running
        }
    }

    /**
     * One-time connectivity check through the running Xray core.
     * Uses CoreController.measureDelay(url) so it works even when the app
     * package is excluded from the TUN.
     */
    fun measureDelayOnce(url: String = "https://www.gstatic.com/generate_204"): Long? {
        val controller = coreController ?: return null
        return try {
            val delay = controller.measureDelay(url)
            if (delay > 0) delay else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun notify(running: Boolean, message: String) {
        stateListener?.onCoreStateChanged(running, message)
    }

    private fun shouldLogStatus(msg: String): Boolean {
        val m = msg.lowercase()
        if (m.isBlank()) return false
        if (m == "ok") return false
        // keep important status lines; suppress noisy internal chatter
        return true
    }

    private fun getOrCreateXudpKey(context: Context): String {
        val prefs = context.getSharedPreferences("xray_core_prefs", Context.MODE_PRIVATE)
        val existing = prefs.getString("xudp_basekey", null)
        if (!existing.isNullOrBlank()) return existing
        val key = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "").take(8)
        prefs.edit().putString("xudp_basekey", key).apply()
        return key
    }
}
