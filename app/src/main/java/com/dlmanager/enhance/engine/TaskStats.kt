package com.dlmanager.enhance.engine

import android.os.Bundle

/**
 * aria2-next 任务统计快照（详情页用）。
 *
 * 全部字段来自引擎的真实运行数据；「读不到」时字段缺省，
 * UI 侧按缺省值渲染为「—」，绝不编造。
 */
object TaskStats {
    internal fun snapshot(status: org.json.JSONObject, configured: Int): Bundle = Bundle().apply {
        putBoolean("found", true)
        putInt("connections", status.optInt("connections"))
        putInt("configured", configured)
        putLong("total", status.optLong("totalLength", -1))
        putLong("downloaded", status.optLong("completedLength"))
        putLong("speed", status.optLong("downloadSpeed"))
    }

    internal fun parts(status: org.json.JSONObject, configured: Int): Bundle = Bundle().apply {
        status.optJSONArray("metalinkFiles")?.let { files ->
            putStringArray("metalink_files", Array(files.length()) { i ->
                val file = files.getJSONObject(i)
                val name = java.io.File(file.optString("path")).name
                val total = file.optLong("length")
                val downloaded = file.optLong("completedLength")
                if (total > 0) "$name ($downloaded / $total B)" else name
            })
            return@apply
        }
        val media = status.optJSONObject("media")
        if (media != null && status.optLong("totalLength") <= 0 &&
            media.optString("protocol") in listOf("hls", "dash")) {
            val duration = media.optLong("duration")
            val completed = media.optLong("completedDuration", -1)
            val finalizing = media.optString("state") == "finalizing"
            if (!media.optBoolean("live") && duration > 0 && completed >= 0) {
                putLong("duration", duration)
                putLong("completed_duration", completed.coerceAtMost(duration))
            }
            putBoolean("finalizing", finalizing)
            return@apply
        }
        val length = status.optLong("totalLength")
        if (length <= 0) return@apply
        status.optJSONArray("completedRanges")?.let { ranges ->
            // Native HTTP reports coalesced byte ranges, not sampled piece buckets.
            val spans = ArrayList<LongRange>()
            val states = ArrayList<Int>()
            var cursor = 0L
            for (i in 0 until ranges.length()) {
                val range = ranges.getJSONArray(i)
                val begin = range.getLong(0).coerceIn(cursor, length)
                val end = range.getLong(1).coerceIn(begin, length)
                if (end == begin) continue
                if (cursor < begin) {
                    spans += cursor until begin
                    states += 0
                }
                spans += begin until end
                states += 3
                cursor = end
            }
            if (cursor < length) {
                spans += cursor until length
                states += 0
            }
            putBoolean("found", true)
            putBoolean("completed", status.optString("status") == "complete")
            putLongArray("starts", LongArray(spans.size) { spans[it].first })
            putLongArray("ends", LongArray(spans.size) { spans[it].last })
            putLongArray("currents", LongArray(spans.size) { if (states[it] == 3) spans[it].last + 1 else spans[it].first })
            putIntArray("statuses", states.toIntArray())
            putInt("active", status.optInt("connections"))
            putInt("configured", configured)
            return@apply
        }
        val piece = status.optLong("pieceLength")
        val count = status.optLong("numPieces")
        val bits = status.optString("bitfield")
        if (length <= 0 || piece <= 0 || count <= 0 || bits.isEmpty()) return@apply
        // Group the engine's verified pieces for the existing details widget.
        val groups = minOf(count, 128).toInt()
        val starts = LongArray(groups)
        val ends = LongArray(groups)
        val currents = LongArray(groups)
        val statuses = IntArray(groups)
        for (i in 0 until groups) {
            val first = count * i / groups
            val last = count * (i + 1) / groups
            val from = first * piece
            val until = minOf(last * piece, length)
            starts[i] = from
            ends[i] = until - 1
            var bytes = 0L
            for (n in first until minOf(last, bits.length.toLong() * 4)) {
                val nibble = bits[(n / 4).toInt()].digitToIntOrNull(16) ?: continue
                if (nibble and (8 shr (n % 4).toInt()) != 0) bytes += minOf(piece, length - n * piece)
            }
            currents[i] = from + bytes
            statuses[i] = if (currents[i] == until) 3 else 0
        }
        putBoolean("found", true)
        putBoolean("completed", status.optString("status") == "complete")
        putLongArray("starts", starts)
        putLongArray("ends", ends)
        putLongArray("currents", currents)
        putIntArray("statuses", statuses)
        putInt("active", status.optInt("connections"))
        putInt("configured", configured)
    }

    fun snapshot(id: Long): Bundle {
        val t = Engine.task(id) ?: return Bundle()
        val b = Bundle()
        b.putBoolean("found", true)
        b.putInt("state", t.state.ordinal)
        b.putLong("total", t.total)
        b.putLong("downloaded", t.downloadedSize())
        b.putLong("speed", t.speed)
        b.putInt("connections", t.activeConnections)
        b.putInt("configured", t.configuredConnections)
        b.putInt("segments", synchronized(t.segments) { t.segments.size })
        b.putBoolean("range", t.rangeSupported)
        t.errorMessage?.let { b.putString("error", it) }
        return b
    }
}
