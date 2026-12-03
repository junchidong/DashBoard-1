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
 * - Choreographer 纳秒级 VSYNC 同步驱动临界阻尼弹簧，承接离手速度平滑减速，无突兀闪现
 * - 零首帧跳变跟手拖滑 + 非线性边缘阻尼回弹
 * - 依托 Android 10+ 原生 RenderNode 硬件缓存，不触发 FBO 纹理分配掉帧
 * - 全屏宽滑动配合子页内边距，避免文字在屏幕内侧凌空截断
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

        // 临界阻尼弹簧固有角频率（对应刚度 ~185，dampingRatio = 1.0，接近系统原生丝滑曲线）
        private const val SPRING_OMEGA = 13.6f
        private const val SETTLE_POS_EPSILON = 0.5f
        private const val SETTLE_VEL_EPSILON = 12f
        private const val MAX_SPRING_SEC = 1.15f
    }

    private val density = resources.displayMetrics.density
    private val baseTouchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val horizontalSlop = (baseTouchSlop * 0.45f).coerceAtLeast(4f * density)
    private val verticalSlop = (baseTouchSlop * 0.65f).coerceAtLeast(6f * density)
    private val minFlingVelocity = 240f * density
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private val minFlingDistance = 12f * density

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
            settleAfterDrag(0f, 0f)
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

        // 手指向左划（fingerVx < 0）对应 scrollX 增加（rawScrollV > 0）
        val rawScrollV = -rawFingerVx
        val clampedV0 = if (rawScrollV * x0 < 0f) {
            // 朝向目标页运动：平滑限幅，既保留顺手惯性，又绝不突兀瞬移或过冲
            val maxTowardTarget = min(0.62f * SPRING_OMEGA * abs(x0), 3.4f * pageWidth)
            sign(rawScrollV) * min(abs(rawScrollV), maxTowardTarget)
        } else {
            // 远离目标页（如轻推后回弹）：轻度限幅后柔和折返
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

                if (absDx > horizontalSlop && (absDx > absDy * 0.85f || !canChildScrollV)) {
                    isDragging = true
                    dragStartPage = currentItem
                    // 以当前点作为平滑起点，避免首帧突兀跳变
                    lastX = x
                    parent?.requestDisallowInterceptTouchEvent(true)
                    setScrollState(SCROLL_STATE_DRAGGING)
                    velocityTracker?.addMovement(ev)
                    return true
                }

                if (canChildScrollV && absDy > verticalSlop && absDy > absDx * 1.15f) {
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
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = ev.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return true
                val x = ev.getX(pointerIndex)
                if (!isDragging) {
                    val absDx = abs(x - downX)
                    if (absDx > horizontalSlop * 0.75f) {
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
                val pointerIndex = ev.findPointerIndex(activePointerId)
                val upX = if (pointerIndex >= 0) ev.getX(pointerIndex) else lastX
                val totalDrag = upX - downX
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
                    settleAfterDrag(totalDrag, vx)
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
        val maxScroll = (childCount - 1) * pageWidth
        val maxOver = pageWidth * 0.14f

        val cur = exactScrollX
        val adjustedDelta = when {
            cur < 0f && deltaX < 0f -> {
                val overRatio = (-cur / maxOver).coerceIn(0f, 1f)
                deltaX * (0.38f * (1f - overRatio * 0.75f))
            }
            cur > maxScroll && deltaX > 0f -> {
                val overRatio = ((cur - maxScroll) / maxOver).coerceIn(0f, 1f)
                deltaX * (0.38f * (1f - overRatio * 0.75f))
            }
            else -> deltaX
        }
        val next = (cur + adjustedDelta).coerceIn(-maxOver, maxScroll + maxOver)
        if (next != cur) {
            applyScrollPosition(next)
        }
    }

    private fun settleAfterDrag(totalDrag: Float, vx: Float) {
        val pageWidth = width
        if (pageWidth <= 0 || childCount == 0) {
            setScrollState(SCROLL_STATE_IDLE)
            return
        }
        val basePage = dragStartPage.coerceIn(0, childCount - 1)
        val targetPage = when {
            abs(vx) >= minFlingVelocity && abs(totalDrag) >= minFlingDistance -> {
                if (vx < 0f) basePage + 1 else basePage - 1
            }
            abs(totalDrag) >= pageWidth * 0.30f -> {
                if (totalDrag < 0f) basePage + 1 else basePage - 1
            }
            else -> (exactScrollX / pageWidth).roundToInt()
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