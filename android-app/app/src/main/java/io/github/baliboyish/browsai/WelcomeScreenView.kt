package io.github.baliboyish.browsai

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Native landing screen based on the supplied Wabi Liquid Glass prototype. */
internal class WelcomeScreenView(
    context: Context,
    version: String,
    private val onEnter: () -> Unit,
    private val onQuickPair: () -> Unit,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val badges = mutableListOf<TextView>()
    private lateinit var backdropView: AuroraBackdrop
    private lateinit var liquidOrbView: LiquidOrbView
    private var orbitAnimator: ValueAnimator? = null
    private val badgeLabels = listOf(
        "12 MCP Tools", "OAuth 2.0", "PKCE S256", "tsnet", "LAN Blocked",
        "PII Redacted", "0% Accessibility", "Go + Kotlin", "Public Funnel", "Tailnet Only",
    )

    init {
        clipChildren = true
        clipToPadding = true
        setBackgroundColor(Color.rgb(5, 7, 6))
        backdropView = AuroraBackdrop(context)
        addView(backdropView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val orbit = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(orbit, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        badgeLabels.forEach { label ->
            val badge = TextView(context).apply {
                text = label
                textSize = 10.5f
                typeface = Typeface.create("monospace", Typeface.NORMAL)
                setTextColor(Color.rgb(220, 229, 224))
                setPadding(dp(11), dp(5), dp(11), dp(5))
                background = rounded(Color.argb(222, 16, 20, 19), Color.argb(40, 255, 255, 255), dp(24).toFloat())
                elevation = dp(5).toFloat()
                isClickable = false
            }
            badges += badge
            orbit.addView(badge, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(12), dp(20), dp(24))
        }
        addView(content, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = aibrowsWordmark(dp(2))
            textSize = 21f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            letterSpacing = -0.03f
        }
        header.addView(title)
        val versionChip = TextView(context).apply {
            text = "v$version"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(203, 213, 225))
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = rounded(Color.argb(35, 255, 255, 255), Color.argb(36, 255, 255, 255), dp(16).toFloat())
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.leftMargin = dp(8)
            header.addView(this, lp)
        }
        val spacer = View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
        header.addView(spacer)
        val signIn = TextView(context).apply {
            text = "●  SIGN IN"
            textSize = 10.5f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setTextColor(Color.rgb(253, 211, 77))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(Color.argb(190, 69, 35, 4), Color.argb(120, 217, 119, 6), dp(20).toFloat())
            isClickable = true
            isFocusable = true
            contentDescription = "Sign in to Tailscale and pair an AI agent"
            setOnClickListener { onQuickPair() }
        }
        header.addView(signIn)
        val tuning = TextView(context).apply {
            text = "☷"
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(203, 213, 225))
            background = rounded(Color.argb(150, 18, 21, 20), Color.argb(45, 255, 255, 255), dp(24).toFloat())
            val lp = LinearLayout.LayoutParams(dp(34), dp(34))
            lp.leftMargin = dp(7)
            header.addView(this, lp)
            contentDescription = null
            isClickable = false
            isFocusable = false
        }
        content.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val intro = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val packageLabel = TextView(context).apply {
            text = "io.github.baliboyish.browsai"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.14f
            setTextColor(Color.rgb(52, 211, 153))
            gravity = Gravity.CENTER
        }
        intro.addView(packageLabel)
        val heading = TextView(context).apply {
            text = "Stillness inside the bridge."
            textSize = 28f
            typeface = Typeface.create("serif", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        intro.addView(heading)
        val subtitle = TextView(context).apply {
            text = "No Accessibility Sandbox · Isolated WebView + MCP Traffic Sandbox"
            textSize = 12f
            setTextColor(Color.rgb(203, 213, 225))
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), 0)
        }
        intro.addView(subtitle)
        content.addView(intro, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(26)
        })

        val center = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        liquidOrbView = LiquidOrbView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(224), dp(224))
            contentDescription = "Liquid glass Aibrows lens. Tap or swipe up to enter."
            isFocusable = true
            setOnTouchListener(OrbTouchListener(context, this, onEnter))
            setOnClickListener { onEnter() }
        }
        center.addView(liquidOrbView)
        val hint = TextView(context).apply {
            text = "Drag lens to refract · Swipe up or tap to enter"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(148, 163, 184))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        center.addView(hint)
        content.addView(center, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(12)
            bottomMargin = dp(8)
        })

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val enter = Button(context).apply {
            text = "Enter App   →"
            textSize = 14.5f
            isAllCaps = false
            setTextColor(Color.rgb(4, 25, 12))
            setTypeface(null, Typeface.BOLD)
            background = rounded(Color.rgb(34, 197, 94), Color.rgb(52, 211, 153), dp(18).toFloat())
            minHeight = dp(52)
            setOnClickListener { onEnter() }
            contentDescription = "Enter Aibrows"
        }
        actions.addView(enter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val quickPair = Button(context).apply {
            text = "Quick Pair (OAuth 2.0 + PKCE S256)"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.rgb(253, 211, 77))
            background = rounded(Color.argb(125, 18, 21, 20), Color.argb(80, 217, 119, 6), dp(18).toFloat())
            minHeight = dp(46)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = dp(10)
            actions.addView(this, lp)
            setOnClickListener { onQuickPair() }
        }
        content.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        post { positionBadges() }
        orbitAnimator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 24_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { animator -> positionBadges(animator.animatedValue as Float) }
            start()
        }
    }

    fun setAnimationsRunning(running: Boolean) {
        if (running) {
            if (orbitAnimator?.isRunning != true) orbitAnimator?.start()
            backdropView.setAnimationRunning(true)
            liquidOrbView.setAnimationRunning(true)
        } else {
            orbitAnimator?.cancel()
            backdropView.setAnimationRunning(false)
            liquidOrbView.setAnimationRunning(false)
        }
    }

    override fun onDetachedFromWindow() {
        setAnimationsRunning(false)
        orbitAnimator = null
        super.onDetachedFromWindow()
    }

    private fun positionBadges(angle: Float = 0f) {
        val centerX = width / 2f
        val centerY = height / 2f
        if (width == 0 || height == 0) return
        badges.forEachIndexed { i, badge ->
            val a = angle + (i.toFloat() / badges.size) * (2f * PI.toFloat())
            val radius = dp(if (i % 2 == 0) 128 else 168).toFloat()
            badge.translationX = centerX + cos(a) * radius - badge.width / 2f
            badge.translationY = centerY + sin(a) * radius * 0.78f - badge.height / 2f
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()

    private fun aibrowsWordmark(shiftPx: Int): CharSequence {
        val sb = SpannableStringBuilder("Aibrows")
        sb.setSpan(
            object : MetricAffectingSpan() {
                override fun updateDrawState(tp: TextPaint) {
                    tp.baselineShift -= shiftPx
                    tp.textSkewX = -0.12f
                    tp.color = Color.rgb(52, 211, 153)
                }

                override fun updateMeasureState(tp: TextPaint) {
                    tp.baselineShift -= shiftPx
                    tp.textSkewX = -0.12f
                }
            },
            5,
            6,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return sb
    }

    private fun rounded(fill: Int, stroke: Int, radius: Float) = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        setColor(fill)
        setStroke(dp(1), stroke)
        cornerRadius = radius
    }

    private class AuroraBackdrop(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var phase = 0f
        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 18_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }

        fun setAnimationRunning(running: Boolean) {
            if (running && !animator.isRunning) animator.start()
            if (!running) animator.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.rgb(11, 13, 12))
            val w = width.toFloat()
            val h = height.toFloat()
            val radius = maxOf(w, h) * 0.55f
            val blobs = listOf(
                Triple(w * (0.30f + 0.14f * sin(phase * 6.28f)), h * 0.37f, 0x3822C55E),
                Triple(w * (0.75f + 0.12f * cos(phase * 5.4f)), h * 0.72f, 0x2B10B981),
                Triple(w * 0.54f, h * (0.25f + 0.12f * sin(phase * 4.8f)), 0x28D97706),
            )
            blobs.forEach { (x, y, color) ->
                paint.shader = RadialGradient(x, y, radius, Color.valueOf(color.toInt()).toArgb(), Color.TRANSPARENT, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, w, h, paint)
            }
            paint.shader = null
            animator.let { if (it.isRunning && visibility == VISIBLE) postInvalidateOnAnimation() }
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }
    }

    private class LiquidOrbView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * density }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f * density }
        private val path = Path()
        private var phase = 0f
        private val animator = ValueAnimator.ofFloat(0f, (2 * PI).toFloat()).apply {
            duration = 7_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }

        fun setAnimationRunning(running: Boolean) {
            if (running && !animator.isRunning) animator.start()
            if (!running) animator.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val size = min(width, height).toFloat()
            val cx = width / 2f
            val cy = height / 2f
            val r = size * 0.43f
            path.reset()
            val points = 72
            for (i in 0..points) {
                val a = 2.0 * PI * i / points
                val wobble = 1f + 0.015f * sin(3.0 * a + phase).toFloat() + 0.008f * cos(2.0 * a - phase * 0.7f).toFloat()
                val x = cx + cos(a).toFloat() * r * wobble
                val y = cy + sin(a).toFloat() * r * wobble
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            fill.color = Color.WHITE
            fill.setShadowLayer(28f * density, 0f, 10f * density, 0x7722C55E)
            canvas.drawPath(path, fill)
            fill.clearShadowLayer()
            val save = canvas.save()
            canvas.clipPath(path)
            fill.shader = RadialGradient(cx - r * 0.34f, cy - r * 0.42f, r * 1.5f,
                intArrayOf(0x55FFFFFF, 0x1134D399, 0x2222C55E, 0x0010B981),
                floatArrayOf(0f, 0.38f, 0.72f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRect(cx - r, cy - r, cx + r, cy + r, fill)
            fill.shader = RadialGradient(cx + r * 0.45f, cy + r * 0.48f, r * 0.95f,
                intArrayOf(0x6634D399, 0x0022C55E), null, Shader.TileMode.CLAMP)
            canvas.drawRect(cx - r, cy - r, cx + r, cy + r, fill)
            fill.shader = null
            val rect = RectF(cx - r * 0.84f, cy - r * 0.84f, cx + r * 0.84f, cy + r * 0.84f)
            ring.shader = SweepGradient(cx, cy, intArrayOf(0x00FFFFFF, 0x55FFFFFF, 0x0034D399, 0x9934D399.toInt(), 0x00F59E0B, 0x00FFFFFF), null)
            canvas.save()
            canvas.rotate(Math.toDegrees(phase.toDouble()).toFloat(), cx, cy)
            canvas.drawArc(rect, 0f, 360f, false, ring)
            canvas.restore()
            ring.shader = null
            canvas.restoreToCount(save)

            rim.shader = SweepGradient(cx, cy, intArrayOf(0x66FFFFFF, 0x5534D399, 0x8874DE80.toInt(), 0x44F59E0B, 0x66FFFFFF), null)
            canvas.drawPath(path, rim)
            rim.shader = null

            // Minimal eye/lens mark from the supplied SVG.
            val logo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * density; color = 0xAAFFFFFF.toInt() }
            canvas.drawCircle(cx, cy, r * 0.42f, logo)
            val eye = Path().apply {
                moveTo(cx - r * 0.42f, cy)
                cubicTo(cx - r * 0.18f, cy - r * 0.25f, cx + r * 0.18f, cy - r * 0.25f, cx + r * 0.42f, cy)
                cubicTo(cx + r * 0.18f, cy + r * 0.25f, cx - r * 0.18f, cy + r * 0.25f, cx - r * 0.42f, cy)
            }
            logo.color = 0xFF34D399.toInt()
            logo.strokeWidth = 2f * density
            canvas.drawPath(eye, logo)
            // Subtle raised eyebrow arc above the lens (Aibrows signature).
            val brow = Path().apply {
                moveTo(cx - r * 0.28f, cy - r * 0.27f)
                cubicTo(cx - r * 0.06f, cy - r * 0.44f, cx + r * 0.20f, cy - r * 0.45f, cx + r * 0.36f, cy - r * 0.29f)
            }
            logo.style = Paint.Style.STROKE
            logo.strokeCap = Paint.Cap.ROUND
            logo.color = 0xCC38BDF8.toInt()
            logo.strokeWidth = 2.0f * density
            canvas.drawPath(brow, logo)

            logo.style = Paint.Style.FILL
            logo.color = 0xFF22C55E.toInt()
            canvas.drawCircle(cx, cy, r * 0.118f, logo)
            logo.color = Color.WHITE
            canvas.drawCircle(cx + r * 0.036f, cy - r * 0.036f, r * 0.037f, logo)
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }
    }

    private class OrbTouchListener(
        context: Context,
        private val orb: View,
        private val onEnter: () -> Unit,
    ) : View.OnTouchListener {
        private val density = context.resources.displayMetrics.density
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var startX = 0f
        private var startY = 0f

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startX).coerceIn(-24f, 24f)
                    val dy = (event.rawY - startY).coerceIn(-24f, 24f)
                    orb.translationX = dx
                    orb.translationY = dy
                    orb.rotationY = dx * 0.18f
                    orb.rotationX = -dy * 0.18f
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val dy = startY - event.rawY
                    val moved = kotlin.math.hypot(event.rawX - startX, event.rawY - startY)
                    orb.animate().translationX(0f).translationY(0f).rotationX(0f).rotationY(0f).setDuration(220).start()
                    if (dy > 68f * density || moved < touchSlop) onEnter()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    orb.animate().translationX(0f).translationY(0f).rotationX(0f).rotationY(0f).setDuration(220).start()
                    return true
                }
            }
            return false
        }
    }
}
