package com.vpnaggregator.client.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.vpnaggregator.client.MainActivity
import com.vpnaggregator.client.R
import com.vpnaggregator.client.data.ServerNode
import com.vpnaggregator.client.util.LogStore
import com.vpnaggregator.client.util.Prefs
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class AggregatorVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.vpnaggregator.client.action.CONNECT"
        const val ACTION_DISCONNECT = "com.vpnaggregator.client.action.DISCONNECT"
        const val ACTION_REQUEST_STATUS = "com.vpnaggregator.client.action.REQUEST_STATUS"

        const val EXTRA_NODE_JSON = "extra_node_json"

        const val BROADCAST_STATE = "com.vpnaggregator.client.broadcast.STATE"
        const val EXTRA_STATE = "state"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_NODE_NAME = "node_name"
        const val EXTRA_TX_BYTES = "tx_bytes"
        const val EXTRA_RX_BYTES = "rx_bytes"

        const val STATE_DISCONNECTED = "DISCONNECTED"
        const val STATE_CONNECTING = "CONNECTING"
        const val STATE_CONNECTED = "CONNECTED"
        const val STATE_ERROR = "ERROR"

        private const val NOTIF_CHANNEL_ID = "vpn_aggregator_vpn"
        private const val NOTIF_ID = 1

        @Volatile
        var currentState: String = STATE_DISCONNECTED
            private set

        @Volatile
        var currentNodeName: String = ""
            private set

        fun start(context: Context, node: ServerNode) {
            val intent = Intent(context, AggregatorVpnService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_NODE_JSON, node.toJson().toString())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AggregatorVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                // Service not running
            }
        }

        fun requestStatus(context: Context) {
            val intent = Intent(context, AggregatorVpnService::class.java).apply {
                action = ACTION_REQUEST_STATUS
            }
            try {
                context.startService(intent)
            } catch (_: Throwable) {
                // Service may not be running; UI can use static state.
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var vpnInterface: ParcelFileDescriptor? = null
    private var coreManager: XrayCoreManager? = null
    private var currentNode: ServerNode? = null

    private val isConnecting = AtomicBoolean(false)
    private val userInitiatedDisconnect = AtomicBoolean(false)

    // Traffic baseline (UID-based delta)
    private var baseTxBytes: Long = 0L
    private var baseRxBytes: Long = 0L
    private var trafficUpdateRunnable: Runnable? = null

    // One-time check guard per connection attempt
    private val trafficCheckDone = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val nodeJson = intent.getStringExtra(EXTRA_NODE_JSON)
                val node = parseNode(nodeJson)
                if (node == null) {
                    LogStore.log("Не удалось прочитать выбранный узел")
                    broadcastState(STATE_ERROR, "Ошибка: узел не найден")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithNotification("Подключение к ${node.displayName()}...")
                connect(node)
            }
            ACTION_DISCONNECT -> {
                userInitiatedDisconnect.set(true)
                LogStore.log("Отключение по запросу пользователя")
                disconnect("Отключено пользователем")
            }
            ACTION_REQUEST_STATUS -> {
                broadcastState(currentState, statusMessageFor(currentState), currentNodeName)
            }
            else -> {
                // System restart or unknown action: do NOT auto-reconnect.
                LogStore.log("Сервис запущен без действия пользователя — остаёмся отключёнными")
                stopForegroundSafely()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun connect(node: ServerNode) {
        if (!isConnecting.compareAndSet(false, true)) {
            LogStore.log("Подключение уже выполняется, запрос проигнорирован")
            return
        }
        userInitiatedDisconnect.set(false)
        trafficCheckDone.set(false)
        currentNode = node
        currentNodeName = node.displayName()

        broadcastState(STATE_CONNECTING, "Подключение...", node.displayName())
        updateNotification("Подключение: ${node.displayName()}")

        Thread({
            try {
                // Ensure previous session is fully stopped.
                stopCoreAndInterface(notify = false)
                if (userInitiatedDisconnect.get()) return@Thread

                LogStore.log("Запуск VPN: ${node.displayName()} (${node.protocol}, ${node.host}:${node.port})")

                val tun = buildTunInterface()
                    ?: throw IllegalStateException("Не удалось создать TUN-интерфейс")
                if (userInitiatedDisconnect.get()) {
                    try { tun.close() } catch (_: Throwable) {}
                    return@Thread
                }
                vpnInterface = tun

                // Pass fd to Xray-core; keep ParcelFileDescriptor to close it on stop.
                val fd = tun.fd
                LogStore.log("TUN создан (fd=$fd)")

                val manager = XrayCoreManager(this)
                manager.setStateListener(object : XrayCoreManager.StateListener {
                    override fun onCoreStateChanged(running: Boolean, message: String) {
                        // IMPORTANT: no auto-restart loop. If core stops unexpectedly,
                        // we clean up and report error; user can reconnect manually.
                        if (!running && !userInitiatedDisconnect.get() && currentState == STATE_CONNECTED) {
                            LogStore.log("Ядро остановилось (без автоперезапуска). Нажмите Подключить для повтора.")
                            mainHandler.post {
                                stopCoreAndInterface(notify = false)
                                broadcastState(
                                    STATE_ERROR,
                                    "Ядро остановилось. Нажмите Подключить для повтора.",
                                    currentNode?.displayName().orEmpty()
                                )
                                updateNotification("Ядро остановлено")
                                stopForegroundSafely()
                                stopSelf()
                            }
                        }
                    }
                })
                coreManager = manager

                val started = manager.start(node, fd)
                if (!started) {
                    throw IllegalStateException("Xray-core не запустился")
                }
                if (userInitiatedDisconnect.get()) {
                    stopCoreAndInterface(notify = false)
                    return@Thread
                }

                // Mark as connected (core is running). Do a one-time traffic check.
                baseTxBytes = android.net.TrafficStats.getUidTxBytes(android.os.Process.myUid()).let { if (it < 0) 0 else it }
                baseRxBytes = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid()).let { if (it < 0) 0 else it }
                startTrafficUpdates()

                Prefs.setLastGoodNodeId(this, node.id)
                broadcastState(STATE_CONNECTED, "Подключено", node.displayName())
                updateNotification("Подключено: ${node.displayName()}")

                // One-time traffic check (no loop).
                runOneTimeTrafficCheck(node)

            } catch (e: Throwable) {
                LogStore.log("Ошибка подключения: ${e.javaClass.simpleName}: ${e.message}")
                stopCoreAndInterface(notify = false)
                broadcastState(STATE_ERROR, "Ошибка: ${e.message ?: e.javaClass.simpleName}", node.displayName())
                updateNotification("Ошибка подключения")
            } finally {
                isConnecting.set(false)
            }
        }, "vpn-connect-thread").start()
    }

    private fun disconnect(message: String) {
        stopCoreAndInterface(notify = false)
        broadcastState(STATE_DISCONNECTED, message, currentNode?.displayName().orEmpty())
        updateNotification("Отключено")
        stopTrafficUpdates()
        stopForegroundSafely()
        stopSelf()
    }

    private fun stopCoreAndInterface(notify: Boolean) {
        stopTrafficUpdates()
        try {
            coreManager?.stop()
        } catch (_: Throwable) {
        }
        coreManager = null

        try {
            vpnInterface?.close()
        } catch (_: Throwable) {
        }
        vpnInterface = null

        if (notify) {
            broadcastState(STATE_DISCONNECTED, "Отключено", currentNode?.displayName().orEmpty())
        }
    }

    private fun buildTunInterface(): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("VPN Aggregator")
            .setMtu(1280)
            .addAddress("10.10.12.1", 30)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
            .addRoute("0.0.0.0", 0)
            .setBlocking(true)

        // Exclude our own app from TUN so Xray-core outbound connections do not loop back.
        // (The one-time connectivity check uses CoreController.measureDelay through Xray.)
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Throwable) {
            LogStore.log("Не удалось исключить пакет из туннеля: ${e.message}")
        }

        // Optional: bypass local multicast/broadcast noise (not required).
        // Keep routes simple and stable.

        return try {
            builder.establish()
        } catch (e: Throwable) {
            LogStore.log("Ошибка Builder.establish(): ${e.message}")
            null
        }
    }

    private fun runOneTimeTrafficCheck(node: ServerNode) {
        if (!trafficCheckDone.compareAndSet(false, true)) return

        try {
            // Give the tunnel/core a moment to establish.
            Thread.sleep(1500)
        } catch (_: InterruptedException) {
            return
        }

        if (currentState != STATE_CONNECTED || userInitiatedDisconnect.get()) return

        val url = "https://www.gstatic.com/generate_204"
        LogStore.log("Проверка трафика (одноразовая): $url")

        // Use Xray core delay/measurement (works even when app package is excluded from TUN).
        val delayMs = coreManager?.measureDelayOnce(url)
        if (delayMs != null && delayMs > 0) {
            LogStore.log("Проверка трафика: OK (задержка ${delayMs} мс).")
            broadcastState(STATE_CONNECTED, "Подключено (проверка OK, ${delayMs} мс)", node.displayName())
            updateNotification("Подключено: ${node.displayName()}")
            return
        }

        // Fallback: simple HTTP probe (may bypass TUN if package is excluded; still useful as signal).
        val ok = try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("User-Agent", "VpnAggregator-Android/1.0")
            }
            try {
                val code = conn.responseCode
                val success = code == 204 || code in 200..299
                LogStore.log("Проверка трафика (HTTP fallback): HTTP $code ${if (success) "(OK)" else "(неожиданный ответ)"}")
                success
            } finally {
                conn.disconnect()
            }
        } catch (e: Throwable) {
            LogStore.log("Проверка трафика не прошла: ${e.javaClass.simpleName}: ${e.message}")
            false
        }

        if (ok) {
            LogStore.log("Соединение работает (проверка пройдена).")
        } else {
            // Do NOT restart core and do NOT switch server automatically.
            LogStore.log("Проверка трафика не прошла. Автоперезапуск не выполняется. Можно отключиться или выбрать другой узел вручную.")
            broadcastState(
                STATE_CONNECTED,
                "Подключено, но проверка трафика не прошла",
                node.displayName()
            )
            updateNotification("Подключено (проверка не прошла)")
        }
    }

    private fun startTrafficUpdates() {
        stopTrafficUpdates()
        val runnable = object : Runnable {
            override fun run() {
                if (currentState != STATE_CONNECTED) return
                val uid = android.os.Process.myUid()
                val tx = android.net.TrafficStats.getUidTxBytes(uid).let { if (it < 0) 0 else it }
                val rx = android.net.TrafficStats.getUidRxBytes(uid).let { if (it < 0) 0 else it }
                val deltaTx = (tx - baseTxBytes).coerceAtLeast(0)
                val deltaRx = (rx - baseRxBytes).coerceAtLeast(0)
                broadcastState(currentState, statusMessageFor(currentState), currentNodeName, deltaTx, deltaRx)
                mainHandler.postDelayed(this, 2000)
            }
        }
        trafficUpdateRunnable = runnable
        mainHandler.postDelayed(runnable, 2000)
    }

    private fun stopTrafficUpdates() {
        trafficUpdateRunnable?.let { mainHandler.removeCallbacks(it) }
        trafficUpdateRunnable = null
    }

    private fun statusMessageFor(state: String): String {
        return when (state) {
            STATE_CONNECTED -> "Подключено"
            STATE_CONNECTING -> "Подключение..."
            STATE_ERROR -> "Ошибка"
            else -> "Отключено"
        }
    }

    private fun broadcastState(
        state: String,
        message: String,
        nodeName: String = currentNodeName,
        txBytes: Long = -1L,
        rxBytes: Long = -1L,
    ) {
        currentState = state
        currentNodeName = nodeName
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_MESSAGE, message)
            putExtra(EXTRA_NODE_NAME, nodeName)
            putExtra(EXTRA_TX_BYTES, txBytes)
            putExtra(EXTRA_RX_BYTES, rxBytes)
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                "VPN соединение",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Статус VPN-подключения"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, pendingFlags)

        val disconnectIntent = Intent(this, AggregatorVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = PendingIntent.getService(
            this, 1, disconnectIntent, pendingFlags
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIF_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("VPN Aggregator")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_vpn)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Отключить", disconnectPending).build())
            .build()
    }

    private fun startForegroundWithNotification(text: String) {
        startForeground(NOTIF_ID, buildNotification(text))
    }

    private fun updateNotification(text: String) {
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun stopForegroundSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
    }

    private fun parseNode(json: String?): ServerNode? {
        if (json.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(json)
            ServerNode.fromJson(obj)
        } catch (_: Throwable) {
            null
        }
    }

    override fun onDestroy() {
        stopCoreAndInterface(notify = false)
        stopTrafficUpdates()
        super.onDestroy()
    }

    override fun onRevoke() {
        // System revoked VPN permission.
        LogStore.log("VPN разрешение отозвано системой")
        userInitiatedDisconnect.set(true)
        stopCoreAndInterface(notify = false)
        broadcastState(STATE_DISCONNECTED, "VPN разрешение отозвано", currentNode?.displayName().orEmpty())
        stopForegroundSafely()
        super.onRevoke()
    }
}
