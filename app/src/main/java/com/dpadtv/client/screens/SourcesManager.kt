package com.dpadtv.client.screens

import android.app.AlertDialog
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.dpadtv.client.MainActivity
import com.dpadtv.client.data.SourceConfig
import com.dpadtv.client.ui.ACCENT
import com.dpadtv.client.ui.INK
import com.dpadtv.client.ui.TEXT_COLOR
import com.dpadtv.client.ui.Ui
import com.dpadtv.client.ui.button
import com.dpadtv.client.ui.card
import com.dpadtv.client.ui.dp
import com.dpadtv.client.ui.field
import com.dpadtv.client.ui.hScroll
import com.dpadtv.client.ui.hintText
import com.dpadtv.client.ui.newList
import com.dpadtv.client.ui.screen
import com.dpadtv.client.ui.sectionLabel
import com.dpadtv.client.ui.settingRow
import com.dpadtv.client.ui.topBar
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SourcesManager(private val host: MainActivity) {

    /** 只看某个采集站的结果；搜索结果页也要读，故为 internal */
    internal var sourceFilter = ""

    /**
     * 片源列表的 adapter / 控件引用。
     *
     * 「全部测试」只靠 notifyDataSetChanged() 刷新行状态，**不再整页重建**：
     * 重建（setScreen）会丢掉 ListView 的选中位置和焦点，把所有按键都弹回顶部「返回」，
     * 而测试是逐源串行跑的 —— 73 个源就是 73 次重建，用户表现为「焦点死活离不开返回键」。
     */
    private var sourcesAdapter: BaseAdapter? = null
    private var sourcesList: ListView? = null

    /** 顶栏「共 / 启用 / 可用」统计文字。全部测试跑完后原地改文本，避免整页重建 */
    private var sourcesTail: TextView? = null

    /** 重建片源页后要落回去的行号。null = 按默认逻辑聚焦第一个控件（返回键） */
    private var pendingSourceFocus: Int? = null

    /** 正在测试中的源（列表右侧显示「测试中…」） */
    private val testingUrls = mutableSetOf<String>()

    /** 添加片源列表里的一项：标题 + 一句说明 + 可选角标 */
    private class AddOption(
        val title: String,
        val desc: String,
        val badge: String? = null,
        val key: String? = null,
        val run: () -> Unit,
    )

    /** 服务器是否配了默认片源：null=还没问过 / ready / empty / error */
    private var serverSourceState: String? = null

    /** 「从服务器配置同步」那一行的引用：检测回来后原地更新，不重建页面 */
    private var serverSyncRow: View? = null
    private var serverSyncBadge: TextView? = null

    /** 把任意文本渲染成二维码位图（复用 ZXing） */
    internal fun qrBitmap(text: String, sizePx: Int): android.graphics.Bitmap? = runCatching {
        val matrix = com.google.zxing.qrcode.QRCodeWriter()
            .encode(text, com.google.zxing.BarcodeFormat.QR_CODE, sizePx, sizePx)
        createBitmap(sizePx, sizePx)
            .also { b ->
                for (x in 0 until sizePx) {
                    for (y in 0 until sizePx) {
                        b[x, y] = if (matrix.get(x, y)) 0xFF0B101A.toInt() else 0xFFFFFFFF.toInt()
                    }
                }
            }
    }.getOrNull()

    /** 片源管理：列表为主，导入走独立页面；每条可编辑/停用/上移下移/测试/删除 */
    @RequiresApi(Build.VERSION_CODES.N)
    internal fun showSources(): Unit = host.run {
        // 记录来源：从设置页进来的，返回时回设置；从首页进来的回首页。
        // 导入流程内部会多次回到这里（输入页 → 片源管理），这些情况要沿用原来的来源，
        // 否则「从设置进片源 → 导入 → 返回」会莫名其妙跳回首页。
        sourcesOrigin = when (currentScreen) {
            "setup" -> "setup"
            "sources", "addsource", "input", "manualadd", "files", "qradd" -> sourcesOrigin
            else -> "home"
        }
        currentScreen = "sources"
        val sources = prefs.sources()
        // 重建前先清掉旧引用，避免「全部测试」把状态刷到已经不在屏幕上的 adapter 上
        sourcesList = null
        sourcesAdapter = null
        sourcesTail = null

        val col = screen(padH = 40, padV = 20)
        // 返回目标取决于从哪进来的：设置页进来回设置，首页进来回首页
        val top = topBar(
            "片源管理",
            back = { if (sourcesOrigin == "setup") showSetup() else showRecommend() },
            tail = sourcesTailText(),
        )
        col.addView(top)
        // 统计文字要在「全部测试」结束后原地更新，所以把 tail 那个 TextView 记下来
        sourcesTail = top.getChildAt(top.childCount - 1) as? TextView

        // 只保留两个高频动作（添加 / 全部测试）；「全部启用 / 停用 / 清空」这类批量操作
        // 平时不用、误按代价大，收进「更多」菜单，避免顶部又变回一排等权按钮
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("添加片源", primary = true) { showAddSource() })
        bar.addView(button("全部测试") { runAllSourceTests() })
        bar.addView(button("更多") { sourceBulkActions() })
        col.addView(hScroll(bar))
        col.addView(hintText("OK 打开操作菜单 · 长按直接启用 / 停用"))

        if (sources.isEmpty()) {
            col.addView(emptySourcesCard())
            // 占位把下面的「直播源」推到底部，空状态才不会孤零零浮在屏幕中间
            col.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
            })
        } else {
            // 每行是带底色描边的卡片，不需要分割线
            val listView = newList(dividers = false)
            listView.adapter = object : BaseAdapter() {
                override fun getCount(): Int = sources.size

                override fun getItem(position: Int): Any = sources[position]

                override fun getItemId(position: Int): Long = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    // 外层留 3dp 缝：相邻卡片要能看出边界，焦点框也才有地方画
                    val wrap = (convertView as? LinearLayout)
                        ?: LinearLayout(host).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(3), dp(3), dp(3), dp(3))
                        }
                    wrap.removeAllViews()
                    wrap.addView(sourceRow(sources[position], position))
                    return wrap
                }
            }
            listView.setOnItemClickListener { _, _, position, _ -> sourceActions(position) }
            listView.setOnItemLongClickListener { _, _, position, _ ->
                val list = prefs.sources()
                if (position in list.indices) {
                    list[position] = list[position].copy(enabled = !list[position].enabled)
                    prefs.saveSources(list)
                    toast(
                        if (list[position].enabled) "已启用「${list[position].name}」"
                        else "已停用「${list[position].name}」",
                    )
                    // 重建后把焦点还回这一行，否则焦点会跳到顶部「返回」，
                    // 想连续启用/停用几个源就得每按一次重新往下摸一遍
                    pendingSourceFocus = position
                    showSources()
                }
                true
            }
            col.addView(
                listView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
            sourcesList = listView
            sourcesAdapter = listView.adapter as BaseAdapter
        }

        // 直播源是另一套数据（M3U 订阅），原先混在片源列表末尾，容易被当成「第 N 个片源」，
        // 而且片源一多就被挤到屏幕外。独立成一行，位置固定、语义也清楚。
        col.addView(card().apply {
            addView(settingRow("直播源", "${prefs.liveUrls().size} 个订阅") { showLive() })
        })

        val focusRow = pendingSourceFocus
        pendingSourceFocus = null
        // 有指定行时不要走「聚焦第一个控件」的兜底，否则会先落到「返回」再被我们抢回来
        setScreen(col, focusFirst = focusRow == null)
        val lv = sourcesList
        if (focusRow != null && lv != null) {
            lv.post {
                lv.requestFocus()
                if (focusRow in 0 until lv.count) lv.setSelection(focusRow)
            }
        }
    }

    /**
     * 片源列表的一行：序号 + 名称/地址 + 右侧状态。
     *
     * 序号不是装饰 —— 列表顺序就是搜索时逐个请求的顺序，用户上移/下移时需要看得见结果。
     *
     * 状态只说「可用 / 不可用」，不再带条数。`Api.testSource` 返回的第二个值是测试请求
     * 拿到的条目数，它既不是片库大小、也不等于实际能搜到多少（实测：某源搜「我」有 100 条，
     * 测试却返回 0），挂在状态后面只会让人误判。原文案还一度把它当毫秒显示成「可用 · 320ms」。
     */
    private fun sourceRow(s: SourceConfig, index: Int): LinearLayout = host.run {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = Ui.bg(host, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
        }
        row.addView(TextView(this).apply {
            text = "%02d".format(index + 1)
            textSize = 13f
            setTextColor(Ui.TEXT_FAINT)
            setPadding(0, 0, dp(14), 0)
        })

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = s.name.ifEmpty { labelOf(s.url) }
            textSize = 16f
            setTextColor(if (s.enabled) TEXT_COLOR else Ui.TEXT_FAINT)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            text = s.url
            textSize = 12f
            setTextColor(Ui.TEXT_FAINT)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(
            texts, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        )

        val r = prefs.sourceTest(s.url)
        val label = when {
            testingUrls.contains(s.url) -> "测试中…"
            !s.enabled -> "已停用"
            r == null -> "未测试"
            r.first -> "可用"
            else -> "不可用"
        }
        val color = when {
            testingUrls.contains(s.url) -> ACCENT
            !s.enabled -> Ui.TEXT_FAINT
            r == null -> Ui.TEXT_DIM
            r.first -> Ui.OK
            else -> Ui.DANGER
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(color)
            setPadding(dp(16), 0, 0, 0)
        })
        // 停用的整行压暗：比只在右侧写「已停用」更快扫出来
        if (!s.enabled) row.alpha = 0.55f
        row
    }

    /** 空状态：与其给一张空白列表，不如把「下一步点哪」直接摆出来 */
    /**
     * 空状态：只解释「片源是什么」。
     *
     * 不再放「从服务器同步 / 手动添加」两个按钮 —— 服务端不一定配了 DEFAULT_SOURCES，
     * 把人往那条路上引经常扑空；真正的入口是顶栏那个「添加片源」，六种方式都在里面。
     */
    private fun emptySourcesCard(): LinearLayout = host.run {
        card().apply {
            setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(TextView(host).apply {
                text = "还没有片源"
                setTextColor(TEXT_COLOR)
                textSize = 19f
            })
            addView(TextView(host).apply {
                text = "片源就是提供影片数据的采集站。"
                setTextColor(Ui.TEXT_DIM)
                textSize = 14f
                setLineSpacing(dp(4).toFloat(), 1f)
                setPadding(0, dp(10), 0, 0)
            })
        }
    }

    /** 批量操作：平时用不到，但不给入口就只能一个个点 */
    @RequiresApi(Build.VERSION_CODES.N)
    private fun sourceBulkActions(): Unit = host.run {
        val onlyAvail = prefs.searchOnlyAvailable
        val actions = arrayOf(
            if (onlyAvail) "搜索仅用可用源（当前：开）" else "搜索仅用可用源（当前：关）",
            "全部启用",
            "全部停用",
            "从服务器配置同步",
            "删除全部片源",
        )
        AlertDialog.Builder(this)
            .setTitle("片源批量操作")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        prefs.searchOnlyAvailable = !onlyAvail
                        toast(
                            if (onlyAvail) "已关闭：搜索时用全部启用的源"
                            else "已开启：搜索时只用「测试可用且有结果」的源",
                        )
                        // 重建以刷新顶部的 共/启用/可用 统计
                        showSources()
                    }

                    1, 2 -> {
                        val list = prefs.sources()
                        if (list.isEmpty()) {
                            toast("还没有片源")
                            return@setItems
                        }
                        val on = which == 1
                        prefs.saveSources(list.map { it.copy(enabled = on) })
                        toast(if (on) "已启用全部 ${list.size} 个" else "已停用全部 ${list.size} 个")
                        showSources()
                    }

                    3 -> importServerConfig()
                    4 -> confirmDeleteAllSources()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 「真实可用」的判定：启用中 + 最近一次连通性测试成功。
     *
     * 不再要求测试条数 > 0：那个条数是服务端探一次拿回的样本量，和「这个源能不能出货」
     * 不是一回事（实测某源搜「我」能出 100 条，测试却返回 0）。用条数做闸门会把好源误杀，
     * 也让列表里「可用」的行和顶栏「可用 N」对不上。
     */
    internal fun isUsableSource(s: SourceConfig): Boolean = host.run {
        if (!s.enabled) return@run false
        val t = prefs.sourceTest(s.url) ?: return@run false
        t.first
    }

    /** 清空全部片源：不可撤销的操作，必须二次确认并说清楚影响范围 */
    private fun confirmDeleteAllSources(): Unit = host.run {
        val n = prefs.sources().size
        if (n == 0) {
            toast("还没有片源")
            return@run
        }
        AlertDialog.Builder(this)
            .setTitle("删除全部 $n 个片源？")
            .setMessage("只清空本机列表，服务器上的配置不受影响，之后可以重新同步。")
            .setPositiveButton("删除") { _, _ ->
                prefs.saveSources(emptyList())
                toast("已清空片源")
                showSources()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 全部测试：逐个探测启用中的源，结果写回 Prefs 供列表展示。
     *
     * 关键约束：**测试过程中绝不能整页重建**。早先每测完一个源就调一次 showSources()，
     * 而 setScreen() 会丢掉ListView 的选中行与焦点、并把焦点落到顶部「返回」，
     * 于是每 1~2 秒焦点就被弹回去一次，用户按方向键等于没按（表现为「焦点死锁在返回键上」）。
     * 现在只 notifyDataSetChanged() 刷行状态，选中行与焦点都留在原地。
     */
    private fun runAllSourceTests(): Unit = host.run {
        val list = prefs.sources().filter { it.enabled }
        if (list.isEmpty()) {
            toast("没有启用的片源")
            return@run
        }
        toast("正在测试 ${list.size} 个片源…")
        testingUrls.clear()
        list.forEach { testingUrls.add(it.url) }
        refreshSourceRows()
        scope.launch {
            var failed = 0
            for ((_, url) in list) {
                val r = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { api.testSource(url) }.getOrNull()
                }
                if (r != null) {
                    prefs.saveSourceTest(url, r.first, r.second.toLong())
                    if (!r.first) failed++
                }
                testingUrls.remove(url)
                withContext(kotlinx.coroutines.Dispatchers.Main) { refreshSourceRows() }
            }
            testingUrls.clear()
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                refreshSourceRows()
                toast(if (failed > 0) "测试完成：$failed 个不可用" else "测试完成：全部可用")
            }
        }
    }

    /**
     * 只刷新片源行的状态文字，不重建页面。
     * AbsListView 在 notifyDataSetChanged() 后会保留选中位置和焦点，这正是我们要的。
     * 顶部统计也一起原地更新 —— 测试结果落库后「可用」数会变。
     */
    private fun refreshSourceRows(): Unit = host.run {
        if (currentScreen != "sources") return@run
        sourcesAdapter?.notifyDataSetChanged()
        sourcesTail?.text = sourcesTailText()
    }

    /** 片源页顶栏统计：总数 / 启用数 / 真实可用数（+ 开关状态） */
    private fun sourcesTailText(): String = host.run {
        val sources = prefs.sources()
        if (sources.isEmpty()) return@run "还没有片源"
        val enabled = sources.count { it.enabled }
        val usable = sources.count { isUsableSource(it) }
        return@run buildString {
            append("共 ${sources.size} · 启用 $enabled · 可用 $usable")
            if (prefs.searchOnlyAvailable) append(" · 搜索仅用可用")
        }
    }

    private fun sourceActions(index: Int): Unit = host.run {
        val s = prefs.sources().getOrNull(index) ?: return@run
        val actions = arrayOf(
            if (s.enabled) "停用（搜索时跳过）" else "启用",
            "编辑名称",
            "编辑地址",
            "上移",
            "下移",
            "测试连通性",
            "删除",
        )
        AlertDialog.Builder(this)
            .setTitle(s.name)
            .setItems(actions) { _, which ->
                val cur = prefs.sources()
                if (index !in cur.indices) return@setItems
                when (which) {
                    0 -> {
                        cur[index] = cur[index].copy(enabled = !cur[index].enabled)
                        prefs.saveSources(cur)
                        pendingSourceFocus = index
                        showSources()
                    }

                    1 -> editSourceField(index, name = true)
                    2 -> editSourceField(index, name = false)
                    3 -> swapSources(index, index - 1)
                    4 -> swapSources(index, index + 1)
                    5 -> testSource(cur[index])
                    6 -> {
                        prefs.saveSources(cur.filterIndexed { i, _ -> i != index })
                        toast("已删除")
                        // 删除后焦点落到原位置（删的是最后一个就落到新的最后一行）
                        pendingSourceFocus = index.coerceAtMost(cur.size - 2).coerceAtLeast(0)
                        showSources()
                    }
                }
            }
            .show()
    }

    private fun swapSources(a: Int, b: Int): Unit = host.run {
        val list = prefs.sources()
        if (a !in list.indices || b !in list.indices) {
            toast("已经到边了")
            return@run
        }
        val tmp = list[a]
        list[a] = list[b]
        list[b] = tmp
        prefs.saveSources(list)
        // 焦点跟着这一条走，才能连按上移/下移把源推到目标位置
        pendingSourceFocus = b
        showSources()
    }

    private fun editSourceField(index: Int, name: Boolean): Unit = host.run {
        val item = prefs.sources().getOrNull(index) ?: return@run
        val input = field(
            if (name) "名称" else "https://…/api.php/provide/vod",
            if (name) item.name else item.url,
        )
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(if (name) "片源名称" else "采集站地址")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    val list = prefs.sources()
                    if (index in list.indices) {
                        list[index] =
                            if (name) list[index].copy(name = v) else list[index].copy(url = v)
                        prefs.saveSources(list)
                    }
                    pendingSourceFocus = index
                    showSources()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    internal fun testSource(s: SourceConfig): Unit = host.run {
        runApi("正在测试「${s.name}」…", { api.testSource(s.url) }, { r ->
            toast(
                if (r.first) "「${s.name}」可用"
                else "「${s.name}」不可用（HTTP ${r.second}）",
            )
        })
    }

    /**
     * 进页面时问一次服务端有没有配默认片源。
     *
     * 多数人不会去 LibreTV 服务端配 DEFAULT_SOURCES，那一项点进去只会拿到「没有片源」。
     * 检测为空就把它置灰并写明「服务器未配置源」，省得白点一次；
     * 有配置才恢复成可点。结果只更新那一行的角标与透明度，不重建页面（否则焦点会被弹回「返回」）。
     */
    private fun detectServerSources(): Unit = host.run {
        scope.launch {
            val state = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { api.status() }.fold(
                    { st ->
                        if (st.defaultSources.isNotEmpty() || st.defaultSubscriptions.isNotEmpty()) "ready" else "empty"
                    },
                    { "error" },
                )
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                serverSourceState = state
                applyServerSourceState()
            }
        }
    }

    /** 按 serverSourceState 刷新「从服务器配置同步」这一行 */
    private fun applyServerSourceState(): Unit = host.run {
        val row = serverSyncRow ?: return@run
        val badge = serverSyncBadge ?: return@run
        val usable = serverSourceState == "ready"
        badge.text = when (serverSourceState) {
            "ready" -> "最省事"
            "empty" -> "服务器未配置源"
            "error" -> "检测失败"
            else -> "检测中…"
        }
        // 不可用时角标也跟着走灰底，否则亮蓝色标签贴在暗行上会更刺眼
        if (usable) {
            badge.background = Ui.bg(this, Ui.ACCENT, 6)
            badge.setTextColor(INK)
        } else {
            badge.background = Ui.bg(this, Ui.SURFACE_HI, 6, 0, 1, Ui.STROKE)
            badge.setTextColor(Ui.TEXT_FAINT)
        }
        row.alpha = if (usable) 1f else 0.45f
        row.isEnabled = usable
    }

    /** 添加片源：应用内列表（不是弹窗） */
    @RequiresApi(Build.VERSION_CODES.N)
    internal fun showAddSource(): Unit = host.run {
        currentScreen = "addsource"

        // 按「最省事 → 最麻烦」排序，每项一句用途说明。
        // 「从服务器配置同步」提到第一：多数人服务端早就配好了，这一步不用碰电视遥控器打字
        // 扫码放第一位：这是唯一不用在电视上用遥控器敲字、也不用插 U 盘的方式，
        // 手机扫一下就能把订阅文件传上电视。服务端同步退到第二，它只适用于服务端确实
        // 配过 DEFAULT_SOURCES 的人，大部分人第一次进来这里其实是空的。
        val options = listOf(
            AddOption("扫码添加", "手机扫码后在网页里选文件或粘贴", badge = "推荐") { showQrAdd() },
            AddOption("从服务器配置同步", "读取服务端 DEFAULT_SOURCES / 订阅链接", badge = "最省事", key = "server") {
                importServerConfig()
            },
            AddOption("粘贴文本", "从电脑复制 sources.json 内容，粘到这里") {
                inputPage("粘贴 sources.json", "把 sources.json 全文粘到这里", multiline = true) { v ->
                    if (v.isEmpty()) toast("内容为空") else importText(v)
                }
            },
            AddOption("从设备文件选择", "读取 U 盘 / 下载目录里的 .json / .m3u") { pickJsonFile() },
            AddOption("从网址导入", "sources.json、订阅链接或 M3U") {
                inputPage("从网址导入", "https://example.com/sources.json") { u ->
                    if (u.isEmpty()) {
                        toast("请填地址")
                    } else {
                        // 先让服务端代拉并解析：订阅地址（返回源列表 JSON）走这条路最稳，
                        // 电视自己拉 gist / GitHub 经常连不上。拉不动再退回本地下载原文解析。
                        runApi("下载中…", {
                            val parsed = runCatching { api.importSourceList(u) }.getOrDefault(emptyList())
                            parsed to (if (parsed.isEmpty()) api.fetchText(u) else "")
                        }, { (parsed, raw) ->
                            if (parsed.isNotEmpty()) {
                                val added = prefs.addSources(parsed)
                                toast("导入 ${parsed.size} 个片源（新增 $added）")
                                showSources()
                            } else {
                                importText(raw)
                            }
                        })
                    }
                }
            },
            AddOption("手动添加采集站", "只添加一个 CMS 接口地址") { showManualAdd() },
        )

        serverSyncRow = null
        serverSyncBadge = null

        val col = screen(padH = 48, padV = 22)
        col.addView(topBar("添加片源", back = { showSources() }))
        col.addView(hintText("越靠上越省事 · 导入按地址去重追加，重复导入不会产生重复项"))
        // 先问一次服务端有没有配默认片源，结果回来只刷新那一行，不重建页面
        detectServerSources()

        val listView = newList(dividers = false)
        listView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = options.size

            override fun getItem(position: Int): Any = options[position]

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val wrap = (convertView as? LinearLayout)
                    ?: LinearLayout(host).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(3), dp(3), dp(3), dp(3))
                    }
                wrap.removeAllViews()
                val opt = options[position]
                val row = LinearLayout(host).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(12), dp(16), dp(12))
                    background = Ui.bg(host, Ui.SURFACE, Ui.R_CARD, 0, 1, Ui.STROKE)
                }
                val texts = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                }
                val titleRow = LinearLayout(host).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                titleRow.addView(TextView(host).apply {
                    text = opt.title
                    setTextColor(TEXT_COLOR)
                    textSize = 17f
                })
                opt.badge?.let { badge ->
                    val badgeView = TextView(host).apply {
                        text = badge
                        setTextColor(INK)
                        textSize = 11f
                        setPadding(dp(8), dp(2), dp(8), dp(2))
                        background = Ui.bg(host, Ui.ACCENT, 6)
                    }
                    titleRow.addView(
                        badgeView, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { leftMargin = dp(10) })
                    if (opt.key == "server") {
                        serverSyncRow = row
                        serverSyncBadge = badgeView
                        applyServerSourceState()
                    }
                }
                texts.addView(titleRow)
                texts.addView(TextView(host).apply {
                    text = opt.desc
                    setTextColor(Ui.TEXT_FAINT)
                    textSize = 13f
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                })
                row.addView(
                    texts, LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    )
                )
                row.addView(TextView(host).apply {
                    text = "›"
                    textSize = 20f
                    setTextColor(Ui.TEXT_FAINT)
                    setPadding(dp(12), 0, 0, 0)
                })
                wrap.addView(row)
                return wrap
            }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            val opt = options[position]
            if (opt.key == "server" && serverSourceState != "ready") {
                toast(
                    when (serverSourceState) {
                        null -> "正在检测服务器配置…"
                        "error" -> "连不上服务器，用扫码或手动添加吧"
                        else -> "服务器上没有配置默认片源，用扫码或手动添加吧"
                    },
                )
                return@setOnItemClickListener
            }
            opt.run()
        }
        col.addView(
            listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        setScreen(col)
    }

    /** 手动添加：两个输入框的应用内页面 */
    internal fun showManualAdd(): Unit = host.run {
        currentScreen = "manualadd"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar("手动添加采集站", back = { showAddSource() }))
        col.addView(hintText("地址形如 https://xxx/api.php/provide/vod（只支持 Apple CMS JSON 接口）"))
        col.addView(sectionLabel("名称"))
        val nameField = field("可留空，自动取域名")
        col.addView(nameField)
        col.addView(sectionLabel("采集站地址"))
        val urlField = field("https://xxx/api.php/provide/vod")
        col.addView(urlField)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("保存", primary = true) {
            val url = urlField.text.toString().trim().trimEnd('/')
            when {
                url.isEmpty() -> {
                    toast("地址不能为空")
                    urlField.requestFocus()
                }
                // 少了协议头服务端会直接 400，用户看到的只是「添加成功但搜不到」，
                // 不如在保存前拦住
                !url.startsWith("http://") && !url.startsWith("https://") -> {
                    toast("地址要以 http:// 或 https:// 开头")
                    urlField.requestFocus()
                }

                prefs.sources().any { it.url.trimEnd('/') == url } -> {
                    toast("这个地址已经在列表里了")
                }

                else -> {
                    val name = nameField.text.toString().trim().ifEmpty {
                        url.substringAfter("//").substringBefore('/')
                    }
                    prefs.addSources(listOf(SourceConfig(name = name, url = url)))
                    toast("已添加「$name」")
                    showSources()
                }
            }
        })
        col.addView(hScroll(bar))
        setScreen(col)
        nameField.requestFocus()
    }
}
