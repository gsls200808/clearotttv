package com.clearotttv.tv.ui

import android.app.AlarmManager
import android.app.AlertDialog
import android.app.Dialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.clearotttv.tv.BuildConfig
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.provider.ChannelCatalog
import com.clearotttv.tv.provider.CredentialStore
import com.clearotttv.tv.provider.Diagnostics
import com.clearotttv.tv.provider.X5Runtime
import com.clearotttv.tv.update.AppUpdater
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** 右侧系统菜单：诊断、系统信息、媒体信息、软件版本；诊断后显示局域网二维码 */
class SystemMenuView(context: Context) : LinearLayout(context) {

    var onClose: (() -> Unit)? = null
    var mediaInfoProvider: (() -> String)? = null
    var modeLabelProvider: (() -> String)? = null
    var onSwitchMode: (() -> Unit)? = null
    var onProviderChanged: (() -> Unit)? = null

    private val items = arrayOf(
        "诊断功能", "凭据管理", "提供商启停", "WebView 诊断", "系统信息", "媒体信息", "电视/广播切换", "关于", "关闭菜单",
    )
    private val modeItemIndex = 6
    private var selectedItem = 0
    private var showingAbout = false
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
    private val checkUpdateButton = Button(context).apply {
        text = "检查更新"
        isFocusable = true
        isFocusableInTouchMode = true
        visibility = GONE
        setOnClickListener { startUpdateCheck() }
    }
    private val updater = AppUpdater(context).apply {
        listener = object : AppUpdater.Listener {
            override fun onUpdateState(state: AppUpdater.State) {
                handler.post { if (showingAbout) renderAbout(state) }
            }

            override fun onUpdateAvailable(info: AppUpdater.UpdateInfo) {
                handler.post { if (showingAbout) showUpdateDialog(info) }
            }
        }
    }
    private val infoBox = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(detailView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(qrView, LayoutParams(dp(180), dp(180)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        addView(
            checkUpdateButton,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            },
        )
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
                    tv.text = if (position == modeItemIndex) {
                        "电视/广播切换（当前：${modeLabelProvider?.invoke() ?: "电视"}）"
                    } else {
                        items[position]
                    }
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
                    1 -> showCredentialDialog()
                    2 -> showProviderToggleDialog()
                    3 -> runWebViewDiagnosis()
                    4 -> showInfo(Diagnostics.systemInfo(context))
                    5 -> showInfo(mediaInfoProvider?.invoke() ?: "暂无媒体信息")
                    6 -> onSwitchMode?.invoke()
                    7 -> showAbout()
                    8 -> onClose?.invoke()
                }
            }
        }
        addView(list, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44) * items.size))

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

    fun onResume() {
        updater.resumePendingInstall()
    }

    private fun showInfo(text: String) {
        showingAbout = false
        checkUpdateButton.visibility = GONE
        qrView.visibility = GONE
        detailView.text = text
    }

    private fun showAbout() {
        showingAbout = true
        qrView.visibility = GONE
        checkUpdateButton.visibility = VISIBLE
        renderAbout(updater.currentState)
        checkUpdateButton.requestFocus()
    }

    private fun renderAbout(state: AppUpdater.State) {
        detailView.text = buildString {
            append("clearOTTTV\n")
            append(Diagnostics.appInfo(context)).append('\n')
            append("GitHub：https://github.com/gsls200808/clearotttv\n")
            append("检查更新后可点击“立即更新”下载并安装，或选择“先预下载后更新”提前下载安装包、之后一键安装；安装包适配当前版本和 ABI，优先直连 GitHub，失败后依次尝试 gh-proxy.com、katch.ggnb.top 镜像。")
            if (state.message.isNotEmpty()) {
                append("\n\n").append(state.message)
            }
        }
        checkUpdateButton.isEnabled = !state.busy
        checkUpdateButton.text = when {
            state.busy && state.progress >= 0 -> "下载中 ${state.progress}%"
            state.busy -> "检查/下载中..."
            else -> "检查更新"
        }
    }

    private fun startUpdateCheck() {
        if (!checkUpdateButton.isEnabled) return
        showingAbout = true
        renderAbout(AppUpdater.State(true, "正在检查更新..."))
        updater.checkForUpdate()
    }

    private fun showUpdateDialog(info: AppUpdater.UpdateInfo) {
        val dialog = AlertDialog.Builder(context)
            .setTitle("发现新版本 ${info.tag}")
            .setMessage("当前版本 v${info.currentVersion}，可立即更新，或先预下载安装包稍后更新。")
            .setPositiveButton("立即更新") { d, _ ->
                d.dismiss()
                startUpdateDownload()
            }
            .setNeutralButton("先预下载后更新") { d, _ ->
                d.dismiss()
                startPreDownload()
            }
            .setNegativeButton("稍后", null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    private fun startUpdateDownload() {
        showingAbout = true
        renderAbout(AppUpdater.State(true, "准备下载更新..."))
        updater.downloadAndInstallUpdate()
    }

    private fun startPreDownload() {
        showingAbout = true
        renderAbout(AppUpdater.State(true, "准备预下载更新..."))
        updater.downloadUpdateOnly()
    }

    private fun showCredentialDialog() {
        CredentialStore.init(context)
        val url = Diagnostics.lanIp()?.let { "http://$it:${ApiForegroundService.PORT}/credential" }
        val dialog = Dialog(context)
        val title = TextView(context).apply {
            text = "凭据管理"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(10))
        }
        val qr = ImageView(context).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            val bitmap = url?.let { qrBitmap(it, dp(220)) }
            if (bitmap != null) setImageBitmap(bitmap) else visibility = GONE
        }
        val urlText = TextView(context).apply {
            text = if (url != null) "配置地址：$url" else "未获取到局域网 IP，无法生成二维码"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFF93C5FD.toInt())
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8), 0, dp(4))
        }
        val statusText = TextView(context).apply {
            val fhx = if (CredentialStore.fhxCredentials().configured) "已配置" else "未配置"
            val cbn = if (CredentialStore.cbnCredentials().configured) "已配置" else "未配置"
            val btime = if (CredentialStore.btimeCredentials().configured) "已配置" else "未配置"
            val tianyi = if (CredentialStore.tianyiCredentials().configured) "已配置" else "未配置"
            val sichuan = if (CredentialStore.sichuanCredentials().configured) "已配置" else "未配置"
            text = "凤凰秀：$fhx · 中国广电：$cbn · 北京时间：$btime · 天翼超高清：$tianyi · 四川观察：$sichuan"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFFE5E7EB.toInt())
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val hint = TextView(context).apply {
            text = "使用手机扫描二维码，在局域网页面配置凤凰秀账号及中国广电、北京时间、天翼超高清、四川观察短信登录凭据。\n" +
                "配置后凤凰秀可切换 FHD 清晰度，中国广电解锁 CCTV/卫视频道，北京时间解锁北京卫视与 BRTV 频道，" +
                "天翼超高清解锁卫视与轮播频道，四川观察解锁四川卫视、四川新闻与四川4K等频道。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFF9CA3AF.toInt())
            setPadding(0, 0, 0, dp(10))
        }
        val closeButton = Button(context).apply {
            text = "关闭"
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            addView(closeButton, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val root = LinearLayout(context).apply {
            orientation = VERTICAL
            setBackgroundColor(0xFF111827.toInt())
            setPadding(dp(20), dp(18), dp(20), dp(16))
            addView(title, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                qr,
                LayoutParams(dp(220), dp(220)).apply { gravity = Gravity.CENTER_HORIZONTAL }
            )
            addView(urlText, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(statusText, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(hint, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(actions, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.setLayout(
            minOf(dp(560), resources.displayMetrics.widthPixels * 3 / 5),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
        closeButton.requestFocus()
    }

    /** 提供商启停：上下选行、OK 切换启用禁用或进入「市区县」二级、返回键回上一级/关闭 */
    private fun showProviderToggleDialog() {
        CredentialStore.init(context)
        val all = ChannelCatalog.providerSummaries()
        val cityItems = all.filter { it.city }
        val cityParent = ChannelCatalog.ProviderInfo(
            module = "",
            label = ChannelCatalog.CITY_PROVIDER_PARENT,
            totalCount = cityItems.sumOf { it.totalCount },
            tvCount = cityItems.sumOf { it.tvCount },
            radioCount = cityItems.sumOf { it.radioCount },
        )
        val rootItems = all.filter { !it.city } + cityParent
        var inCity = false
        var selected = 0
        val dialog = Dialog(context)

        fun items(): List<ChannelCatalog.ProviderInfo> = if (inCity) cityItems else rootItems

        fun statusText(info: ChannelCatalog.ProviderInfo): String {
            if (!inCity && info.module.isEmpty()) {
                val enabledCount = cityItems.count { CredentialStore.isProviderEnabled(it.module) }
                return when (enabledCount) {
                    0 -> "禁用"
                    cityItems.size -> "启用"
                    else -> "部分"
                }
            }
            return if (CredentialStore.isProviderEnabled(info.module)) "启用" else "禁用"
        }

        fun row(info: ChannelCatalog.ProviderInfo?, focused: Boolean): View {
            val status = info?.let { statusText(it) }
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = roundBg(if (focused) 0x663B82F6 else 0x22FFFFFF, 6)
            }
            val name = TextView(context).apply {
                text = info?.label ?: "提供商"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(if (focused) Color.WHITE else 0xFFE5E7EB.toInt())
            }
            row.addView(name, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
            val counts = TextView(context).apply {
                text = if (info == null) {
                    "总数 / 电视 / 广播"
                } else {
                    "${info.totalCount} / ${info.tvCount} / ${info.radioCount}"
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(0xFF93C5FD.toInt())
                gravity = Gravity.CENTER_HORIZONTAL
            }
            row.addView(counts, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
            val statusView = TextView(context).apply {
                text = status ?: "状态"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(when (status) {
                    null -> 0xFF9CA3AF.toInt()
                    "启用" -> 0xFF86EFAC.toInt()
                    "禁用" -> 0xFFFCA5A5.toInt()
                    else -> 0xFFFDE68A.toInt()
                })
                gravity = Gravity.CENTER_HORIZONTAL
            }
            row.addView(statusView, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.6f))
            return row
        }

        val title = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(6))
        }
        val hint = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFF9CA3AF.toInt())
            setPadding(0, 0, 0, dp(8))
        }
        var updateLevel: () -> Unit = {}
        val listAdapter = object : BaseAdapter() {
            override fun getCount(): Int = items().size
            override fun getItem(position: Int): ChannelCatalog.ProviderInfo = items()[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
                row(items()[position], position == selected)
        }
        val list = ListView(context).apply {
            divider = ColorDrawable(0x22FFFFFF)
            dividerHeight = 1
            selector = ColorDrawable(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = true
            adapter = listAdapter
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (position == selected) return
                    selected = position
                    listAdapter.notifyDataSetChanged()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            setOnItemClickListener { _, _, position, _ ->
                val info = items()[position]
                selected = position
                if (!inCity && info.module.isEmpty()) {
                    inCity = true
                    selected = 0
                    updateLevel()
                } else {
                    CredentialStore.setProviderEnabled(info.module, !CredentialStore.isProviderEnabled(info.module))
                    onProviderChanged?.invoke()
                    listAdapter.notifyDataSetChanged()
                    setSelection(position)
                }
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && inCity) {
                        inCity = false
                        selected = rootItems.size - 1
                        updateLevel()
                        return@setOnKeyListener true
                    }
                    if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
                        selectedItemPosition in items().indices
                    ) {
                        val pos = selectedItemPosition
                        performItemClick(getChildAt(pos - firstVisiblePosition), pos, listAdapter.getItemId(pos))
                        return@setOnKeyListener true
                    }
                }
                false
            }
        }
        updateLevel = {
            title.text = if (inCity) ChannelCatalog.CITY_PROVIDER_PARENT else "提供商启停"
            hint.text = if (inCity) {
                "上下键选择 · OK 启用/禁用 · 返回键或左键回到上一级（共 ${cityItems.size} 个市县平台）"
            } else {
                "上下键选择 · OK 启用/禁用或进入市区县 · 返回键关闭（共 ${rootItems.size} 项）"
            }
            listAdapter.notifyDataSetChanged()
            list.setSelection(selected)
            list.requestFocus()
        }
        val closeButton = Button(context).apply {
            text = "关闭"
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        val root = LinearLayout(context).apply {
            orientation = VERTICAL
            setBackgroundColor(0xFF111827.toInt())
            setPadding(dp(18), dp(16), dp(18), dp(14))
            addView(title, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(hint, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(row(null, false), LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(list, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) })
            addView(
                closeButton,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.END
                    topMargin = dp(10)
                },
            )
        }
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN && inCity) {
                inCity = false
                selected = rootItems.size - 1
                updateLevel()
                true
            } else {
                false
            }
        }
        dialog.window?.setLayout(
            minOf(dp(720), resources.displayMetrics.widthPixels * 4 / 5),
            minOf(dp(640), resources.displayMetrics.heightPixels * 3 / 4),
        )
        dialog.show()
        updateLevel()
    }

    private fun runDiagnosis() {
        showingAbout = false
        checkUpdateButton.visibility = GONE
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

    private fun runWebViewDiagnosis() {
        showingAbout = false
        checkUpdateButton.visibility = GONE
        qrView.visibility = GONE
        detailView.text = "WebView 检测中..."
        Thread {
            val result = try {
                Diagnostics.webViewDiagnosis(context)
            } catch (e: Exception) {
                Diagnostics.WebViewCheck(
                    ok = false,
                    needsInstall = true,
                    report = "WebView 检测失败：${e.message}",
                    json = "{}",
                )
            }
            handler.post {
                detailView.text = result.report
                showWebViewDialog(result)
            }
        }.apply { isDaemon = true }.start()
    }

    private fun showWebViewDialog(check: Diagnostics.WebViewCheck) {
        val dialog = Dialog(context)
        var restartReady = false
        val needsX5Apk = check.needsInstall && Build.VERSION.SDK_INT < 23 && !BuildConfig.X5_OFFLINE && !BuildConfig.WASM_NATIVE

        val title = TextView(context).apply {
            text = if (BuildConfig.WASM_NATIVE) "运行诊断" else "WebView 诊断"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(10))
        }
        val message = TextView(context).apply {
            text = check.report
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0xFFE5E7EB.toInt())
            setPadding(0, 0, 0, dp(10))
        }
        val statusText = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFF93C5FD.toInt())
            visibility = if (check.needsInstall) VISIBLE else GONE
            text = when {
                BuildConfig.WASM_NATIVE -> "wasm3 原生运行时不可用，请查看上方诊断信息"
                needsX5Apk -> "请下载带 X5 的安装包（文件名含 -x5-）"
                check.needsInstall -> "点击“安装 X5 内核”后按提示操作"
                else -> ""
            }
        }
        val installButton = Button(context).apply {
            text = "安装 X5 内核"
            isFocusable = true
            visibility = if (check.needsInstall && !needsX5Apk && !BuildConfig.WASM_NATIVE) VISIBLE else GONE
            setOnClickListener {
                if (restartReady) {
                    restartApp()
                } else {
                    isEnabled = false
                    text = "正在启动安装..."
                    X5Runtime.install(context)
                }
            }
        }
        val closeButton = Button(context).apply {
            text = "关闭"
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            addView(installButton, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(closeButton, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            })
        }
        val root = LinearLayout(context).apply {
            orientation = VERTICAL
            setBackgroundColor(0xFF111827.toInt())
            setPadding(dp(20), dp(18), dp(20), dp(16))
            addView(title, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(message, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(statusText, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(actions, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            })
        }

        val listener: X5Runtime.Listener? = if (BuildConfig.WASM_NATIVE) null else object : X5Runtime.Listener {
            override fun onStatus(status: X5Runtime.Status) {
                handler.post {
                    if (!dialog.isShowing) return@post
                    statusText.visibility = VISIBLE
                    statusText.text = if (needsX5Apk) {
                        "请下载带 X5 的安装包（文件名含 -x5-）\n${status.message}"
                    } else {
                        status.message
                    }
                    if (status.installReady && status.initialized) {
                        restartReady = true
                        installButton.isEnabled = true
                        installButton.text = "重启应用生效"
                    } else if (status.needsRestart) {
                        restartReady = true
                        installButton.isEnabled = true
                        installButton.text = "重启应用"
                    } else if (status.installing) {
                        restartReady = false
                        installButton.isEnabled = false
                        installButton.text = "安装中..."
                    } else if (status.downloading) {
                        restartReady = false
                        installButton.isEnabled = false
                        installButton.text = "安装中 ${status.progress}%"
                    } else if (status.message.contains("失败")) {
                        restartReady = false
                        installButton.isEnabled = true
                        installButton.text = "重试安装"
                    } else {
                        restartReady = false
                        installButton.isEnabled = true
                        installButton.text = "安装 X5 内核"
                    }
                }
            }
        }

        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener { listener?.let { X5Runtime.removeListener(it) } }
        dialog.window?.setLayout(
            minOf(dp(760), resources.displayMetrics.widthPixels * 3 / 5),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        dialog.show()
        listener?.let { X5Runtime.addListener(it) }
        if (!restartReady && check.needsInstall && !BuildConfig.WASM_NATIVE) installButton.requestFocus() else closeButton.requestFocus()
    }

    private fun restartApp() {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val flags = if (Build.VERSION.SDK_INT >= 23) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getActivity(context.applicationContext, 0, launchIntent, flags)
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        alarm?.set(AlarmManager.RTC, System.currentTimeMillis() + 500, pending)
        val ctx = context
        if (ctx is android.app.Activity) ctx.finish()
        Runtime.getRuntime().exit(0)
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
