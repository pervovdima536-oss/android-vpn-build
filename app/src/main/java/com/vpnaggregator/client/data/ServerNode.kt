package com.vpnaggregator.client.data

import org.json.JSONObject
import java.security.MessageDigest

data class ServerNode(
    val id: String,
    val name: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val rawUri: String,
    val latencyMs: Int? = null,
    val country: String? = null,
    val lastCheckedAt: String? = null,
) {
    fun displayName(): String {
        val base = name.ifBlank { "$protocol://$host:$port" }
        return base
    }

    fun metaLine(): String {
        val c = if (!country.isNullOrBlank()) " · $country" else ""
        return "${protocol.lowercase()} · $host:$port$c"
    }

    fun pingLabel(): String {
        return if (latencyMs != null) "${latencyMs} ms" else "—"
    }

    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("name", name)
            put("protocol", protocol)
            put("host", host)
            put("port", port)
            put("raw_uri", rawUri)
            if (latencyMs != null) put("latency_ms", latencyMs) else put("latency_ms", JSONObject.NULL)
            if (country != null) put("country", country) else put("country", JSONObject.NULL)
            if (lastCheckedAt != null) put("last_checked_at", lastCheckedAt) else put("last_checked_at", JSONObject.NULL)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): ServerNode? {
            val raw = obj.optString("raw_uri", obj.optString("rawUri", "")).trim()
            val protocol = obj.optString("protocol", "").trim().lowercase()
            val host = obj.optString("host", "").trim()
            val port = obj.optInt("port", 0)
            if (raw.isEmpty() && (host.isEmpty() || port <= 0)) return null
            val name = obj.optString("name", "").trim()
            val latency = if (obj.has("latency_ms") && !obj.isNull("latency_ms")) obj.optInt("latency_ms") else null
            val country = if (obj.has("country") && !obj.isNull("country")) obj.optString("country", null) else null
            val lastCheckedAt = if (obj.has("last_checked_at") && !obj.isNull("last_checked_at")) obj.optString("last_checked_at", null) else null
            val id = obj.optString("id", "").ifBlank { makeId(protocol, host, port, raw) }
            return ServerNode(
                id = id,
                name = name.ifBlank { "$protocol $host" },
                protocol = protocol,
                host = host,
                port = port,
                rawUri = raw,
                latencyMs = latency,
                country = country,
                lastCheckedAt = lastCheckedAt,
            )
        }

        fun makeId(protocol: String, host: String, port: Int, rawUri: String): String {
            val base = "${protocol.lowercase()}|${host.lowercase()}|$port|$rawUri"
            val digest = MessageDigest.getInstance("SHA-256").digest(base.toByteArray(Charsets.UTF_8))
            return digest.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
