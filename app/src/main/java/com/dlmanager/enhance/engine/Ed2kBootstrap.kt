package com.dlmanager.enhance.engine

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Downloads bootstrap files for the existing native file readers. */
internal object Ed2kBootstrap {
    const val SERVERS = "ed2k-server-list"
    const val NODES = "ed2k-node-list"
    private const val MAX_BYTES = 256 * 1024

    fun fetch(source: String): ByteArray = RemoteLists.fetch(source, MAX_BYTES)

    fun fetchServers(source: String): String = serverAddresses(fetch(source)).joinToString(",")

    fun store(context: Context, key: String, bytes: ByteArray): String {
        validate(key, bytes)
        val name = if (key == SERVERS) "server.met" else "nodes.dat"
        // The engine deduplicates bootstrap files by path, so changed contents need a new path.
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val dir = File(context.filesDir, "engine/bootstrap/$hash")
        check(dir.isDirectory || dir.mkdirs()) { "无法创建引导列表目录" }
        val file = AtomicFile(File(dir, name))
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (t: Throwable) {
            file.failWrite(stream)
            throw t
        }
        return file.baseFile.absolutePath
    }

    internal fun validate(key: String, bytes: ByteArray) {
        require(key == SERVERS || key == NODES) { "未知的引导列表类型" }
        val valid = bytes.size in 4..MAX_BYTES && runCatching {
            if (key == SERVERS) serverAddresses(bytes).isNotEmpty()
            else validateNodes(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
        }.getOrDefault(false)
        require(valid) { if (key == SERVERS) "不是有效的 server.met 或服务器文本列表" else "不是有效的 nodes.dat 文件" }
    }

    internal fun serverAddresses(bytes: ByteArray): List<String> {
        require(bytes.size in 4..MAX_BYTES) { "服务器列表大小无效" }
        val binary = runCatching { readServers(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)) }.getOrNull()
        if (!binary.isNullOrEmpty()) return binary
        val lines = bytes.decodeToString().removePrefix("\uFEFF").lineSequence()
            .map { it.replace(Regex("\\s+#.*$"), "").trim() }
            .filter { it.isNotEmpty() && !it.startsWith('#') }.toList()
        require(lines.isNotEmpty() && lines.all(::validServer)) { "不是有效的 server.met 或主机:端口文本列表" }
        return lines.distinct()
    }

    private fun validServer(value: String): Boolean = runCatching {
        val uri = URI("ed2k://$value")
        uri.host != null && uri.port in 1..65535 && uri.rawUserInfo == null &&
            uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null && ',' !in value
    }.getOrDefault(false)

    private fun readServers(data: ByteBuffer): List<String> {
        if ((data.get(0).toInt() and 0xff) in listOf(0x0e, 0x0f, 0xe0)) data.get()
        val count = data.int
        require(count in 1..(data.remaining() / 10))
        val servers = ArrayList<String>()
        repeat(count) {
            val ip = ByteArray(4).also { data.get(it) }
            var host = ip.joinToString(".") { (it.toInt() and 0xff).toString() }
            val port = data.ushort()
            val tags = data.int
            require(tags in 0..(data.remaining() / 2))
            repeat(tags) {
                val type = data.get().toInt() and 0xff
                val tag = if (type and 0x80 != 0) byteArrayOf(data.get())
                    else ByteArray(data.ushort()).also { data.get(it) }
                val value = type and 0x7f
                val size = when (value) {
                    1 -> 16
                    2 -> data.ushort()
                    3 -> 4
                    7 -> data.int
                    8 -> 2
                    9 -> 1
                    0x0b -> 8
                    in 0x11..0x20 -> value - 0x10
                    else -> error("未知的 server.met 标签")
                }
                val dynip = (tag.size == 1 && tag[0].toInt() and 0xff == 0x85) || tag.decodeToString() == "dynip"
                if (host == "0.0.0.0" && dynip && (value == 2 || value in 0x11..0x20)) {
                    require(size in 0..data.remaining())
                    host = ByteArray(size).also { data.get(it) }.decodeToString()
                } else data.skip(size)
            }
            if (port != 0 && host != "0.0.0.0") {
                val address = "$host:$port"
                require(validServer(address))
                servers.add(address)
            }
        }
        require(!data.hasRemaining() && servers.isNotEmpty())
        return servers.distinct()
    }

    private fun validateNodes(data: ByteBuffer): Boolean {
        var count = data.int
        var entrySize = 25
        if (count == 0) {
            val version = data.int
            if (version !in 1..3) return false
            val edition = if (version == 3) data.int else 0
            if (version >= 2 && edition == 0) entrySize += 9
            count = data.int
        }
        return count > 0 && count <= data.remaining() / entrySize && data.remaining() == count * entrySize
    }

    private fun ByteBuffer.ushort(): Int = short.toInt() and 0xffff

    private fun ByteBuffer.skip(size: Int) {
        require(size in 0..remaining())
        position(position() + size)
    }
}
