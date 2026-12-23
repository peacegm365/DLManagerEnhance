package com.dlmanager.enhance.xposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.dlmanager.enhance.engine.Settings

/**
 * 任务详情页的 aria2-next 状态面板。
 *
 * 承载组件用宿主的 miuix 进度条（反射创建），视觉跟随宿主：
 *   一整条圆角槽，段内按字节数占宽、按已下载比例填充，颜色 = 连接中黄 / 下载中蓝 / 已完成绿 / 失败红。
 *
 * 数据全部来自 provider 进程的引擎快照（content://downloads 的 parts / stats 调用）：
 * - parts：分段进度（分段游标、状态、活跃连接数）
 * - stats：aria2-next 统计（状态 / 总大小 / 已下载 / 速度 / 连接数 / 是否支持 Range / 错误信息）
 *
 * 「读不到」一律渲染为「—」并隐藏整块面板，不编造数据。
 */
class AbPartPanel(context: Context) : LinearLayout(context) {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.ForkJoinPool.commonPool()
    private var hostId = -1L
    private var generation = 0
    private var inFlight = false
    private val density = resources.displayMetrics.density
    private val barHeight = (4 * density).toInt()

    private val label = TextView(context).apply {
        textSize = 13f
        setTextColor(Color.GRAY)
    }

    /** miuix 进度条组件 + 自定义多色 drawable（一整条、分段着色） */
    private val partsDrawable = PartsDrawable()
    private val bar: View = createBar().apply {
        if (this is ProgressBar) {
            isIndeterminate = false
            max = 1000
            progress = 1000
            progressDrawable = partsDrawable
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || hostId < 0) return
            if (!inFlight) {
                inFlight = true
                val id = hostId
                val gen = generation
                worker.execute {
                    val uri = Uri.parse("content://downloads")
                    val method = "com.dlmanager.enhance.engine.settings.v1"
                    val parts = runCatching {
                        context.contentResolver.call(uri, method, "parts", Bundle().apply { putLong("host_id", id) })
                    }.onFailure { Trace.log("part panel read failed", it) }.getOrNull()
                    val stats = runCatching {
                        context.contentResolver.call(uri, method, "stats", Bundle().apply { putLong("host_id", id) })
                    }.onFailure { Trace.log("stats panel read failed", it) }.getOrNull()
                    handler.post {
                        inFlight = false
                        if (gen == generation && id == hostId && isAttachedToWindow) update(parts, stats)
                    }
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    init {
        orientation = VERTICAL
        visibility = GONE
        setPadding(0, (12 * density).toInt(), 0, 0)
        addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, barHeight).apply { topMargin = (8 * density).toInt() })
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            leftMargin = (16 * density).toInt(); rightMargin = (16 * density).toInt()
        }
    }

    private fun createBar(): View = runCatching {
        val cls = Class.forName("miuix.androidbasewidget.widget.ProgressBar")
        cls.getConstructor(Context::class.java, android.util.AttributeSet::class.java)
            .newInstance(context, null) as View
    }.getOrElse {
        ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    }

