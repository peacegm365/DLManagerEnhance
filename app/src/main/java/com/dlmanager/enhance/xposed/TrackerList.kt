package com.dlmanager.enhance.xposed

import com.dlmanager.enhance.engine.RemoteLists
import java.net.URI

internal object TrackerList {
    fun fetch(source: String): String = parse(RemoteLists.fetch(source, 64 * 1024).decodeToString())

    internal fun parse(text: String): String = text.removePrefix("\uFEFF").lineSequence()
        .map { it.replace(Regex("\\s+#.*$"), "").trim() }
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
