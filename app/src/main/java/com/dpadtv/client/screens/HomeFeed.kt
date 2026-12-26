package com.dpadtv.client.screens

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.view.isNotEmpty
import com.dpadtv.client.MainActivity
import com.dpadtv.client.PlayerActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.Detail
import com.dpadtv.client.data.DoubanItem
import com.dpadtv.client.data.HomeBar
import com.dpadtv.client.data.Quality
import com.dpadtv.client.data.SearchItem
import com.dpadtv.client.data.SourceConfig
import com.dpadtv.client.data.episodeDisplayNames
import com.dpadtv.client.data.episodeLabels
import com.dpadtv.client.data.hasLongEpisodeLabels
import com.dpadtv.client.data.toQualityItem
import com.dpadtv.client.data.toQualityItems
import com.dpadtv.client.databinding.DialogDescBinding
import com.dpadtv.client.databinding.DialogQrPopupBinding
import com.dpadtv.client.databinding.ItemHomeButtonBinding
import com.dpadtv.client.databinding.ItemHomeButtonPrimaryBinding
import com.dpadtv.client.databinding.ItemHomeChipActiveBinding
import com.dpadtv.client.databinding.ItemHomeChipBinding
import com.dpadtv.client.databinding.ItemHomeDividerBinding
import com.dpadtv.client.databinding.ItemHomeEpisodeBinding
import com.dpadtv.client.databinding.ItemHomeEpisodeWatchedBinding
import com.dpadtv.client.databinding.ItemHomeNavTabActiveBinding
import com.dpadtv.client.databinding.ItemHomeNavTabBinding
import com.dpadtv.client.databinding.ItemPosterBinding
import com.dpadtv.client.databinding.ItemSourceChoiceBinding
import com.dpadtv.client.databinding.ItemTextRowBinding
import com.dpadtv.client.databinding.ScreenDetailBinding
import com.dpadtv.client.databinding.ScreenHomeSearchBinding
import com.dpadtv.client.databinding.ScreenRecommendBinding
import com.dpadtv.client.ui.dp
import com.dpadtv.client.ui.firstFocusable
import com.dpadtv.client.util.QrAddServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val TAG_ACTIVE_TAB = "navTabActive"

class HomeFeed(private val host: MainActivity) {

    internal var recommendItems: List<DoubanItem> = emptyList()
    internal var mediaType = "tv"
    internal var recommendPage = 0
    internal var recommendTag = host.getString(R.string.hot)

    /** 当前选中的自定义栏目 id；null = 内置分类（或还没选过） */
    internal var activeDoubanCategoryId: String? = null

    /**
     * 当前栏目已加载但结果为空（比如自定义标签写错）。
     * 与「还没加载」区分开：空结果也要把首页（含栏目页签）渲染出来，
     * 否则用户被甩去搜索页、返回又重载同一栏目，换不了栏目。
     */
    internal var recommendLoadedEmpty = false
    internal var isLoadingMore = false
    internal var noMoreRecommend = false
    internal var suppressAutoLoad = false
    internal var pendingGridSelection = -1
    internal var lastVisibleIndex = 0

    /** 搜索框聚焦时弹出的远程搜片二维码：popup 与局域网服务同生共死 */
    private var searchQrServer: QrAddServer? = null
    private var searchQrPopup: PopupWindow? = null

    /** 搜索框聚焦：起一个只收文本的局域网服务，把二维码贴在搜索框右下角 */
    private fun showSearchQr(anchor: View): Unit = host.run {
        hideSearchQr()
        val server = QrAddServer.forSearch(this) { text ->
            val kw = text.trim()
            if (kw.isEmpty()) {
                getString(R.string.qr_search_empty)
            } else {
                // 服务端线程不能直接碰 UI：手机送来的片名覆盖旧草稿，并立刻发起搜索
                runOnUiThread {
                    searchResults.searchDraft = kw
                    doSearch(kw)
                }
                getString(R.string.qr_search_sent, kw)
            }
        }
        if (!server.start()) {
            toast(getString(R.string.qr_server_failed))
            return@run
        }
        val sizePx = dp(180)
        val bmp = qrBitmap(server.url, sizePx)
        if (bmp == null) {
            server.stop()
            return@run
        }
        searchQrServer = server
        // setScreen() 是同步给焦点的，此刻控件还没 layout；等下一帧再定位 popup，
        // 否则 showAsDropDown 会按 0 宽高把二维码算到左上角
        anchor.post {
            if (searchQrServer !== server) return@post // 焦点已经离开，别弹过期的码
            val popupBinding = DialogQrPopupBinding.inflate(layoutInflater)
            popupBinding.qrPopupImage.setImageBitmap(bmp)
            popupBinding.qrPopupImage.setBackgroundColor(Color.WHITE)
            popupBinding.qrPopupImage.setPadding(dp(8), dp(8), dp(8), dp(8))
            popupBinding.qrPopupRoot.setPadding(dp(10), dp(10), dp(18), dp(8))
            popupBinding.qrPopupHint.text = server.url
            popupBinding.qrPopupHint.textSize = 12f
            popupBinding.qrPopupHint.setPadding(0, dp(6), 0, 0)
            PopupWindow(
                popupBinding.root,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                false, // 不抢焦点，遥控器焦点留在输入框
            ).apply {
                elevation = dp(8).toFloat()
                // end-bottom：对齐搜索框右端，落在它的下边
                showAsDropDown(anchor, 0, dp(6), Gravity.END)
                searchQrPopup = this
            }
        }
    }

