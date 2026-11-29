package com.dlmanager.enhance.xposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

/** Android View adaptation of AB Android ProgressDownloadPage.RenderParts/RenderPart.
 * The provider sends live RangedPart values; the UI process never opens the provider's files.
 */
class AbPartPanel(context: Context) : LinearLayout(context) {
    private val handler = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.ForkJoinPool.commonPool()
    private var hostId = -1L
    private var generation = 0
    private var inFlight = false
    private val label = TextView(context)
    private val bar = PartBar(context)
    private val density = resources.displayMetrics.density
    private val tick = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || hostId < 0) return
            if (!inFlight) {
                inFlight = true
                val id = hostId
                val gen = generation
                worker.execute {
                    val result = runCatching {
                        context.contentResolver.call(Uri.parse("content://downloads"),
                            "com.dlmanager.enhance.abdm.settings.v1", "parts",
                            Bundle().apply { putLong("host_id", id) })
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
        label.textSize = 13f
        label.setTextColor(Color.GRAY)
        addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, (5 * density).toInt()).apply { topMargin = (8 * density).toInt() })
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            leftMargin = (16 * density).toInt(); rightMargin = (16 * density).toInt()
        }
    }
    fun bind(id: Long) {
        if (hostId == id) return
        hostId = id; generation++; visibility = GONE
        handler.removeCallbacks(tick)
        if (isAttachedToWindow) handler.post(tick)
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); handler.removeCallbacks(tick); handler.post(tick) }
    override fun onDetachedFromWindow() { handler.removeCallbacks(tick); generation++; super.onDetachedFromWindow() }
    private fun update(b: Bundle?) {
        if (b?.getBoolean("found") != true) { visibility = GONE; return }
        val starts = b.getLongArray("starts") ?: longArrayOf()
        val ends = b.getLongArray("ends") ?: longArrayOf()
        val currents = b.getLongArray("currents") ?: longArrayOf()
        val statuses = b.getIntArray("statuses") ?: intArrayOf()
        if (starts.size != ends.size || starts.size != currents.size || starts.size != statuses.size) { visibility = GONE; return }
        visibility = VISIBLE
        b.getString("display_name")?.let { displayName ->
            val activity = context as? android.app.Activity
            val titleId = resources.getIdentifier("task_name", "id", context.packageName)
            activity?.findViewById<TextView>(titleId)?.text = displayName
        }
        label.text = "线程：${b.getInt("active")} 活跃 / ${b.getInt("configured")} 设置 · ${starts.size} 分段"
        bar.setParts(starts, ends, currents, statuses, b.getBoolean("completed"))
    }
    private class PartBar(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var starts = longArrayOf(); private var ends = longArrayOf(); private var currents = longArrayOf(); private var states = intArrayOf()
        private var completed = false
        fun setParts(s: LongArray, e: LongArray, c: LongArray, t: IntArray, done: Boolean) { starts=s; ends=e; currents=c; states=t; completed=done; invalidate() }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val radius = height / 2f
            paint.color = Color.argb(35, 100, 100, 100)
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, paint)
            canvas.save(); val path = android.graphics.Path().apply { addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, android.graphics.Path.Direction.CW) }; canvas.clipPath(path)
            val lengths = starts.indices.map { i -> if (ends[i] >= starts[i]) (ends[i] - starts[i] + 1).toDouble() else 0.0 }
            val total = lengths.sum()
            if (completed) {
                paint.color = Color.rgb(55, 148, 224)
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            } else if (total > 0) {
                var consumed = 0.0
                for (i in starts.indices) {
                    val left = kotlin.math.round(width * consumed / total).toFloat()
                    consumed += lengths[i]
                    val right = kotlin.math.round(width * consumed / total).toFloat()
                    val fraction = if (states[i] == 3) 1.0 else if (lengths[i] > 0) ((currents[i] - starts[i]) / lengths[i]).coerceIn(0.0, 1.0) else 0.0
                    paint.color = when (states[i]) { 4 -> Color.rgb(210, 66, 66); 3 -> Color.rgb(55, 148, 224); 2 -> Color.rgb(77, 177, 100); 1 -> Color.rgb(229, 171, 52); else -> Color.argb(45, 55, 148, 224) }
                    val filledRight = if (fraction >= 1.0) right else left + (right - left) * fraction.toFloat()
                    canvas.drawRect(left, 0f, filledRight, height.toFloat(), paint)
                }
            }
            canvas.restore()
        }
    }
}