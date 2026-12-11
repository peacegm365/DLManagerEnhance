package com.dlmanager.enhance.engine

import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

/** Small configuration lists share the download proxy and keep a bounded response in memory. */
internal object RemoteLists {
    fun recommendedUrl(key: String): String = when (key) {
        "bt-tracker" -> "https://trackerslist.com/best.txt"
        "bt-exclude-tracker" -> "https://raw.githubusercontent.com/ngosang/trackerslist/master/blacklist.txt"
        "ed2k-server", Ed2kBootstrap.SERVERS -> "https://upd.emule-security.org/server.met"
        Ed2kBootstrap.NODES -> "https://upd.emule-security.org/nodes.dat"
        else -> error("未知的列表类型")
    }

    fun fetch(source: String, maxBytes: Int, settings: Settings.Values = Settings.load()): ByteArray {
        val request = runCatching { Request.Builder().url(source.trim()).build() }.getOrNull()
        require(request != null && (source.trim().startsWith("https://", true) || source.trim().startsWith("http://", true))) { "请输入有效的 HTTP 或 HTTPS 列表地址" }
        val builder = OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS)
        val proxy = settings["all-proxy"].trim()
        val bypass = settings["no-proxy"].split(',').any {
            val host = it.trim().trimStart('.').lowercase()
            host.isNotEmpty() && (request.url.host == host || request.url.host.endsWith(".$host"))
        }
        if (proxy.isBlank() || bypass) {
            builder.proxy(Proxy.NO_PROXY)
        } else {
            val uri = runCatching { URI(if ("://" in proxy) proxy else "http://$proxy") }.getOrNull()
            require(uri?.host != null && uri.scheme.lowercase() in listOf("http", "socks", "socks5", "socks5h")) {
                "列表导入代理地址无效，请使用 HTTP 或 SOCKS5 代理"
            }
            val socks = !uri.scheme.equals("http", true)
            val port = if (uri.port == -1) (if (socks) 1080 else 8080) else uri.port
            require(port in 1..65535) { "代理端口无效" }
            require(!socks || uri.userInfo == null) { "列表导入暂不支持带认证的 SOCKS5 代理" }
            builder.proxy(Proxy(if (socks) Proxy.Type.SOCKS else Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(uri.host, port)))
            uri.userInfo?.let { info ->
                val credentials = Credentials.basic(info.substringBefore(':'), info.substringAfter(':', ""))
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", credentials).build()
                }
            }
        }
        settings["user-agent"].takeIf(String::isNotBlank)?.let {
            // Build the header separately so invalid settings fail before sending a request.
            builder.addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", it).build()) }
        }
        val client = builder.build()
        try {
            client.newCall(request).execute().use { response ->
                require(response.isSuccessful) { "获取失败（HTTP ${response.code}）" }
                val body = requireNotNull(response.body) { "列表为空" }.source()
                require(!body.request(maxBytes.toLong() + 1)) { "列表超过 ${maxBytes / 1024} KiB" }
                return body.readByteArray()
            }
        } catch (error: java.net.SocketTimeoutException) {
            throw IllegalArgumentException("下载列表超时，请检查网络或代理后重试", error)
        } catch (error: javax.net.ssl.SSLException) {
            throw IllegalArgumentException("列表下载的 HTTPS 连接失败，请检查网络或代理", error)
        } catch (error: java.io.IOException) {
            throw IllegalArgumentException("无法下载列表，请检查网络、代理和地址", error)
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
