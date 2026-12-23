package com.dlmanager.enhance.engine

import android.util.AtomicFile
import android.util.Base64
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** The native handles are strings (unsigned 64-bit GIDs), not Kotlin engine IDs. */
internal object NativeTasks {
    enum class Kind { URI, TORRENT, MAGNET }

    fun start(entry: Bridge.TaskEntry, restartCorruptZip: Boolean = false): String {
        val options = JSONObject().put("dir", entry.folder)
        val settings = Settings.load()
        val global = JSONObject()
        val globalKeys = listOf("max-concurrent-downloads", "max-overall-download-limit", "max-overall-upload-limit") +
            if (entry.kind == Kind.URI) emptyList() else listOf("listen-port", "bt-max-connections", "bt-port-mapping")
        for (key in globalKeys) {
            settings.get(key).takeIf(String::isNotBlank)?.let { global.put(key, it) }
        }
        if (global.length() != 0) Aria2Native.call("aria2.changeGlobalOption", args(global))
        for (key in listOf("split", "min-split-size", "max-connection-per-server", "connect-timeout", "timeout",
            "max-tries", "retry-wait", "continue", "file-allocation", "allow-overwrite", "auto-file-renaming",
            "max-download-limit", "max-upload-limit", "all-proxy", "no-proxy", "user-agent", "referer", "http-no-cache", "seed-time", "seed-ratio", "detach-share-only")) {
            settings.get(key).takeIf(String::isNotBlank)?.let { options.put(key, it) }
        }
        if (entry.kind != Kind.URI) {
            for (key in listOf("enable-dht", "enable-peer-exchange", "bt-enable-lpd", "bt-max-peers",
                "bt-tracker", "bt-exclude-tracker", "bt-encryption", "bt-transport", "force-sequential", "bt-first-last-piece-first")) {
                settings.get(key).takeIf(String::isNotBlank)?.let { options.put(key, it) }
            }
        } else if (entry.url.startsWith("http://", true) || entry.url.startsWith("https://", true)) {
            for (key in listOf("dynamic-split", "media-format", "media-video", "media-audio", "media-subtitles", "media-record-time")) {
                settings.get(key).takeIf(String::isNotBlank)?.let { options.put(key, it) }
            }
        }
        if (entry.url.startsWith("ed2k://", true)) {
            options.put("seed-time", options.optString("seed-time", "0"))
            for (key in listOf("ed2k-server", Ed2kBootstrap.SERVERS, Ed2kBootstrap.NODES)) {
                settings.get(key).takeIf(String::isNotBlank)?.let { options.put(key, it) }
            }
        }
        if (entry.pendingSpeedLimit > 0) options.put("max-download-limit", entry.pendingSpeedLimit.toString())
        if (restartCorruptZip) options.put("continue", "false").put("allow-overwrite", "true")
        if (entry.hostId >= 0 && !restartCorruptZip) {
            options.put("gid", (entry.hostId xor Long.MIN_VALUE).toULong().toString(16))
        }
        when (entry.kind) {
            Kind.URI -> {
                if (entry.automaticName) options.put("filename-hint", entry.name)
                else options.put("out", entry.name)
                entry.mediaMode?.let { options.put("media", it) }
                // Xiaomi owns the torrent picker; do not start a duplicate
                // swarm automatically when the user downloads its .torrent file.
                options.put("follow-torrent", "false")
                if (entry.headers.isNotEmpty()) options.put("header", JSONArray(entry.headers.map { (k, v) -> "$k: $v" }))
            }
            Kind.TORRENT -> {
                val selected = entry.selectedFiles()
                if (selected.isNotEmpty()) options.put("select-file", selected)
                options.put("seed-time", options.optString("seed-time", "0"))
            }
            Kind.MAGNET -> {
                options.put("pause-metadata", "true")
            }
        }
        return Aria2Native.call("aria2.addUri", args(args(entry.url), options)) as String
    }

    private fun statusKeys(pieces: Boolean) =
        args("status", "totalLength", "completedLength", "downloadSpeed", "connections", "files", "errorMessage", "followedBy").apply {
            if (pieces) put("completedRanges").put("bitfield").put("numPieces").put("pieceLength").put("media")
        }

    fun status(gid: String, pieces: Boolean = false): JSONObject =
        Aria2Native.call("aria2.tellStatus", args(gid, statusKeys(pieces))) as JSONObject

    fun perServerLimit(gid: String): Int? =
        (Aria2Native.call("aria2.getOption", args(gid)) as? JSONObject)
            ?.optInt("max-connection-per-server")?.takeIf { it > 0 }

