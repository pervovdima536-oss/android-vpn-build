package com.vpnaggregator.client.data

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

object SubscriptionParser {

    fun parse(content: String, sourceHint: String = ""): List<ServerNode> {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return emptyList()

        // JSON format (our API: {nodes:[...]})
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val jsonNodes = tryParseJson(trimmed)
            if (jsonNodes.isNotEmpty()) return dedupe(jsonNodes)
        }

        // Base64 or plain text URI list
        val text = decodeIfBase64(trimmed)
        val lines = extractLines(text)
        val out = ArrayList<ServerNode>(lines.size)
        for (line in lines) {
            val node = parseUriLine(line) ?: continue
            out.add(node)
        }
        return dedupe(out)
    }

    private fun tryParseJson(text: String): List<ServerNode> {
        return try {
            val arr: JSONArray = when {
                text.startsWith("[") -> JSONArray(text)
                else -> {
                    val obj = JSONObject(text)
                    when {
                        obj.has("nodes") -> obj.getJSONArray("nodes")
                        obj.has("data") -> obj.optJSONArray("data") ?: JSONArray()
                        obj.has("servers") -> obj.optJSONArray("servers") ?: JSONArray()
                        else -> JSONArray()
                    }
                }
            }
            val out = ArrayList<ServerNode>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val node = parseJsonNode(item)
                if (node != null) out.add(node)
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseJsonNode(obj: JSONObject): ServerNode? {
        // Our API shape
        val raw = obj.optString("raw_uri", obj.optString("rawUri", obj.optString("uri", ""))).trim()
        if (raw.isNotEmpty()) {
            val parsed = parseUriLine(raw)
            if (parsed != null) {
                // Enrich with metadata from JSON
                val latency = if (obj.has("latency_ms") && !obj.isNull("latency_ms")) obj.optInt("latency_ms") else parsed.latencyMs
                val name = obj.optString("name", parsed.name).ifBlank { parsed.name }
                val country = if (obj.has("country") && !obj.isNull("country")) obj.optString("country", null) else parsed.country
                val lastChecked = if (obj.has("last_checked_at") && !obj.isNull("last_checked_at")) obj.optString("last_checked_at", null) else null
                return parsed.copy(
                    name = name,
                    latencyMs = latency,
                    country = country,
                    lastCheckedAt = lastChecked,
                    // Keep stable ID from server if present
                    id = obj.optString("id", "").let { if (it.isNotBlank()) "srv_$it" else parsed.id }
                )
            }
        }

        // Fallback: build from fields (no raw_uri)
        val host = obj.optString("host", "").trim()
        val port = obj.optInt("port", 0)
        val protocol = obj.optString("protocol", "").trim().lowercase()
        if (host.isEmpty() || port <= 0 || protocol.isEmpty()) return null
        return ServerNode.fromJson(obj)
    }

    private fun decodeIfBase64(text: String): String {
        // If it already looks like URI lines, return as is.
        if (text.contains("://")) return text

        val compact = text.replace("\\s+".toRegex(), "")
        if (compact.length < 8) return text
        if (!compact.matches(Regex("[A-Za-z0-9+/=_-]+"))) return text

        val candidates = listOf(
            Base64.DEFAULT,
            Base64.NO_WRAP,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            Base64.URL_SAFE or Base64.NO_WRAP,
        )
        for (flags in candidates) {
            try {
                val bytes = Base64.decode(compact, flags)
                val decoded = String(bytes, Charsets.UTF_8).trim()
                if (decoded.contains("://") || decoded.contains(":")) {
                    return decoded
                }
            } catch (_: Throwable) {
            }
        }
        return text
    }

    private fun extractLines(text: String): List<String> {
        val rawLines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val out = ArrayList<String>(rawLines.size)
        for (raw in rawLines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#") || line.startsWith("//")) continue
            // Some subscriptions pack multiple URIs in one line
            if (line.contains(" ") && line.contains("://")) {
                val parts = line.split(Regex("\\s+"))
                for (p in parts) {
                    val t = p.trim()
                    if (t.contains("://")) out.add(t)
                }
                continue
            }
            out.add(line)
        }
        return out
    }

    fun parseUriLine(line: String): ServerNode? {
        val uri = line.trim().trim('"', '\'')
        if (uri.isEmpty() || !uri.contains("://")) return null
        val lower = uri.lowercase()
        return try {
            when {
                lower.startsWith("vmess://") -> parseVmess(uri)
                lower.startsWith("vless://") -> parseStandard(uri, "vless")
                lower.startsWith("trojan://") -> parseStandard(uri, "trojan")
                lower.startsWith("ss://") -> parseShadowsocks(uri)
                lower.startsWith("ssr://") -> parseSsr(uri)
                lower.startsWith("hysteria2://") || lower.startsWith("hy2://") -> parseStandard(uri, "hysteria2")
                lower.startsWith("tuic://") -> parseStandard(uri, "tuic")
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseStandard(uri: String, protocol: String): ServerNode? {
        val normalized = when {
            uri.lowercase().startsWith("hy2://") -> "hysteria2://" + uri.substring(6)
            else -> uri
        }
        val parsed = safeUriParse(normalized) ?: return null
        val host = parsed.host?.lowercase()?.trim().orEmpty()
        val port = parsed.port
        if (host.isEmpty() || port <= 0) return null
        val name = decodeFragment(parsed.fragment).ifBlank { "$protocol $host" }
        return ServerNode(
            id = ServerNode.makeId(protocol, host, port, uri),
            name = name,
            protocol = protocol,
            host = host,
            port = port,
            rawUri = uri,
        )
    }

    private fun parseVmess(uri: String): ServerNode? {
        val payload = uri.substringAfter("://", "").trim()
        if (payload.isEmpty()) return null

        // Non-standard vmess://uuid@host:port form
        if (payload.contains("@") && !payload.trimStart().startsWith("{")) {
            val asStandard = "vmess://" + payload
            val parsed = safeUriParse(asStandard)
            if (parsed != null && !parsed.host.isNullOrBlank() && parsed.port > 0) {
                val host = parsed.host!!.lowercase()
                val port = parsed.port
                val name = decodeFragment(parsed.fragment).ifBlank { "vmess $host" }
                return ServerNode(
                    id = ServerNode.makeId("vmess", host, port, uri),
                    name = name,
                    protocol = "vmess",
                    host = host,
                    port = port,
                    rawUri = uri,
                )
            }
        }

        val decoded = decodeBase64ToString(payload) ?: return null
        val obj = JSONObject(decoded)
        val host = obj.optString("add", obj.optString("host", "")).trim().lowercase()
        val port = obj.optInt("port", 0)
        if (host.isEmpty() || port <= 0) return null
        val name = obj.optString("ps", obj.optString("name", "vmess $host")).trim().ifBlank { "vmess $host" }
        return ServerNode(
            id = ServerNode.makeId("vmess", host, port, uri),
            name = name,
            protocol = "vmess",
            host = host,
            port = port,
            rawUri = uri,
        )
    }

    private fun parseShadowsocks(uri: String): ServerNode? {
        // ss:// can be many forms. We keep rawUri for the core; we just need host/port/name for UI.
        val raw = uri.substringAfter("://", "").trim()
        if (raw.isEmpty()) return null

        val fragment = raw.substringAfter('#', "")
        val withoutFragment = raw.substringBefore('#')
        val name = decodeFragment(fragment)

        // Form: method:password@host:port
        val atIdx = withoutFragment.lastIndexOf('@')
        if (atIdx > 0) {
            val hostPortPart = withoutFragment.substring(atIdx + 1).substringBefore('/').substringBefore('?')
            val hp = parseHostPort(hostPortPart)
            if (hp != null) {
                val (host, port) = hp
                return ServerNode(
                    id = ServerNode.makeId("ss", host, port, uri),
                    name = name.ifBlank { "ss $host" },
                    protocol = "ss",
                    host = host,
                    port = port,
                    rawUri = uri,
                )
            }
        }

        // Form: base64(method:password@host:port)
        val mainPart = withoutFragment.substringBefore('?').substringBefore('/')
        val decoded = decodeBase64ToString(mainPart)
        if (decoded != null && decoded.contains("@")) {
            val hostPortPart = decoded.substringAfterLast('@').substringBefore('/').substringBefore('?').trim()
            val hp = parseHostPort(hostPortPart)
            if (hp != null) {
                val (host, port) = hp
                val decodedName = if (name.isNotBlank()) name else decoded.substringAfter('#', "")
                return ServerNode(
                    id = ServerNode.makeId("ss", host, port, uri),
                    name = decodedName.ifBlank { "ss $host" },
                    protocol = "ss",
                    host = host,
                    port = port,
                    rawUri = uri,
                )
            }
        }

        // Last resort: try URI parser
        val parsed = safeUriParse(uri)
        if (parsed != null && !parsed.host.isNullOrBlank() && parsed.port > 0) {
            return ServerNode(
                id = ServerNode.makeId("ss", parsed.host!!.lowercase(), parsed.port, uri),
                name = name.ifBlank { "ss ${parsed.host}" },
                protocol = "ss",
                host = parsed.host!!.lowercase(),
                port = parsed.port,
                rawUri = uri,
            )
        }
        return null
    }

    private fun parseSsr(uri: String): ServerNode? {
        // ssr://base64(host:port:protocol:method:obfs:passwordb64/?params)
        val payload = uri.substringAfter("://", "").trim()
        val decoded = decodeBase64ToString(payload) ?: return null
        val main = decoded.substringBefore("/?")
        val parts = main.split(":")
        if (parts.size < 6) return null
        val host = parts.dropLast(5).joinToString(":").lowercase().trim()
        val port = parts[parts.size - 5].toIntOrNull() ?: return null
        if (host.isEmpty() || port <= 0) return null
        val paramStr = decoded.substringAfter("/?", "")
        val params = parseQueryString(paramStr)
        val remarks = params["remarks"]?.let { decodeBase64ToString(it) ?: it } ?: ""
        val name = remarks.ifBlank { "ssr $host" }
        return ServerNode(
            id = ServerNode.makeId("ssr", host, port, uri),
            name = name,
            protocol = "ssr",
            host = host,
            port = port,
            rawUri = uri,
        )
    }

    private fun parseHostPort(value: String): Pair<String, Int>? {
        val v = value.trim()
        if (v.isEmpty()) return null
        if (v.startsWith("[")) {
            val m = Regex("^\\[([^]]+)]:(\\d{1,5})$").find(v) ?: return null
            val port = m.groupValues[2].toIntOrNull() ?: return null
            return Pair(m.groupValues[1].lowercase(), port)
        }
        val idx = v.lastIndexOf(':')
        if (idx <= 0) return null
        val host = v.substring(0, idx).lowercase().trim()
        val port = v.substring(idx + 1).toIntOrNull() ?: return null
        if (host.isEmpty() || port <= 0) return null
        return Pair(host, port)
    }

    private fun safeUriParse(uri: String): URI? {
        return try {
            URI(uri)
        } catch (_: Throwable) {
            // Try to recover by encoding spaces
            try {
                URI(uri.replace(" ", "%20"))
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun decodeFragment(fragment: String?): String {
        if (fragment.isNullOrBlank()) return ""
        return try {
            URLDecoder.decode(fragment, "UTF-8").trim()
        } catch (_: Throwable) {
            fragment.trim()
        }
    }

    private fun decodeBase64ToString(value: String): String? {
        val clean = value.trim().replace("\n", "").replace("\r", "").replace(" ", "")
        if (clean.isEmpty()) return null
        val candidates = listOf(
            Base64.DEFAULT,
            Base64.NO_WRAP,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            Base64.URL_SAFE or Base64.NO_WRAP,
            Base64.NO_PADDING,
        )
        for (flags in candidates) {
            try {
                val bytes = Base64.decode(clean, flags)
                val s = String(bytes, Charsets.UTF_8)
                if (s.isNotEmpty()) return s
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun parseQueryString(q: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        if (q.isBlank()) return out
        for (part in q.split("&")) {
            if (part.isBlank()) continue
            val idx = part.indexOf('=')
            if (idx < 0) {
                out[part] = ""
            } else {
                val k = part.substring(0, idx)
                val v = part.substring(idx + 1)
                out[k] = v
            }
        }
        return out
    }

    private fun dedupe(nodes: List<ServerNode>): List<ServerNode> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<ServerNode>(nodes.size)
        for (n in nodes) {
            val key = "${n.protocol.lowercase()}|${n.host.lowercase()}|${n.port}|${n.rawUri}"
            if (seen.add(key)) out.add(n)
        }
        return out
    }
}
