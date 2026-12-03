package com.dashboard.kotlin

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * 轻量纵向日志列表：禁用嵌套滚动冒泡开销，横纵手势由外层 SmoothLogPager 统一零延迟仲裁。
 */
class LogRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    init {
        isNestedScrollingEnabled = false
    }
}