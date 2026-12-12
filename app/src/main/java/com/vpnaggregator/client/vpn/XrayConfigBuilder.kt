package com.vpnaggregator.client.vpn

import android.util.Base64
import com.vpnaggregator.client.data.ServerNode
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * Builds Xray-core JSON config for a selected node.
 *
 * Key points:
 * - TUN inbound receives the fd from VpnService.Builder.
 * - DNS is configured inside Xray and DNS traffic is routed through the tunnel
 *   (dns-out + routing rules) to prevent DNS leaks.
 */
object XrayConfigBuilder {

    data class BuildResult(
        val configJson: String,
        val outboundTag: String = "proxy",
    )

    fun build(node: ServerNode, tunFd: Int = -1, mtu: Int = 1280): BuildResult {
        val outbound = buildOutbound(node)

        val root = JSONObject()

        // Logging: keep it quiet to avoid spam.
        root.put("log", JSONObject().apply {
            put("loglevel", "warning")
        })

        // DNS: resolved through Xray; queries are routed via tunnel (see routing below).
        root.put("dns", JSONObject().apply {
            put("servers", JSONArray().apply {
                put(JSONObject().apply {
                    put("address", "1.1.1.1")
                    put("port", 53)
                    put("domains", JSONArray())
                })
                put(JSONObject().apply {
                    put("address", "8.8.8.8")
                    put("port", 53)
                    put("domains", JSONArray())
                })
            })
            put("queryStrategy", "UseIPv4")
            put("disableCache", false)
            put("tag", "dns_internal")
        })

        // Inbounds: TUN from VpnService.
        // Note: tunFd is passed to CoreController.startLoop(config, tunFd) (libv2ray API),
        // not inside the JSON config.
        root.put("inbounds", JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "tun-in")
                put("protocol", "tun")
                put("settings", JSONObject().apply {
                    put("mtu", mtu)
                    put("userLevel", 8)
                })
                put("sniffing", JSONObject().apply {
                    put("enabled", true)
                    put("destOverride", JSONArray().apply {
                        put("http")
                        put("tls")
                        put("quic")
                    })
                    put("routeOnly", true)
                })
            })
        })

        // Outbounds: proxy + direct + block + dns-out.
        root.put("outbounds", JSONArray().apply {
            put(outbound)
            put(JSONObject().apply {
                put("tag", "direct")
                put("protocol", "freedom")
                put("settings", JSONObject().apply {
                    put("domainStrategy", "UseIPv4")
                })
            })
            put(JSONObject().apply {
                put("tag", "block")
                put("protocol", "blackhole")
                put("settings", JSONObject().apply {
                    put("response", JSONObject().apply {
                        put("type", "http")
                    })
                })
            })
            put(JSONObject().apply {
                put("tag", "dns-out")
                put("protocol", "dns")
                put("settings", JSONObject().apply {
                    put("nonIPQuery", "skip")
                })
            })
        })

        // Routing: intercept DNS and send through Xray DNS/proxy.
        root.put("routing", JSONObject().apply {
            put("domainStrategy", "AsIs")
            put("rules", JSONArray().apply {
                // DNS queries captured by sniffing / port 53 go to dns-out.
                put(JSONObject().apply {
                    put("type", "field")
                    put("inboundTag", JSONArray().apply { put("tun-in") })
                    put("port", "53")
                    put("outboundTag", "dns-out")
                })
                put(JSONObject().apply {
                    put("type", "field")
                    put("port", "53")
                    put("outboundTag", "dns-out")
                })
                // DNS servers themselves must be reachable via proxy (through tunnel).
                put(JSONObject().apply {
                    put("type", "field")
                    put("ip", JSONArray().apply {
                        put("1.1.1.1")
                        put("8.8.8.8")
                    })
                    put("outboundTag", "proxy")
                })
                // Private/local addresses direct (optional safety).
                put(JSONObject().apply {
                    put("type", "field")
                    put("ip", JSONArray().apply {
                        put("geoip:private")
                    })
                    put("outboundTag", "direct")
                })
                // Everything else goes through the selected proxy.
                put(JSONObject().apply {
                    put("type", "field")
                    put("network", "tcp,udp")
                    put("outboundTag", "proxy")
                })
            })
        })

        return BuildResult(root.toString())
    }

    fun buildOutbound(node: ServerNode): JSONObject {
        val uri = node.rawUri.trim()
        val lower = uri.lowercase()
        return when {
            lower.startsWith("vless://") -> buildVless(node)
            lower.startsWith("vmess://") -> buildVmess(node)
            lower.startsWith("trojan://") -> buildTrojan(node)
            lower.startsWith("ss://") -> buildShadowsocks(node)
            else -> throw IllegalArgumentException("Неподдерживаемый протокол: ${node.protocol}")
        }
    }

    private fun buildVless(node: ServerNode): JSONObject {
        val u = safeUri(node.rawUri) ?: throw IllegalArgumentException("Некорректный VLESS URI")
        val uuid = u.userInfo.orEmpty().substringBefore(":")
        val host = u.host.orEmpty().ifBlank { node.host }
        val port = if (u.port > 0) u.port else node.port
        val q = queryParams(u.rawQuery)

        val security = q["security"] ?: "none"
        val network = q["type"] ?: q["net"] ?: "tcp"
        val headerType = q["headerType"] ?: "none"
        val flow = q["flow"] ?: ""
        val sni = q["sni"] ?: q["host"] ?: host
        val fp = q["fp"] ?: ""
        val alpn = q["alpn"] ?: ""
        val pbk = q["pbk"] ?: ""
        val sid = q["sid"] ?: ""
        val spx = q["spx"] ?: ""

        val outbound = JSONObject()
        outbound.put("tag", "proxy")
        outbound.put("protocol", "vless")
        outbound.put("settings", JSONObject().apply {
            put("vnext", JSONArray().apply {
                put(JSONObject().apply {
                    put("address", host)
                    put("port", port)
                    put("users", JSONArray().apply {
                        put(JSONObject().apply {
                            put("id", uuid)
                            put("encryption", q["encryption"] ?: "none")
                            put("flow", flow)
                            put("level", 0)
                        })
                    })
                })
            })
        })
        outbound.put("streamSettings", buildStreamSettings(
            network = network,
            security = security,
            sni = sni,
            hostHeader = q["host"] ?: q["authority"] ?: "",
            path = q["path"] ?: "/",
            headerType = headerType,
            fp = fp,
            alpn = alpn,
            pbk = pbk,
            sid = sid,
            spx = spx,
            serviceName = q["serviceName"] ?: q["path"] ?: "",
            mode = q["mode"] ?: "gun",
            authority = q["authority"] ?: ""
        ))
        return outbound
    }

    private fun buildVmess(node: ServerNode): JSONObject {
        val payload = node.rawUri.substringAfter("://", "").trim()
        val decoded = decodeB64(payload)
            ?: throw IllegalArgumentException("Не удалось декодировать VMess URI")
        val obj = JSONObject(decoded)

        val host = obj.optString("add", obj.optString("host", node.host)).trim()
        val port = obj.optInt("port", node.port)
        val uuid = obj.optString("id", "").trim()
        val aid = obj.optInt("aid", obj.optInt("alterId", 0))
        val scy = obj.optString("scy", "auto").ifBlank { "auto" }
        val network = obj.optString("net", "tcp").ifBlank { "tcp" }
        val headerType = obj.optString("type", "none").ifBlank { "none" }
        val tls = obj.optString("tls", "")
        val sni = obj.optString("sni", obj.optString("host", host))
        val path = obj.optString("path", "/")
        val wsHost = obj.optString("host", "")
        val fp = obj.optString("fp", "")
        val alpn = obj.optString("alpn", "")

        val security = when (tls.lowercase()) {
            "tls" -> "tls"
            "reality" -> "reality"
            else -> "none"
        }

        val outbound = JSONObject()
        outbound.put("tag", "proxy")
        outbound.put("protocol", "vmess")
        outbound.put("settings", JSONObject().apply {
            put("vnext", JSONArray().apply {
                put(JSONObject().apply {
                    put("address", host)
                    put("port", port)
                    put("users", JSONArray().apply {
                        put(JSONObject().apply {
                            put("id", uuid)
                            put("alterId", aid)
                            put("security", scy)
                            put("level", 0)
                        })
                    })
                })
            })
        })
        outbound.put("streamSettings", buildStreamSettings(
            network = network,
            security = security,
            sni = sni,
            hostHeader = wsHost,
            path = path,
            headerType = headerType,
            fp = fp,
            alpn = alpn,
            pbk = obj.optString("pbk", ""),
            sid = obj.optString("sid", ""),
            spx = obj.optString("spx", ""),
            serviceName = obj.optString("path", ""),
            mode = "gun",
            authority = obj.optString("authority", "")
        ))
        return outbound
    }

    private fun buildTrojan(node: ServerNode): JSONObject {
        val u = safeUri(node.rawUri) ?: throw IllegalArgumentException("Некорректный Trojan URI")
        val password = decodeUrl(u.userInfo.orEmpty().substringBefore(":"))
        val host = u.host.orEmpty().ifBlank { node.host }
        val port = if (u.port > 0) u.port else node.port
        val q = queryParams(u.rawQuery)

        val security = q["security"] ?: "tls"
        val network = q["type"] ?: q["net"] ?: "tcp"
        val sni = q["sni"] ?: q["host"] ?: host
        val fp = q["fp"] ?: ""
        val alpn = q["alpn"] ?: ""

        val outbound = JSONObject()
        outbound.put("tag", "proxy")
        outbound.put("protocol", "trojan")
        outbound.put("settings", JSONObject().apply {
            put("servers", JSONArray().apply {
                put(JSONObject().apply {
                    put("address", host)
                    put("port", port)
                    put("password", password)
                    put("level", 0)
                })
            })
        })
        outbound.put("streamSettings", buildStreamSettings(
            network = network,
            security = security,
            sni = sni,
            hostHeader = q["host"] ?: "",
            path = q["path"] ?: "/",
            headerType = q["headerType"] ?: "none",
            fp = fp,
            alpn = alpn,
            pbk = q["pbk"] ?: "",
            sid = q["sid"] ?: "",
            spx = q["spx"] ?: "",
            serviceName = q["serviceName"] ?: q["path"] ?: "",
            mode = q["mode"] ?: "gun",
            authority = q["authority"] ?: ""
        ))
        return outbound
    }

    private fun buildShadowsocks(node: ServerNode): JSONObject {
        val parsed = parseSs(node.rawUri)
            ?: throw IllegalArgumentException("Не удалось разобрать Shadowsocks URI")

        val outbound = JSONObject()
        outbound.put("tag", "proxy")
        outbound.put("protocol", "shadowsocks")
        outbound.put("settings", JSONObject().apply {
            put("servers", JSONArray().apply {
                put(JSONObject().apply {
                    put("address", parsed.host)
                    put("port", parsed.port)
                    put("method", parsed.method)
                    put("password", parsed.password)
                    put("level", 0)
                })
            })
        })
        outbound.put("streamSettings", JSONObject().apply {
            put("network", "tcp")
        })
        return outbound
    }

    private data class SsParsed(
        val host: String,
        val port: Int,
        val method: String,
        val password: String,
    )

    private fun parseSs(uri: String): SsParsed? {
        val raw = uri.substringAfter("://", "").trim()
        val noFrag = raw.substringBefore('#')
        val noQuery = noFrag.substringBefore('?')

        // method:password@host:port  OR base64(method:password)@host:port
        val at = noQuery.lastIndexOf('@')
        if (at > 0) {
            val userInfo = noQuery.substring(0, at)
            val hostPort = noQuery.substring(at + 1).substringBefore('/')
            val hp = parseHostPort(hostPort) ?: return null

            val (method, password) = parseSsUserInfo(userInfo) ?: return null
            return SsParsed(hp.first, hp.second, method, password)
        }

        // Whole thing base64 encoded: method:password@host:port
        val decoded = decodeB64(noQuery) ?: return null
        val decodedMain = decoded.substringBefore('#').substringBefore('?')
        val at2 = decodedMain.lastIndexOf('@')
        if (at2 > 0) {
            val userInfo = decodedMain.substring(0, at2)
            val hostPort = decodedMain.substring(at2 + 1).substringBefore('/')
            val hp = parseHostPort(hostPort) ?: return null
            val (method, password) = if (userInfo.contains(":")) {
                Pair(userInfo.substringBefore(':'), userInfo.substringAfter(':'))
            } else {
                val ui = decodeB64(userInfo)?.let {
                    if (it.contains(":")) Pair(it.substringBefore(':'), it.substringAfter(':')) else null
                }
                ui ?: return null
            }
            return SsParsed(hp.first, hp.second, method, password)
        }

        return null
    }

    private fun parseSsUserInfo(userInfo: String): Pair<String, String>? {
        // plain method:password
        if (userInfo.contains(":")) {
            val method = decodeUrl(userInfo.substringBefore(':'))
            val password = decodeUrl(userInfo.substringAfter(':'))
            if (method.isNotBlank()) return Pair(method, password)
        }
        // base64(method:password)
        val decoded = decodeB64(userInfo) ?: return null
        if (decoded.contains(":")) {
            return Pair(decoded.substringBefore(':'), decoded.substringAfter(':'))
        }
        return null
    }

    private fun buildStreamSettings(
        network: String,
        security: String,
        sni: String,
        hostHeader: String,
        path: String,
        headerType: String,
        fp: String,
        alpn: String,
        pbk: String,
        sid: String,
        spx: String,
        serviceName: String,
        mode: String,
        authority: String,
    ): JSONObject {
        val ss = JSONObject()
        val net = network.lowercase().ifBlank { "tcp" }
        val sec = security.lowercase().ifBlank { "none" }

        ss.put("network", net)
        ss.put("security", sec)

        when (net) {
            "ws", "websocket" -> {
                ss.put("wsSettings", JSONObject().apply {
                    put("path", path.ifBlank { "/" })
                    put("headers", JSONObject().apply {
                        val h = hostHeader.ifBlank { sni }
                        if (h.isNotBlank()) put("Host", h)
                    })
                })
            }
            "grpc" -> {
                ss.put("grpcSettings", JSONObject().apply {
                    put("serviceName", serviceName.ifBlank { path })
                    put("multiMode", mode.equals("multi", ignoreCase = true))
                    if (authority.isNotBlank()) put("authority", authority)
                })
            }
            "http", "h2" -> {
                ss.put("httpSettings", JSONObject().apply {
                    put("path", path.ifBlank { "/" })
                    if (hostHeader.isNotBlank()) {
                        put("host", JSONArray().apply {
                            hostHeader.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(it) }
                        })
                    }
                })
            }
            "httpupgrade" -> {
                ss.put("httpupgradeSettings", JSONObject().apply {
                    put("path", path.ifBlank { "/" })
                    if (hostHeader.isNotBlank()) put("host", hostHeader)
                })
            }
            "splithttp", "xhttp" -> {
                ss.put("splithttpSettings", JSONObject().apply {
                    put("path", path.ifBlank { "/" })
                    if (hostHeader.isNotBlank()) put("host", hostHeader)
                })
            }
            "tcp" -> {
                if (headerType.equals("http", ignoreCase = true)) {
                    ss.put("tcpSettings", JSONObject().apply {
                        put("header", JSONObject().apply {
                            put("type", "http")
                            put("request", JSONObject().apply {
                                put("path", JSONArray().apply { put(path.ifBlank { "/" }) })
                                put("headers", JSONObject().apply {
                                    put("Host", JSONArray().apply {
                                        put(hostHeader.ifBlank { sni })
                                    })
                                })
                            })
                        })
                    })
                }
            }
        }

        when (sec) {
            "tls" -> {
                ss.put("tlsSettings", JSONObject().apply {
                    if (sni.isNotBlank()) put("serverName", sni)
                    put("allowInsecure", false)
                    if (fp.isNotBlank()) put("fingerprint", fp)
                    if (alpn.isNotBlank()) {
                        put("alpn", JSONArray().apply {
                            alpn.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(it) }
                        })
                    }
                })
            }
            "reality" -> {
                ss.put("realitySettings", JSONObject().apply {
                    if (sni.isNotBlank()) put("serverName", sni)
                    if (fp.isNotBlank()) put("fingerprint", fp)
                    if (pbk.isNotBlank()) put("publicKey", pbk)
                    if (sid.isNotBlank()) put("shortId", sid)
                    put("spiderX", spx.ifBlank { "/" })
                })
            }
        }

        ss.put("sockopt", JSONObject().apply {
            put("tcpKeepAliveIdle", 100)
            put("tcpNoDelay", true)
        })

        return ss
    }

    // ---------- helpers ----------

    private fun safeUri(raw: String): URI? {
        return try {
            URI(raw)
        } catch (_: Throwable) {
            try {
                URI(raw.replace(" ", "%20"))
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun queryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (part in rawQuery.split("&")) {
            if (part.isBlank()) continue
            val idx = part.indexOf('=')
            if (idx < 0) {
                out[decodeUrl(part)] = ""
            } else {
                val key = decodeUrl(part.substring(0, idx))
                val value = decodeUrl(part.substring(idx + 1))
                out[key] = value
            }
        }
        return out
    }

    private fun decodeUrl(value: String): String {
        return try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Throwable) {
            value
        }
    }

    private fun decodeB64(value: String): String? {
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

    private fun parseHostPort(value: String): Pair<String, Int>? {
        val v = value.trim()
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
}
