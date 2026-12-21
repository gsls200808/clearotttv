package com.clearotttv.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.clearotttv.tv.provider.ChannelCatalog

/**
 * 透明频道选择层：一级为逐行分组，OK 展开后为逐行频道；同名频道合并为一行，左右切换来源。
 */
class ChannelOverlayView(context: Context) : LinearLayout(context) {

    var onPlay: ((ChannelCatalog.MergedChannel, Int) -> Unit)? = null
    var onItemClicked: (() -> Unit)? = null

    private val groups: List<Pair<String, List<ChannelCatalog.MergedChannel>>> = ChannelCatalog.mergedByGroup()
    private val currentChannels = ArrayList<ChannelCatalog.MergedChannel>()
    private val rememberSource = HashMap<String, Int>()
    private val listView: ListView
    private val adapter: RowAdapter
    private var currentGroupIndex = 0
    private var selectedPosition = 0
    private var showingGroups = true
    private var currentChannel: ChannelCatalog.MergedChannel? = null
    private var currentSourceIndex = 0
    private var playingKey: String? = null
    private var suppressSelectionChange = false

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(8))
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xD90B1220.toInt(), 0x8C0B1220.toInt(), 0x260B1220.toInt()),
        )

        listView = ListView(context).apply {
            id = View.generateViewId()
            setDivider(null)
            selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(4))
            isFocusable = true
            isFocusableInTouchMode = true
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (suppressSelectionChange) return
                    if (showingGroups) {
                        if (position in groups.indices && position != currentGroupIndex) {
                            currentGroupIndex = position
                            loadGroup(position, false)
                            this@ChannelOverlayView.adapter.notifyDataSetChanged()
                        }
                    } else if (position in currentChannels.indices && position != selectedPosition) {
                        selectChannelInData(position)
                        this@ChannelOverlayView.adapter.notifyDataSetChanged()
                    }
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            })
            setOnItemClickListener { _, _, position, _ ->
                if (showingGroups) {
                    if (position in groups.indices) expandGroup(position)
                } else if (position in currentChannels.indices) {
                    selectAndPlay(position)
                    onItemClicked?.invoke()
                }
            }
        }
        adapter = RowAdapter()
        listView.adapter = adapter
        addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        if (groups.isNotEmpty()) loadGroup(0, false)
        adapter.notifyDataSetChanged()
    }

    fun start() {
        if (currentChannels.isNotEmpty()) {
            showingGroups = false
            selectAndPlay(0)
            adapter.notifyDataSetChanged()
        }
    }

    /** 无菜单时换台：当前分组内循环，不跨组 */
    fun stepChannel(delta: Int) {
        if (currentChannels.isEmpty() || delta == 0) return
        val size = currentChannels.size
        val pos = ((selectedPosition + delta) % size + size) % size
        selectAndPlay(pos)
    }

    /** 菜单内只移动高亮，不播放 */
    fun stepSelection(delta: Int) {
        if (delta == 0) return
        if (showingGroups) {
            if (groups.isEmpty()) return
            currentGroupIndex = ((currentGroupIndex + delta) % groups.size + groups.size) % groups.size
            loadGroup(currentGroupIndex, false)
            setListSelectionSilently(currentGroupIndex)
            adapter.notifyDataSetChanged()
        } else {
            if (currentChannels.isEmpty()) return
            val size = currentChannels.size
            val pos = ((selectedPosition + delta) % size + size) % size
            selectChannelInData(pos)
            setListSelectionSilently(pos)
            adapter.notifyDataSetChanged()
        }
    }

    fun focusList() {
        listView.requestFocus()
        val row = if (showingGroups) currentGroupIndex else selectedPosition
        val count = if (showingGroups) groups.size else currentChannels.size
        if (row in 0 until count) setListSelectionSilently(row)
    }

    /** OK 打开菜单时定位到当前播放频道的分组与频道 */
    fun focusCurrentPlaying() {
        val k = playingKey
        if (k != null) {
            for ((groupIndex, group) in groups.withIndex()) {
                val pos = group.second.indexOfFirst { key(it) == k }
                if (pos >= 0) {
                    currentGroupIndex = groupIndex
                    loadGroup(groupIndex, false)
                    selectChannelInData(pos)
                    break
                }
            }
        }
        showingGroups = true
        adapter.notifyDataSetChanged()
        focusList()
    }

    /** OK 在分组行展开该组频道；若展开的是当前播放组则定位到当前频道 */
    fun expandGroup(index: Int) {
        if (index !in groups.indices) return
        currentGroupIndex = index
        loadGroup(index, false)
        playingKey?.let { k ->
            val pos = currentChannels.indexOfFirst { key(it) == k }
            if (pos >= 0) selectChannelInData(pos)
        }
        showingGroups = false
        adapter.notifyDataSetChanged()
        focusList()
    }

    /** Back 在频道行返回分组行 */
    fun collapseToGroups() {
        showingGroups = true
        adapter.notifyDataSetChanged()
        focusList()
    }

    fun isShowingGroups(): Boolean = showingGroups

    fun isAtFirstChannel(): Boolean =
        if (showingGroups) currentGroupIndex <= 0 else selectedPosition <= 0

    fun isAtLastChannel(): Boolean =
        if (showingGroups) currentGroupIndex >= groups.size - 1
        else currentChannels.isNotEmpty() && selectedPosition >= currentChannels.size - 1

    /** OK 的一级展开、二级确认播放并关闭菜单 */
    fun confirmFocused() {
        if (showingGroups) {
            expandGroup(currentGroupIndex)
        } else if (selectedPosition in currentChannels.indices) {
            selectAndPlay(selectedPosition)
            onItemClicked?.invoke()
        }
    }

    private fun setListSelectionSilently(position: Int) {
        suppressSelectionChange = true
        listView.setSelection(position)
        suppressSelectionChange = false
    }

    /** 左右切换当前频道来源；返回切换后的频道与来源序号 */
    fun switchSource(delta: Int): Pair<ChannelCatalog.MergedChannel, Int>? {
        val ch = currentChannel ?: currentChannels.getOrNull(selectedPosition) ?: return null
        if (ch.sources.size <= 1) return null
        val next = ((currentSourceIndex + delta) % ch.sources.size + ch.sources.size) % ch.sources.size
        if (next == currentSourceIndex) return null
        currentChannel = ch
        currentSourceIndex = next
        rememberSource[key(ch)] = next
        adapter.notifyDataSetChanged()
        onPlay?.invoke(ch, next)
        return ch to next
    }

    private fun loadGroup(index: Int, playFirst: Boolean) {
        if (index !in groups.indices) return
        currentGroupIndex = index
        currentChannels.clear()
        currentChannels.addAll(groups[index].second)
        selectedPosition = 0
        if (currentChannels.isNotEmpty()) {
            val ch = currentChannels[0]
            currentChannel = ch
            currentSourceIndex = (rememberSource[key(ch)] ?: 0).coerceIn(0, ch.sources.size - 1)
        }
        if (playFirst && currentChannels.isNotEmpty()) selectAndPlay(0)
    }

    private fun selectChannelInData(position: Int) {
        if (position !in currentChannels.indices) return
        val ch = currentChannels[position]
        val idx = sourceIndexFor(ch)
        selectedPosition = position
        currentChannel = ch
        currentSourceIndex = idx
    }

    private fun selectAndPlay(position: Int) {
        if (position !in currentChannels.indices) return
        selectedPosition = position
        val ch = currentChannels[position]
        val k = key(ch)
        if (playingKey == k) {
            currentChannel = ch
            adapter.notifyDataSetChanged()
            return
        }
        val idx = (rememberSource[k] ?: 0).coerceIn(0, ch.sources.size - 1)
        currentChannel = ch
        currentSourceIndex = idx
        playingKey = k
        rememberSource[k] = idx
        adapter.notifyDataSetChanged()
        onPlay?.invoke(ch, idx)
    }

    private fun key(ch: ChannelCatalog.MergedChannel): String = ch.group + "|" + ch.name

    private fun sourceIndexFor(ch: ChannelCatalog.MergedChannel): Int {
        val idx = if (currentChannel?.let { key(it) == key(ch) } == true) {
            currentSourceIndex
        } else {
            rememberSource[key(ch)] ?: 0
        }
        return idx.coerceIn(0, ch.sources.size - 1)
    }

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount(): Int = if (showingGroups) groups.size else currentChannels.size

        override fun getItem(position: Int): Any =
            if (showingGroups) groups[position] else currentChannels[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = if (convertView is LinearLayout) convertView else LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(8), dp(9))
                minimumHeight = dp(46)
            }
            while (row.childCount < 2) {
                val nameView = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val badgeView = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 1
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    setTextColor(0xFFBFDBFE.toInt())
                }
                row.addView(nameView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(
                    badgeView,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(8)
                    },
                )
            }
            val nameView = row.getChildAt(0) as TextView
            val badgeView = row.getChildAt(1) as TextView
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            val selected = if (showingGroups) position == currentGroupIndex else position == selectedPosition

            if (showingGroups) {
                val group = groups[position]
                nameView.text = group.first
                badgeView.text = "${group.second.size} 个频道  ›"
            } else {
                val ch = currentChannels[position]
                val srcIdx = sourceIndexFor(ch)
                val providerText = buildString {
                    append(ch.sources[srcIdx].providerGroup)
                    if (ch.sources.size > 1) append("  ").append(srcIdx + 1).append('/').append(ch.sources.size)
                }
                nameView.text = ch.name
                badgeView.text = providerText
            }
            nameView.setTextColor(if (selected) Color.WHITE else 0xFFE5E7EB.toInt())
            badgeView.setTextColor(0xFFBFDBFE.toInt())
            badgeView.background = roundBg(0x332563EB, 8)
            row.background = if (selected) roundBg(0x663B82F6, 8) else null
            return row
        }
    }

    private fun roundBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
