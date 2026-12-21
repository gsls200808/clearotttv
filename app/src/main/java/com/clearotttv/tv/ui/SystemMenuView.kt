package com.clearotttv.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.provider.Diagnostics
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** 右侧系统菜单：诊断、系统信息、软件版本；诊断后显示局域网二维码 */
class SystemMenuView(context: Context) : LinearLayout(context) {

    var onClose: (() -> Unit)? = null

    private val items = arrayOf("诊断功能", "系统信息", "软件版本信息", "关闭菜单")
    private var selectedItem = 0
    private val handler = Handler(Looper.getMainLooper())
    private val detailView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(0xFFE5E7EB.toInt())
        setPadding(dp(4), dp(12), dp(4), dp(4))
        text = "选择一项查看详情"
    }
    private val qrView = ImageView(context).apply {
        visibility = GONE
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(0, dp(12), 0, dp(8))
    }
    private val infoBox = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(detailView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(qrView, LayoutParams(dp(180), dp(180)).apply { gravity = Gravity.CENTER_HORIZONTAL })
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
            val menuAdapter = object : BaseAdapter() {
                override fun getCount(): Int = items.size
                override fun getItem(position: Int): Any = items[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val tv = (convertView as? TextView) ?: TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    val selected = position == this@SystemMenuView.selectedItem
                    tv.text = items[position]
                    tv.setTextColor(if (selected) Color.WHITE else 0xFFE5E7EB.toInt())
                    tv.background = roundBg(if (selected) 0x663B82F6 else 0x22FFFFFF, 8)
                    return tv
                }
            }
            adapter = menuAdapter
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (position == this@SystemMenuView.selectedItem) return
                    this@SystemMenuView.selectedItem = position
                    menuAdapter.notifyDataSetChanged()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            setOnItemClickListener { _, _, position, _ ->
                when (position) {
                    0 -> runDiagnosis()
                    1 -> showInfo(Diagnostics.systemInfo(context))
                    2 -> showInfo(Diagnostics.appInfo(context))
                    3 -> onClose?.invoke()
                }
            }
        }
        addView(list, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48) * items.size))

        val divider = View(context).apply { setBackgroundColor(0x33FFFFFF) }
        addView(divider, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = dp(10) })

        val scroll = ScrollView(context).apply { addView(infoBox) }
        addView(scroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun focusList() {
        val list = getChildAt(1) as? ListView ?: return
        list.requestFocus()
        list.setSelection(0)
    }

    private fun showInfo(text: String) {
        qrView.visibility = GONE
        detailView.text = text
    }

    private fun runDiagnosis() {
        qrView.visibility = GONE
        detailView.text = "检测中..."
        Thread {
            val result = try {
                Diagnostics.fullDiagnosis(context)
            } catch (e: Exception) {
                "诊断失败：${e.message}"
            }
            val url = Diagnostics.lanIp()?.let { "http://$it:${ApiForegroundService.PORT}/diag.html" }
            handler.post {
                detailView.text = buildString {
                    append(result)
                    if (url != null) append("\n\n局域网地址：").append(url)
                    else append("\n\n未获取到局域网 IP，二维码不可用")
                }
                if (url != null) {
                    val bitmap = qrBitmap(url, dp(180))
                    if (bitmap != null) {
                        qrView.setImageBitmap(bitmap)
                        qrView.visibility = VISIBLE
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun qrBitmap(text: String, size: Int): Bitmap? = try {
        val hints = mapOf<EncodeHintType, Any>(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 1,
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
        for (x in 0 until matrix.width) {
            for (y in 0 until matrix.height) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
        }
        bitmap
    } catch (e: Exception) {
        null
    }

    private fun roundBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
