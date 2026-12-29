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
import com.clearotttv.tv.provider.ChannelKind
import com.clearotttv.tv.provider.CredentialStore

/**
 * 透明频道选择层：左侧分组列表，OK 后在右侧展开该组频道；同名频道合并为一行，左右切换来源。
 */
class ChannelOverlayView(context: Context) : LinearLayout(context) {

    var onPlay: ((ChannelCatalog.MergedChannel, Int) -> Unit)? = null
    var onItemClicked: (() -> Unit)? = null

    private val prefs = context.getSharedPreferences("clearotttv_player", Context.MODE_PRIVATE)
    private var groups: List<Pair<String, List<ChannelCatalog.MergedChannel>>> = ChannelCatalog.mergedByGroup(ChannelKind.TV)
    private val channelLocationByNumber = ArrayList<Pair<Int, Int>>()
    private val channelNumberByKey = HashMap<String, Int>()
    private var maxChannelNumber = 0
    var currentMode: ChannelKind = ChannelKind.TV
        private set
    private val currentChannels = ArrayList<ChannelCatalog.MergedChannel>()
    private val rememberSource = HashMap<String, Int>()
    private val groupList: ListView
    private val channelList: ListView
    private val groupParams: LinearLayout.LayoutParams
    private val groupAdapter = GroupAdapter()
    private val channelAdapter = ChannelAdapter()
    private var currentGroupIndex = 0
    private var selectedPosition = 0
    private var currentChannel: ChannelCatalog.MergedChannel? = null
    private var currentSourceIndex = 0
    private var playingKey: String? = null
    private var suppressGroupSelection = false
    private var suppressChannelSelection = false
    private var catalogVersion = CredentialStore.version

    init {
        orientation = HORIZONTAL
        setPadding(dp(12), dp(10), dp(12), dp(8))
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(0xD90B1220.toInt(), 0x8C0B1220.toInt(), 0x260B1220.toInt()),
        )

