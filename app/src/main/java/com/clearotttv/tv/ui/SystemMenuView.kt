package com.clearotttv.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.clearotttv.tv.provider.Diagnostics

/** 右侧系统菜单：诊断、系统信息、软件版本 */
class SystemMenuView(context: Context) : LinearLayout(context) {

    var onClose: (() -> Unit)? = null

    private val items = arrayOf("诊断功能", "系统信息", "软件版本信息", "关闭菜单")
    private val handler = Handler(Looper.getMainLooper())
    private val detailView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(0xFFE5E7EB.toInt())
        setPadding(dp(4), dp(12), dp(4), dp(4))
        text = "选择一项查看详情"
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(0xF0111826.toInt())
        setPadding(dp(16), dp(16), dp(12), dp(16))

        val title = TextView(context).apply {
            text = "系统菜单"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, 0, dp(12))
        }
        addView(title, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val list = ListView(context).apply {
            setDivider(null)
            selector = ColorDrawable(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            adapter = object : BaseAdapter() {
                override fun getCount(): Int = items.size
                override fun getItem(position: Int): Any = items[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val tv = (convertView as? TextView) ?: TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        setTextColor(0xFFE5E7EB.toInt())
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    tv.text = items[position]
                    tv.background = roundBg(0x33FFFFFF, 8)
                    return tv
                }
            }
            setOnItemClickListener { _, _, position, _ ->
                when (position) {
                    0 -> runDiagnosis()
                    1 -> detailView.text = Diagnostics.systemInfo(context)
                    2 -> detailView.text = Diagnostics.appInfo()
                    3 -> onClose?.invoke()
                }
            }
        }
        addView(list, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48) * items.size))

        val divider = View(context).apply { setBackgroundColor(0x33FFFFFF) }
        addView(divider, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = dp(10) })

        val scroll = ScrollView(context).apply { addView(detailView) }
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun focusList() {
        val list = getChildAt(1) as? ListView ?: return
        list.requestFocus()
        list.setSelection(0)
    }

    private fun runDiagnosis() {
        detailView.text = "检测中..."
        Thread {
            val result = try {
                Diagnostics.fullDiagnosis()
            } catch (e: Exception) {
                "诊断失败：${e.message}"
            }
            handler.post { detailView.text = result }
        }.apply { isDaemon = true }.start()
    }

    private fun roundBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