    fun bind(id: Long) {
        if (hostId == id) return
        hostId = id; generation++; visibility = GONE
        handler.removeCallbacks(tick)
        if (isAttachedToWindow) handler.post(tick)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow(); handler.removeCallbacks(tick); handler.post(tick)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick); generation++; super.onDetachedFromWindow()
    }

    private fun update(parts: Bundle?, stats: Bundle?) {
        val files = parts?.getStringArray("metalink_files")
        if (!files.isNullOrEmpty()) {
            label.text = files.joinToString("\n", prefix = "Metalink 文件：\n")
            bar.visibility = GONE
            visibility = VISIBLE
            return
        }
        val duration = parts?.getLong("duration") ?: 0L
        val finalizing = parts?.getBoolean("finalizing") == true
        if (parts != null && (duration > 0 || finalizing)) {
            val progress = if (duration > 0) {
                val elapsed = android.text.format.DateUtils.formatElapsedTime(parts.getLong("completed_duration") / 1000)
                val total = android.text.format.DateUtils.formatElapsedTime(duration / 1000)
                "视频进度：$elapsed / $total"
            } else ""
            label.text = if (finalizing) {
                if (progress.isEmpty()) "正在合成视频" else "$progress · 正在合成视频"
            } else progress
            bar.visibility = GONE
            visibility = VISIBLE
            return
        }
        if (parts?.getBoolean("found") != true) { visibility = GONE; return }
        val starts = parts.getLongArray("starts") ?: longArrayOf()
        val ends = parts.getLongArray("ends") ?: longArrayOf()
        val currents = parts.getLongArray("currents") ?: longArrayOf()
        val statuses = parts.getIntArray("statuses") ?: intArrayOf()
        if (starts.size != ends.size || starts.size != currents.size || starts.size != statuses.size) {
            visibility = GONE; return
        }
        bar.visibility = VISIBLE
        visibility = VISIBLE
        parts.getString("display_name")?.let { displayName ->
            val activity = context as? android.app.Activity
            val titleId = resources.getIdentifier("task_name", "id", context.packageName)
            activity?.findViewById<TextView>(titleId)?.text = displayName
        }
        val completed = parts.getBoolean("completed")
        val active = stats?.getInt("connections", -1)?.takeIf { it >= 0 } ?: parts.getInt("active")
        val perServer = stats?.getInt("per_server_limit", -1)?.takeIf { it > 0 }
        label.text = if (perServer != null) "连接：$active 活跃 · 每服务器最多 $perServer"
            else "连接：$active 活跃"
        partsDrawable.setData(starts, ends, currents, statuses, completed)
        (bar as? ProgressBar)?.invalidate()
    }

    /** 一行两个 key/value；value 用主色，key 用灰色（当前未使用，保留结构以便后续扩展） */
    private fun row(k1: String, v1: String, k2: String?, v2: String?): LinearLayout {
        val ctx = context
        val rowView = LinearLayout(ctx).apply { orientation = HORIZONTAL }
        fun cell(k: String, v: String): LinearLayout {
            val keyView = TextView(ctx).apply {
                textSize = 12f; setTextColor(Color.GRAY); text = "$k  "
            }
            val valueView = TextView(ctx).apply {
                textSize = 12f; setTextColor(0xFF444444.toInt())
                text = v; maxLines = 1
                setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            }
            return LinearLayout(ctx).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(keyView); addView(valueView)
            }
        }
        rowView.addView(cell(k1, v1), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        if (k2 != null && v2 != null) {
            rowView.addView(cell(k2, v2), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        } else {
            rowView.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        }
        return rowView
    }

    /** 一整条圆角槽 + 按字节占宽、按比例填充的多段前景；圆角由外层 clip 统一裁出，段间无割裂。 */
    private class PartsDrawable : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clip = Path()
        private var starts = longArrayOf(); private var ends = longArrayOf()
        private var currents = longArrayOf(); private var states = intArrayOf()
        private var completed = false

        fun setData(s: LongArray, e: LongArray, c: LongArray, t: IntArray, done: Boolean) {
            starts = s; ends = e; currents = c; states = t; completed = done
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val r = b.height() / 2f
            paint.color = BG
            canvas.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, paint)
            if (starts.isEmpty()) return

            clip.reset()
            clip.addRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)

            val lengths = LongArray(starts.size) { i -> if (ends[i] >= starts[i]) ends[i] - starts[i] + 1 else 0 }
            val total = lengths.sum().toDouble()
            if (completed) {
                paint.color = COLOR_DONE
                canvas.drawRect(b, paint)
            } else if (total > 0) {
                var consumed = 0.0
                val span = b.width().toDouble()
                var runLeft = 0f
                var runRight = 0f
                var runColor = 0
                fun flush() {
                    if (runRight > runLeft) {
                        paint.color = runColor
                        canvas.drawRect(runLeft, b.top.toFloat(), runRight, b.bottom.toFloat(), paint)
                    }
                }
                for (i in starts.indices) {
                    val left = b.left + (span * consumed / total).toFloat()
                    consumed += lengths[i]
                    val right = b.left + (span * consumed / total).toFloat()
                    val len = lengths[i]
                    val fraction = if (completed || states[i] == STATUS_DONE) 1f
                                   else if (len > 0) ((currents[i] - starts[i]).toFloat() / len).coerceIn(0f, 1f)
                                   else 0f
                    val color = when (states[i]) {
                        STATUS_CONNECTING -> COLOR_CONNECTING
                        STATUS_RUNNING -> COLOR_RUNNING
                        STATUS_DONE -> COLOR_DONE
                        STATUS_FAILED -> COLOR_FAILED
                        else -> COLOR_DONE
                    }
                    val filled = left + (right - left) * fraction
                    if (filled <= left) continue
                    if (color == runColor && left <= runRight) {
                        runRight = maxOf(runRight, filled)
                    } else {
                        flush()
                        runLeft = left
                        runRight = filled
                        runColor = color
                    }
                }
                flush()
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        private companion object {
            const val STATUS_CONNECTING = 1
            const val STATUS_RUNNING = 2
            const val STATUS_DONE = 3
            const val STATUS_FAILED = 4
            val BG = Color.argb(38, 128, 128, 128)
            val COLOR_CONNECTING = Color.rgb(255, 193, 7)
            val COLOR_RUNNING = Color.rgb(33, 150, 243)
            val COLOR_DONE = Color.rgb(76, 175, 80)
            val COLOR_FAILED = Color.rgb(244, 67, 54)
        }
    }
}