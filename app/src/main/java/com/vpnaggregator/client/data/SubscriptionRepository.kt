package com.vpnaggregator.client.data

import android.content.Context
import com.vpnaggregator.client.util.LogStore
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

class SubscriptionRepository(context: Context) {

    private val cache = NodeCache(context.applicationContext)

    data class LoadResult(
        val nodes: List<ServerNode>,
        val fromCache: Boolean,
        val message: String,
    )

    fun load(url: String, forceRefresh: Boolean): LoadResult {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) {
            val cached = cache.load()
            return if (cached != null && cached.nodes.isNotEmpty()) {
                LoadResult(cached.nodes, true, "URL пустой. Использован локальный кэш (${cached.nodes.size} узлов).")
            } else {
                LoadResult(emptyList(), false, "URL подписки пустой.")
            }
        }

        return try {
            val body = httpGet(trimmedUrl)
            val nodes = SubscriptionParser.parse(body, sourceHint = trimmedUrl)
            if (nodes.isEmpty()) {
                val cached = cache.load()
                if (cached != null && cached.nodes.isNotEmpty()) {
                    LogStore.log("Подписка загружена, но узлы не распознаны. Использован кэш.")
                    LoadResult(cached.nodes, true, "Не удалось распознать узлы. Использован кэш (${cached.nodes.size}).")
                } else {
                    LoadResult(emptyList(), false, "Подписка загружена, но узлы не распознаны.")
                }
            } else {
                cache.save(nodes, trimmedUrl)
                LoadResult(nodes, false, "Загружено узлов: ${nodes.size}")
            }
        } catch (e: Throwable) {
            LogStore.log("Ошибка загрузки подписки: ${e.javaClass.simpleName}: ${e.message}")
            val cached = cache.load()
            if (cached != null && cached.nodes.isNotEmpty()) {
                LoadResult(
                    cached.nodes,
                    true,
                    "Сбой загрузки (${e.javaClass.simpleName}). Использован кэш (${cached.nodes.size})."
                )
            } else {
                LoadResult(emptyList(), false, "Сбой загрузки: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun loadCacheOnly(): CachedNodes? = cache.load()

    private fun httpGet(urlStr: String): String {
        val url = URL(urlStr)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "text/plain, application/json, */*")
            setRequestProperty("User-Agent", "VpnAggregator-Android/1.0")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use(BufferedReader::readText).orEmpty()
            if (code !in 200..299) {
                throw RuntimeException("HTTP $code: ${body.take(200)}")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }
}
