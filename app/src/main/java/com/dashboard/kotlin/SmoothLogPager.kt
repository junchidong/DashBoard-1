package com.dashboard.kotlin

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.Interpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * 零 Fragment 开销、面向 Android 10-17（60-144Hz）的原生横向分页容器：
 * - ACTION_DOWN 即刻通知冻结后台 UI 刷新，彻底消除首帧触控延迟
 * - 极低横向起滑阈值（~0.42 * touchSlop）+ 无跳变锚点，贴手 1:1 跟滑
 * - 拖拽与惯性滑行期间启用硬件纹理层（LAYER_TYPE_HARDWARE），静止即释放
 * - 支持滑行中途接管、快甩切页与边缘轻阻尼回弹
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

        private val QUINTIC_OUT = Interpolator { t ->
            val f = t - 1f
            f * f * f * f * f + 1f
        }
    }

    private val density = resources.displayMetrics.density
    private val baseTouchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val horizontalSlop = (baseTouchSlop * 0.42f).coerceAtLeast(3.5f * density)
    private val verticalSlop = (baseTouchSlop * 0.65f).coerceAtLeast(6f * density)
    private val minFlingVelocity = 220f * density
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private val minFlingDistance = 12f * density

    private val scroller = OverScroller(context, QUINTIC_OUT)
    private var velocityTracker: VelocityTracker? = null

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var isDragging = false
    private var verticalLocked = false
    private var isTouching = false
    private var hardwareLayerActive = false

    var currentItem: Int = 0
        private set

    var scrollState: Int = SCROLL_STATE_IDLE
        private set

    private var lastReportedIdle = true

    var onPageChanged: ((Int) -> Unit)? = null
    var onIdleStateChanged: ((Boolean) -> Unit)? = null

    init {
        isFocusable = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        setWillNotDraw(true)
    }

    fun setPages(vararg pages: View) {
        scroller.abortAnimation()
        isDragging = false
        verticalLocked = false
        isTouching = false
        setHardwareLayers(false)
        removeAllViews()
        for (page in pages) {
            (page.parent as? ViewGroup)?.removeView(page)
            addView(page, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        if (childCount > 0) {
            currentItem = currentItem.coerceIn(0, childCount - 1)
        } else {
            currentItem = 0
        }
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
        if (pageWidth <= 0) {
            return
        }
        val targetX = target * pageWidth
        if (!smoothScroll || scrollX == targetX) {
            scroller.abortAnimation()
            isDragging = false
            scrollTo(targetX, 0)
            setScrollState(SCROLL_STATE_IDLE)
        } else {
            smoothScrollToPage(target, 0f)
        }
    }

    fun resetIdleState() {
        isTouching = false
        if (isDragging) {
            isDragging = false
            settleAfterDrag(0f, 0f)
        } else if (scroller.isFinished) {
            setScrollState(SCROLL_STATE_IDLE)
            dispatchIdleState()
        }
    }

    private fun setScrollState(newState: Int) {
        if (scrollState != newState) {
            scrollState = newState
            setHardwareLayers(newState != SCROLL_STATE_IDLE)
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

    private fun setHardwareLayers(enable: Boolean) {
        if (hardwareLayerActive == enable) return
        if (enable && !isHardwareAccelerated) return
        hardwareLayerActive = enable
        val targetLayer = if (enable) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.layerType != targetLayer) {
                child.setLayerType(targetLayer, null)
            }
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
        if (pageWidth > 0 && !isDragging && scroller.isFinished) {
            val clamped = if (childCount > 0) currentItem.coerceIn(0, childCount - 1) else 0
            currentItem = clamped
            val expectedX = clamped * pageWidth
            if (scrollX != expectedX) {
                scrollTo(expectedX, 0)
            }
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

                if (!scroller.isFinished) {
                    scroller.abortAnimation()
                    isDragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    setScrollState(SCROLL_STATE_DRAGGING)
                    return true
                }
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

                if (absDx > horizontalSlop && (absDx > absDy * 0.78f || !canChildScrollV)) {
                    isDragging = true
                    val anchorX = downX + sign(dx) * (horizontalSlop * 0.45f)
                    lastX = x
                    parent?.requestDisallowInterceptTouchEvent(true)
                    setScrollState(SCROLL_STATE_DRAGGING)
                    performDrag(anchorX - x)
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
                if (!scroller.isFinished) {
                    scroller.abortAnimation()
                    isDragging = true
                    setScrollState(SCROLL_STATE_DRAGGING)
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
                    val dx = x - downX
                    val absDx = abs(dx)
                    val trigger = horizontalSlop * 0.75f
                    if (absDx > trigger) {
                        isDragging = true
                        val anchorX = downX + sign(dx) * (trigger * 0.4f)
                        lastX = x
                        parent?.requestDisallowInterceptTouchEvent(true)
                        setScrollState(SCROLL_STATE_DRAGGING)
                        performDrag(anchorX - x)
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
                } else if (scroller.isFinished) {
                    setScrollState(SCROLL_STATE_IDLE)
                }
                return true
            }
        }
        return true
    }

    private fun performDrag(deltaX: Float) {
        val pageWidth = width
        if (pageWidth <= 0 || childCount <= 1) return
        val maxScroll = (childCount - 1) * pageWidth
        val maxOver = (pageWidth * 0.08f).roundToInt()

        val cur = scrollX
        val adjustedDelta = when {
            cur < 0 && deltaX < 0f -> deltaX * 0.25f
            cur > maxScroll && deltaX > 0f -> deltaX * 0.25f
            else -> deltaX
        }
        val next = (cur + adjustedDelta).roundToInt().coerceIn(-maxOver, maxScroll + maxOver)
        if (next != cur) {
            scrollTo(next, 0)
        }
    }

    private fun settleAfterDrag(totalDrag: Float, vx: Float) {
        val pageWidth = width
        if (pageWidth <= 0 || childCount == 0) {
            setScrollState(SCROLL_STATE_IDLE)
            return
        }
        val basePage = currentItem
        val targetPage = when {
            abs(vx) >= minFlingVelocity && abs(totalDrag) >= minFlingDistance -> {
                if (vx < 0f) basePage + 1 else basePage - 1
            }
            abs(totalDrag) >= pageWidth * 0.26f -> {
                if (totalDrag < 0f) basePage + 1 else basePage - 1
            }
            else -> (scrollX.toFloat() / pageWidth).roundToInt()
        }.coerceIn(0, childCount - 1)

        val changed = targetPage != currentItem
        currentItem = targetPage
        if (changed) {
            onPageChanged?.invoke(targetPage)
        }
        smoothScrollToPage(targetPage, vx)
    }

    private fun smoothScrollToPage(targetPage: Int, vx: Float) {
        val pageWidth = width
        if (pageWidth <= 0) {
            setScrollState(SCROLL_STATE_IDLE)
            return
        }
        val targetX = targetPage * pageWidth
        val dx = targetX - scrollX
        if (dx == 0) {
            scroller.abortAnimation()
            setScrollState(SCROLL_STATE_IDLE)
            return
        }
        val absDx = abs(dx)
        val ratio = (absDx.toFloat() / pageWidth).coerceIn(0f, 1f)
        val duration = if (abs(vx) >= minFlingVelocity) {
            (1000f * absDx / (abs(vx) * 0.65f)).roundToInt().coerceIn(140, 250)
        } else {
            (150f + 120f * ratio).roundToInt().coerceIn(150, 270)
        }
        scroller.abortAnimation()
        scroller.startScroll(scrollX, 0, dx, 0, duration)
        setScrollState(SCROLL_STATE_SETTLING)
        postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTo(scroller.currX, scroller.currY)
            postInvalidateOnAnimation()
        } else if (scrollState == SCROLL_STATE_SETTLING) {
            val pageWidth = width
            if (pageWidth > 0 && childCount > 0) {
                val expected = currentItem.coerceIn(0, childCount - 1) * pageWidth
                if (scrollX != expected) {
                    scrollTo(expected, 0)
                }
            }
            setScrollState(SCROLL_STATE_IDLE)
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            resetIdleState()
        }
    }

    override fun onDetachedFromWindow() {
        scroller.abortAnimation()
        recycleVelocityTracker()
        isTouching = false
        isDragging = false
        verticalLocked = false
        setHardwareLayers(false)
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