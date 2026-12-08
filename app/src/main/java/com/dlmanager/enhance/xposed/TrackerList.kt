package com.dlmanager.enhance.xposed

import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

internal object TrackerList {
    const val RECOMMENDED_URL = "https://trackerslist.com/best.txt"
    private const val MAX_BYTES = 64L * 1024
    private val client by lazy { OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build() }

    fun fetch(source: String): String {
        val request = try {
            Request.Builder().url(source).build()
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("请输入有效的 HTTP 或 HTTPS 列表地址")
        }
        require(source.startsWith("https://", true) || source.startsWith("http://", true)) {
            "请输入有效的 HTTP 或 HTTPS 列表地址"
        }
        client.newCall(request).execute().use { response ->
            require(response.isSuccessful) { "获取失败（HTTP ${response.code}）" }
            val body = requireNotNull(response.body) { "列表为空" }.source()
            require(!body.request(MAX_BYTES + 1)) { "Tracker 列表超过 64 KiB" }
            return parse(body.readUtf8())
        }
    }

    internal fun parse(text: String): String = text.removePrefix("\uFEFF").lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith('#') }
        .filter {
            // This build has no WebTorrent support. Public lists may mix these with regular trackers.
            val scheme = it.substringBefore(':')
            !scheme.equals("ws", true) && !scheme.equals("wss", true)
        }
        .map {
            val url = runCatching { URI(it) }.getOrNull()
            require(',' !in it && url?.host != null &&
                (url.scheme.equals("http", true) || url.scheme.equals("https", true) || url.scheme.equals("udp", true))) {
                "列表格式无效：每行应为一个 HTTP、HTTPS 或 UDP Tracker 地址"
            }
            it
        }
        .distinct()
        .joinToString(",")
        .also { require(it.isNotEmpty()) { "列表中没有 Tracker 地址" } }
}
