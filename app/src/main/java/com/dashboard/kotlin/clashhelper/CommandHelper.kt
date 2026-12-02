package com.dashboard.kotlin.clashhelper

import android.util.Log
import java.math.BigDecimal
import java.math.RoundingMode

object CommandHelper {
    fun autoUnitForSpeed(byte: String): String {
        val units = listOf("B/S", "KB/S", "MB/S", "GB/S")
        var index = 0
        return try {
            var value: Double = byte.toDouble()
            while (value >= 1024.00 && index < units.lastIndex) {
                value /= 1024.0
                index++
            }
            "${BigDecimal(value).setScale(2, RoundingMode.HALF_UP)}${units[index]}"
        } catch (ex: Exception) {
            Log.w("autoUnit", ex.toString())
            "error"
        }
    }

    fun autoUnitForSize(kbyte: String): String {
        val units = listOf("KB", "MB", "GB", "TB")
        var num = runCatching { kbyte.toDouble() }
            .onFailure { return "error" }
            .getOrDefault(0.00)

        for (i in units.indices) {
            if (num >= 1024.0 && i < units.lastIndex) {
                num /= 1024.0
            } else {
                return "${BigDecimal(num).setScale(2, RoundingMode.HALF_UP)}${units[i]}"
            }
        }
        return "error"
    }
}