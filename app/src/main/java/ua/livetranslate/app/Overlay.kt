package ua.livetranslate.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.*
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

class Overlay(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val dp get() = context.resources.displayMetrics.density
    private fun px(n: Int) = (n * dp).roundToInt()
    private fun background(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = px(radius).toFloat()
    }

    @Suppress("DEPRECATION")
    private fun bounds(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            return b.width() to b.height()
        }
        val size = android.graphics.Point()
        wm.defaultDisplay.getSize(size)
        return size.x to size.y
    }

    @SuppressLint("ClickableViewAccessibility", "RtlHardcoded")
    private inner class Panel(val button: Boolean) {
        val view = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(px(12), px(6), px(12), px(6))
            if (button) {
                textSize = 20f
                setTextColor(Color.rgb(11,32,34))
                background = background(Color.rgb(101,240,198), 26)
                setOnClickListener { context.command(TOGGLE) }
                setOnLongClickListener { context.openApp().send(); true }
            }
        }
        val params = WindowManager.LayoutParams(
            if (button) px(52) else minOf(px(620), (bounds().first * .87f).toInt()),
            if (button) px(52) else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = if (button) bounds().first - px(68) else (bounds().first - width) / 2
            y = (bounds().second * if (button) .36 else .66).toInt()
        }

        init {
            var dx = 0f
            var dy = 0f
            var dragged = false
            val slop = ViewConfiguration.get(context).scaledTouchSlop
            view.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dx = event.rawX - params.x
                        dy = event.rawY - params.y
                        dragged = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val x = event.rawX - dx
                        val y = event.rawY - dy
                        if (dragged || abs(x - params.x) > slop || abs(y - params.y) > slop) {
                            dragged = true
                            v.cancelLongPress()
                            val (w, h) = bounds()
                            params.x = x.toInt().coerceIn(0, maxOf(0, w - v.width))
                            params.y = y.toInt().coerceIn(0, maxOf(0, h - v.height))
                            if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, params) }
                        }
                    }
                }
                if (button) {
                    if (dragged) v.isPressed = false
                    dragged
                } else true
            }
        }

        fun visible(show: Boolean) {
            if (show && view.parent == null) runCatching { wm.addView(view, params) }
            if (!show && view.parent != null) runCatching { wm.removeViewImmediate(view) }
        }
    }

    private var button: Panel? = null
    private var subtitle: Panel? = null

    fun render() {
        val s = context.app.status.value
        val o = context.app.options.value
        if (!s.active || !Settings.canDrawOverlays(context)) return close()
        val b = button ?: Panel(true).also { button = it }
        b.view.text = if (s.paused) "▶" else "Ⅱ"
        b.view.contentDescription = if (s.paused) "Продовжити" else "Пауза"
        b.visible(o.bubble)
        val c = subtitle ?: Panel(false).also { subtitle = it }
        if (o.captions && s.caption.isNotBlank()) {
            c.view.apply {
                textSize = o.font
                background = background(Color.argb((o.opacity * 255).toInt(), 5, 12, 16), 14)
                text = s.caption.trim()
                val layout = android.text.StaticLayout.Builder.obtain(text, 0, text.length,
                    paint, (c.params.width - paddingLeft - paddingRight).coerceAtLeast(1)).build()
                if (layout.lineCount > 3) text = text.subSequence(layout.getLineStart(layout.lineCount - 3), text.length)
            }
            c.visible(true)
        } else c.visible(false)
    }

    fun close() {
        button?.visible(false)
        subtitle?.visible(false)
        button = null
        subtitle = null
    }
}
