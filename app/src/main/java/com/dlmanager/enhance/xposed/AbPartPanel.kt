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
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * 任务详情页的多线程分段进度面板。
 *
 * 承载组件用宿主的 miuix 进度条（`miuix.androidbasewidget.widget.ProgressBar`，反射创建，
 * 因为模块编译期没有宿主类；取不到时回退系统 ProgressBar），视觉跟随 miuix/AB：
 *   一整条圆角槽，段内按字节数占宽、按已下载比例填充，颜色 = 连接中黄 / 下载中蓝 / 已完成绿 / 失败红。
 * 粗细用 miuix 默认 6dp。
 *
 * 暂停后未完成段状态会变成 Idle(0)，但已下载量仍在 —— 仍按 current 比例显示，不再整段消失。
 * 数据来自 provider 的分段快照（content://downloads 的 parts 调用），UI 进程不直接读文件。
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
                    val result = runCatching {
                        context.contentResolver.call(
                            Uri.parse("content://downloads"),
                            "com.dlmanager.enhance.abdm.settings.v1", "parts",
                            Bundle().apply { putLong("host_id", id) }
                        )
                    }.onFailure { Trace.log("part panel read failed", it) }.getOrNull()
                    handler.post {
                        inFlight = false
                        if (gen == generation && id == hostId && isAttachedToWindow) update(result)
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

    private fun update(b: Bundle?) {
        if (b?.getBoolean("found") != true) { visibility = GONE; return }
        val starts = b.getLongArray("starts") ?: longArrayOf()
        val ends = b.getLongArray("ends") ?: longArrayOf()
        val currents = b.getLongArray("currents") ?: longArrayOf()
        val statuses = b.getIntArray("statuses") ?: intArrayOf()
        if (starts.size != ends.size || starts.size != currents.size || starts.size != statuses.size) {
            visibility = GONE; return
        }
        visibility = VISIBLE
        b.getString("display_name")?.let { displayName ->
            val activity = context as? android.app.Activity
            val titleId = resources.getIdentifier("task_name", "id", context.packageName)
            activity?.findViewById<TextView>(titleId)?.text = displayName
        }
        val completed = b.getBoolean("completed")
        label.text = "线程：${b.getInt("active")} 活跃 / ${b.getInt("configured")} 设置 · ${starts.size} 分段"
        partsDrawable.setData(starts, ends, currents, statuses, completed)
        (bar as? ProgressBar)?.invalidate()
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
            // 整条背景槽（miuix secondaryContainer 近似色）
            paint.color = BG
            canvas.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, paint)
            if (starts.isEmpty()) return

            // 用整条圆角裁剪，段内画直角即可，首尾自然成圆角、段间无缺口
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
                for (i in starts.indices) {
                    val left = b.left + (span * consumed / total).toFloat()
                    consumed += lengths[i]
                    val right = b.left + (span * consumed / total).toFloat()
                    val len = lengths[i]
                    // 比例只由已下载量决定，状态只决定颜色：暂停(Idle=0)也照常按比例显示，不再消失
                    val fraction = if (completed || states[i] == STATUS_DONE) 1f
                                   else if (len > 0) ((currents[i] - starts[i]).toFloat() / len).coerceIn(0f, 1f)
                                   else 0f
                    paint.color = when (states[i]) {
                        STATUS_CONNECTING -> COLOR_CONNECTING
                        STATUS_RUNNING, 0 -> COLOR_RUNNING
                        STATUS_DONE -> COLOR_DONE
                        STATUS_FAILED -> COLOR_FAILED
                        else -> COLOR_RUNNING
                    }
                    val filled = left + (right - left) * fraction
                    if (filled > left + 0.5f) canvas.drawRect(left, b.top.toFloat(), filled, b.bottom.toFloat(), paint)
                }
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