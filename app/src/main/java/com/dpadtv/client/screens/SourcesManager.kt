package com.dpadtv.client.screens

import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.SourceConfig
import com.dpadtv.client.databinding.DialogEditSourceBinding
import com.dpadtv.client.databinding.ItemAddOptionRowBinding
import com.dpadtv.client.databinding.ItemSourceRowBinding
import com.dpadtv.client.databinding.ScreenAddSourceBinding
import com.dpadtv.client.databinding.ScreenManualAddBinding
import com.dpadtv.client.databinding.ScreenSourcesBinding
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

    /**
     * 连续移动模式：movingSources 是一份未写回 prefs 的顺序快照，movingSource 是正在挪的行号。
     * 方向键只改这份快照里的位置，OK 才 saveSources；按返回离开时不保存，下次进入会清空。
     */
    private var movingSources: MutableList<SourceConfig>? = null
    private var movingSource: Int? = null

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

    /**
     * 输入框的初始文字必须等第一次布局完成后再写入：
     * 首次布局前宽度是 0，此时 setText 会算出横向滚动偏移，撑开后开头字符会被裁掉。
     * bg_field 的状态选择器负责焦点视觉，这里只补回键盘弹出这一行为。
     */
    private fun prepareField(input: EditText, hint: String, value: String = "") = host.run {
        input.setHint(hint)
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
        input.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                input.postDelayed({
                    (host.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.showSoftInput(input, 0)
                }, 120)
            }
        }
    }

    /**
     * 列表焦点环：selector 由 XML 的 @drawable/list_selector 提供，
     * 这里只保留原 newList() 的行为 —— 失焦时把 drawable alpha 归零，且 setSelector 不重排。
     */
    private fun attachListFocusRing(listView: ListView) = host.run {
        val ring = listView.selector
        listView.setOnFocusChangeListener { v, hasFocus ->
            ring.alpha = if (hasFocus) 255 else 0
            v.invalidate()
        }
    }

    /** 片源管理：列表为主，导入走独立页面；每条可编辑/停用/移动/测试/删除 */
    internal fun showSources(): Unit = host.run {
        // 每次真正进入片源页都丢掉未提交的移动：返回或从别处进来，都不该带着半截顺序
        movingSources = null
        movingSource = null
        renderSources()
    }

    private fun renderSources(): Unit = host.run {
        // 记录来源：从设置页进来的，返回时回设置；从首页进来的回首页。
        // 导入流程内部会多次回到这里（输入页 → 片源管理），这些情况要沿用原来的来源，
        // 否则「从设置进片源 → 导入 → 返回」会莫名其妙跳回首页。
        sourcesOrigin = when (currentScreen) {
            "setup" -> "setup"
            "sources", "addsource", "input", "manualadd", "files", "qradd" -> sourcesOrigin
            else -> "home"
        }
        currentScreen = "sources"
        // 移动期间列表读内存快照（还没写回），否则每次重绘都会把挪过的顺序冲掉
        val sources = movingSources ?: prefs.sources()
        // 重建前先清掉旧引用，避免「全部测试」把状态刷到已经不在屏幕上的 adapter 上
        sourcesList = null
        sourcesAdapter = null
        sourcesTail = null

        val binding = ScreenSourcesBinding.inflate(layoutInflater)
        binding.sourcesBack.setOnClickListener { if (sourcesOrigin == "setup") showSetup() else showRecommend() }
        binding.sourcesTail.text = sourcesTailText()
        // 统计文字要在「全部测试」结束后原地更新，所以把 tail 那个 TextView 记下来
        sourcesTail = binding.sourcesTail

        // 只保留两个高频动作（添加 / 全部测试）；「全部启用 / 停用 / 清空」这类批量操作
        // 平时不用、误按代价大，收进「更多」菜单，避免顶部又变回一排等权按钮
        binding.sourcesAdd.setOnClickListener { showAddSource() }
        binding.sourcesTestAll.setOnClickListener { runAllSourceTests() }
        binding.sourcesMore.setOnClickListener { sourceBulkActions() }
        binding.sourcesHint.text =
            host.getString(if (movingSource != null) R.string.move_hint else R.string.sources_hint)

        if (sources.isEmpty()) {
            emptySourcesCard(binding)
        } else {
            binding.sourcesList.visibility = View.VISIBLE
            val listView = binding.sourcesList
            attachListFocusRing(listView)
            listView.adapter = object : BaseAdapter() {
                override fun getCount(): Int = sources.size

                override fun getItem(position: Int): Any = sources[position]

                override fun getItemId(position: Int): Long = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    sourceRow(sources[position], position, convertView)
            }
            listView.setOnItemClickListener { _, _, position, _ ->
                // 移动中触屏点击也当作落位，别弹出操作菜单打断连续移动
                if (movingSource != null) commitSourceMove() else sourceActions(position)
            }
            listView.setOnItemLongClickListener { _, _, position, _ ->
                if (movingSource != null) return@setOnItemLongClickListener true
                val list = prefs.sources()
                if (position in list.indices) {
                    list[position] = list[position].copy(enabled = !list[position].enabled)
                    prefs.saveSources(list)
                    toast(
                        if (list[position].enabled) host.getString(R.string.source_enabled, list[position].name)
                        else host.getString(R.string.source_disabled, list[position].name),
                    )
                    // 重建后把焦点还回这一行，否则焦点会跳到顶部「返回」，
                    // 想连续启用/停用几个源就得每按一次重新往下摸一遍
                    pendingSourceFocus = position
                    showSources()
                }
                true
            }
            // 移动模式：方向键改的是这一行在快照里的位置，OK 才写回。
            // 非移动模式不拦按键，交给 ListView 自己处理 OK / 上下滚动。
            listView.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val cur = movingSource
                val pending = movingSources
                if (cur == null || pending == null) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (cur > 0) {
                            val tmp = pending[cur]; pending[cur] = pending[cur - 1]; pending[cur - 1] = tmp
                            movingSource = cur - 1
                            pendingSourceFocus = cur - 1
                            renderSources()
                        } else {
                            toast(host.getString(R.string.already_first))
                        }
                        true
                    }

                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (cur < pending.size - 1) {
                            val tmp = pending[cur]; pending[cur] = pending[cur + 1]; pending[cur + 1] = tmp
                            movingSource = cur + 1
                            pendingSourceFocus = cur + 1
                            renderSources()
                        } else {
                            toast(host.getString(R.string.already_last))
                        }
                        true
                    }

                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        commitSourceMove()
                        true
                    }

                    else -> false
                }
            }
            sourcesList = listView
            sourcesAdapter = listView.adapter as BaseAdapter
        }

        // 直播源是另一套数据（M3U 订阅），原先混在片源列表末尾，容易被当成「第 N 个片源」，
        // 而且片源一多就被挤到屏幕外。独立成一行，位置固定、语义也清楚。
        binding.liveSourceRow.rowTitle.text = host.getString(R.string.live_source)
        binding.liveSourceRow.rowValue.text = host.getString(R.string.live_subscriptions, prefs.liveUrls().size)
        binding.liveSourceRow.settingRow.setOnClickListener { showLive() }

        val focusRow = pendingSourceFocus
        pendingSourceFocus = null
        // 有指定行时不要走「聚焦第一个控件」的兜底，否则会先落到「返回」再被我们抢回来
        setScreen(binding.root, focusFirst = focusRow == null)
        val lv = sourcesList
        if (focusRow != null && lv != null) {
            lv.post {
                lv.requestFocus()
                if (focusRow in 0 until lv.count) lv.setSelection(focusRow)
            }
        }
    }

    /** 把移动中的顺序写回 prefs 并退出移动模式，焦点留在最终位置 */
    private fun commitSourceMove() = host.run {
        val pending = movingSources ?: return@run
        val cur = movingSource ?: return@run
        prefs.saveSources(pending)
        movingSource = null
        movingSources = null
        pendingSourceFocus = cur
        renderSources()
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
    private fun sourceRow(s: SourceConfig, index: Int, reuse: View? = null): View = host.run {
        val row = reuse?.let { ItemSourceRowBinding.bind(it) }
            ?: ItemSourceRowBinding.inflate(layoutInflater)
        val isMoving = movingSource == index
        // 移动中的行用 2dp 强调色描边标出来；复用时也要恢复普通行的卡片背景
        if (isMoving) {
            row.sourceRow.background = GradientDrawable().apply {
                setColor(host.getColor(R.color.surface))
                cornerRadius = host.resources.getDimension(R.dimen.r_card)
                setStroke(
                    host.resources.getDimensionPixelSize(R.dimen.focus_stroke),
                    host.getColor(R.color.accent),
                )
            }
        } else {
            row.sourceRow.setBackgroundResource(R.drawable.bg_source_row)
        }

        row.sourceIndex.text = host.getString(R.string.index_number, index + 1)

        val name = s.name.ifEmpty { labelOf(s.url) }
        row.sourceName.text = if (isMoving) host.getString(R.string.name_moving, name) else name
        row.sourceName.setTextColor(
            if (s.enabled) host.getColor(R.color.text) else host.getColor(R.color.text_faint)
        )
        row.sourceUrl.text = s.url

        val r = prefs.sourceTest(s.url)
        row.sourceStatus.text = when {
            testingUrls.contains(s.url) -> host.getString(R.string.testing)
            !s.enabled -> host.getString(R.string.disabled)
            r == null -> host.getString(R.string.untested)
            r.first -> host.getString(R.string.available)
            else -> host.getString(R.string.unavailable)
        }
        row.sourceStatus.setTextColor(
            when {
                testingUrls.contains(s.url) -> host.getColor(R.color.accent)
                !s.enabled -> host.getColor(R.color.text_faint)
                r == null -> host.getColor(R.color.text_dim)
                r.first -> host.getColor(R.color.ok)
                else -> host.getColor(R.color.danger)
            }
        )
        // 停用的整行压暗：比只在右侧写「已停用」更快扫出来
        row.root.alpha = if (s.enabled) 1f else 0.55f
        row.root
    }

    /** 空状态卡片（已移到 screen_sources.xml）：与其给一张空白列表，不如把下一步摆出来 */
    private fun emptySourcesCard(binding: ScreenSourcesBinding) = host.run {
        binding.sourcesEmptyCard.visibility = View.VISIBLE
        binding.sourcesSpacer.visibility = View.VISIBLE
        binding.sourcesList.visibility = View.GONE
    }

    /** 批量操作：平时用不到，但不给入口就只能一个个点 */
    private fun sourceBulkActions(): Unit = host.run {
        val onlyAvail = prefs.searchOnlyAvailable
        val actions = arrayOf(
            if (onlyAvail) host.getString(R.string.only_available_on) else host.getString(R.string.only_available_off),
            host.getString(R.string.enable_all),
            host.getString(R.string.disable_all),
            host.getString(R.string.sync_from_server),
            host.getString(R.string.delete_all_sources),
        )
        AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.bulk_actions))
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        prefs.searchOnlyAvailable = !onlyAvail
                        toast(
                            if (onlyAvail) host.getString(R.string.only_available_disabled_notice)
                            else host.getString(R.string.only_available_enabled_notice),
                        )
                        // 重建以刷新顶部的 共/启用/可用 统计
                        showSources()
                    }

                    1, 2 -> {
                        val list = prefs.sources()
                        if (list.isEmpty()) {
                            toast(host.getString(R.string.no_sources))
                            return@setItems
                        }
                        val on = which == 1
                        prefs.saveSources(list.map { it.copy(enabled = on) })
                        toast(if (on) host.getString(R.string.enabled_all, list.size) else host.getString(R.string.disabled_all, list.size))
                        showSources()
                    }

                    3 -> importServerConfig()
                    4 -> confirmDeleteAllSources()
                }
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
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
            toast(host.getString(R.string.no_sources))
            return@run
        }
        AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.confirm_delete_all, n))
            .setMessage(host.getString(R.string.delete_all_msg))
            .setPositiveButton(host.getString(R.string.delete)) { _, _ ->
                prefs.saveSources(emptyList())
                toast(host.getString(R.string.sources_cleared))
                showSources()
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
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
            toast(host.getString(R.string.no_enabled_sources_short))
            return@run
        }
        toast(host.getString(R.string.testing_sources, list.size))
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
                toast(if (failed > 0) host.getString(R.string.test_done_failed, failed) else host.getString(R.string.test_done_ok))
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
        if (sources.isEmpty()) return@run host.getString(R.string.no_sources)
        val enabled = sources.count { it.enabled }
        val usable = sources.count { isUsableSource(it) }
        return@run buildString {
            append(host.getString(R.string.sources_tail, sources.size, enabled, usable))
            if (prefs.searchOnlyAvailable) append(host.getString(R.string.only_available_tail))
        }
    }

    private fun sourceActions(index: Int): Unit = host.run {
        val s = prefs.sources().getOrNull(index) ?: return@run
        val actions = arrayOf(
            if (s.enabled) host.getString(R.string.disable_skip) else host.getString(R.string.enable),
            host.getString(R.string.edit_name),
            host.getString(R.string.edit_url),
            host.getString(R.string.move),
            host.getString(R.string.test_connection),
            host.getString(R.string.delete),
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
                    3 -> {
                        // 进连续移动模式：顺序先放在内存快照里，方向键挪，OK 才落盘
                        movingSources = cur.toMutableList()
                        movingSource = index
                        pendingSourceFocus = index
                        renderSources()
                    }

                    4 -> testSource(cur[index])
                    5 -> {
                        prefs.saveSources(cur.filterIndexed { i, _ -> i != index })
                        toast(host.getString(R.string.deleted))
                        // 删除后焦点落到原位置（删的是最后一个就落到新的最后一行）
                        pendingSourceFocus = index.coerceAtMost(cur.size - 2).coerceAtLeast(0)
                        showSources()
                    }
                }
            }
            .show()
    }

    private fun editSourceField(index: Int, name: Boolean): Unit = host.run {
        val item = prefs.sources().getOrNull(index) ?: return@run
        val binding = DialogEditSourceBinding.inflate(layoutInflater)
        prepareField(
            binding.editField.root,
            if (name) host.getString(R.string.name) else host.getString(R.string.edit_source_url_hint),
            if (name) item.name else item.url,
        )
        AlertDialog.Builder(this)
            .setTitle(if (name) host.getString(R.string.source_name) else host.getString(R.string.source_address))
            .setView(binding.root)
            .setPositiveButton(host.getString(R.string.save)) { _, _ ->
                val v = binding.editField.root.text.toString().trim()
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
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }

    internal fun testSource(s: SourceConfig): Unit = host.run {
        runApi(host.getString(R.string.testing_source, s.name), { api.testSource(s.url) }, { r ->
            toast(
                if (r.first) host.getString(R.string.source_available, s.name)
                else host.getString(R.string.source_unavailable, s.name, r.second),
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
            "ready" -> host.getString(R.string.easiest)
            "empty" -> host.getString(R.string.server_no_source_configured)
            "error" -> host.getString(R.string.detect_failed)
            else -> host.getString(R.string.detecting)
        }
        // 不可用时角标也跟着走灰底，否则亮蓝色标签贴在暗行上会更刺眼
        if (usable) {
            badge.setBackgroundResource(R.drawable.bg_badge)
            badge.setTextColor(host.getColor(R.color.ink))
        } else {
            badge.background = GradientDrawable().apply {
                setColor(host.getColor(R.color.surface_hi))
                cornerRadius = host.resources.getDimension(R.dimen.r_badge)
                setStroke(
                    host.resources.getDimensionPixelSize(R.dimen.card_stroke),
                    host.getColor(R.color.stroke),
                )
            }
            badge.setTextColor(host.getColor(R.color.text_faint))
        }
        row.alpha = if (usable) 1f else 0.45f
        row.isEnabled = usable
    }

    /** 添加片源：应用内列表（不是弹窗） */
    internal fun showAddSource(): Unit = host.run {
        currentScreen = "addsource"

        // 按「最省事 → 最麻烦」排序，每项一句用途说明。
        // 「从服务器配置同步」提到第一：多数人服务端早就配好了，这一步不用碰电视遥控器打字
        // 扫码放第一位：这是唯一不用在电视上用遥控器敲字、也不用插 U 盘的方式，
        // 手机扫一下就能把订阅文件传上电视。服务端同步退到第二，它只适用于服务端确实
        // 配过 DEFAULT_SOURCES 的人，大部分人第一次进来这里其实是空的。
        val options = listOf(
            AddOption(
                host.getString(R.string.qr_add),
                host.getString(R.string.qr_add_desc),
                badge = host.getString(R.string.recommended)
            ) { showQrAdd() },
            AddOption(
                host.getString(R.string.sync_from_server),
                host.getString(R.string.server_sync_desc),
                badge = host.getString(R.string.easiest),
                key = "server"
            ) {
                importServerConfig()
            },
            AddOption(host.getString(R.string.paste_text), host.getString(R.string.paste_text_desc)) {
                inputPage(
                    host.getString(R.string.paste_sources_json_title),
                    host.getString(R.string.paste_sources_json_hint),
                    multiline = true
                ) { v ->
                    if (v.isEmpty()) toast(host.getString(R.string.empty_content)) else importText(v)
                }
            },
            AddOption(host.getString(R.string.pick_file), host.getString(R.string.pick_file_desc)) { pickJsonFile() },
            AddOption(host.getString(R.string.import_from_url), host.getString(R.string.import_url_desc)) {
                inputPage(host.getString(R.string.import_from_url), host.getString(R.string.import_url_hint)) { u ->
                    if (u.isEmpty()) {
                        toast(host.getString(R.string.enter_url))
                    } else {
                        // 先让服务端代拉并解析：订阅地址（返回源列表 JSON）走这条路最稳，
                        // 电视自己拉 gist / GitHub 经常连不上。拉不动再退回本地下载原文解析。
                        runApi(host.getString(R.string.downloading), {
                            val parsed = runCatching { api.importSourceList(u) }.getOrDefault(emptyList())
                            parsed to (if (parsed.isEmpty()) api.fetchText(u) else "")
                        }, { (parsed, raw) ->
                            if (parsed.isNotEmpty()) {
                                val added = prefs.addSources(parsed)
                                toast(host.getString(R.string.imported_sources, parsed.size, added))
                                showSources()
                            } else {
                                importText(raw)
                            }
                        })
                    }
                }
            },
            AddOption(host.getString(R.string.manual_add_source), host.getString(R.string.manual_add_desc)) { showManualAdd() },
        )

        serverSyncRow = null
        serverSyncBadge = null

        val binding = ScreenAddSourceBinding.inflate(layoutInflater)
        binding.addSourceBack.setOnClickListener { showSources() }
        // 先问一次服务端有没有配默认片源，结果回来只刷新那一行，不重建页面
        detectServerSources()

        val listView = binding.addSourceList
        attachListFocusRing(listView)
        listView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = options.size

            override fun getItem(position: Int): Any = options[position]

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView?.let { ItemAddOptionRowBinding.bind(it) }
                    ?: ItemAddOptionRowBinding.inflate(layoutInflater)
                val opt = options[position]
                row.optionTitle.text = opt.title
                row.optionDesc.text = opt.desc
                val badge = opt.badge
                if (badge == null) {
                    row.optionBadge.visibility = View.GONE
                } else {
                    row.optionBadge.visibility = View.VISIBLE
                    row.optionBadge.text = badge
                    // 复用行时恢复普通角标样式，只有「服务器同步」那一行受检测结果控制
                    if (opt.key == "server") {
                        serverSyncRow = row.optionRow
                        serverSyncBadge = row.optionBadge
                        applyServerSourceState()
                    } else {
                        row.optionBadge.setBackgroundResource(R.drawable.bg_badge)
                        row.optionBadge.setTextColor(host.getColor(R.color.ink))
                    }
                }
                return row.root
            }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            val opt = options[position]
            if (opt.key == "server" && serverSourceState != "ready") {
                toast(
                    when (serverSourceState) {
                        null -> host.getString(R.string.detecting_server_config)
                        "error" -> host.getString(R.string.server_unreachable)
                        else -> host.getString(R.string.server_no_default_sources)
                    },
                )
                return@setOnItemClickListener
            }
            opt.run()
        }

        setScreen(binding.root)
    }

    /** 手动添加：两个输入框的应用内页面 */
    internal fun showManualAdd(): Unit = host.run {
        currentScreen = "manualadd"
        val binding = ScreenManualAddBinding.inflate(layoutInflater)
        binding.manualBack.setOnClickListener { showAddSource() }

        val nameField = binding.manualNameField.root
        val urlField = binding.manualUrlField.root
        prepareField(nameField, host.getString(R.string.name_auto_hint))
        prepareField(urlField, host.getString(R.string.manual_url_hint_2))

        binding.manualSave.setOnClickListener {
            val url = urlField.text.toString().trim().trimEnd('/')
            when {
                url.isEmpty() -> {
                    toast(host.getString(R.string.url_empty))
                    urlField.requestFocus()
                }
                // 少了协议头服务端会直接 400，用户看到的只是「添加成功但搜不到」，
                // 不如在保存前拦住
                !url.startsWith("http://") && !url.startsWith("https://") -> {
                    toast(host.getString(R.string.url_scheme))
                    urlField.requestFocus()
                }

                prefs.sources().any { it.url.trimEnd('/') == url } -> {
                    toast(host.getString(R.string.url_duplicate))
                }

                else -> {
                    val name = nameField.text.toString().trim().ifEmpty {
                        url.substringAfter("//").substringBefore('/')
                    }
                    prefs.addSources(listOf(SourceConfig(name = name, url = url)))
                    toast(host.getString(R.string.source_added, name))
                    showSources()
                }
            }
        }
        setScreen(binding.root)
        nameField.requestFocus()
    }
}
