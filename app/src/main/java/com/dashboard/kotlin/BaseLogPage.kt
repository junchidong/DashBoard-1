package com.dashboard.kotlin

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class LogLineItem(
    val id: Long,
    val raw: String,
    val formatted: CharSequence,
    val version: Int = 0
)

/**
 * 主线程同步增量适配器：
 * 彻底消除 AsyncListDiffer 后台回调在手指按下瞬间突袭主线程导致的掉帧，
 * 仅在 pagerIdleFlow == true 时执行 O(1) 头插/尾插或全量替换。
 */
class DirectLogAdapter : RecyclerView.Adapter<DirectLogAdapter.ViewHolder>() {

    class ViewHolder(val textView: TextView) : RecyclerView.ViewHolder(textView)

    private val items = ArrayList<LogLineItem>(200)

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val tv = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_log_line, parent, false) as TextView
        return ViewHolder(tv)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.textView.text = items[position].formatted
    }

    fun replaceAll(newItems: List<LogLineItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun applyTailOrReplace(newItems: List<LogLineItem>) {
        val oldSize = items.size
        if (oldSize > 0 && newItems.size > oldSize) {
            var prefixSame = true
            for (i in 0 until oldSize) {
                val a = items[i]
                val b = newItems[i]
                if (a.id != b.id || a.version != b.version || a.raw != b.raw) {
                    prefixSame = false
                    break
                }
            }
            if (prefixSame) {
                val added = newItems.subList(oldSize, newItems.size)
                items.addAll(added)
                notifyItemRangeInserted(oldSize, added.size)
                return
            }
        }
        replaceAll(newItems)
    }

    fun prependBatch(newBatchNewestFirst: List<LogLineItem>, maxLength: Int) {
        if (newBatchNewestFirst.isEmpty()) return
        if (items.isEmpty() || newBatchNewestFirst.size >= maxLength) {
            items.clear()
            items.addAll(newBatchNewestFirst.take(maxLength))
            notifyDataSetChanged()
            return
        }
        items.addAll(0, newBatchNewestFirst)
        notifyItemRangeInserted(0, newBatchNewestFirst.size)
        if (items.size > maxLength) {
            val removeCount = items.size - maxLength
            items.subList(maxLength, items.size).clear()
            notifyItemRangeRemoved(maxLength, removeCount)
        }
    }
}