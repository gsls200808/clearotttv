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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.clearotttv.tv.provider.ChannelCatalog

/**
 * 参考 DIYP / 酷9 的透明频道选择层：
 * 顶部分组标签、下方频道列表；同名频道合并为一行，左右切换来源。
 */
class ChannelOverlayView(context: Context) : LinearLayout(context) {

    var onPlay: ((ChannelCatalog.MergedChannel, Int) -> Unit)? = null
    var onItemClicked: (() -> Unit)? = null

    private val groups: List<Pair<String, List<ChannelCatalog.MergedChannel>>> = ChannelCatalog.mergedByGroup()
    private val currentChannels = ArrayList<ChannelCatalog.MergedChannel>()
    private val rememberSource = HashMap<String, Int>()
    private val groupTabs: LinearLayout
    private val listView: ListView
    private val adapter: ChannelAdapter
    private var currentGroupIndex = 0
    private var selectedPosition = 0
    private var currentChannel: ChannelCatalog.MergedChannel? = null
    private var currentSourceIndex = 0
    private var playingKey: String? = null

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(8))
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xD90B1220.toInt(), 0x8C0B1220.toInt(), 0x260B1220.toInt()),
        )

        groupTabs = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tabScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(groupTabs)
        }
        addView(
            tabScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val dividerLine = View(context).apply { setBackgroundColor(0x33FFFFFF) }
        addView(dividerLine, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            topMargin = dp(8)
            bottomMargin = dp(2)
        })

        listView = ListView(context).apply {
            setDivider(null)
            selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(4))
            isFocusable = true
            isFocusableInTouchMode = true
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (position < 0 || position >= currentChannels.size) return
                    if (position == selectedPosition && playingKey == key(currentChannels[position])) return
                    selectAndPlay(position)
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            })
            setOnItemClickListener { _, _, position, _ ->
                if (position in currentChannels.indices) {
                    selectAndPlay(position)
                    onItemClicked?.invoke()
                }
            }
        }
        adapter = ChannelAdapter()
        listView.adapter = adapter
        addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        buildTabs()
        if (groups.isNotEmpty()) loadGroup(0, false)
    }

    fun start() {
        if (currentChannels.isNotEmpty()) {
            listView.setSelection(0)
            selectAndPlay(0)
        }
    }

    fun focusList() {
        listView.requestFocus()
        if (selectedPosition in currentChannels.indices) listView.setSelection(selectedPosition)
    }

    fun stepChannel(delta: Int) {
        if (groups.isEmpty()) return
        var idx = selectedPosition + delta
        if (idx in currentChannels.indices) {
            selectAndPlay(idx)
            return
        }
        if (groups.size <= 1) {
            idx = ((idx % currentChannels.size) + currentChannels.size) % currentChannels.size
            selectAndPlay(idx)
            return
        }
        val nextGroup = ((currentGroupIndex + if (delta > 0) 1 else -1) % groups.size + groups.size) % groups.size
        loadGroup(nextGroup, false)
        val pos = if (delta > 0) 0 else currentChannels.size - 1
        listView.setSelection(pos)
        selectAndPlay(pos)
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

    private fun buildTabs() {
        groupTabs.removeAllViews()
        if (groups.isEmpty()) return
        for ((index, pair) in groups.withIndex()) {
            val tv = TextView(context).apply {
                text = pair.first
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                isClickable = true
                setOnClickListener { loadGroup(index, true) }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.marginEnd = dp(6)
            groupTabs.addView(tv, lp)
        }
        updateTabStyles()
    }

    private fun updateTabStyles() {
        for (i in 0 until groupTabs.childCount) {
            val tv = groupTabs.getChildAt(i) as? TextView ?: continue
            val selected = i == currentGroupIndex
            tv.setTextColor(if (selected) Color.WHITE else 0xCCFFFFFF.toInt())
            tv.background = roundBg(if (selected) 0xFF2563EB.toInt() else 0x22FFFFFF, 14)
        }
    }

    private fun loadGroup(index: Int, playFirst: Boolean) {
        if (index !in groups.indices) return
        currentGroupIndex = index
        currentChannels.clear()
        currentChannels.addAll(groups[index].second)
        selectedPosition = 0
        adapter.notifyDataSetChanged()
        updateTabStyles()
        listView.setSelection(0)
        if (playFirst && currentChannels.isNotEmpty()) {
            val ch = currentChannels[0]
            if (playingKey != key(ch)) selectAndPlay(0) else adapter.notifyDataSetChanged()
        }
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

    private inner class ChannelAdapter : BaseAdapter() {
        override fun getCount(): Int = currentChannels.size
        override fun getItem(position: Int): Any = currentChannels[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = if (convertView is LinearLayout) convertView else LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(8), dp(9))
                minimumHeight = dp(46)
            }
            val ch = currentChannels[position]
            val srcIdx = sourceIndexFor(ch)
            val providerText = buildString {
                append(ch.sources[srcIdx].providerGroup)
                if (ch.sources.size > 1) append("  ").append(srcIdx + 1).append('/').append(ch.sources.size)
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
            nameView.text = ch.name
            nameView.setTextColor(if (position == selectedPosition) Color.WHITE else 0xFFE5E7EB.toInt())
            badgeView.text = providerText
            badgeView.background = roundBg(0x332563EB, 8)
            row.background = if (position == selectedPosition) roundBg(0x663B82F6, 8) else null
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
