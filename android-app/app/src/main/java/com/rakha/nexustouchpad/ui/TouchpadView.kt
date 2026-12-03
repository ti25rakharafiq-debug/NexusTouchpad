package com.rakha.nexustouchpad.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onMouse: ((buttons: Int, dx: Int, dy: Int, wheelY: Int, wheelX: Int) -> Unit)? = null
    var onZoom: ((delta: Int) -> Unit)? = null
    var sensitivity = 1.6f
    var scrollSpeed = 1.2f

    private enum class TwoFinger { UNDECIDED, SCROLL, PINCH }
    private class Ripple(val x: Float, val y: Float, val start: Long)

    private val density = resources.displayMetrics.density
    private val moveSlop = 6f * density
    private val scrollSlop = 8f * density
    private val pinchSlop = 24f * density
    private val zoomStep = 32f * density
    private val doubleTapSlop = 56f * density

    private var heldButtons = 0
    private var dragButtons = 0
    private val buttons get() = heldButtons or dragButtons

    private var accX = 0f
    private var accY = 0f
    private var accWheelY = 0f
    private var accWheelX = 0f

    private var activeId = MotionEvent.INVALID_POINTER_ID
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var maxPointers = 0
    private var moved = false
    private var dragCandidate = false
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private var twoMode = TwoFinger.UNDECIDED
    private var startCx = 0f
    private var startCy = 0f
    private var startSpan = 0f
    private var lastCx = 0f
    private var lastCy = 0f
    private var zoomAnchor = 0f

    private var ticking = false
    private val ticker = object : Runnable {
        override fun run() {
            if (!ticking) return
            flush()
            postDelayed(this, FRAME_MS)
        }
    }

    private val fingers = ArrayList<PointF>()
    private val ripples = ArrayList<Ripple>()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FF7A59")
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF7A59")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    init {
        isHapticFeedbackEnabled = true
    }

    fun setButton(mask: Int, pressed: Boolean) {
        val next = if (pressed) heldButtons or mask else heldButtons and mask.inv()
        if (next == heldButtons) return
        drain()
        heldButtons = next
        send()
    }

    fun releaseAll() {
        stopTicker()
        resetAccumulators()
        val wasPressed = buttons != 0
        heldButtons = 0
        dragButtons = 0
        dragCandidate = false
        lastTapTime = 0L
        maxPointers = IGNORE
        fingers.clear()
        if (wasPressed) send()
        invalidate()
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestUnbufferedDispatch(event)
                parent?.requestDisallowInterceptTouchEvent(true)
                onFirstDown(event)
                addRipple(event, 0)
                startTicker()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                addRipple(event, event.actionIndex)
                if (dragButtons == 0) {
                    dragCandidate = false
                    maxPointers = max(maxPointers, event.pointerCount)
                    if (maxPointers == 2) {
                        accX = 0f
                        accY = 0f
                        beginTwoFinger(event)
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragButtons != 0 || maxPointers == 1) {
                    oneFingerMove(event)
                } else if (maxPointers == 2 && event.pointerCount == 2) {
                    twoFingerMove(event)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (dragButtons != 0 && event.getPointerId(event.actionIndex) == activeId) {
                    endDrag()
                    maxPointers = IGNORE
                }
            }
            MotionEvent.ACTION_UP -> {
                onLastUp(event)
                stopTicker()
            }
            MotionEvent.ACTION_CANCEL -> {
                stopTicker()
                resetAccumulators()
                if (dragButtons != 0) endDrag()
                lastTapTime = 0L
            }
        }
        trackFingers(event)
        invalidate()
        return true
    }

    private fun onFirstDown(e: MotionEvent) {
        resetAccumulators()
        activeId = e.getPointerId(0)
        downTime = e.eventTime
        downX = e.x
        downY = e.y
        lastX = e.x
        lastY = e.y
        maxPointers = 1
        moved = false
        twoMode = TwoFinger.UNDECIDED
        dragCandidate = lastTapTime != 0L &&
            e.eventTime - lastTapTime <= DOUBLE_TAP_MS &&
            hypot(e.x - lastTapX, e.y - lastTapY) <= doubleTapSlop
    }

    private fun oneFingerMove(e: MotionEvent) {
        val index = e.findPointerIndex(activeId)
        if (index < 0) return
        val x = e.getX(index)
        val y = e.getY(index)
        if (!moved) {
            if (hypot(x - downX, y - downY) < moveSlop) return
            moved = true
            lastX = x
            lastY = y
            if (dragCandidate) {
                dragButtons = LEFT
                send()
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
            return
        }
        val gain = BASE_GAIN * sensitivity / density
        accX += (x - lastX) * gain
        accY += (y - lastY) * gain
        lastX = x
        lastY = y
    }

    private fun beginTwoFinger(e: MotionEvent) {
        startCx = (e.getX(0) + e.getX(1)) / 2f
        startCy = (e.getY(0) + e.getY(1)) / 2f
        startSpan = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
        lastCx = startCx
        lastCy = startCy
        zoomAnchor = startSpan
    }

    private fun twoFingerMove(e: MotionEvent) {
        val cx = (e.getX(0) + e.getX(1)) / 2f
        val cy = (e.getY(0) + e.getY(1)) / 2f
        val span = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))

        if (twoMode == TwoFinger.UNDECIDED) {
            val travel = hypot(cx - startCx, cy - startCy)
            val spread = abs(span - startSpan)
            if (travel > moveSlop || spread > moveSlop) moved = true
            if (spread > pinchSlop && spread > travel) {
                twoMode = TwoFinger.PINCH
            } else if (travel > scrollSlop && travel >= spread) {
                twoMode = TwoFinger.SCROLL
                moved = true
                lastCx = cx
                lastCy = cy
            }
        }

        when (twoMode) {
            TwoFinger.SCROLL -> {
                val k = scrollSpeed / (SCROLL_STEP_DP * density)
                accWheelY += (cy - lastCy) * k
                accWheelX -= (cx - lastCx) * k
                lastCx = cx
                lastCy = cy
            }
            TwoFinger.PINCH -> {
                while (abs(span - zoomAnchor) >= zoomStep) {
                    val delta = if (span > zoomAnchor) 1 else -1
                    zoomAnchor += delta * zoomStep
                    onZoom?.invoke(delta)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            TwoFinger.UNDECIDED -> Unit
        }
    }

    private fun onLastUp(e: MotionEvent) {
        val duration = e.eventTime - downTime
        drain()
        if (dragButtons != 0) {
            endDrag()
            lastTapTime = 0L
        } else if (maxPointers == 1 && !moved && duration < TAP_MS) {
            click(LEFT)
            lastTapTime = e.eventTime
            lastTapX = e.x
            lastTapY = e.y
        } else {
            if (maxPointers == 2 && !moved && duration < TWO_FINGER_TAP_MS) click(RIGHT)
            lastTapTime = 0L
        }
        resetAccumulators()
    }

    private fun click(mask: Int) {
        onMouse?.invoke(buttons or mask, 0, 0, 0, 0)
        send()
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun endDrag() {
        drain()
        dragButtons = 0
        send()
    }

    private fun send(dx: Int = 0, dy: Int = 0, wheelY: Int = 0, wheelX: Int = 0) {
        onMouse?.invoke(buttons, dx, dy, wheelY, wheelX)
    }

    private fun flush(): Boolean {
        val dx = accX.toInt().coerceIn(-MAX_STEP, MAX_STEP)
        val dy = accY.toInt().coerceIn(-MAX_STEP, MAX_STEP)
        val wy = accWheelY.toInt().coerceIn(-MAX_STEP, MAX_STEP)
        val wx = accWheelX.toInt().coerceIn(-MAX_STEP, MAX_STEP)
        if (dx == 0 && dy == 0 && wy == 0 && wx == 0) return false
        accX -= dx
        accY -= dy
        accWheelY -= wy
        accWheelX -= wx
        send(dx, dy, wy, wx)
        return true
    }

    private fun drain() {
        var guard = 0
        while (guard++ < 32 && flush()) Unit
    }

    private fun resetAccumulators() {
        accX = 0f
        accY = 0f
        accWheelY = 0f
        accWheelX = 0f
    }

    private fun startTicker() {
        removeCallbacks(ticker)
        ticking = true
        postDelayed(ticker, FRAME_MS)
    }

    private fun stopTicker() {
        ticking = false
        removeCallbacks(ticker)
    }

    private fun addRipple(e: MotionEvent, index: Int) {
        ripples.add(Ripple(e.getX(index), e.getY(index), SystemClock.uptimeMillis()))
    }

    private fun trackFingers(e: MotionEvent) {
        fingers.clear()
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) return
        for (i in 0 until e.pointerCount) {
            if (action == MotionEvent.ACTION_POINTER_UP && i == e.actionIndex) continue
            fingers.add(PointF(e.getX(i), e.getY(i)))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        ringPaint.alpha = 160
        for (f in fingers) {
            canvas.drawCircle(f.x, f.y, 30f * density, fillPaint)
            canvas.drawCircle(f.x, f.y, 30f * density, ringPaint)
        }
        val now = SystemClock.uptimeMillis()
        ripples.removeAll { now - it.start >= RIPPLE_MS }
        for (r in ripples) {
            val t = (now - r.start) / RIPPLE_MS.toFloat()
            ringPaint.alpha = (150 * (1f - t)).toInt().coerceIn(0, 255)
            canvas.drawCircle(r.x, r.y, (24f + 40f * t) * density, ringPaint)
        }
        if (ripples.isNotEmpty()) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        releaseAll()
        super.onDetachedFromWindow()
    }

    companion object {
        const val LEFT = 1
        const val RIGHT = 2
        private const val FRAME_MS = 8L
        private const val TAP_MS = 200L
        private const val TWO_FINGER_TAP_MS = 220L
        private const val DOUBLE_TAP_MS = 260L
        private const val RIPPLE_MS = 320L
        private const val BASE_GAIN = 2f
        private const val SCROLL_STEP_DP = 24f
        private const val MAX_STEP = 127
        private const val IGNORE = 99
    }
}
