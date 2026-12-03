package com.dashboard.kotlin

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/**
 * 面向 ViewPager2 内嵌纵向日志列表的轴向仲裁 RecyclerView：
 * - 禁用冗余 nestedScrolling 冒泡开销
 * - 横向意图明显或当前纵向已触顶/触底时，立即交还事件给外层 ViewPager2
 * - 明确纵向滚日志时锁住父级，避免斜滑误切页
 */
class LogRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    // 0 = 未判定，1 = 横向交由 ViewPager2，2 = 纵向由日志列表接管
    private var lockedAxis = 0

    init {
        isNestedScrollingEnabled = false
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = ev.x
                startY = ev.y
                lockedAxis = 0
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_MOVE -> {
                if (lockedAxis == 0) {
                    val dx = ev.x - startX
                    val dy = ev.y - startY
                    val absDx = abs(dx)
                    val absDy = abs(dy)
                    val trigger = touchSlop * 0.55f
                    if (absDx > trigger || absDy > trigger) {
                        val scrollDir = if (dy > 0f) -1 else 1
                        val canScrollV = canScrollVertically(scrollDir)
                        if (absDx > absDy * 0.85f || !canScrollV) {
                            lockedAxis = 1
                            parent?.requestDisallowInterceptTouchEvent(false)
                        } else {
                            lockedAxis = 2
                            parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                lockedAxis = 0
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (lockedAxis == 1 && e.actionMasked == MotionEvent.ACTION_MOVE) {
            return false
        }
        return super.onTouchEvent(e)
    }
}