    fun children(status: JSONObject): List<String> {
        val ids = status.optJSONArray("followedBy") ?: return emptyList()
        return List(ids.length()) { ids.getString(it) }
    }

    fun groupStatus(parent: JSONObject): JSONObject {
        val ids = children(parent)
        if (ids.isEmpty()) return parent
        val calls = JSONArray()
        for (id in ids) calls.put(JSONObject().put("methodName", "aria2.tellStatus")
            .put("params", args(id, statusKeys(false))))
        val results = Aria2Native.call("system.multicall", args(calls)) as JSONArray
        val children = List(ids.size) { i ->
            results.optJSONArray(i)?.optJSONObject(0) ?: JSONObject().put("status", "error")
                .put("errorMessage", results.optJSONObject(i)?.optString("message") ?: "Metalink child is missing")
        }
        val failed = children.firstOrNull { it.optString("status") in listOf("error", "removed") }
        val active = children.filterNot { it.optString("status") == "complete" }
        val state = when {
            failed != null -> "error"
            active.isEmpty() -> "complete"
            active.all { it.optString("status") == "paused" } -> "paused"
            else -> "active"
        }
        val files = JSONArray()
        children.forEach { child ->
            child.optJSONArray("files")?.let { entries ->
                for (i in 0 until entries.length()) files.put(entries.getJSONObject(i))
            }
        }
        return parent.put("status", state)
            .put("errorMessage", failed?.optString("errorMessage").orEmpty())
            .put("totalLength", if (children.all { it.optLong("totalLength") > 0 }) children.sumOf { it.optLong("totalLength") } else -1L)
            .put("completedLength", children.sumOf { it.optLong("completedLength") })
            .put("downloadSpeed", children.sumOf { it.optLong("downloadSpeed") })
            .put("connections", children.sumOf { it.optInt("connections") })
            .put("metalinkFiles", files)
    }

    fun change(gid: String, name: String, value: String) {
        for (id in listOf(gid) + children(status(gid))) {
            if (id == gid || status(id).optString("status") in listOf("active", "waiting", "paused")) {
                Aria2Native.call("aria2.changeOption", args(id, JSONObject().put(name, value)))
            }
        }
    }

    fun pause(gid: String) {
        val parent = status(gid)
        for (id in children(parent).ifEmpty { listOf(gid) }) {
            if (status(id).optString("status") in listOf("active", "waiting")) action("forcePause", id)
        }
    }

    fun resume(gid: String, entry: Bridge.TaskEntry) {
        val parent = status(gid)
        for (id in children(parent).ifEmpty { listOf(gid) }) {
            val state = if (id == gid) parent.optString("status") else status(id).optString("status")
            if (entry.kind == Kind.URI && (state == "paused" || state == "error")) {
                val settings = Settings.load()
                val limits = JSONObject().put("split", settings.get("split"))
                    .put("max-connection-per-server", settings.get("max-connection-per-server"))
                if (entry.url.startsWith("http://", true) || entry.url.startsWith("https://", true)) {
                    limits.put("dynamic-split", settings.get("dynamic-split"))
                }
                Aria2Native.call("aria2.changeOption", args(id, limits))
            }
            when (state) {
                "paused" -> action("unpause", id)
                "error" -> Aria2Native.call("dlmen.retryDownload", args(id))
            }
        }
    }

    fun remove(gid: String) {
        for (id in children(status(gid)) + gid) {
            if (status(id).optString("status") in listOf("active", "waiting", "paused")) action("remove", id)
            else action("removeDownloadResult", id)
        }
    }

    private fun action(name: String, gid: String) = Aria2Native.call("aria2.$name", args(gid))

    fun exportMagnet(entry: Bridge.TaskEntry, gid: String): Long? {
        val data = Aria2Native.call("dlmen.torrentMetadata", args(gid)) as String
        if (data.isEmpty()) return null
        val bytes = Base64.decode(data, Base64.DEFAULT)
        val dest = AtomicFile(File(entry.folder, entry.name))
        val stream = dest.startWrite()
        try {
            stream.write(bytes)
            dest.finishWrite(stream)
        } catch (t: Throwable) {
            dest.failWrite(stream)
            throw t
        }
        entry.metadataLength = bytes.size.toLong()
        remove(gid)
        return bytes.size.toLong()
    }

    fun args(vararg values: Any) = JSONArray().apply { values.forEach { put(it) } }
}
