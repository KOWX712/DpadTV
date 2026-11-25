package com.dpadtv.client.screens

import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import com.dpadtv.client.MainActivity
import com.dpadtv.client.data.SearchItem
import com.dpadtv.client.ui.PosterHolder
import com.dpadtv.client.ui.bindPoster
import com.dpadtv.client.ui.buildPoster
import com.dpadtv.client.ui.button
import com.dpadtv.client.ui.chip
import com.dpadtv.client.ui.dp
import com.dpadtv.client.ui.hScroll
import com.dpadtv.client.ui.hintText
import com.dpadtv.client.ui.posterGrid
import com.dpadtv.client.ui.screen
import com.dpadtv.client.ui.topBar
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SearchResults(private val host: MainActivity) {

    internal var lastResults: List<SearchItem> = emptyList()

    /** 搜索框里还没提交的文字，用于页面重建时恢复 */
    internal var searchDraft = ""
    internal var resultGroups: List<Pair<String, List<SearchItem>>> = emptyList()

    /** 搜索页热门搜索：按类型缓存，取首页排行榜前 10 条 */
    internal val hotSearchTitles = mutableMapOf<String, List<String>>()

    /** 当前这一批搜索结果是「从哪进来的」，决定返回键回到搜索页还是首页 */
    internal var resultsFrom = "home"

    /**
     * 搜索结果：和首页同一套海报网格。
     * 同一片名收成一张卡片（多来源在详情页「换源」里切）。
     */
    internal fun showResults(): Unit = host.run {
        currentScreen = "results"
        val visible = if (sourcesManager.sourceFilter.isEmpty()) {
            lastResults
        } else {
            lastResults.filter { it.sourceName == sourcesManager.sourceFilter }
        }
        resultGroups = visible.groupBy { it.name }.map { (title, items) -> title to items }

        val col = screen()
        col.addView(
            topBar(
                "搜索结果",
                back = { backFromResults() },
                tail = "${resultGroups.size} 部 · ${visible.size} 条",
            )
        )

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(
            chip(
                if (sourcesManager.sourceFilter.isEmpty()) "全部来源" else "来源：${sourcesManager.sourceFilter}",
                active = sourcesManager.sourceFilter.isNotEmpty(),
            ) { pickSourceFilter() })
        bar.addView(button("重新搜索") { showHome() })
        col.addView(hScroll(bar))

        if (resultGroups.isEmpty()) {
            col.addView(hintText("没有匹配的结果，换个片名或增加片源试试"))
            setScreen(col)
            return@run
        }

        val grid = posterGrid(6).apply { setPadding(0, dp(12), 0, 0) }
        grid.adapter = resultsAdapter()
        grid.setOnItemClickListener { _, _, pos, _ ->
            resultGroups.getOrNull(pos)?.let { openDetail(it.second.first()) }
        }
        col.addView(
            grid, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        setScreen(col)
        grid.requestFocus()
    }

    /** 来源筛选：多源搜同一部片时，先把结果收窄到一个采集站 */
    internal fun pickSourceFilter(): Unit = host.run {
        val names = listOf("全部来源") + lastResults.map { it.sourceName }.distinct().sorted()
        AlertDialog.Builder(this)
            .setTitle("只看某个采集站的结果")
            .setItems(names.toTypedArray()) { _, which ->
                sourcesManager.sourceFilter = if (which == 0) "" else names[which]
                showResults()
            }
            .show()
    }

    internal fun resultsAdapter(): BaseAdapter = object : BaseAdapter() {
        override fun getCount() = resultGroups.size
        override fun getItem(position: Int): Any = resultGroups[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder = (convertView?.tag as? PosterHolder) ?: host.buildPoster()
            val group = resultGroups[position]
            val title = group.first
            val items = group.second
            val first = items.first()
            val srcs = items.map { it.sourceName }.distinct()
            // 角标显示「几个来源找得到」，比把来源名塞进标题更省空间
            host.bindPoster(
                holder,
                first.pic,
                title,
                meta = if (srcs.size > 1) "${srcs.size} 个来源" else srcs.firstOrNull().orEmpty(),
            )
            holder.cell.setOnClickListener { host.openDetail(first) }
            return holder.cell
        }
    }

    internal fun ensureHotSearch(): Unit = host.run {
        if (hotSearchTitles.size >= 3) return@run
        scope.launch {
            val specs = listOf("movie" to "热门", "tv" to "热门", "show" to "综艺")
            for ((type, tag) in specs) {
                if (hotSearchTitles.containsKey(type)) continue
                val items = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { api.douban(type, tag, 0, 10) }.getOrDefault(emptyList())
                }
                hotSearchTitles[type] = items.map { it.title }.filter { it.isNotBlank() }
            }
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (currentScreen == "home") showHome()
            }
        }
    }

    /** 清空搜索记录：误按一下就要重新攒，先问一句 */
    internal fun confirmClearSearchHistory(): Unit = host.run {
        AlertDialog.Builder(this)
            .setTitle("清空搜索记录？")
            .setMessage("只会清掉这一页的「最近搜索」，观看记录不受影响。")
            .setPositiveButton("清空") { _, _ ->
                prefs.clearSearchHistory()
                showHome()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    internal fun doSearch(keyword: String): Unit = host.run {
        val kw = keyword.trim()
        if (kw.isEmpty()) {
            toast("请输入片名"); return@run
        }
        // 在搜索页发起 = 返回时回搜索页；在首页点海报发起 = 返回时回首页
        resultsFrom = if (currentScreen == "home") "home" else "recommend"
        var sources = prefs.sources().filter { it.enabled }
        if (sources.isEmpty()) {
            toast("没有启用的片源，去「片源管理」开启或添加"); showSources(); return@run
        }
        // 「搜索仅用可用源」开关：只搜测试可用且真出过结果的源。
        // 一个可用源都没有时（比如都还没测试过）不硬卡住，退回全部启用源并提示，
        // 否则新装用户把开关一开就再也搜不出任何东西
        if (prefs.searchOnlyAvailable) {
            val usable = sources.filter { sourcesManager.isUsableSource(it) }
            if (usable.isNotEmpty()) {
                sources = usable
            } else {
                toast("暂无「可用且有结果」的源，本次仍搜全部 ${sources.size} 个启用源")
            }
        }
        runApi("正在搜索「$kw」（${sources.size} 个源，可能需要几秒）…", {
            val first = api.search(kw, sources)
            // 兜底：豆瓣条目常带「（2023）」「：副标题」这类噪声，采集站匹配不到时再试一次干净片名
            if (first.items.isNotEmpty()) {
                first
            } else {
                val cleaned = cleanKeyword(kw)
                if (cleaned.isNotEmpty() && cleaned != kw) api.search(cleaned, sources) else first
            }
        }, { result ->
            prefs.addSearchHistory(kw)
            lastResults = result.items
            val failedNote = if (result.failures > 0) "（${result.failures} 个源无响应）" else ""
            if (result.items.isEmpty()) {
                // 没搜到就把关键词留在框里，方便改一个字重搜
                toast("没有找到结果$failedNote，换个片名或别的源试试")
                showHome()
            } else {
                searchDraft = ""
                toast("找到 ${result.items.size} 个结果$failedNote")
                showResults()
            }
        })
    }

    /** 采集站的简介常带 <p>/<br>/&nbsp; 这类标记，直接显示会很脏。 */
    internal fun stripHtml(text: String): String =
        text.replace(Regex("<[^>]{0,40}>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** 去掉括号注记、年份与标点，得到更可能被采集站命中的片名。 */
    internal fun cleanKeyword(keyword: String): String =
        keyword
            .replace(Regex("[（(\\[【][^）)\\]】]*[）)\\]】]"), "")
            .replace(Regex("[·:：!！?？,，.。\\-—_~、|]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}
