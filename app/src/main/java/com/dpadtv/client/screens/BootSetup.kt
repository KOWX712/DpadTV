package com.dpadtv.client.screens

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.AppStatus
import com.dpadtv.client.data.LiveSource
import com.dpadtv.client.data.SourceConfig
import com.dpadtv.client.databinding.ComponentSettingRowBinding
import com.dpadtv.client.databinding.ItemTextRowBinding
import com.dpadtv.client.databinding.ScreenBootBinding
import com.dpadtv.client.databinding.ScreenFileBrowserBinding
import com.dpadtv.client.databinding.ScreenInputBinding
import com.dpadtv.client.databinding.ScreenSetupCompactBinding
import com.dpadtv.client.ui.dp

class BootSetup(private val host: MainActivity) {
    /** 设置页是否展开「服务器连接」区块。已连接时默认收起（低频操作不占首屏） */
    private var setupShowFields = false

    /** 启动页：先自动连服务器（同时拉取服务端下发的片源配置），再进首页。 */
    internal fun showBoot(): Unit = host.run {
        currentScreen = "boot"
        val binding = ScreenBootBinding.inflate(layoutInflater)
        binding.bootBaseUrl.text = api.baseUrl
        binding.bootReconnect.setOnClickListener { autoConnect() }
        binding.bootManualSetup.setOnClickListener { showSetup() }
        // 垂直水平居中，别让开机画面孤零零挂在左上角（由 screen_boot.xml 的 gravity=center 实现）
        setScreen(binding.root)
        autoConnect()
    }

    internal fun autoConnect(): Unit = host.run {
        runApi(host.getString(R.string.connecting_server), {
            val first = api.status()
            val st = if (first.passwordRequired && !first.verified) {
                api.login(prefs.password)
            } else {
                first
            }
            // 服务端还可能下发 DEFAULT_SUBSCRIPTIONS（订阅链接），需要再解析一次；
            // 解析失败（例如内网地址被防 SSRF 拦掉）不影响其它通道
            val subSources = if (prefs.sources().isEmpty() && st.defaultSources.isEmpty()) {
                st.defaultSubscriptions.flatMap { url ->
                    runCatching { api.importSourceList(url) }.getOrDefault(emptyList())
                }
            } else {
                emptyList()
            }
            st to subSources
        }, { (st, subSources) ->
            seedFromServer(st, subSources)
            showRecommend()
        })
    }

    /**
     * 用服务端下发的配置填充本地：这就是「NAS 上配好了片源，客户端不用再配」的通道。
     * 只在本地为空时填充，不覆盖用户自己加过的源。
     */
    internal fun seedFromServer(st: AppStatus, extraSources: List<SourceConfig> = emptyList()): Unit = host.run {
        val serverSources = st.defaultSources + extraSources
        if (prefs.sources().isEmpty() && serverSources.isNotEmpty()) {
            prefs.saveSources(serverSources)
            toast(host.getString(R.string.synced_sources, serverSources.size))
        }
        if (prefs.liveUrls().isEmpty() && st.defaultLiveSources.isNotEmpty()) {
            prefs.saveLiveUrls(st.defaultLiveSources)
            prefs.activeLiveUrl = st.defaultLiveSources.first()
        }
    }

    /* --------------------------------------------------------- 源列表的导入 */

    /**
     * 所有导入入口最终都走这里：一份文本 → 片源（含网页版导出格式）→ 直播源。
     * 导入是「按 URL 去重追加」，重复导入不会产生重复项。
     */
    internal fun importText(text: String): Unit = host.run {
        val sources = api.parseSourceList(text)
        val lives = api.parseLiveSources(text)
        if (sources.isEmpty() && lives.isEmpty()) {
            toast(host.getString(R.string.parse_sources_failed))
            return
        }
        val added = prefs.addSources(sources)
        var liveAdded = 0
        if (lives.isNotEmpty()) {
            val current = prefs.liveSources()
            for (src in lives) {
                val idx = current.indexOfFirst { it.url == src.url }
                when {
                    idx < 0 -> {
                        current.add(src)
                        liveAdded++
                    }

                    current[idx].name.isEmpty() && src.name.isNotEmpty() -> current[idx] = src
                }
            }
            prefs.saveLiveSources(current)
            if (prefs.activeLiveUrl.isEmpty()) prefs.activeLiveUrl = current.first().url
        }
        val liveNote = if (liveAdded > 0) host.getString(R.string.live_added_note, liveAdded) else ""
        toast(host.getString(R.string.import_sources_result, sources.size, added, liveNote))
        showSources()
    }

