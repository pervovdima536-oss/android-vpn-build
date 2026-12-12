package com.vpnaggregator.client.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class NodeCache(private val context: Context) {

    private val file: File
        get() = File(context.filesDir, "nodes_cache.json")

    @Synchronized
    fun save(nodes: List<ServerNode>, sourceUrl: String) {
        try {
            val arr = JSONArray()
            for (n in nodes) {
                arr.put(n.toJson())
            }
            val root = JSONObject().apply {
                put("saved_at", System.currentTimeMillis())
                put("source_url", sourceUrl)
                put("nodes", arr)
            }
            file.writeText(root.toString())
        } catch (_: Throwable) {
            // Ignore cache write errors; app should still work.
        }
    }

    @Synchronized
    fun load(): CachedNodes? {
        return try {
            if (!file.exists()) return null
            val text = file.readText()
            if (text.isBlank()) return null
            val root = JSONObject(text)
            val arr = root.optJSONArray("nodes") ?: return null
            val nodes = ArrayList<ServerNode>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val node = ServerNode.fromJson(obj)
                if (node != null) nodes.add(node)
            }
            CachedNodes(
                nodes = nodes,
                savedAtMs = root.optLong("saved_at", 0L),
                sourceUrl = root.optString("source_url", ""),
            )
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    fun clear() {
        try {
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
    }
}

data class CachedNodes(
    val nodes: List<ServerNode>,
    val savedAtMs: Long,
    val sourceUrl: String,
)
