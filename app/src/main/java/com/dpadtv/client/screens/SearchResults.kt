package com.dpadtv.client.screens

import android.app.AlertDialog
import android.graphics.Outline
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.FilterOption
import com.dpadtv.client.data.Quality
import com.dpadtv.client.data.SearchFilterState
import com.dpadtv.client.data.SearchItem
import com.dpadtv.client.data.SortOrder
import com.dpadtv.client.data.StatusFilter
import com.dpadtv.client.data.applySearchFilters
import com.dpadtv.client.data.buildFilterOptions
import com.dpadtv.client.data.toQualityItems
import com.dpadtv.client.databinding.DialogClearSearchHistoryBinding
import com.dpadtv.client.databinding.DialogSourceFilterBinding
import com.dpadtv.client.databinding.ItemPosterBinding
import com.dpadtv.client.databinding.ScreenResultsBinding
import com.dpadtv.client.ui.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SearchResults(private val host: MainActivity) {

    internal var lastResults: List<SearchItem> = emptyList()

    /** 搜索框里还没提交的文字，用于页面重建时恢复 */
    internal var searchDraft = ""
    internal var resultGroups: List<Pair<String, List<SearchItem>>> = emptyList()

    /** 结果级筛选/排序（纯客户端过滤）；新一次搜索时重置，返回结果页时保留 */
    internal var searchFilters = SearchFilterState()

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
        val allGroups = lastResults.groupBy { it.name }.map { (title, items) -> title to items }
        val options = buildFilterOptions(allGroups)
        resultGroups = applySearchFilters(allGroups, searchFilters)

        val binding = ScreenResultsBinding.inflate(layoutInflater)
        binding.topBarTitle.text = host.getString(R.string.search_results)
        binding.resultsTail.text = if (searchFilters.isActive) {
            host.getString(
                R.string.results_tail_filtered,
                resultGroups.size, allGroups.size, lastResults.size
            )
        } else {
            host.getString(R.string.results_tail, resultGroups.size, lastResults.size)
        }
        binding.backButton.setOnClickListener { backFromResults() }

        // 筛选条：未生效显示维度名，生效显示「维度：实际值」并高亮（与网页版胶囊筛选条一致）。
        // 来源只有一个、或年份/类型一个选项都没有时该维度筛不出区别，直接隐藏。
        bindFilterChip(
            binding.sourceFilterChip, R.string.filter_source, searchFilters.source,
            visible = options.sources.size > 1
        ) { pickFilterOption(R.string.filter_source_title, R.string.all_sources, options.sources) {
            searchFilters = searchFilters.copy(source = it)
        } }
        bindFilterChip(
            binding.yearFilterChip, R.string.filter_year, searchFilters.year,
            visible = options.years.isNotEmpty()
        ) { pickFilterOption(R.string.filter_year_title, R.string.all_years, options.years) {
            searchFilters = searchFilters.copy(year = it)
        } }
        bindFilterChip(
            binding.typeFilterChip, R.string.filter_type, searchFilters.typeName,
            visible = options.types.isNotEmpty()
        ) { pickFilterOption(R.string.filter_type_title, R.string.all_types, options.types) {
            searchFilters = searchFilters.copy(typeName = it)
        } }
        val statusLabel = when (searchFilters.status) {
            StatusFilter.ALL -> ""
            StatusFilter.COMPLETED -> host.getString(R.string.status_completed)
            StatusFilter.ONGOING -> host.getString(R.string.status_ongoing)
        }
        bindFilterChip(binding.statusFilterChip, R.string.filter_status, statusLabel) {
            pickFilterChoice(
                R.string.filter_status_title,
                listOf(
                    host.getString(R.string.all_statuses),
                    host.getString(R.string.status_completed),
                    host.getString(R.string.status_ongoing),
                )
            ) { which ->
                searchFilters = searchFilters.copy(
                    status = StatusFilter.entries[which]
                )
            }
        }
        val sortLabel = when (searchFilters.sort) {
            SortOrder.DEFAULT -> ""
            SortOrder.YEAR -> host.getString(R.string.sort_year)
            SortOrder.EPISODES -> host.getString(R.string.sort_episodes)
        }
        bindFilterChip(binding.sortChip, R.string.filter_sort, sortLabel) {
            pickFilterChoice(
                R.string.filter_sort_title,
                listOf(
                    host.getString(R.string.sort_default),
                    host.getString(R.string.sort_year),
                    host.getString(R.string.sort_episodes),
                )
            ) { which ->
                searchFilters = searchFilters.copy(sort = SortOrder.entries[which])
            }
        }
        binding.clearFiltersChip.apply {
            visibility = if (searchFilters.isActive) View.VISIBLE else View.GONE
            setOnClickListener {
                searchFilters = SearchFilterState()
                showResults()
            }
        }
        binding.searchAgainButton.setOnClickListener { showHome() }

        binding.noResultsHint.hintText.text = host.getString(
            if (searchFilters.isActive) R.string.no_filtered_results else R.string.no_results
        )

        if (resultGroups.isEmpty()) {
            binding.noResultsHint.root.visibility = View.VISIBLE
            binding.resultsGrid.visibility = View.GONE
            setScreen(binding.root)
            return@run
        }

        binding.noResultsHint.root.visibility = View.GONE
        binding.resultsGrid.visibility = View.VISIBLE
        binding.resultsGrid.adapter = resultsAdapter()
        binding.resultsGrid.setOnItemClickListener { _, _, pos, _ ->
            resultGroups.getOrNull(pos)?.let { openDetail(it.second.first()) }
        }

        // 收起的卡片也给个结论：每组最多探前三个源，由全局队列限流，结果写回缓存供换源复用
        val targets = resultGroups.flatMap { it.second.take(3) }.toQualityItems(prefs)
        qualityProbe.prime(targets)
        qualityProbe.probe(targets)
        val onQuality = { if (currentScreen == "results") binding.resultsGrid.invalidateViews() }
        qualityProbe.addListener(onQuality)
        binding.root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = qualityProbe.removeListener(onQuality)
        })

        setScreen(binding.root)
        binding.resultsGrid.requestFocus()
    }

    /** 筛选 chip 的统一外观：生效时高亮并显示实际值，未生效只显示维度名 */
    private fun bindFilterChip(
        chip: TextView,
        dimensionRes: Int,
        valueLabel: String,
        visible: Boolean = true,
        onClick: () -> Unit,
    ) {
        val active = valueLabel.isNotEmpty()
        chip.apply {
            visibility = if (visible) View.VISIBLE else View.GONE
            text = if (active) {
                host.getString(
                    R.string.filter_chip_label,
                    host.getString(dimensionRes), valueLabel
                )
            } else {
                host.getString(dimensionRes)
            }
            // chip() 的选中态强调色/文字色在 XML 里拆成两套 drawable，这里只切资源；
            // setBackgroundResource 会用 drawable 自带的 padding 覆盖 XML padding，需手动恢复
            setTextColor(ContextCompat.getColor(host, if (active) R.color.ink else R.color.text_dim))
            val padL = paddingLeft
            val padT = paddingTop
            val padR = paddingRight
            val padB = paddingBottom
            setBackgroundResource(if (active) R.drawable.bg_nav_tab_active else R.drawable.bg_chip)
            setPadding(padL, padT, padR, padB)
            setOnClickListener { onClick() }
        }
    }

    /** 带计数的维度（来源/年份/类型）：第一项为「全部…」，选中后回写空串 */
    private fun pickFilterOption(
        titleRes: Int,
        allLabelRes: Int,
        options: List<FilterOption>,
        apply: (String) -> Unit,
    ) {
        val labels = listOf(host.getString(allLabelRes)) + options.map {
            host.getString(R.string.filter_option_count, it.value, it.count)
        }
        pickFilterChoice(titleRes, labels) { which ->
            apply(if (which == 0) "" else options[which - 1].value)
        }
    }

    /** 筛选弹窗：单选列表，点选后关弹窗并按新条件重建结果页 */
    private fun pickFilterChoice(titleRes: Int, labels: List<String>, apply: (Int) -> Unit): Unit =
        host.run {
            val dialogBinding = DialogSourceFilterBinding.inflate(layoutInflater)
            dialogBinding.sourceFilterList.adapter =
                ArrayAdapter(this, R.layout.item_text_row, R.id.textRow, labels)
            val dialog = AlertDialog.Builder(this)
                .setTitle(host.getString(titleRes))
                .setView(dialogBinding.root)
                .show()
            dialogBinding.sourceFilterList.setOnItemClickListener { _, _, which, _ ->
                apply(which)
                // setItems() 点选后会自动关掉弹窗，这里手动补上同样的行为
                dialog.dismiss()
                showResults()
            }
        }

    internal fun resultsAdapter(): BaseAdapter = object : BaseAdapter() {
        override fun getCount() = resultGroups.size
        override fun getItem(position: Int): Any = resultGroups[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val fresh = convertView == null
            val binding = if (fresh) {
                ItemPosterBinding.inflate(host.layoutInflater, parent, false)
            } else {
                ItemPosterBinding.bind(convertView)
            }
            if (fresh) {
                // 共享的 item_poster.xml 不含圆角裁剪，补回原 buildPoster() 的海报轮廓
                binding.posterImg.clipToOutline = true
                binding.posterImg.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        val radius = host.resources.getDimensionPixelSize(R.dimen.r_card).toFloat()
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
            }
            val group = resultGroups[position]
            val title = group.first
            val items = group.second
            val first = items.first()
            val srcs = items.map { it.sourceName }.distinct()
            // 角标显示「几个来源找得到」，比把来源名塞进标题更省空间；
            // 探到画质时顺手带出最高档（与网页版收起态卡片一致）
            val best = Quality.summarize(
                items.map { host.qualityProbe.entry(Quality.key(it.sourceUrl, it.vodId)) }
            ).best
            val meta = buildString {
                append(if (srcs.size > 1) host.getString(R.string.source_count, srcs.size) else srcs.firstOrNull().orEmpty())
                if (!best.isNullOrEmpty()) append(" · ").append(best)
            }
            binding.posterTitle.text = title
            binding.posterMeta.text = meta
            binding.posterMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
            // 原 bindPoster 不传评分，角标保持隐藏
            binding.posterBadge.visibility = View.GONE
            binding.posterImg.tag = first.pic
            binding.posterImg.setImageBitmap(null)
            host.imageLoader.load(first.pic, host.dp(200), host.dp(300)) { bmp ->
                if (binding.posterImg.tag == first.pic) binding.posterImg.setImageBitmap(bmp)
            }
            binding.posterCell.setOnClickListener { host.openDetail(first) }
            return binding.posterCell
        }
    }

    internal fun ensureHotSearch(): Unit = host.run {
        if (hotSearchTitles.size >= 3) return@run
        scope.launch {
            val specs = listOf("movie" to host.getString(R.string.hot), "tv" to host.getString(R.string.hot), "show" to host.getString(R.string.show))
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
        val dialogBinding = DialogClearSearchHistoryBinding.inflate(layoutInflater)
        dialogBinding.clearSearchMessage.text = host.getString(R.string.clear_search_history_msg)
        AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.clear_search_history_title))
            .setView(dialogBinding.root)
            .setPositiveButton(host.getString(R.string.clear)) { _, _ ->
                prefs.clearSearchHistory()
                showHome()
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }

    internal fun doSearch(keyword: String): Unit = host.run {
        val kw = keyword.trim()
        if (kw.isEmpty()) {
            toast(host.getString(R.string.enter_title)); return@run
        }
        // 在搜索页发起 = 返回时回搜索页；在首页点海报发起 = 返回时回首页
        resultsFrom = if (currentScreen == "home") "home" else "recommend"
        var sources = prefs.sources().filter { it.enabled }
        if (sources.isEmpty()) {
            toast(host.getString(R.string.no_enabled_sources)); showSources(); return@run
        }
        // 「搜索仅用可用源」开关：只搜测试可用且真出过结果的源。
        // 一个可用源都没有时（比如都还没测试过）不硬卡住，退回全部启用源并提示，
        // 否则新装用户把开关一开就再也搜不出任何东西
        if (prefs.searchOnlyAvailable) {
            val usable = sources.filter { sourcesManager.isUsableSource(it) }
            if (usable.isNotEmpty()) {
                sources = usable
            } else {
                toast(host.getString(R.string.no_usable_sources, sources.size))
            }
        }
        runApi(host.getString(R.string.searching, kw, sources.size), {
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
            val failedNote = if (result.failures > 0) host.getString(R.string.failed_note, result.failures) else ""
            if (result.items.isEmpty()) {
                // 没搜到就把关键词留在框里，方便改一个字重搜
                toast(host.getString(R.string.no_results_found, failedNote))
                showHome()
            } else {
                searchDraft = ""
                // 新一次搜索从全部结果看起，上一轮的筛选不带过来（与网页版一致）
                searchFilters = SearchFilterState()
                toast(host.getString(R.string.results_found, result.items.size, failedNote))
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