    /** 焦点离开搜索框：收起二维码并停掉服务，端口立刻释放 */
    private fun hideSearchQr() {
        runCatching { searchQrPopup?.dismiss() }
        searchQrPopup = null
        searchQrServer?.stop()
        searchQrServer = null
    }

    /** 详情页状态：detail 还在路上时先画骨架，拿到数据再原地补全 */
    internal var detailState = ""            // "" 已就绪 / "loading" / "error"
    internal var detailError = ""

    /** 当前详情页对应的搜索结果，用于「换源 / 重试」原地重绘时比对请求是否已经过期 */
    internal var openItem: SearchItem? = null

    /**
     * 搜索页：只负责「输入」和「挑一个最近搜过的」。
     *
     * 原先把搜索结果也塞在这一页（一个列表），于是同一个数据有两种长相 ——
     * 搜索页是列表、点进去又是海报网格，用户不知道自己在哪。
     * 现在搜索页只做输入，结果统一交给 showResults()。
     */
    internal fun showHome(): Unit = host.run {
        currentScreen = "home"
        val binding = ScreenHomeSearchBinding.inflate(layoutInflater)

        // 顶栏：品牌 + 片源状态胶囊（点一下直接进片源管理）。
        // 原先这里是 logo 下面再加一行巨大的「搜索」标题 —— logo 已经说明这是哪，
        // 标题纯占地方；换成片源状态，顺手把「为什么搜不到」的常见原因摆到眼前
        val enabledSources = prefs.sources().count { it.enabled }
        binding.sourcesChip.text = if (enabledSources == 0)
            getString(R.string.no_sources_configured)
        else getString(R.string.enabled_sources_chip, enabledSources)
        binding.sourcesChip.setOnClickListener { showSources() }

        val keywordField = binding.keywordField.root
        // 热门搜索是异步加载的，加载完会重建这一页；不保留草稿的话，
        // 用户正好在打字时输入会被清空（真机上很难受，也很难复现）
        val draft = searchResults.searchDraft
        if (draft.isNotEmpty()) {
            keywordField.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View, left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                ) {
                    v.removeOnLayoutChangeListener(this)
                    (v as android.widget.EditText).setText(draft)
                    v.setSelection(draft.length)
                    v.scrollTo(0, 0)
                }
            })
        }
        keywordField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchResults.searchDraft = s?.toString().orEmpty()
            }

            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        keywordField.imeOptions = EditorInfo.IME_ACTION_SEARCH
        // 输入框聚焦：弹软键盘 + 起远程搜片二维码；失焦立刻收起
        keywordField.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                keywordField.postDelayed({
                    (getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as?
                            android.view.inputmethod.InputMethodManager)
                        ?.showSoftInput(keywordField, 0)
                }, 120)
                showSearchQr(binding.searchRow)
            } else {
                hideSearchQr()
            }
        }
        binding.searchButton.setOnClickListener { doSearch(keywordField.text.toString()) }

        // 热门搜索：遥控器打字太累，能直接点的就别让人输入。
        // 但原来「电影/剧集/综艺」各占一行标题 + 一行词（共 30 个），一个人一次只看得到
        // 前四五个，剩下全靠横向滚动，等于占掉半个屏幕还没什么用。
        // 现在合并成一行：三类轮流各取 4 个、去重，够点就行。
        ensureHotSearch()
        val hot = listOf("movie", "tv", "show")
            .flatMap { type -> searchResults.hotSearchTitles[type].orEmpty().take(4) }
            .distinct()
            .take(12)
        if (hot.isNotEmpty()) {
            binding.hotSection.root.text = getString(R.string.hot)
            binding.hotSection.root.visibility = View.VISIBLE
            binding.hotScroll.visibility = View.VISIBLE
            hot.forEach { title -> inflateChip(binding.hotRow, title) { doSearch(title) } }
        } else {
            binding.hotSection.root.visibility = View.GONE
            binding.hotScroll.visibility = View.GONE
        }

        binding.recentSection.root.text = getString(R.string.recent_search)
        val history = prefs.searchHistory()
        if (history.isEmpty()) {
            binding.emptyHistoryHint.root.text = getString(R.string.no_search_history)
            binding.emptyHistoryHint.root.visibility = View.VISIBLE
            binding.historyList.visibility = View.GONE
        } else {
            binding.emptyHistoryHint.root.visibility = View.GONE
            // 清空历史是低频且不可撤销的操作，放在列表最后一行，
            // 不跟「搜索」抢主操作位（原先是搜索框旁边的一个按钮）
            val listView = binding.historyList
            listView.visibility = View.VISIBLE
            bindHistoryList(listView, history.map { it } + getString(R.string.clear_search_history)) { idx ->
                if (idx == history.size) {
                    confirmClearSearchHistory()
                } else {
                    doSearch(history[idx])
                }
            }
        }

        keywordField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch(keywordField.text.toString())
                true
            } else {
                false
            }
        }

        setScreen(binding.root)
        keywordField.requestFocus()
    }

    /** 历史列表行：item_text_row  inflated from XML，保留 OK 键兜底 */
    private fun bindHistoryList(
        listView: ListView,
        items: List<String>,
        onItem: (Int) -> Unit,
    ): Unit = host.run {
        listView.adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int): Any = items[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView?.tag as? ItemTextRowBinding)
                    ?: ItemTextRowBinding.inflate(layoutInflater, parent, false).also {
                        it.root.tag = it
                    }
                row.root.text = items[position]
                row.root.setOnClickListener { onItem(position) }
                return row.root
            }
        }
        listView.setOnItemClickListener { _, _, position, _ -> onItem(position) }
        // 有些遥控器/模拟器的 OK 键不走 onItemClick，这里显式兜底，保证按下去一定有反应
        listView.setOnKeyListener { v, keyCode, event ->
            val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    keyCode == KeyEvent.KEYCODE_ENTER ||
                    keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (event.action == KeyEvent.ACTION_DOWN && isOk) {
                val pos = (v as ListView).selectedItemPosition
                if (pos >= 0) {
                    onItem(pos)
                    true
                } else {
                    false
                }
            } else {
                false
            }
        }
    }

    /** 顶部工具按钮：item_home_button.xml */
    private fun addBarButton(container: ViewGroup, label: String, onClick: () -> Unit): Unit = host.run {
        val btn = ItemHomeButtonBinding.inflate(layoutInflater, container, false).root
        btn.text = label
        btn.setOnClickListener { onClick() }
        container.addView(btn)
    }

    /** 首页分类页签：选中态换一套样式并打上 TAG_ACTIVE_TAB */
    private fun addNavTab(
        container: ViewGroup,
        label: String,
        active: Boolean,
        onClick: () -> Unit,
    ): Unit = host.run {
        val tab = if (active) {
            ItemHomeNavTabActiveBinding.inflate(layoutInflater, container, false).root
        } else {
            ItemHomeNavTabBinding.inflate(layoutInflater, container, false).root
        }
        tab.text = label
        if (active) tab.tag = TAG_ACTIVE_TAB
        tab.setOnClickListener { onClick() }
        container.addView(tab)
    }

    /** 热门词 / 来源胶囊 */
    private fun inflateChip(
        container: ViewGroup,
        label: String,
        active: Boolean = false,
        onClick: () -> Unit,
    ): Unit = host.run {
        val chip = if (active) {
            ItemHomeChipActiveBinding.inflate(layoutInflater, container, false).root
        } else {
            ItemHomeChipBinding.inflate(layoutInflater, container, false).root
        }
        chip.text = label
        chip.setOnClickListener { onClick() }
        container.addView(chip)
    }

    /**
     * 画质徽章四态：探测中「…」/ 档位 / 未知 / 未探到。
     * 「未探到」是可点击的独立焦点，点了只重试画质，不会误触整卡的换源。
     */
    private fun bindQualityBadge(badge: TextView, alt: SearchItem): Unit = host.run {
        val key = Quality.key(alt.sourceUrl, alt.vodId)
        val view = Quality.badge(qualityProbe.entry(key), qualityProbe.isLoading(key))
        if (view == null) {
            badge.visibility = View.GONE
            badge.isFocusable = false
            badge.isFocusableInTouchMode = false
            badge.isClickable = false
            badge.setOnClickListener(null)
            return@run
        }

        badge.visibility = View.VISIBLE
        badge.text = when (view.kind) {
            Quality.Kind.LOADING -> getString(R.string.quality_probing)
            Quality.Kind.VALUE -> view.label.orEmpty()
            Quality.Kind.UNKNOWN -> getString(R.string.quality_unknown)
            Quality.Kind.FAILED -> getString(R.string.quality_not_found)
        }
        val height = qualityProbe.entry(key)?.height ?: 0
        when (view.kind) {
            Quality.Kind.VALUE -> {
                // 高画质给强调色；≤480P 退到 faint，让它在「源名 / 画质」里自然后置
                if (height >= 1080) {
                    badge.setBackgroundResource(R.drawable.bg_quality)
                    badge.setTextColor(getColor(R.color.accent))
                } else if (height in 1..479) {
                    badge.setBackgroundResource(R.drawable.bg_quality_muted)
                    badge.setTextColor(getColor(R.color.text_faint))
                } else {
                    badge.setBackgroundResource(R.drawable.bg_quality_muted)
                    badge.setTextColor(getColor(R.color.text_dim))
                }
            }

            Quality.Kind.FAILED -> {
                badge.setBackgroundResource(R.drawable.bg_quality_muted)
                badge.setTextColor(getColor(R.color.text_faint))
            }

            else -> {
                badge.setBackgroundResource(R.drawable.bg_quality_muted)
                badge.setTextColor(getColor(R.color.text_faint))
            }
        }
        val retryable = view.kind == Quality.Kind.FAILED
        badge.isFocusable = retryable
        badge.isFocusableInTouchMode = retryable
        badge.isClickable = retryable
        badge.contentDescription = if (retryable) getString(R.string.quality_retry_desc) else null
        badge.setOnClickListener(if (retryable) View.OnClickListener {
            qualityProbe.retry(listOf(alt.toQualityItem(prefs)))
        } else null)
    }

    internal fun openDetail(item: SearchItem): Unit = host.run {
        openItem = item
        detailError = ""
        detailState = "loading"
        // 先出骨架：点一下立刻有反应。原来是先弹一个「正在获取详情…」的遮罩，
        // 网络慢时要盯着黑屏等一秒多，电视上体感很差。
        showDetail(item, null)

        val source = prefs.sources().firstOrNull { it.url == item.sourceUrl }
            ?: SourceConfig(item.sourceName, item.sourceUrl)
        job?.cancel()
        job = scope.launch {
            try {
                val detail = withContext(Dispatchers.IO) { api.detail(item.vodId, source) }
                // 用户可能已经按返回或换了来源（data class 的相等性刚好够用）
                if (currentScreen != "detail" || openItem != item) return@launch
                if (detail.episodes.isEmpty()) {
                    detailState = "error"
                    detailError = host.getString(R.string.no_playable_url)
                    showDetail(item, null)
                } else {
                    detailState = ""
                    showDetail(item, detail)
                }
            } catch (e: Exception) {
                if (currentScreen != "detail" || openItem != item) return@launch
                detailState = "error"
                detailError = describe(e)
                showDetail(item, null)
            }
        }
    }

    internal fun showDetail(item: SearchItem, detail: Detail?): Unit = host.run {
        currentScreen = "detail"
        val episodes = detail?.episodes.orEmpty()
        // 源站集名（如综艺期数）优先展示，缺失/整列同名时回退序号
        val epLabels = episodeLabels(detail?.episodeNames.orEmpty(), episodes.size)
        val epNames = episodeDisplayNames(detail?.episodeNames.orEmpty(), episodes.size)
        val title = detail?.info?.title?.takeIf { it.isNotEmpty() } ?: item.name
        val coverUrl = detail?.info?.cover?.takeIf { it.isNotEmpty() } ?: item.pic

        val binding = ScreenDetailBinding.inflate(layoutInflater)
        binding.detailBack.setOnClickListener { backFromDetail() }
        binding.detailTail.text = when {
            episodes.isNotEmpty() -> getString(R.string.episode_count, episodes.size)
            detailState == "loading" -> getString(R.string.loading)
            detailState == "error" -> getString(R.string.load_failed)
            else -> ""
        }

        // 封面 + 文字信息做成头部：电视上纯文字太干，有封面能一眼确认是不是要找的那部片
        // 很多电视盒子只有 540dp 高，头部每多占一行，选集网格就少一行。
        // 矮屏幕上简介收成 2 行、封面收窄，优先保证集数可见。
        val compact = resources.displayMetrics.heightPixels / resources.displayMetrics.density < 620f
        // 封面从 140×200 收到 108×154：窄一点才能把纵向空间让给选集网格
        val cover = binding.detailCover
        cover.layoutParams.height = dp(if (compact) 132 else 154)
        // 圆角靠 View 自身的 outline 裁剪：只给背景设圆角会被图片盖住
        cover.clipToOutline = true
        cover.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
            }
        }
        binding.detailInfoTitle.text = title
        // 元信息收成一行：年份 · 地区 · 状态 · 来源。集数在右上角，这里不重复
        binding.detailInfoMeta.text = listOfNotNull(
            (detail?.info?.year ?: item.year).takeIf { it.isNotEmpty() },
            detail?.info?.area?.takeIf { it.isNotEmpty() },
            (detail?.info?.remarks ?: item.remarks).takeIf { it.isNotEmpty() },
            item.sourceName.takeIf { it.isNotEmpty() },
        ).joinToString("  ·  ").ifEmpty { " " }
        val actor = detail?.info?.actor.orEmpty()
        val desc = stripHtml(detail?.info?.desc.orEmpty())
        if (actor.isNotEmpty()) {
            binding.detailActor.apply {
                text = getString(R.string.starring, actor)
                visibility = View.VISIBLE
            }
        }
        if (desc.isNotEmpty()) {
            binding.detailDesc.apply {
                text = desc
                // 简介固定 2–3 行，全文走「简介」按钮的弹窗 —— 展开会顶掉选集网格
                maxLines = if (compact) 2 else 3
                visibility = View.VISIBLE
            }
        }

        if (coverUrl.isNotEmpty()) {
            imageLoader.load(coverUrl, dp(240), dp(350)) { bmp -> bmp?.let { cover.setImageBitmap(it) } }
        }

        // 进度：以观看历史的时间戳为准，而不是「集数最大的那一集」——
        // 用户可能回去重看某一集，那一次才是真正的「上次看到哪」。
        // 只认「有进度且没播完」的记录：播完时 progress 会被清零，历史条目还在。
        val lastWatched = prefs.history().firstOrNull {
            episodes.contains(it.playUrl) && prefs.progressOf(it.playUrl) > 0
        }
        val resumeIndex = lastWatched?.let { episodes.indexOf(it.playUrl) } ?: -1
        val watchedCount = episodes.count { prefs.progressOf(it) > 0 }

        /* ---- 操作行：继续观看 / 从头播放 / 简介 / 换源，一行放不下就横向滚动 ---- */
        var primaryAction: View? = null

        if (episodes.isNotEmpty()) {
            val watchedAt = formatTime(lastWatched?.positionMs ?: 0L)
            val label = when {
                // 单集电影不拼集名（「继续观看 · HD中字 · 12:34」没信息量），与 TvHomeBridge 一致
                resumeIndex >= 0 && episodes.size > 1 && epNames[resumeIndex].isNotEmpty() ->
                    getString(R.string.resume_episode_named, epNames[resumeIndex], watchedAt)

                resumeIndex >= 0 && episodes.size > 1 ->
                    getString(R.string.resume_episode, resumeIndex + 1, watchedAt)

                resumeIndex >= 0 -> getString(R.string.resume_watch, watchedAt)
                episodes.size == 1 -> getString(R.string.play)
                else -> getString(R.string.play_from_first)
            }
            val playBtn = ItemHomeButtonPrimaryBinding.inflate(
                layoutInflater, binding.detailActions, false,
            ).root.apply {
                text = label
                setOnClickListener {
                    playFromList(episodes, resumeIndex.coerceAtLeast(0), title, coverUrl, itemTitles = epNames)
                }
            }
            primaryAction = playBtn
            binding.detailActions.addView(playBtn)
            // 有进度时给一个「从头开始」的出口，否则用户只能续播，没法重看
            if (resumeIndex >= 0) {
                val fromStart = ItemHomeButtonBinding.inflate(
                    layoutInflater, binding.detailActions, false,
                ).root.apply {
                    text = getString(R.string.play_from_start)
                    setOnClickListener {
                        playFromList(episodes, 0, title, coverUrl, fromStart = true, itemTitles = epNames)
                    }
                }
                binding.detailActions.addView(fromStart)
            }
        }

        if (desc.length > 90) {
            val descBtn = ItemHomeButtonBinding.inflate(
                layoutInflater, binding.detailActions, false,
            ).root.apply {
                text = getString(R.string.description)
                setOnClickListener { showDescDialog(title, desc) }
            }
            binding.detailActions.addView(descBtn)
        }
        binding.detailActionsScroll.visibility =
            if (binding.detailActions.isNotEmpty()) View.VISIBLE else View.GONE

        // 换源单独一行：这是这个 App 的核心操作（一个源挂了立刻换下一个），
        // 混在操作行里会被挤到屏幕外，用户根本发现不了。
        val alternatives = searchResults.lastResults
            .filter { it.name == item.name }
            .distinctBy { it.sourceUrl }
        if (alternatives.size > 1) {
            binding.detailSourceScroll.visibility = View.VISIBLE
            val shown = alternatives.take(8)
            val targets = shown.toQualityItems(prefs)
            // 用户正是在这里比较来源：先读缓存，再补探画质（快与清楚一起看）
            qualityProbe.prime(targets)
            qualityProbe.probe(targets)

            val badgeViews = LinkedHashMap<String, Pair<ItemSourceChoiceBinding, SearchItem>>()
            shown.forEach { alt ->
                val cb = ItemSourceChoiceBinding.inflate(layoutInflater, binding.detailSourceRow, false)
                val current = alt.sourceUrl == item.sourceUrl
                val sourceName = alt.sourceName.ifEmpty { getString(R.string.source_label) }
                cb.sourceChoiceName.text = if (current) {
                    getString(R.string.source_choice_current, sourceName)
                } else {
                    sourceName
                }
                if (current) {
                    cb.root.setBackgroundResource(R.drawable.bg_nav_tab_active)
                    cb.sourceChoiceName.setTextColor(getColor(R.color.ink))
                    cb.root.isFocusable = false
                    cb.root.isFocusableInTouchMode = false
                } else {
                    cb.root.setOnClickListener { this@HomeFeed.openDetail(alt) }
                }
                binding.detailSourceRow.addView(cb.root)
                badgeViews[Quality.key(alt.sourceUrl, alt.vodId)] = cb to alt
                bindQualityBadge(cb.sourceChoiceQuality, alt)
            }

            // 徽章异步更新：探测进度与最高档在表头给一个结论，不必逐行比对
            fun refresh() {
                badgeViews.values.forEach { (cb, alt) -> bindQualityBadge(cb.sourceChoiceQuality, alt) }
                val s = qualityProbe.summarize(targets)
                val probing = targets.any { qualityProbe.isLoading(Quality.key(it.sourceKey, it.vodId)) }
                binding.detailSourceLabel.text = when {
                    probing || s.total < targets.size -> getString(R.string.source_label) + " · " +
                            getString(R.string.quality_progress, s.total, targets.size)

                    s.best != null -> getString(R.string.source_label) + " · " +
                            getString(R.string.quality_best, s.best)

                    else -> getString(R.string.source_label) + " · " + getString(R.string.quality_none)
                }
            }
            refresh()
            val listener: () -> Unit = { refresh() }
            qualityProbe.addListener(listener)
            binding.root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    qualityProbe.removeListener(listener)
                }
            })
        }

        // 集数还没到（加载中 / 失败）：给状态和重试，不占选集网格的位置
        if (episodes.isEmpty()) {
            binding.detailStatus.apply {
                text = when (detailState) {
                    "loading" -> getString(R.string.loading_episodes)
                    "error" -> getString(R.string.episodes_load_failed, detailError)
                    else -> ""
                }
                setTextColor(if (detailState == "error") getColor(R.color.danger) else getColor(R.color.text_dim))
                visibility = View.VISIBLE
            }
            if (detailState == "error") {
                binding.detailRetry.setOnClickListener { openDetail(item) }
                binding.detailRetry.visibility = View.VISIBLE
                if (primaryAction == null) primaryAction = binding.detailRetry
            }
            setScreen(binding.root, focusFirst = false)
            binding.root.post {
                // 没有主按钮时退回到第一个可聚焦控件（返回 / 来源），
                // 否则整页没有焦点，遥控器按下去毫无反应
                (primaryAction ?: firstFocusable(binding.root))?.requestFocus()
            }
            return
        }

        binding.episodeSection.root.text = buildString {
            append(getString(R.string.episodes_label, episodes.size))
            if (watchedCount > 0) append(getString(R.string.watched_count, watchedCount))
        }
        binding.episodeSection.root.visibility = View.VISIBLE

        val epGrid = binding.detailEpisodeGrid
        // 长集名（综艺期数）用宽列，纯序号保持 8 列紧凑排布
        epGrid.numColumns = if (hasLongEpisodeLabels(epLabels)) 4 else 8
        epGrid.horizontalSpacing = dp(6)
        epGrid.verticalSpacing = dp(6)
        epGrid.visibility = View.VISIBLE
        epGrid.adapter = object : BaseAdapter() {
            override fun getCount() = episodes.size
            override fun getItem(position: Int): Any = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val watched = prefs.progressOf(episodes[position]) > 0
                val cell: View
                val label: TextView
                if (watched) {
                    val vb = (convertView?.tag as? ItemHomeEpisodeWatchedBinding)
                        ?: ItemHomeEpisodeWatchedBinding.inflate(layoutInflater, parent, false).also {
                            it.root.tag = it
                        }
                    cell = vb.root
                    label = vb.episodeNumberWatched
                } else {
                    val vb = (convertView?.tag as? ItemHomeEpisodeBinding)
                        ?: ItemHomeEpisodeBinding.inflate(layoutInflater, parent, false).also {
                            it.root.tag = it
                        }
                    cell = vb.root
                    label = vb.episodeNumber
                }
                // 源站集名优先，缺失时 epLabels 已回退为纯序号
                label.text = epLabels[position]
                return cell
            }
        }
        epGrid.setOnItemClickListener { _, _, position, _ ->
            playFromList(episodes, position, title, coverUrl, itemTitles = epNames)
        }

        setScreen(binding.root, focusFirst = false)
        val target = primaryAction
        binding.root.post {
            // 默认焦点落在「继续观看」上，而不是左上角的返回键 ——
            // 否则一进详情页按 OK 就直接退回去了
            target?.requestFocus()
            if (resumeIndex > 0) epGrid.setSelection(resumeIndex)
        }
    }

    /** 完整简介：详情页只留 3 行，全文放弹窗里，避免挤掉选集网格 */
    internal fun showDescDialog(title: String, text: String): Unit = host.run {
        // 边距由共享 layout 里 TextView 自己的 padding 负责
        val binding = DialogDescBinding.inflate(layoutInflater)
        binding.descText.text = text
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(binding.root)
            .setPositiveButton(getString(R.string.close), null)
            .show()
    }

    /** 详情页的返回目标：有结果就回结果页，直接从首页点进来则回首页 */
    internal fun backFromDetail(): Unit = host.run {
        if (searchResults.lastResults.isNotEmpty()) showResults() else showRecommend()
    }

    /** 结果页的返回目标：从搜索页搜的回搜索页，从首页海报搜的直接回首页 */
    internal fun backFromResults(): Unit = host.run {
        if (searchResults.resultsFrom == "home") showHome() else showRecommend()
    }

    /** 从 m3u8 路径里取一个可读标签，例如 .../HD国语版/index.m3u8 → HD国语版 */
    internal fun labelOf(url: String): String = host.run {
        val parts = url.substringBefore('?').split('/')
        when {
            parts.size >= 2 -> parts[parts.size - 2]
            else -> ""
        }
    }

    /** 单集播放（直播频道、观看历史都用这个） */
    internal fun play(url: String, title: String, isLive: Boolean = false) = host.run {
        playFromList(listOf(url), 0, title, isLive = isLive)
    }

    /** 整季播放：把整个集数列表交给播放器，一集放完自动进下一集 */
    internal fun playFromList(
        urls: List<String>,
        index: Int,
        title: String,
        cover: String = "",
        fromStart: Boolean = false,
        isLive: Boolean = false,
        itemTitles: List<String> = emptyList(),
    ): Unit = host.run {
        if (urls.isEmpty()) return
        // 直播统一走服务端代理：地方台直连经常被地区限制或断流，网页版就是靠代理播的
        val finalUrls = if (isLive) urls.map { api.proxyUrl(it) } else urls
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putStringArrayListExtra(PlayerActivity.EXTRA_URLS, ArrayList(finalUrls))
            if (isLive) putExtra(PlayerActivity.EXTRA_COOKIE, api.sessionCookie)
            // 每一集/每个频道各自的标题：切台后片名要跟着变，不能一直显示进来时的那个
            if (itemTitles.isNotEmpty()) {
                putStringArrayListExtra(PlayerActivity.EXTRA_ITEM_TITLES, ArrayList(itemTitles))
            }
            putExtra(PlayerActivity.EXTRA_INDEX, index.coerceIn(0, urls.size - 1))
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            putExtra(PlayerActivity.EXTRA_COVER, cover)
            // 「从头播放」要忽略续播记录，否则点它会接着上次的位置放
            putExtra(PlayerActivity.EXTRA_FROM_START, fromStart)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, isLive)
        })
    }

    /**
     * 首页的返回层级：卡片 → 顶部按钮栏 → 退出确认。
     *
     * 原来是直接 super.onBackPressed()，焦点停在卡片上时误按返回就把应用杀了；
     * 遥控器的返回键和方向键挨得很近，这个代价太大。所以按 Android TV 的通行做法分两级退。
     */
    internal fun backFromRecommend(): Unit = host.run {
        val bar = homeBar
        val focused = currentFocus
        if (bar != null && (focused == null || !isInBar(focused, bar))) {
            // 焦点还在海报网格（或页面某处）上：先退回顶部按钮，不退出
            val target = bar.findViewWithTag(TAG_ACTIVE_TAB) ?: firstFocusable(bar)
            if (target != null) {
                target.requestFocus()
                return
            }
        }
        confirmExit()
    }

    internal fun showRecommend(): Unit = host.run {
        currentScreen = "recommend"
        // 自定义栏目（设置里配置）：非空时覆盖内置分类，留空恢复内置。
        // 先把当前选中项对齐到栏目列表，再决定要不要重新加载——
        // 否则从设置改完栏目回来，首页还停在旧栏目/旧标签的数据上。
        val doubanCategories = prefs.doubanCategories()
        if (doubanCategories.isNotEmpty()) {
            val active = doubanCategories.firstOrNull { it.id == activeDoubanCategoryId }
                ?: doubanCategories.first()
            if (active.id != activeDoubanCategoryId ||
                active.type != mediaType || active.tag != recommendTag
            ) {
                // 选中栏目被删/改了标签，或还没选过：切到对齐后的栏目重新加载
                // 已加载为空也算有旧数据：标签改了就必须重载，不能停在旧的空状态
                val stale = (recommendItems.isNotEmpty() || recommendLoadedEmpty) &&
                        (active.type != mediaType || active.tag != recommendTag)
                activeDoubanCategoryId = active.id
                mediaType = active.type
                recommendTag = active.tag
                if (stale) {
                    recommendItems = emptyList()
                    recommendLoadedEmpty = false
                    recommendPage = 0
                    noMoreRecommend = false
                    isLoadingMore = false
                }
            }
        } else {
            activeDoubanCategoryId = null
            // 清空自定义栏目后若还停在自定义标签上，回到内置的剧集·热门
            val builtin = (mediaType == "movie" && recommendTag == getString(R.string.hot)) ||
                    (mediaType == "tv" && recommendTag == getString(R.string.hot)) ||
                    (mediaType == "anime" && recommendTag == getString(R.string.anime)) ||
                    (mediaType == "show" && recommendTag == getString(R.string.show))
            if (!builtin) {
                mediaType = "tv"
                recommendTag = getString(R.string.hot)
                recommendItems = emptyList()
                recommendLoadedEmpty = false
                recommendPage = 0
                noMoreRecommend = false
                isLoadingMore = false
            }
        }
        if (recommendItems.isEmpty() && !recommendLoadedEmpty) {
            loadRecommend()
            return
        }
        val binding = ScreenRecommendBinding.inflate(layoutInflater)

        // 更新胶囊的宿主交给 UpdateInfo，后续检测结果回来时它自己就地刷新
        updateInfo.capsuleHost = binding.brandCapsuleHost
        updateCapsule()?.let { updateInfo.capsuleHost?.addView(it) }

        // 顶部按「分类」和「工具」分两组：
        // 分类用实心页签表示当前是哪一类，工具用按钮。原来 8 个按钮长得一模一样，
        // 既看不出选中了哪个分类，也分不清主次。
        val bar = binding.navBar
        val hiddenIds = prefs.homeBarHidden()
        // 老用户存的排序里没有后来新增的页签（比如动漫）：按默认顺序插回它该在的位置，
        // 不能直接补到末尾（那会变成「设置 动漫」这种怪顺序）
        val order = HomeBar.merge(prefs.homeBarOrder())
        var toolsDividerAdded = false
        // 自定义栏目按设置里的顺序排在最前，替代内置分类页签；工具按钮照旧
        for (category in doubanCategories) {
            addNavTab(bar, category.name, category.id == activeDoubanCategoryId) {
                if (category.id != activeDoubanCategoryId) {
                    switchCategory(category.type, category.tag, category.id)
                }
            }
        }
        for (id in order) {
            if (hiddenIds.contains(id)) continue
            val isCategory = id == "movie" || id == "tv" || id == "anime" || id == "show"
            if (isCategory && doubanCategories.isNotEmpty()) continue
            // 分类组和工具组之间加一根竖线，视觉上分成两段
            if (!isCategory && !toolsDividerAdded && bar.isNotEmpty()) {
                bar.addView(ItemHomeDividerBinding.inflate(layoutInflater, bar, false).root)
                toolsDividerAdded = true
            }
            when (id) {
                "movie" -> addNavTab(bar, getString(R.string.movie), mediaType == "movie") {
                    switchCategory("movie", getString(R.string.hot))
                }

                "tv" -> addNavTab(bar, getString(R.string.tv), mediaType == "tv") {
                    switchCategory("tv", getString(R.string.hot))
                }

                "anime" -> addNavTab(bar, getString(R.string.anime), mediaType == "anime") {
                    switchCategory("anime", getString(R.string.anime))
                }

                "show" -> addNavTab(bar, getString(R.string.show), mediaType == "show") {
                    switchCategory("show", getString(R.string.show))
                }

                "search" -> addBarButton(bar, getString(R.string.search)) { showHome() }
                "live" -> addBarButton(bar, getString(R.string.live)) {
                    liveChannels = emptyList()
                    showLive()
                }

                "history" -> addBarButton(bar, getString(R.string.resume)) { showHistoryCards() }
                "sources" -> addBarButton(bar, getString(R.string.source)) { showSources() }
                "setup" -> addBarButton(bar, getString(R.string.settings)) { showSetup() }
            }
        }
        homeBar = bar

        // 只保留「这一屏是什么」，去掉原来的「第 N 批 / 共 M 条」——那是调试信息
        val activeCategory = doubanCategories.firstOrNull { it.id == activeDoubanCategoryId }
        val sectionName = when {
            activeCategory != null -> getString(R.string.douban_custom_section, activeCategory.name)
            mediaType == "show" -> getString(R.string.douban_show)
            mediaType == "anime" -> getString(R.string.douban_anime)
            mediaType == "tv" -> getString(R.string.douban_tv, recommendTag)
            else -> getString(R.string.douban_movie, recommendTag)
        }
        binding.recommendSection.root.text = if (recommendLoadedEmpty) {
            getString(R.string.recommend_empty, sectionName)
        } else {
            getString(R.string.section_count, sectionName, recommendItems.size)
        }

        val grid = binding.recommendGrid
        grid.adapter = recommendAdapter()
        if (pendingGridSelection >= 0) {
            grid.setSelection(pendingGridSelection)
            pendingGridSelection = -1
            suppressAutoLoad = true
        }
        grid.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, state: Int) = Unit
            override fun onScroll(
                view: AbsListView,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int,
            ) {
                lastVisibleIndex = firstVisibleItem
                if (suppressAutoLoad) {
                    suppressAutoLoad = false
                    return
                }
                // 滚到末尾前两行时自动加载下一批
                if (!isLoadingMore && !noMoreRecommend &&
                    firstVisibleItem + visibleItemCount >= totalItemCount - 2
                ) {
                    loadRecommend(true)
                }
            }
        })
        // 顶部栏在 HorizontalScrollView 内，焦点搜索找不到下方网格，这里直接接管
        for (bi in 0 until bar.childCount) {
            bar.getChildAt(bi).setOnKeyListener { _, code, ev ->
                if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.action == KeyEvent.ACTION_DOWN) {
                    grid.requestFocus()
                    true
                } else {
                    false
                }
            }
        }
        // 网格已在第一行时，上方向键回到顶部按钮
        grid.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_DPAD_UP && ev.action == KeyEvent.ACTION_DOWN && grid.selectedItemPosition < grid.numColumns) {
                // 用 firstFocusable 而不是 childAt(0)：第一个子项可能是那根分隔线
                firstFocusable(bar)?.requestFocus()
                true
            } else {
                false
            }
        }
        grid.setOnItemClickListener { _, _, pos, _ ->
            recommendItems.getOrNull(pos)?.let { doSearch(it.title) }
        }

        setScreen(binding.root)
        if (recommendLoadedEmpty) {
            // 空状态下网格没东西可聚焦：焦点落在当前栏目页签上，左右就能换栏目
            (bar.findViewWithTag<View>(TAG_ACTIVE_TAB) ?: firstFocusable(bar))?.requestFocus()
        } else {
            grid.requestFocus()
        }
    }

    /** 切换首页分类：抽出来是因为三个页签的点击逻辑原本各写了一遍 */
    internal fun switchCategory(type: String, tag: String, categoryId: String? = null): Unit = host.run {
        mediaType = type
        recommendTag = tag
        activeDoubanCategoryId = categoryId
        recommendItems = emptyList()
        recommendLoadedEmpty = false
        recommendPage = 0
        noMoreRecommend = false
        isLoadingMore = false
        showRecommend()
    }

    internal fun loadRecommend(more: Boolean = false): Unit = host.run {
        if (more && (isLoadingMore || noMoreRecommend)) return
        isLoadingMore = true
        val page = if (more) recommendPage + 1 else 0
        runApi(if (more) getString(R.string.loading_more) else getString(R.string.loading_recommend), {
            api.douban(mediaType, recommendTag, page * 48, 48)
        }, { items ->
            isLoadingMore = false
            if (items.isEmpty()) {
                if (more) {
                    noMoreRecommend = true
                    toast(getString(R.string.no_more))
                } else {
                    // 空结果（多半是自定义标签没内容）：留在首页渲染空状态，
                    // 栏目页签还在，用户能直接换栏目，而不是被甩去搜索页
                    recommendItems = emptyList()
                    recommendLoadedEmpty = true
                    noMoreRecommend = true
                    showRecommend()
                }
            } else {
                recommendLoadedEmpty = false
                recommendItems = if (more) recommendItems + items else items
                recommendPage = page
                // 追加时记住当前滚动位置，重建网格后回到原处，避免"跳回顶部"又触发加载
                if (more) pendingGridSelection = lastVisibleIndex
                showRecommend()
            }
        })
    }

    /**
     * 首页海报：与搜索结果、继续观看共用 item_poster，三处观感一致。
     * ViewBuilders 移除后由本页自持绑定逻辑。
     */
    internal fun recommendAdapter(): BaseAdapter = host.run {
        object : BaseAdapter() {
            override fun getCount() = recommendItems.size
            override fun getItem(position: Int): Any = recommendItems[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val itemBinding = (convertView?.tag as? ItemPosterBinding)
                    ?: ItemPosterBinding.inflate(layoutInflater, parent, false).also {
                        it.posterCell.tag = it
                    }
                val item = recommendItems[position]
                // 评分从标题里挪到封面角标：标题只放片名，扫读时不再被 ★8.7 打断
                bindRecommendPoster(itemBinding, item.cover, item.title, rating = item.rating)
                itemBinding.posterCell.setOnClickListener { doSearch(item.title) }
                return itemBinding.posterCell
            }
        }
    }

    private fun bindRecommendPoster(
        binding: ItemPosterBinding,
        cover: String,
        title: String,
        meta: String = "",
        rating: String = "",
    ): Unit = host.run {
        binding.posterTitle.text = title
        binding.posterMeta.text = meta
        binding.posterMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        if (rating.isEmpty()) {
            binding.posterBadge.visibility = View.GONE
        } else {
            binding.posterBadge.text = getString(R.string.rating_badge, rating)
            binding.posterBadge.visibility = View.VISIBLE
        }
        // 复用时要校验 URL，否则快速滚动会把上一张图贴到新卡片上
        binding.posterImg.tag = cover
        binding.posterImg.setImageBitmap(null)
        // 圆角必须裁图片本身，只给背景设圆角会被图盖住
        binding.posterImg.clipToOutline = true
        binding.posterImg.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
            }
        }
        imageLoader.load(cover, dp(200), dp(300)) { bmp ->
            if (binding.posterImg.tag == cover) binding.posterImg.setImageBitmap(bmp)
        }
    }

}
