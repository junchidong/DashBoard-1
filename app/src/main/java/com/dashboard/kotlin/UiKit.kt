package com.dashboard.kotlin

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * 统一视觉辅助工具：
 * 集中封装深浅模式判定、语义胶囊背景绘制与圆角 BottomSheetDialog 配置。
 */
object UiKit {

    /**
     * 判断当前是否处于系统深色模式
     */
    fun isDarkMode(context: Context): Boolean {
        val mask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mask == Configuration.UI_MODE_NIGHT_YES
    }

    /**
     * 创建自适应圆角矩形胶囊背景
     */
    fun pillDrawable(
        context: Context,
        fillColorRes: Int,
        strokeColorRes: Int? = null,
        radiusDp: Float = 14f,
        strokeWidthDp: Float = 1f
    ): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(ContextCompat.getColor(context, fillColorRes))
            if (strokeColorRes != null) {
                setStroke(
                    (strokeWidthDp * density).toInt().coerceAtLeast(1),
                    ContextCompat.getColor(context, strokeColorRes)
                )
            }
        }
    }

    /**
     * 创建圆形指示点背景
     */
    fun dotDrawable(context: Context, colorRes: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(context, colorRes))
        }

    /**
     * 统一配置圆角 BottomSheetDialog
     */
    fun createAppleSheet(context: Context, contentView: View): BottomSheetDialog {
        return BottomSheetDialog(context, R.style.AppleBottomSheetDialog).apply {
            setContentView(contentView)
            setOnShowListener {
                val sheet = findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                sheet?.let {
                    it.setBackgroundColor(Color.TRANSPARENT)
                    val behavior = BottomSheetBehavior.from(it)
                    behavior.skipCollapsed = true
                    behavior.state = BottomSheetBehavior.STATE_EXPANDED
                }
            }
        }
    }
}
