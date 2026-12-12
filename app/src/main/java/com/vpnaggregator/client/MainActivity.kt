package com.vpnaggregator.client

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.vpnaggregator.client.data.NodeCache
import com.vpnaggregator.client.data.ServerNode
import com.vpnaggregator.client.data.SubscriptionRepository
import com.vpnaggregator.client.ui.NodeAdapter
import com.vpnaggregator.client.util.LogStore
import com.vpnaggregator.client.util.PingUtil
import com.vpnaggregator.client.util.Prefs
import com.vpnaggregator.client.vpn.AggregatorVpnService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvCurrentNode: TextView
    private lateinit var tvTraffic: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnQuickStart: Button
    private lateinit var etSubscriptionUrl: EditText
    private lateinit var btnRefresh: Button
    private lateinit var btnSaveUrl: Button
    private lateinit var tvSubscriptionStatus: TextView
    private lateinit var tvNodesCount: TextView
    private lateinit var rvNodes: androidx.recyclerview.widget.RecyclerView
    private lateinit var tvLog: TextView
    private lateinit var btnClearLog: Button

    private lateinit var adapter: NodeAdapter
    private lateinit var repository: SubscriptionRepository

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val nodes = mutableListOf<ServerNode>()
    private var selectedNodeId: String? = null

    private var pendingNodeForVpnPermission: ServerNode? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val node = pendingNodeForVpnPermission
            pendingNodeForVpnPermission = null
            if (node != null) {
                startVpn(node)
            } else {
                LogStore.log("VPN разрешение получено, но узел не выбран")
            }
        } else {
            pendingNodeForVpnPermission = null
            LogStore.log("VPN разрешение отклонено пользователем")
            Toast.makeText(this, "VPN разрешение отклонено", Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            LogStore.log("Разрешение на уведомления не выдано (не критично)")
        }
    }

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AggregatorVpnService.BROADCAST_STATE) return
            val state = intent.getStringExtra(AggregatorVpnService.EXTRA_STATE) ?: return
            val message = intent.getStringExtra(AggregatorVpnService.EXTRA_MESSAGE) ?: ""
            val nodeName = intent.getStringExtra(AggregatorVpnService.EXTRA_NODE_NAME) ?: ""
            val tx = intent.getLongExtra(AggregatorVpnService.EXTRA_TX_BYTES, -1L)
            val rx = intent.getLongExtra(AggregatorVpnService.EXTRA_RX_BYTES, -1L)
            renderState(state, message, nodeName, tx, rx)
        }
    }

    private val logListener: () -> Unit = {
        tvLog.text = LogStore.snapshot()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()

        repository = SubscriptionRepository(this)

        setupUi()
        setupList()
        bindLog()
        requestNotificationPermissionIfNeeded()

        // Initial state
        renderState(AggregatorVpnService.currentState, statusText(AggregatorVpnService.currentState), AggregatorVpnService.currentNodeName, -1, -1)
        loadCachedThenRefresh()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(AggregatorVpnService.BROADCAST_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(vpnStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(vpnStateReceiver, filter)
        }
        // Ask service for current state.
        AggregatorVpnService.requestStatus(this)
        renderState(AggregatorVpnService.currentState, statusText(AggregatorVpnService.currentState), AggregatorVpnService.currentNodeName, -1, -1)
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(vpnStateReceiver)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        LogStore.removeListener(logListener)
    }


    private fun bindViews() {
        tvStatus = findViewById(R.id.tvStatus)
        tvCurrentNode = findViewById(R.id.tvCurrentNode)
        tvTraffic = findViewById(R.id.tvTraffic)
        btnConnect = findViewById(R.id.btnConnect)
        btnQuickStart = findViewById(R.id.btnQuickStart)
        etSubscriptionUrl = findViewById(R.id.etSubscriptionUrl)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnSaveUrl = findViewById(R.id.btnSaveUrl)
        tvSubscriptionStatus = findViewById(R.id.tvSubscriptionStatus)
        tvNodesCount = findViewById(R.id.tvNodesCount)
        rvNodes = findViewById(R.id.rvNodes)
        tvLog = findViewById(R.id.tvLog)
        btnClearLog = findViewById(R.id.btnClearLog)
    }
    private fun setupUi() {
        etSubscriptionUrl.setText(Prefs.getSubscriptionUrl(this))

        btnSaveUrl.setOnClickListener {
            val url = etSubscriptionUrl.text?.toString().orEmpty().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, "Укажите URL подписки", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Prefs.setSubscriptionUrl(this, url)
            LogStore.log("URL подписки сохранён")
            Toast.makeText(this, "URL сохранён", Toast.LENGTH_SHORT).show()
        }

        btnRefresh.setOnClickListener {
            val url = etSubscriptionUrl.text?.toString().orEmpty().trim()
            if (url.isNotEmpty()) Prefs.setSubscriptionUrl(this, url)
            refreshSubscription(force = true)
        }

        btnConnect.setOnClickListener {
            val state = AggregatorVpnService.currentState
            if (state == AggregatorVpnService.STATE_CONNECTED || state == AggregatorVpnService.STATE_CONNECTING) {
                LogStore.log("Запрос отключения")
                AggregatorVpnService.stop(this)
            } else {
                val node = getSelectedNode()
                if (node == null) {
                    Toast.makeText(this, "Выберите сервер из списка", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                connectToNode(node)
            }
        }

        btnQuickStart.setOnClickListener {
            quickStart()
        }

        btnClearLog.setOnClickListener {
            LogStore.clear()
        }
    }

    private fun setupList() {
        adapter = NodeAdapter(
            onClick = { node ->
                selectedNodeId = node.id
                Prefs.setSelectedNodeId(this, node.id)
                adapter.setSelected(node.id)
                tvCurrentNode.text = "Узел: ${node.displayName()}"
                LogStore.log("Выбран узел: ${node.displayName()}")
            }
        )
        rvNodes.layoutManager = LinearLayoutManager(this)
        rvNodes.adapter = adapter
    }

    private fun bindLog() {
        LogStore.addListener(logListener)
        tvLog.text = LogStore.snapshot()
    }

    private fun loadCachedThenRefresh() {
        // 1) Show cache immediately
        val cached = repository.loadCacheOnly()
        if (cached != null && cached.nodes.isNotEmpty()) {
            applyNodes(cached.nodes, fromCache = true)
            val age = formatAge(cached.savedAtMs)
            tvSubscriptionStatus.text = "Кэш: ${cached.nodes.size} узлов ($age)"
            LogStore.log("Загружен кэш: ${cached.nodes.size} узлов")
        } else {
            tvSubscriptionStatus.text = "Кэш пуст. Загружаю подписку..."
        }

        // 2) Refresh from network
        refreshSubscription(force = false)
    }

    private fun refreshSubscription(force: Boolean) {
        val url = etSubscriptionUrl.text?.toString().orEmpty().trim().ifBlank {
            Prefs.getSubscriptionUrl(this)
        }
        if (url.isBlank()) {
            Toast.makeText(this, "Укажите URL подписки", Toast.LENGTH_SHORT).show()
            return
        }
        Prefs.setSubscriptionUrl(this, url)
        tvSubscriptionStatus.text = "Обновление подписки..."
        btnRefresh.isEnabled = false

        ioExecutor.execute {
            val result = repository.load(url, forceRefresh = force)
            runOnUiThread {
                btnRefresh.isEnabled = true
                tvSubscriptionStatus.text = result.message
                if (result.nodes.isNotEmpty()) {
                    applyNodes(result.nodes, fromCache = result.fromCache)
                    LogStore.log(result.message)
                } else {
                    if (nodes.isEmpty()) {
                        adapter.submitList(emptyList())
                        tvNodesCount.text = "0"
                    }
                    LogStore.log(result.message)
                }
            }
        }
    }

    private fun applyNodes(newNodes: List<ServerNode>, fromCache: Boolean) {
        nodes.clear()
        nodes.addAll(newNodes)
        adapter.submitList(newNodes.toList())
        tvNodesCount.text = newNodes.size.toString()

        // Restore selection
        val savedId = Prefs.getSelectedNodeId(this)
        val selected = newNodes.firstOrNull { it.id == savedId }
            ?: newNodes.firstOrNull { it.id == selectedNodeId }
            ?: newNodes.firstOrNull()

        if (selected != null) {
            selectedNodeId = selected.id
            adapter.setSelected(selected.id)
            tvCurrentNode.text = "Узел: ${selected.displayName()}"
        } else {
            selectedNodeId = null
            tvCurrentNode.text = "Узел: не выбран"
        }
    }

    private fun getSelectedNode(): ServerNode? {
        val id = selectedNodeId ?: Prefs.getSelectedNodeId(this)
        if (id != null) {
            val found = nodes.firstOrNull { it.id == id }
            if (found != null) return found
        }
        return nodes.firstOrNull()
    }

    private fun connectToNode(node: ServerNode) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            pendingNodeForVpnPermission = node
            LogStore.log("Запрос VPN-разрешения у системы")
            vpnPermissionLauncher.launch(prepareIntent)
            return
        }
        startVpn(node)
    }

    private fun startVpn(node: ServerNode) {
        selectedNodeId = node.id
        Prefs.setSelectedNodeId(this, node.id)
        adapter.setSelected(node.id)
        tvCurrentNode.text = "Узел: ${node.displayName()}"
        LogStore.log("Подключение к: ${node.displayName()}")
        AggregatorVpnService.start(this, node)
    }

    private fun quickStart() {
        if (nodes.isEmpty()) {
            Toast.makeText(this, "Список узлов пуст. Нажмите «Обновить список».", Toast.LENGTH_SHORT).show()
            LogStore.log("Быстрый старт: список узлов пуст")
            return
        }

        // Don't interrupt an active connection unless user explicitly disconnected.
        val state = AggregatorVpnService.currentState
        if (state == AggregatorVpnService.STATE_CONNECTING) {
            Toast.makeText(this, "Уже выполняется подключение", Toast.LENGTH_SHORT).show()
            return
        }

        btnQuickStart.isEnabled = false
        tvSubscriptionStatus.text = "Быстрый старт: проверка узлов..."
        LogStore.log("Быстрый старт: подбор самого быстрого рабочего узла")

        ioExecutor.execute {
            try {
                val picked = pickBestNodeForQuickStart(nodes)
                runOnUiThread {
                    btnQuickStart.isEnabled = true
                    if (picked == null) {
                        tvSubscriptionStatus.text = "Быстрый старт: рабочий узел не найден"
                        LogStore.log("Быстрый старт: ни один из топ-3 кандидатов не прошёл проверку")
                        Toast.makeText(this, "Не найден рабочий узел (топ-3)", Toast.LENGTH_SHORT).show()
                    } else {
                        tvSubscriptionStatus.text = "Быстрый старт: выбран ${picked.displayName()}"
                        LogStore.log("Быстрый старт: выбран ${picked.displayName()} (${picked.latencyMs?.let { "$it ms" } ?: "пинг неизвестен"})")
                        connectToNode(picked)
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    btnQuickStart.isEnabled = true
                    tvSubscriptionStatus.text = "Ошибка быстрого старта: ${e.message}"
                    LogStore.log("Ошибка быстрого старта: ${e.message}")
                }
            }
        }
    }

    /**
     * Ranks nodes by ping and checks top-3 candidates. Returns first working node.
     * No auto-switch loops: this is a one-shot user action.
     */
    private fun pickBestNodeForQuickStart(source: List<ServerNode>): ServerNode? {
        // Step 1: rank candidates by known latency or by quick TCP ping.
        val ranked = rankNodesByPing(source)

        // Step 2: take top 3 and verify reachability (stop on first working).
        val top = ranked.take(3)
        LogStore.log("Быстрый старт: кандидаты top-${top.size}: ${top.joinToString { it.displayName() }}")

        for ((index, candidate) in top.withIndex()) {
            LogStore.log("Быстрый старт: проверка ${index + 1}/${top.size} — ${candidate.displayName()} (${candidate.host}:${candidate.port})")
            val ping = PingUtil.pingNode(candidate, timeoutMs = 2500)
            if (ping != null) {
                LogStore.log("Быстрый старт: узел отвечает, ping=${ping}ms — выбираем его")
                // Update local latency info for UI
                val updated = candidate.copy(latencyMs = ping)
                updateNodeLatency(updated)
                return updated
            } else {
                LogStore.log("Быстрый старт: узел не ответил (${candidate.displayName()})")
            }
        }

        // Fallback: if top-3 failed but list had metadata, try next few.
        val rest = ranked.drop(3).take(5)
        for (candidate in rest) {
            val ping = PingUtil.pingNode(candidate, timeoutMs = 2000)
            if (ping != null) {
                LogStore.log("Быстрый старт: запасной рабочий узел найден — ${candidate.displayName()} (${ping}ms)")
                val updated = candidate.copy(latencyMs = ping)
                updateNodeLatency(updated)
                return updated
            }
        }

        return null
    }

    private fun rankNodesByPing(source: List<ServerNode>): List<ServerNode> {
        // If many nodes already have latency metadata (from JSON subscription), trust it.
        val withLatency = source.filter { it.latencyMs != null && it.latencyMs > 0 }
        if (withLatency.size >= 3) {
            return source.sortedWith(compareBy<ServerNode> { it.latencyMs ?: Int.MAX_VALUE })
        }

        // Otherwise measure a limited sample.
        val sample = source.take(20)
        LogStore.log("Быстрый старт: измеряю TCP-пинг для ${sample.size} узлов...")
        val measured = sample.map { node ->
            val existing = node.latencyMs
            val ping = existing ?: PingUtil.pingNode(node, timeoutMs = 1500)
            node.copy(latencyMs = ping ?: node.latencyMs)
        }.sortedWith(compareBy<ServerNode> { it.latencyMs ?: Int.MAX_VALUE })

        // Update UI list with measured pings
        runOnUiThread {
            for (m in measured) updateNodeLatency(m)
        }

        // Put measured first, then the rest.
        val measuredIds = measured.map { it.id }.toSet()
        val rest = source.filter { it.id !in measuredIds }
        return measured + rest
    }

    private fun updateNodeLatency(updated: ServerNode) {
        val idx = nodes.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            nodes[idx] = updated
            runOnUiThread {
                adapter.submitList(nodes.toList())
                adapter.setSelected(selectedNodeId)
            }
        }
    }

    private fun renderState(state: String, message: String, nodeName: String, txBytes: Long, rxBytes: Long) {
        val statusText = when (state) {
            AggregatorVpnService.STATE_CONNECTED -> "Статус: подключено"
            AggregatorVpnService.STATE_CONNECTING -> "Статус: подключение..."
            AggregatorVpnService.STATE_ERROR -> "Статус: ошибка"
            else -> "Статус: отключено"
        }
        tvStatus.text = statusText

        if (nodeName.isNotBlank()) {
            tvCurrentNode.text = "Узел: $nodeName"
        }

        val btnLabel = when (state) {
            AggregatorVpnService.STATE_CONNECTED, AggregatorVpnService.STATE_CONNECTING -> "Отключить"
            else -> "Подключить"
        }
        btnConnect.text = btnLabel

        // Traffic
        if (txBytes >= 0 && rxBytes >= 0) {
            tvTraffic.text = "Трафик: ↑ ${formatBytes(txBytes)}   ↓ ${formatBytes(rxBytes)}"
        } else if (state != AggregatorVpnService.STATE_CONNECTED) {
            if (state == AggregatorVpnService.STATE_DISCONNECTED) {
                // keep last shown value; or reset if you prefer
            }
        }

        // Status hint in log-friendly form (no spam)
        if (message.isNotBlank() && state == AggregatorVpnService.STATE_ERROR) {
            // already logged elsewhere
        }
    }

    private fun statusText(state: String): String {
        return when (state) {
            AggregatorVpnService.STATE_CONNECTED -> "Подключено"
            AggregatorVpnService.STATE_CONNECTING -> "Подключение..."
            AggregatorVpnService.STATE_ERROR -> "Ошибка"
            else -> "Отключено"
        }
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0)
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            b >= gb -> String.format(Locale.US, "%.2f GB", b / gb)
            b >= mb -> String.format(Locale.US, "%.2f MB", b / mb)
            b >= kb -> String.format(Locale.US, "%.1f KB", b / kb)
            else -> "$b B"
        }
    }

    private fun formatAge(savedAtMs: Long): String {
        if (savedAtMs <= 0) return "время неизвестно"
        val fmt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
        return fmt.format(Date(savedAtMs))
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