    /** 用系统文件选择器（SAF）读 JSON：不需要任何存储权限，U 盘/下载目录都能选。 */
    internal fun pickJsonFile(): Unit = host.run {
        try {
            openDocument()
        } catch (_: Exception) {
            // 电视/投影仪常把 DocumentsUI 精简掉 —— 退回内置文件浏览器
            toast(host.getString(R.string.no_file_picker))
            showFileBrowser()
        }
    }

    /* ------------------------------------------------- 内置文件浏览器（无 SAF 时） */

    internal var browsePath = "/storage"

    /** 请求读存储权限（API 23+）。已授权则直接返回 true。 */
    internal fun ensureReadPermission(): Boolean = host.run {
        if (Build.VERSION.SDK_INT >= 33) return true // 33+ 由 SAF 负责，这里不折腾
        val granted = checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestStoragePermission()
        }
        return granted
    }

    /**
     * 简易文件浏览器：只列目录与 .json，纯 D-pad 操作。
     * 起点 /storage（U 盘一般挂在 /storage/xxxx-xxxx 或 /mnt/media_rw）。
     */
    /** 判断是不是可导入的文本类文件 */
    internal fun isImportableFile(name: String): Boolean {
        val n = name.lowercase()
        return n.endsWith(".json") || n.endsWith(".txt") ||
                n.endsWith(".m3u") || n.endsWith(".m3u8")
    }

    /**
     * Android 11+ 的分区存储下，直接 listFiles() 常常返回空。
     * 这里依次试几个常见位置，返回第一个「存在且能列出内容」的目录，
     * 让内置浏览器至少有个能用的起点（U 盘 / 下载目录 / 内置存储根）。
     */
    @SuppressLint("SdCardPath")
    internal fun findReadableStorageRoot(): String? {
        val candidates = mutableListOf(
            "/sdcard/Download",
            "/storage/emulated/0/Download",
            "/sdcard",
            "/storage/emulated/0",
            "/mnt/media_rw",
            "/storage",
        )
        runCatching {
            java.io.File("/storage").listFiles()?.forEach { f ->
                if (f.isDirectory) candidates.add(f.absolutePath)
            }
        }
        for (p in candidates) {
            val dir = java.io.File(p)
            if (dir.isDirectory && dir.listFiles()?.isNotEmpty() == true) return p
        }
        return null
    }

    @SuppressLint("SdCardPath")
    internal fun showFileBrowser(path: String = browsePath): Unit = host.run {
        currentScreen = "files"
        if (!ensureReadPermission()) return
        val dir = java.io.File(path)
        browsePath = dir.absolutePath

        val entries = ArrayList<Pair<String, java.io.File>>()
        dir.parentFile?.let { entries.add(host.getString(R.string.parent_dir) to it) }
        val children = dir.listFiles()?.sortedWith(
            compareBy({ !it.isDirectory }, { it.name.lowercase() }),
        ).orEmpty()
        children.forEach { f ->
            val name = if (f.isDirectory) "📁  " + f.name else "📄  " + f.name
            entries.add(name to f)
        }

        val binding = ScreenFileBrowserBinding.inflate(layoutInflater)
        binding.filePath.text = browsePath
        binding.fileBack.setOnClickListener { showSources() }
        binding.fileSdcard.setOnClickListener { showFileBrowser("/sdcard") }
        binding.fileStorage.setOnClickListener { showFileBrowser("/storage") }
        binding.fileAutoFind.setOnClickListener {
            val found = findReadableStorageRoot()
            if (found != null) {
                showFileBrowser(found)
            } else {
                toast(host.getString(R.string.storage_restricted))
            }
        }

        // 顶部栏是横向滚动容器：左右键若找不到可见邻居，就吞掉按键，避免焦点跑到屏幕外
        val bar = binding.fileButtonBar
        for (bi in 0 until bar.childCount) {
            val bv = bar.getChildAt(bi)
            bv.setOnKeyListener { view, code, ev ->
                ev.action == android.view.KeyEvent.ACTION_DOWN && if (code == android.view.KeyEvent.KEYCODE_DPAD_LEFT ||
                    code == android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                ) {
                    val dir = if (code == android.view.KeyEvent.KEYCODE_DPAD_LEFT) {
                        View.FOCUS_LEFT
                    } else {
                        View.FOCUS_RIGHT
                    }
                    val next = view.focusSearch(dir)
                    // 没有邻居，或邻居不可见（在滚动区域外）时，消费掉按键
                    // 只允许在按钮栏内部移动：邻居跑到栏外（比如海报格子）就吞掉按键
                    next == null || next.parent !== bar
                } else {
                    false
                }
            }
        }

        if (entries.isEmpty()) {
            binding.fileEmptyHint.visibility = View.VISIBLE
        } else {
            val onEntry: (Int) -> Unit = { idx ->
                val f = entries[idx].second
                if (f.isDirectory) {
                    showFileBrowser(f.absolutePath)
                } else if (!isImportableFile(f.name)) {
                    toast(host.getString(R.string.unsupported_file))
                } else {
                    runApi(host.getString(R.string.reading_file), { f.readText() }, { text -> importText(text) })
                }
            }
            val listView = binding.fileList
            listView.adapter = object : BaseAdapter() {
                override fun getCount() = entries.size
                override fun getItem(position: Int): Any = entries[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    // 行布局复用共享的 item_text_row.xml（根即 TextView，样式/焦点环与旧代码一致）
                    val row = (convertView as? TextView)?.let { ItemTextRowBinding.bind(it) }
                        ?: ItemTextRowBinding.inflate(layoutInflater, parent, false)
                    val tv = row.textRow
                    tv.text = entries[position].first
                    tv.setOnClickListener { onEntry(position) }
                    return tv
                }
            }
            listView.setOnItemClickListener { _, _, position, _ -> onEntry(position) }
            // 有些遥控器/模拟器的 OK 键不走 onItemClick，这里显式兜底，保证按下去一定有反应
            listView.setOnKeyListener { _, keyCode, event ->
                val isOk = keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER ||
                        keyCode == android.view.KeyEvent.KEYCODE_ENTER ||
                        keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
                if (event.action == android.view.KeyEvent.ACTION_DOWN && isOk) {
                    val pos = listView.selectedItemPosition
                    if (pos >= 0) {
                        onEntry(pos)
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
            listView.visibility = View.VISIBLE
        }
        setScreen(binding.root)
    }

    /* ------------------------------------------------------------- 设置界面 */

    /** 设置页入口：已连接时只保留高频操作，连接设置收进「修改服务器设置」 */
    /**
     * 设置页入口。
     * 其余情况（从菜单、返回键回来）自动收起 —— 之前这个标志一旦置真就永不复位，
     * 导致改过一次服务器之后，再进设置永远是展开态、页脚也被挤掉。
     */
    internal fun showSetup(): Unit = host.run {
        currentScreen = "setup"
        val hasServer = prefs.serverUrl.isNotEmpty()
        if (hasServer) showSetupCompact() else showServerSettings()
    }

    /* ------------------------------------------------------------- 播放设置 */

    /** 把标题/当前值/点击回调写进共享的 component_setting_row 布局。 */
    private fun bindRow(
        row: ComponentSettingRowBinding,
        title: String,
        value: String = "",
        onClick: () -> Unit,
    ) {
        row.rowTitle.text = title
        // 原来的 settingRow() 在没有 value 时根本不添加那个 TextView，这里用 GONE 对齐
        if (value.isEmpty()) {
            row.rowValue.visibility = View.GONE
        } else {
            row.rowValue.text = value
        }
        row.settingRow.setOnClickListener { onClick() }
    }

    internal fun showSetupCompact(): Unit = host.run {
        val sources = prefs.sources()
        val enabledCount = sources.count { it.enabled }
        val binding = ScreenSetupCompactBinding.inflate(layoutInflater)
        binding.setupServerUrl.text = prefs.serverUrl

        // 设置项按「内容 / 播放 / 界面 / 服务器」分组：
        // 原来 7 个按钮平铺，谁高频谁低频完全看不出来，也没有任何当前值。
        bindRow(
            binding.rowSources, host.getString(R.string.source_management),
            host.getString(R.string.sources_enabled_count, enabledCount, sources.size)
        ) { showSources() }
        bindRow(
            binding.rowLive, host.getString(R.string.live_source),
            host.getString(R.string.live_count, prefs.liveUrls().size)
        ) {
            liveChannels = emptyList()
            showLive()
        }
        bindRow(binding.rowPlayback, host.getString(R.string.playback_settings), playSettingsSummary()) { showPlaySettings() }
        bindRow(binding.rowHomeBar, host.getString(R.string.homebar_settings)) { showHomeBarSettings() }
        val doubanCategoryCount = prefs.doubanCategories().size
        bindRow(
            binding.rowDoubanCategories, host.getString(R.string.douban_categories_settings),
            if (doubanCategoryCount == 0) host.getString(R.string.douban_categories_builtin)
            else host.getString(R.string.douban_categories_count, doubanCategoryCount)
        ) { showDoubanCategorySettings() }
        bindRow(
            binding.rowUpdateBanner, host.getString(R.string.update_banner_setting),
            if (prefs.updateBannerEnabled) host.getString(R.string.on) else host.getString(R.string.off)
        ) {
            prefs.updateBannerEnabled = !prefs.updateBannerEnabled
            showSetup()
        }
        bindRow(
            binding.rowLaunchOnBoot, host.getString(R.string.launch_on_boot_setting),
            if (prefs.launchOnBoot) host.getString(R.string.on) else host.getString(R.string.off)
        ) {
            prefs.launchOnBoot = !prefs.launchOnBoot
            showSetup()
        }
        bindRow(binding.rowServerAddress, host.getString(R.string.server_address), prefs.serverUrl) { showServerSettings() }
        bindRow(binding.rowClearCache, host.getString(R.string.clear_cache), cacheSummary()) { showClearCache() }

        binding.setupHome.setOnClickListener { showRecommend() }
        host.updateInfo.footerView = githubFooter().also { binding.setupFooterHost.addView(it) }
        setScreen(binding.root)
    }

    /* --------------------------------------------------------------- 添加片源 */

    /** 统一样式的输入页：替代 AlertDialog，风格与全站一致（白框 + 按钮） */
    internal fun inputPage(
        title: String,
        hint: String,
        value: String = "",
        multiline: Boolean = false,
        backTo: () -> Unit = { host.showAddSource() },
        onOk: (String) -> Unit,
    ): Unit = host.run {
        currentScreen = "input"
        inputBackTo = backTo
        val binding = ScreenInputBinding.inflate(layoutInflater)
        binding.inputTitle.text = title
        binding.inputBack.setOnClickListener { backTo() }

        val input = binding.inputField.root
        input.setHint(hint)
        // 首次布局前控件宽度是 0，此时 setText 会算出横向滚动偏移，布局撑开后开头字符被裁掉。
        // post{} 无效（在布局前执行），所以等第一次布局真正完成后再写入文字。
        if (value.isNotEmpty()) {
            input.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View, left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                ) {
                    v.removeOnLayoutChangeListener(this)
                    (v as EditText).setText(value)
                    v.setSelection(value.length)
                    v.scrollTo(0, 0)
                }
            })
        }
        if (multiline) {
            input.isSingleLine = false
            input.minLines = 8
            input.maxLines = 14
            // 输入框不放大：放大后它会比父容器宽出 46px，实测会导致聚焦状态首字符渲染异常
            input.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300)
            )
        }
        binding.inputConfirm.setOnClickListener { onOk(input.text.toString().trim()) }
        setScreen(binding.root)
        input.requestFocus()
    }

    internal fun importServerConfig(): Unit = host.run {
        runApi(host.getString(R.string.reading_server_config), {
            val st = api.status()
            // 订阅里通常同时带片源和直播源，一起取回来
            val pairs = st.defaultSubscriptions.map { u ->
                runCatching { api.importSubscription(u) }
                    .getOrDefault(emptyList<SourceConfig>() to emptyList())
            }
            val subs = pairs.flatMap { it.first }
            // 直播源有两个来源：服务端直接配的 DEFAULT_LIVE_SOURCES + 订阅文件里的 liveSources
            val subLives = pairs.flatMap { it.second }
            val serverLives = st.defaultLiveSources.map { LiveSource("", it) }
            Triple(st, subs, (serverLives + subLives).distinctBy { it.url })
        }, { (st, subs, lives) ->
            val all = st.defaultSources + subs
            val added = if (all.isEmpty()) 0 else prefs.addSources(all)

            var liveAdded = 0
            if (lives.isNotEmpty()) {
                val cur = prefs.liveSources()
                lives.forEach { src ->
                    val idx = cur.indexOfFirst { it.url == src.url }
                    when {
                        idx < 0 -> {
                            cur.add(src)
                            liveAdded++
                        }
                        // 老数据只存了地址：这次拿到了名字就补上，不然界面上永远是一串链接
                        cur[idx].name.isEmpty() && src.name.isNotEmpty() -> cur[idx] = src
                    }
                }
                prefs.saveLiveSources(cur)
                if (prefs.activeLiveUrl.isEmpty()) prefs.activeLiveUrl = cur.firstOrNull()?.url.orEmpty()
            }

            if (all.isEmpty() && lives.isEmpty()) {
                toast(host.getString(R.string.server_no_sources))
                return@runApi
            }
            val parts = mutableListOf<String>()
            if (all.isNotEmpty()) parts.add(host.getString(R.string.sources_import_result, all.size, added))
            if (lives.isNotEmpty()) parts.add(host.getString(R.string.live_import_result, lives.size, liveAdded))
            toast(parts.joinToString("，"))
            liveChannels = emptyList()
            liveChannelSource = ""
            showSources()
        })
    }
}