        groupList = ListView(context).apply {
            id = View.generateViewId()
            setDivider(null)
            selector = ColorDrawable(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (suppressGroupSelection) return
                    if (position in groups.indices && position != currentGroupIndex) {
                        currentGroupIndex = position
                        loadGroup(position, false)
                        refresh()
                        setChannelSelectionSilently(selectedPosition)
                    }
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            })
            setOnItemClickListener { _, _, position, _ ->
                if (position in groups.indices) expandGroup(position)
            }
        }
        channelList = ListView(context).apply {
            id = View.generateViewId()
            setDivider(null)
            selector = ColorDrawable(Color.TRANSPARENT)
            clipToPadding = false
            setPadding(dp(4), 0, 0, 0)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (suppressChannelSelection) return
                    if (position in currentChannels.indices && position != selectedPosition) {
                        selectChannelInData(position)
                        channelAdapter.notifyDataSetChanged()
                    }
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
        groupParams = LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.MATCH_PARENT)
        addView(groupList, groupParams)
        addView(channelList, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        channelList.visibility = View.GONE

        groupList.adapter = groupAdapter
        channelList.adapter = channelAdapter
        buildChannelNumbers()
        if (groups.isNotEmpty()) loadGroup(0, false)
        refresh()
    }

    val channelNumberMaxDigits: Int
        get() = maxChannelNumber.toString().length.coerceAtLeast(1)

    /** 列表加载后按分组顺序对当前类型的所有频道做内部编号，从 1 开始 */
    private fun buildChannelNumbers() {
        channelLocationByNumber.clear()
        channelNumberByKey.clear()
        maxChannelNumber = 0
        var number = 0
        for ((groupIndex, group) in groups.withIndex()) {
            for ((channelIndex, channel) in group.second.withIndex()) {
                number++
                channelLocationByNumber.add(groupIndex to channelIndex)
                channelNumberByKey[key(channel)] = number
            }
        }
        maxChannelNumber = number
    }

    fun channelNumber(channel: ChannelCatalog.MergedChannel): Int? = channelNumberByKey[key(channel)]

    /** 数字键换台：按内部编号定位到对应分组并播放 */
    fun playChannelByNumber(number: Int): Boolean {
        if (number !in 1..maxChannelNumber) return false
        val (groupIndex, channelIndex) = channelLocationByNumber[number - 1]
        currentGroupIndex = groupIndex
        loadGroup(groupIndex, false)
        refresh()
        setGroupSelectionSilently(groupIndex)
        if (channelIndex !in currentChannels.indices) return false
        selectAndPlay(channelIndex)
        setChannelSelectionSilently(channelIndex)
        return true
    }

    fun start() {
        if (currentChannels.isEmpty()) return
        val savedKey = savedKeyForMode()
        if (savedKey != null) {
            val restoredGroup = groups.indexOfFirst { (_, channels) -> channels.any { key(it) == savedKey } }
            if (restoredGroup >= 0) {
                currentGroupIndex = restoredGroup
                loadGroup(restoredGroup, false)
                val restoredPos = currentChannels.indexOfFirst { key(it) == savedKey }
                if (restoredPos >= 0) {
                    selectedPosition = restoredPos
                    selectAndPlay(restoredPos)
                    refresh()
                    setGroupSelectionSilently(restoredGroup)
                    setChannelSelectionSilently(restoredPos)
                    return
                }
            }
        }
        selectAndPlay(selectedPosition)
    }

    fun modeLabel(): String = if (currentMode == ChannelKind.RADIO) "广播" else "电视"

    /** 凭据保存后重建频道分组（中国广电频道随凭据启停），尽量保持当前选中频道 */
    fun reloadIfNeeded() {
        val version = CredentialStore.version
        if (version == catalogVersion) return
        catalogVersion = version
        val targetGroups = ChannelCatalog.mergedByGroup(currentMode)
        groups = targetGroups
        buildChannelNumbers()
        val keepKey = playingKey ?: currentChannel?.let { key(it) }
        currentChannels.clear()
        currentChannel = null
        currentSourceIndex = 0
        currentGroupIndex = 0
        selectedPosition = 0
        val restoredGroup = if (keepKey != null) {
            groups.indexOfFirst { (_, channels) -> channels.any { key(it) == keepKey } }
        } else {
            -1
        }
        if (restoredGroup >= 0) {
            currentGroupIndex = restoredGroup
            loadGroup(restoredGroup, false)
            val restoredPos = currentChannels.indexOfFirst { key(it) == keepKey }
            if (restoredPos >= 0) {
                selectedPosition = restoredPos
                val channel = currentChannels[restoredPos]
                currentChannel = channel
                currentSourceIndex = (rememberSource[key(channel)] ?: 0)
                    .coerceIn(0, channel.sources.size - 1)
            }
        } else if (groups.isNotEmpty()) {
            loadGroup(0, false)
        }
        refresh()
        setGroupSelectionSilently(currentGroupIndex)
        setChannelSelectionSilently(selectedPosition)
    }

    /** 切换电视/广播模式，切换到目标类型并立即播放该类型上次的频道（无记录则播放第一个） */
    fun switchMode(): ChannelKind? {
        val target = if (currentMode == ChannelKind.TV) ChannelKind.RADIO else ChannelKind.TV
        val targetGroups = ChannelCatalog.mergedByGroup(target)
        if (targetGroups.isEmpty()) return null
        currentMode = target
        groups = targetGroups
        buildChannelNumbers()
        currentGroupIndex = 0
        selectedPosition = 0
        playingKey = null
        currentChannel = null
        currentSourceIndex = 0
        currentChannels.clear()

        val savedKey = savedKeyForMode()
        val restoredGroup = if (savedKey != null) {
            groups.indexOfFirst { (_, channels) -> channels.any { key(it) == savedKey } }
        } else {
            -1
        }
        if (restoredGroup >= 0) {
            currentGroupIndex = restoredGroup
            loadGroup(restoredGroup, false)
            val restoredPos = currentChannels.indexOfFirst { key(it) == savedKey }
            if (restoredPos >= 0) {
                selectedPosition = restoredPos
                selectAndPlay(restoredPos)
                refresh()
                setGroupSelectionSilently(restoredGroup)
                setChannelSelectionSilently(restoredPos)
                return currentMode
            }
        }
        loadGroup(0, false)
        if (currentChannels.isNotEmpty()) {
            selectAndPlay(0)
            refresh()
            setGroupSelectionSilently(0)
            setChannelSelectionSilently(selectedPosition)
        }
        return currentMode
    }

    private fun savedKeyForMode(): String? =
        prefs.getString(
            if (currentMode == ChannelKind.RADIO) KEY_LAST_CHANNEL_RADIO else KEY_LAST_CHANNEL_TV,
            null,
        ) ?: if (currentMode == ChannelKind.TV) prefs.getString(KEY_LAST_CHANNEL, null) else null

    /** 无菜单时换台：当前分组内循环，不跨组 */
    fun stepChannel(delta: Int) {
        if (currentChannels.isEmpty() || delta == 0) return
        val size = currentChannels.size
        selectAndPlay(((selectedPosition + delta) % size + size) % size)
    }

    /** 菜单内只移动高亮，不播放；分组和频道均不循环，到边界后保持不动 */
    fun stepSelection(delta: Int) {
        if (delta == 0) return
        if (groupHasFocus()) {
            if (groups.isEmpty()) return
            val next = (currentGroupIndex + delta).coerceIn(0, groups.size - 1)
            if (next == currentGroupIndex) return
            currentGroupIndex = next
            loadGroup(currentGroupIndex, false)
            refresh()
            setGroupSelectionSilently(currentGroupIndex)
            setChannelSelectionSilently(selectedPosition)
        } else {
            if (currentChannels.isEmpty()) return
            val pos = (selectedPosition + delta).coerceIn(0, currentChannels.size - 1)
            if (pos == selectedPosition) return
            selectChannelInData(pos)
            channelAdapter.notifyDataSetChanged()
            setChannelSelectionSilently(pos)
        }
    }

    fun focusGroupList() {
        channelList.visibility = View.GONE
        // 折叠回分组列表时保持原有分组列宽，不扩展成两列的整行宽度
        groupParams.width = dp(150)
        groupList.layoutParams = groupParams
        groupList.requestFocus()
        setGroupSelectionSilently(currentGroupIndex)
        setChannelSelectionSilently(selectedPosition)
    }

    fun focusChannelList() {
        channelList.visibility = View.VISIBLE
        groupParams.width = dp(150)
        groupList.layoutParams = groupParams
        channelList.requestFocus()
        setChannelSelectionSilently(selectedPosition)
    }

    fun groupHasFocus(): Boolean = groupList.isFocused

    fun channelHasFocus(): Boolean = channelList.isFocused

    /** OK 打开菜单时定位到当前播放频道所在分组下的频道行 */
    fun focusCurrentPlaying() {
        val k = playingKey
        if (k != null) {
            for ((groupIndex, group) in groups.withIndex()) {
                if (group.second.any { key(it) == k }) {
                    currentGroupIndex = groupIndex
                    loadGroup(groupIndex, false)
                    break
                }
            }
        }
        refresh()
        focusChannelList()
    }

    /** 分组确认：把该组频道加载到右侧并把焦点交给频道列表 */
    fun expandGroup(index: Int) {
        if (index !in groups.indices) return
        currentGroupIndex = index
        loadGroup(index, false)
        refresh()
        focusChannelList()
    }

    /** 分组列按右键展开当前组频道 */
    fun expandCurrentGroup() {
        expandGroup(currentGroupIndex)
    }

    fun collapseToGroups() {
        focusGroupList()
    }

    /** 退出菜单时回到实际播放频道所在分组：仅浏览分组而未确认播放时，不把浏览状态带出菜单 */
    fun restoreToPlaying() {
        val k = playingKey ?: return
        val groupIndex = groups.indexOfFirst { (_, channels) -> channels.any { key(it) == k } }
        if (groupIndex < 0) return
        currentGroupIndex = groupIndex
        loadGroup(groupIndex, false)
        refresh()
        setGroupSelectionSilently(groupIndex)
        setChannelSelectionSilently(selectedPosition)
    }

    fun isAtFirstChannel(): Boolean =
        if (groupHasFocus()) currentGroupIndex <= 0 else selectedPosition <= 0

    fun isAtLastChannel(): Boolean =
        if (groupHasFocus()) currentGroupIndex >= groups.size - 1
        else currentChannels.isNotEmpty() && selectedPosition >= currentChannels.size - 1

    /** OK 一级展开右侧频道，二级确认播放并关闭菜单 */
    fun confirmFocused() {
        if (groupHasFocus()) {
            expandGroup(currentGroupIndex)
        } else if (channelHasFocus() && selectedPosition in currentChannels.indices) {
            selectAndPlay(selectedPosition)
            onItemClicked?.invoke()
        }
    }

    private fun setGroupSelectionSilently(position: Int) {
        suppressGroupSelection = true
        groupList.setSelection(position)
        suppressGroupSelection = false
    }

    private fun setChannelSelectionSilently(position: Int) {
        suppressChannelSelection = true
        channelList.setSelection(position)
        suppressChannelSelection = false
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
        channelAdapter.notifyDataSetChanged()
        onPlay?.invoke(ch, next)
        return ch to next
    }

    /**
     * 超时换源专用：只切到该频道的下一条来源，不循环；已是最后一条时返回 null。
     * 同时同步菜单里记忆的来源序号。
     */
    fun rememberNextSourceForRecovery(channel: ChannelCatalog.MergedChannel, currentIdx: Int): Int? {
        val next = currentIdx + 1
        if (next >= channel.sources.size) return null
        rememberSource[key(channel)] = next
        if (currentChannel?.let { key(it) == key(channel) } == true) {
            currentSourceIndex = next
        }
        channelAdapter.notifyDataSetChanged()
        return next
    }

    private fun loadGroup(index: Int, playFirst: Boolean) {
        if (index !in groups.indices) return
        currentGroupIndex = index
        currentChannels.clear()
        currentChannels.addAll(groups[index].second)
        selectedPosition = 0
        if (currentChannels.isNotEmpty()) {
            val k = playingKey
            val idx = if (k == null) 0 else currentChannels.indexOfFirst { key(it) == k }.let { if (it >= 0) it else 0 }
            selectedPosition = idx
            val ch = currentChannels[idx]
            currentChannel = ch
            currentSourceIndex = (rememberSource[key(ch)] ?: 0).coerceIn(0, ch.sources.size - 1)
        }
        if (playFirst && currentChannels.isNotEmpty()) selectAndPlay(selectedPosition)
    }

    private fun refresh() {
        groupAdapter.notifyDataSetChanged()
        channelAdapter.notifyDataSetChanged()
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
            channelAdapter.notifyDataSetChanged()
            return
        }
        val idx = (rememberSource[k] ?: 0).coerceIn(0, ch.sources.size - 1)
        currentChannel = ch
        currentSourceIndex = idx
        playingKey = k
        rememberSource[k] = idx
        val prefKey = if (ch.isRadio) KEY_LAST_CHANNEL_RADIO else KEY_LAST_CHANNEL_TV
        prefs.edit().putString(prefKey, k).apply()
        channelAdapter.notifyDataSetChanged()
        setChannelSelectionSilently(position)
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

    private inner class GroupAdapter : BaseAdapter() {
        override fun getCount(): Int = groups.size
        override fun getItem(position: Int): Any = groups[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = makeRow(convertView)
            val nameView = row.getChildAt(0) as TextView
            val badgeView = row.getChildAt(1) as TextView
            val selected = position == currentGroupIndex
            nameView.text = groups[position].first
            badgeView.text = "${groups[position].second.size}"
            nameView.setTextColor(if (selected) Color.WHITE else 0xFFE5E7EB.toInt())
            badgeView.setTextColor(0xFFBFDBFE.toInt())
            badgeView.background = roundBg(0x332563EB, 8)
            row.background = if (selected) roundBg(0x663B82F6, 8) else null
            return row
        }
    }

    private inner class ChannelAdapter : BaseAdapter() {
        override fun getCount(): Int = currentChannels.size
        override fun getItem(position: Int): Any = currentChannels[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = makeRow(convertView)
            val nameView = row.getChildAt(0) as TextView
            val badgeView = row.getChildAt(1) as TextView
            val ch = currentChannels[position]
            val srcIdx = sourceIndexFor(ch)
            val providerText = buildString {
                append(ch.sources[srcIdx].providerGroup)
                if (ch.sources.size > 1) append("  ").append(srcIdx + 1).append('/').append(ch.sources.size)
            }
            val selected = position == selectedPosition
            nameView.text = ch.name
            nameView.setTextColor(if (selected) Color.WHITE else 0xFFE5E7EB.toInt())
            badgeView.text = providerText
            badgeView.setTextColor(0xFFBFDBFE.toInt())
            badgeView.background = roundBg(0x332563EB, 8)
            row.background = if (selected) roundBg(0x663B82F6, 8) else null
            return row
        }
    }

    private fun makeRow(convertView: View?): LinearLayout {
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
            }
            row.addView(nameView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(
                badgeView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                },
            )
        }
        (row.getChildAt(0) as TextView).setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        return row
    }

    private fun roundBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val KEY_LAST_CHANNEL = "last_channel_key"
        const val KEY_LAST_CHANNEL_TV = "last_channel_key_tv"
        const val KEY_LAST_CHANNEL_RADIO = "last_channel_key_radio"
    }
}
