package com.dashboard.kotlin

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * 系统级物理弹簧横向分页容器（适配 Android 10-17 / 60-144Hz）：
 * - Choreographer 纳秒级 VSYNC 同步驱动临界阻尼弹簧，承接离手速度平滑减速
 * - 起步磁吸停顿区 + 明确的横滑/快甩确认门槛，避免误滑到相邻页
 * - 单次拖拽柔顺限位在相邻页（1 页），形成自然的一页一停顿节奏
 * - 依托 Android 10+ 原生 RenderNode 硬件渲染，无纹理分配掉帧
 */
class SmoothLogPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    companion object {
        const val SCROLL_STATE_IDLE = 0
        const val SCROLL_STATE_DRAGGING = 1
        const val SCROLL_STATE_SETTLING = 2

        // 临界阻尼弹簧固有角频率（dampingRatio = 1.0，保持系统级丝滑减速）
        private const val SPRING_OMEGA = 13.6f
        private const val SETTLE_POS_EPSILON = 0.5f
        private const val SETTLE_VEL_EPSILON = 12f
        private const val MAX_SPRING_SEC = 1.15f

        // 慢拖切页比例门槛（需划过 42% 屏宽才翻页，否则柔和回弹）
        private const val COMMIT_DRAG_FRACTION = 0.42f
    }

    private val density = resources.displayMetrics.density
    private val baseTouchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    // 起滑与切页停顿参数
    private val horizontalSlop = (baseTouchSlop * 0.85f).coerceAtLeast(8f * density)
    private val verticalSlop = (baseTouchSlop * 0.70f).coerceAtLeast(6.5f * density)
    private val detentZonePx = 24f * density
    private val minFlingVelocity = 450f * density
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private val minFlingDistance = 32f * density

    private val choreographer: Choreographer = Choreographer.getInstance()
    private var springActive = false
    private var springStartNanos = 0L
    private var springTargetX = 0f
    private var springX0 = 0f
    private var springV0 = 0f

    private var velocityTracker: VelocityTracker? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var exactScrollX = 0f
    private var dragStartPage = 0
    private var isDragging = false
    private var verticalLocked = false
    private var isTouching = false

    var currentItem: Int = 0
        private set

    var scrollState: Int = SCROLL_STATE_IDLE
        private set

    private var lastReportedIdle = true

    var onPageChanged: ((Int) -> Unit)? = null
    var onIdleStateChanged: ((Boolean) -> Unit)? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!springActive) return
            val elapsedSec = ((frameTimeNanos - springStartNanos) / 1_000_000_000.0)
                .toFloat()
                .coerceAtLeast(0f)

            val b = springV0 + SPRING_OMEGA * springX0
            val decay = exp(-SPRING_OMEGA * elapsedSec)
            val x = (springX0 + b * elapsedSec) * decay
            val v = (b - SPRING_OMEGA * (springX0 + b * elapsedSec)) * decay

            if (elapsedSec >= MAX_SPRING_SEC || (abs(x) <= SETTLE_POS_EPSILON && abs(v) <= SETTLE_VEL_EPSILON)) {
                springActive = false
                applyScrollPosition(springTargetX)
                setScrollState(SCROLL_STATE_IDLE)
                return
            }

            applyScrollPosition(springTargetX + x)
            choreographer.postFrameCallback(this)
        }
    }

    init {
        isFocusable = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        setWillNotDraw(true)
    }

    fun setPages(vararg pages: View) {
        stopSpring()
        isDragging = false
        verticalLocked = false
        isTouching = false
        removeAllViews()
        for (page in pages) {
            (page.parent as? ViewGroup)?.removeView(page)
            addView(page, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        currentItem = if (childCount > 0) currentItem.coerceIn(0, childCount - 1) else 0
        requestLayout()
    }

    fun setCurrentItem(item: Int, smoothScroll: Boolean) {
        if (childCount == 0) {
            currentItem = item.coerceAtLeast(0)
            return
        }
        val target = item.coerceIn(0, childCount - 1)
        val changed = target != currentItem
        currentItem = target
        if (changed) {
            onPageChanged?.invoke(target)
        }
        val pageWidth = width
        if (pageWidth <= 0) return

        val targetX = (target * pageWidth).toFloat()
        if (!smoothScroll || abs(exactScrollX - targetX) < 0.5f) {
            stopSpring()
            isDragging = false
            applyScrollPosition(targetX)
            setScrollState(SCROLL_STATE_IDLE)
        } else {
            startSpringTo(targetX, 0f)
        }
    }

    fun resetIdleState() {
        isTouching = false
        if (isDragging) {
            isDragging = false
            settleAfterDrag(0f)
        } else if (!springActive) {
            setScrollState(SCROLL_STATE_IDLE)
            dispatchIdleState()
        }
    }

    private fun stopSpring() {
        if (springActive) {
            springActive = false
            choreographer.removeFrameCallback(frameCallback)
        }
    }

    private fun startSpringTo(targetX: Float, rawFingerVx: Float) {
        val pageWidth = width.coerceAtLeast(1)
        val x0 = exactScrollX - targetX
        if (abs(x0) <= SETTLE_POS_EPSILON) {
            stopSpring()
            applyScrollPosition(targetX)
            setScrollState(SCROLL_STATE_IDLE)
            return
        }

        val rawScrollV = -rawFingerVx
        val clampedV0 = if (rawScrollV * x0 < 0f) {
            val maxTowardTarget = min(0.62f * SPRING_OMEGA * abs(x0), 3.4f * pageWidth)
            sign(rawScrollV) * min(abs(rawScrollV), maxTowardTarget)
        } else {
            val maxAway = 1.6f * pageWidth
            sign(rawScrollV) * min(abs(rawScrollV), maxAway)
        }

        stopSpring()
        springTargetX = targetX
        springX0 = x0
        springV0 = clampedV0
        springStartNanos = System.nanoTime()
        springActive = true
        setScrollState(SCROLL_STATE_SETTLING)
        choreographer.postFrameCallback(frameCallback)
    }

    private fun applyScrollPosition(posX: Float) {
        exactScrollX = posX
        val targetInt = posX.roundToInt()
        if (scrollX != targetInt) {
            scrollTo(targetInt, 0)
        }
        updatePageVisuals(posX)
    }

    private fun updatePageVisuals(posX: Float) {
        val pageWidth = width
        if (pageWidth <= 0 || childCount == 0) return
        val invWidth = 1f / pageWidth
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val dist = abs(posX * invWidth - i).coerceIn(0f, 1f)
            val targetAlpha = 1f - 0.30f * dist
            if (abs(child.alpha - targetAlpha) > 0.004f) {
                child.alpha = targetAlpha
            }
        }
    }

    private fun setScrollState(newState: Int) {
        if (scrollState != newState) {
            scrollState = newState
        }
        dispatchIdleState()
    }

    private fun dispatchIdleState() {
        val nowIdle = !isTouching && scrollState == SCROLL_STATE_IDLE
        if (nowIdle != lastReportedIdle) {
            lastReportedIdle = nowIdle
            onIdleStateChanged?.invoke(nowIdle)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = getDefaultSize(0, widthMeasureSpec)
        val h = getDefaultSize(0, heightMeasureSpec)
        setMeasuredDimension(w, h)
        if (childCount == 0) return
        val childWSpec = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
        val childHSpec = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            getChildAt(i).measure(childWSpec, childHSpec)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val pageWidth = r - l
        val pageHeight = b - t
        for (i in 0 until childCount) {
            val left = i * pageWidth
            getChildAt(i).layout(left, 0, left + pageWidth, pageHeight)
        }
        if (pageWidth > 0 && !isDragging && !springActive) {
            val clamped = if (childCount > 0) currentItem.coerceIn(0, childCount - 1) else 0
            currentItem = clamped
            applyScrollPosition((clamped * pageWidth).toFloat())
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isTouching = true
                dispatchIdleState()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isTouching = false
                val handled = super.dispatchTouchEvent(ev)
                dispatchIdleState()
                return handled
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (childCount <= 1 || width <= 0) return false
        val action = ev.actionMasked

        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
            isDragging = false
            verticalLocked = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            recycleVelocityTracker()
            return false
        }

        if (action == MotionEvent.ACTION_MOVE) {
            if (isDragging) return true
            if (verticalLocked) return false
        }

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = ev.getPointerId(0)
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                verticalLocked = false
                initOrResetVelocityTracker(ev)

                if (springActive) {
                    stopSpring()
                    dragStartPage = (exactScrollX / width).roundToInt().coerceIn(0, childCount - 1)
                    isDragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    setScrollState(SCROLL_STATE_DRAGGING)
                    return true
                }
                dragStartPage = currentItem
                isDragging = false
            }

            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = ev.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return false
                val x = ev.getX(pointerIndex)
                val y = ev.getY(pointerIndex)
                val dx = x - downX
                val dy = y - downY
                val absDx = abs(dx)
                val absDy = abs(dy)

                val curChild = getChildAt(currentItem)
                val canChildScrollV = curChild != null && dy != 0f &&
                    curChild.canScrollVertically(if (dy > 0f) -1 else 1)

                val angleFactor = if (canChildScrollV) 1.25f else 1.0f
                if (absDx > horizontalSlop && absDx > absDy * angleFactor) {
                    isDragging = true
                    dragStartPage = currentItem
                    lastX = x
                    parent?.requestDisallowInterceptTouchEvent(true)
                    setScrollState(SCROLL_STATE_DRAGGING)
                    velocityTracker?.addMovement(ev)
                    return true
                }

                if (absDy > verticalSlop && absDy > absDx * 1.15f) {
                    verticalLocked = true
                    return false
                }
                velocityTracker?.addMovement(ev)
            }

            MotionEvent.ACTION_POINTER_UP -> onSecondaryPointerUp(ev)
        }

        return isDragging
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (childCount <= 1 || width <= 0) return false
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(ev)

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (springActive) {
                    stopSpring()
                    dragStartPage = (exactScrollX / width).roundToInt().coerceIn(0, childCount - 1)
                    isDragging = true
                    setScrollState(SCROLL_STATE_DRAGGING)
                } else {
                    dragStartPage = currentItem
                }
                activePointerId = ev.getPointerId(0)
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                verticalLocked = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (verticalLocked) return true
                val pointerIndex = ev.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return true
                val x = ev.getX(pointerIndex)
                val y = ev.getY(pointerIndex)
                if (!isDragging) {
                    val absDx = abs(x - downX)
                    val absDy = abs(y - downY)
                    if (absDy > verticalSlop && absDy > absDx * 1.15f) {
                        verticalLocked = true
                        return true
                    }
                    if (absDx > horizontalSlop && absDx > absDy * 1.0f) {
                        isDragging = true
                        dragStartPage = currentItem
                        lastX = x
                        parent?.requestDisallowInterceptTouchEvent(true)
                        setScrollState(SCROLL_STATE_DRAGGING)
                    }
                    return true
                }
                val deltaX = lastX - x
                lastX = x
                performDrag(deltaX)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val index = ev.actionIndex
                activePointerId = ev.getPointerId(index)
                lastX = ev.getX(index)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                onSecondaryPointerUp(ev)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                var vx = 0f
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity)
                    if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                        vx = velocityTracker?.getXVelocity(activePointerId) ?: 0f
                    }
                }
                recycleVelocityTracker()
                activePointerId = MotionEvent.INVALID_POINTER_ID
                verticalLocked = false

                if (isDragging) {
                    isDragging = false
                    settleAfterDrag(vx)
                } else if (!springActive) {
                    setScrollState(SCROLL_STATE_IDLE)
                }
                return true
            }
        }
        return true
    }

    private fun performDrag(deltaX: Float) {
        val pageWidth = width.toFloat()
        if (pageWidth <= 0f || childCount <= 1) return

        // 单次手势柔顺限位在相邻页（1 页），防止滑过头直接跨两页
        val minBound = (dragStartPage - 1).coerceAtLeast(0) * pageWidth
        val maxBound = (dragStartPage + 1).coerceAtMost(childCount - 1) * pageWidth
        val maxOver = pageWidth * 0.14f

        val anchorX = dragStartPage * pageWidth
        val cur = exactScrollX
        val distFromAnchor = cur - anchorX
        val movingAwayFromAnchor = (distFromAnchor == 0f) || (distFromAnchor * deltaX > 0f)

        val adjustedDelta = when {
            cur < minBound && deltaX < 0f -> {
                val overRatio = ((minBound - cur) / maxOver).coerceIn(0f, 1f)
                deltaX * (0.35f * (1f - overRatio * 0.78f))
            }
            cur > maxBound && deltaX > 0f -> {
                val overRatio = ((cur - maxBound) / maxOver).coerceIn(0f, 1f)
                deltaX * (0.35f * (1f - overRatio * 0.78f))
            }
            // 起步磁吸停顿区：刚离开静止页时带轻微阻尼，拉出 24dp 后 1:1 丝滑跟手
            movingAwayFromAnchor && abs(distFromAnchor) < detentZonePx -> {
                val ratio = (abs(distFromAnchor) / detentZonePx).coerceIn(0f, 1f)
                deltaX * (0.58f + 0.42f * ratio)
            }
            else -> deltaX
        }

        val next = (cur + adjustedDelta).coerceIn(minBound - maxOver, maxBound + maxOver)
        if (next != cur) {
            applyScrollPosition(next)
        }
    }

    private fun settleAfterDrag(vx: Float) {
        val pageWidth = width
        if (pageWidth <= 0 || childCount == 0) {
            setScrollState(SCROLL_STATE_IDLE)
            return
        }
        val basePage = dragStartPage.coerceIn(0, childCount - 1)
        val pageOffset = exactScrollX - basePage * pageWidth

        val targetPage = when {
            // 快甩切页：速度与位移达标，且甩动方向与实际拖动方向一致
            vx <= -minFlingVelocity && pageOffset >= minFlingDistance -> basePage + 1
            vx >= minFlingVelocity && pageOffset <= -minFlingDistance -> basePage - 1
            // 慢拖切页：位移超过 42% 屏宽才确认翻页，否则柔和回弹回当前页
            abs(pageOffset) >= pageWidth * COMMIT_DRAG_FRACTION -> {
                if (pageOffset > 0f) basePage + 1 else basePage - 1
            }
            else -> basePage
        }.coerceIn(0, childCount - 1)

        val changed = targetPage != currentItem
        currentItem = targetPage
        if (changed) {
            onPageChanged?.invoke(targetPage)
        }
        startSpringTo((targetPage * pageWidth).toFloat(), vx)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            resetIdleState()
        }
    }

    override fun onDetachedFromWindow() {
        stopSpring()
        recycleVelocityTracker()
        isTouching = false
        isDragging = false
        verticalLocked = false
        scrollState = SCROLL_STATE_IDLE
        dispatchIdleState()
        super.onDetachedFromWindow()
    }

    private fun initOrResetVelocityTracker(ev: MotionEvent) {
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        } else {
            velocityTracker?.clear()
        }
        velocityTracker?.addMovement(ev)
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun onSecondaryPointerUp(ev: MotionEvent) {
        val pointerIndex = ev.actionIndex
        val pointerId = ev.getPointerId(pointerIndex)
        if (pointerId == activePointerId) {
            val newIndex = if (pointerIndex == 0) 1 else 0
            if (newIndex < ev.pointerCount) {
                activePointerId = ev.getPointerId(newIndex)
                lastX = ev.getX(newIndex)
            }
        }
    }
}