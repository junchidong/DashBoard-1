package com.dashboard.kotlin

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dashboard.kotlin.databinding.FragmentLogBinding
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.flow.first

data class LogLineItem(
    val id: Long,
    val raw: String,
    val formatted: CharSequence,
    val version: Int = 0
)

class LogLineAdapter : ListAdapter<LogLineItem, LogLineAdapter.ViewHolder>(DIFF_CALLBACK) {

    class ViewHolder(val textView: TextView) : RecyclerView.ViewHolder(textView)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val tv = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_log_line, parent, false) as TextView
        return ViewHolder(tv)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.textView.text = getItem(position).formatted
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<LogLineItem>() {
            override fun areItemsTheSame(oldItem: LogLineItem, newItem: LogLineItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: LogLineItem, newItem: LogLineItem): Boolean =
                oldItem.version == newItem.version && oldItem.raw == newItem.raw
        }
    }
}

open class BaseLogPage : Fragment() {
    private var _binding: FragmentLogBinding? = null
    protected val binding get() = _binding!!
    protected val bindingOrNull get() = _binding

    protected lateinit var logAdapter: LogLineAdapter
        private set
    protected lateinit var logLayoutManager: LinearLayoutManager
        private set

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        _binding = FragmentLogBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        logAdapter = LogLineAdapter()
        logLayoutManager = LinearLayoutManager(view.context).apply {
            isItemPrefetchEnabled = true
            initialPrefetchItemCount = 8
        }
        binding.logRecycler.apply {
            layoutManager = logLayoutManager
            adapter = logAdapter
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(24)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    protected suspend fun awaitPagerIdle() {
        val flow = (parentFragment as? MainPage)?.pagerIdleFlow ?: return
        if (!flow.value) {
            flow.first { it }
        }
    }

    protected fun isRecyclerNearBottom(): Boolean {
        val rv = _binding?.logRecycler ?: return true
        val count = logAdapter.itemCount
        if (count == 0) return true
        if (!rv.canScrollVertically(1)) return true
        val lastVisible = logLayoutManager.findLastVisibleItemPosition()
        return lastVisible == RecyclerView.NO_POSITION || lastVisible >= count - 2
    }

    protected fun isRecyclerNearTop(): Boolean {
        val rv = _binding?.logRecycler ?: return true
        if (logAdapter.itemCount == 0) return true
        if (!rv.canScrollVertically(-1)) return true
        val firstVisible = logLayoutManager.findFirstVisibleItemPosition()
        return firstVisible == RecyclerView.NO_POSITION || firstVisible <= 1
    }

    override fun onDestroyView() {
        _binding?.logRecycler?.adapter = null
        super.onDestroyView()
        _binding = null
    }
}