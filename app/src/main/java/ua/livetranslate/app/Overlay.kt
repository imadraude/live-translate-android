package ua.livetranslate.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.StaticLayout
import android.view.*
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

class Overlay(private val context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val dp get() = context.resources.displayMetrics.density
    private fun px(n: Int) = (n * dp).roundToInt()

    private fun makeBackground(color: Int, radius: Int, strokeColor: Int = Color.TRANSPARENT) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = px(radius).toFloat()
            if (strokeColor != Color.TRANSPARENT) setStroke(px(1).coerceAtLeast(1), strokeColor)
        }

    @Suppress("DEPRECATION")
    private fun safeArea(): Rect {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = wm.currentWindowMetrics
            val b = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            return Rect(insets.left, insets.top, (b.width() - insets.right).coerceAtLeast(insets.left + 1),
                (b.height() - insets.bottom).coerceAtLeast(insets.top + 1))
        }
        val size = android.graphics.Point()
        wm.defaultDisplay.getSize(size)
        return Rect(0, 0, size.x, size.y)
    }

    private fun subtitleWidth(area: Rect) = minOf(px(620), (area.width() * .87f).toInt()).coerceAtLeast(1)

    @SuppressLint("ClickableViewAccessibility", "RtlHardcoded")
    private inner class Panel(val button: Boolean) {
        val bg = makeBackground(
            color = if (button) Color.rgb(101, 240, 198) else Color.argb(200, 5, 12, 16),
            radius = if (button) 26 else 14,
            strokeColor = if (button) Color.argb(40, 255, 255, 255) else Color.argb(38, 113, 234, 195)
        )
        val view = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(px(14), px(8), px(14), px(8))
            background = bg
            if (button) {
                textSize = 20f
                setTextColor(Color.rgb(11, 32, 34))
                setOnClickListener { context.command(TOGGLE) }
                setOnLongClickListener {
                    runCatching {
                        context.startActivity(
                            Intent(context, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    }
                    true
                }
            }
        }
        val params = run {
            val area = safeArea()
            val w = if (button) px(52) else subtitleWidth(area)
            WindowManager.LayoutParams(
                w,
                if (button) px(52) else WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = if (button) area.right - px(68) else area.left + (area.width() - w) / 2
                y = area.top + (area.height() * if (button) .36 else .66).toInt()
            }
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
                            val area = safeArea()
                            val maxX = maxOf(area.left, area.right - v.width)
                            val maxY = maxOf(area.top, area.bottom - v.height)
                            params.x = x.toInt().coerceIn(area.left, maxX)
                            params.y = y.toInt().coerceIn(area.top, maxY)
                            if (v.isAttachedToWindow) runCatching { wm.updateViewLayout(v, params) }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val wasDragged = dragged
                        dragged = false
                        if (button) {
                            if (wasDragged) v.isPressed = false
                            return@setOnTouchListener wasDragged
                        }
                        return@setOnTouchListener true
                    }
                }
                if (button) {
                    if (dragged) v.isPressed = false
                    dragged
                } else true
            }
        }

        fun clampTo(area: Rect) {
            if (!button) params.width = subtitleWidth(area)
            val viewW = if (view.width > 0) view.width else params.width
            val viewH = if (view.height > 0) view.height else if (button) params.height else px(48)
            params.x = params.x.coerceIn(area.left, maxOf(area.left, area.right - viewW))
            params.y = params.y.coerceIn(area.top, maxOf(area.top, area.bottom - viewH))
            if (view.isAttachedToWindow) runCatching { wm.updateViewLayout(view, params) }
        }

        fun visible(show: Boolean) {
            if (show && view.parent == null) runCatching { wm.addView(view, params) }
            if (!show && view.parent != null) runCatching { wm.removeViewImmediate(view) }
        }
    }

    private var button: Panel? = null
    private var subtitle: Panel? = null
    private var lastArea: Rect? = null
    private var lastButtonPaused: Boolean? = null
    private var lastFont = Float.NaN
    private var lastAlpha = -1
    private var lastCaption = ""
    private var lastSubWidth = -1

    fun onBoundsChanged() {
        val area = safeArea()
        if (area == lastArea) return
        lastArea = area
        button?.clampTo(area)
        subtitle?.clampTo(area)
        lastSubWidth = -1
        render(checkPermission = true)
    }

    fun render(checkPermission: Boolean = false) {
        val s = context.app.status.value
        val o = context.app.options.value
        if (!s.active) return close()
        val hasViews = button?.view?.parent != null || subtitle?.view?.parent != null
        if ((checkPermission || !hasViews) && !Settings.canDrawOverlays(context)) return close()
        if (lastArea == null) lastArea = safeArea()

        val b = button ?: Panel(true).also { button = it }
        if (lastButtonPaused != s.paused) {
            b.view.text = if (s.paused) "▶" else "Ⅱ"
            b.view.contentDescription = context.getString(
                if (s.paused) R.string.action_resume else R.string.action_pause
            )
            lastButtonPaused = s.paused
        }
        b.visible(o.bubble)

        val c = subtitle ?: Panel(false).also { subtitle = it }
        val trimmed = s.caption.trim()
        if (o.captions && trimmed.isNotEmpty()) {
            val alpha = (o.opacity * 255).roundToInt().coerceIn(0, 255)
            if (alpha != lastAlpha) {
                c.bg.setColor(Color.argb(alpha, 5, 12, 16))
                lastAlpha = alpha
            }
            val fontChanged = o.font != lastFont
            if (fontChanged) {
                c.view.textSize = o.font
                lastFont = o.font
            }
            if (trimmed != lastCaption || fontChanged || c.params.width != lastSubWidth) {
                val contentWidth = (c.params.width - c.view.paddingLeft - c.view.paddingRight).coerceAtLeast(1)
                val layout = StaticLayout.Builder.obtain(trimmed, 0, trimmed.length, c.view.paint, contentWidth).build()
                val display = if (layout.lineCount > 3) {
                    trimmed.substring(layout.getLineStart(layout.lineCount - 3))
                } else trimmed
                c.view.text = display
                lastCaption = trimmed
                lastSubWidth = c.params.width
            }
            c.visible(true)
        } else {
            lastCaption = ""
            c.visible(false)
        }
    }

    fun close() {
        button?.visible(false)
        subtitle?.visible(false)
        button = null
        subtitle = null
        lastArea = null
        lastButtonPaused = null
        lastFont = Float.NaN
        lastAlpha = -1
        lastCaption = ""
        lastSubWidth = -1
    }
}
