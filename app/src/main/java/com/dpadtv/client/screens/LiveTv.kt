package com.dpadtv.client.screens

import android.app.AlertDialog
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.Channel
import com.dpadtv.client.data.FavLive
import com.dpadtv.client.ui.applyFocusStyle
import com.dpadtv.client.ui.button
import com.dpadtv.client.ui.dp
import com.dpadtv.client.ui.hScroll
import com.dpadtv.client.ui.hintText
import com.dpadtv.client.ui.newList
import com.dpadtv.client.ui.topBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LiveTv(private val host: MainActivity) {

    /** 频道测活结果：url -> 能不能连上。换源时清空 */
    internal val liveProbeResult = mutableMapOf<String, Boolean>()

    /** 只看测活通过的频道 */
    internal var liveOnlyAlive = false

    /** 收藏夹视图：不区分直播源，列出全部收藏 */
    internal var liveShowFavorites = false

    /** 当前列表里显示的频道 */
    internal var liveShown: List<Channel> = emptyList()

    /** 排序后实际渲染的行，左右键要靠它把「当前行」翻回频道 */
    internal var liveSorted: List<Channel> = emptyList()
    internal var liveListView: ListView? = null

    /** 列表当前焦点所在的行号（selectedItemPosition 会因数据刷新失效，自己记一份） */
    internal var livePos = 0
    internal var liveGroupFilter = ""

    /**
     * 直播：把整个频道列表交给播放器，而不是只传当前这一个。
     * 播放器据此提供「上一频道 / 下一频道」，切台时不用退回列表重选。
     */
    internal fun playLive(channels: List<Channel>, index: Int): Unit = host.run {
        if (channels.isEmpty()) return
        val idx = index.coerceIn(0, channels.lastIndex)
        playFromList(
            urls = channels.map { it.url },
            index = idx,
            title = channels[idx].name,
            isLive = true,
            itemTitles = channels.map { it.name },
        )
    }

    internal fun showLive(): Unit = host.run {
        currentScreen = "live"
        val sources = prefs.liveSources()
        if (sources.isEmpty() && !liveShowFavorites) {
            addLiveDialog()
            return
        }
        val active = prefs.activeLiveUrl.ifEmpty { sources.firstOrNull()?.url.orEmpty() }
        val activeLabel = sources.firstOrNull { it.url == active }?.label ?: host.getString(R.string.unnamed)

        // 收藏夹：不分直播源，直接铺收藏列表
        if (liveShowFavorites) {
            val favs = favoritesAsChannels()
            renderLivePage(
                shown = favs,
                title = host.getString(R.string.favorites),
                tail = if (favs.isEmpty()) host.getString(R.string.no_favorites) else host.getString(R.string.favorites_tail, favs.size),
                activeLabel = activeLabel,
            )
            return
        }

        if (liveChannelSource != active || liveChannels.isEmpty()) {
            // 源变了（或首次进入）就清掉上一次的分组/可用筛选，否则可能筛出空列表
            liveGroupFilter = ""
            liveOnlyAlive = false
            runApi(host.getString(R.string.loading_channels), { api.liveChannels(active) }, { list ->
                liveChannels = list
                liveChannelSource = active
                liveProbeResult.clear()
                if (list.isEmpty()) toast(host.getString(R.string.no_channels)) else showLive()
            })
            return
        }

        // 有的 m3u 没有 group-title（iptv-org 的 streams/cn.m3u 就是），服务端只能全给「其他」，
        // 这种时候按频道名兜底归类，总比 500 行挤在一起强
        val channels = if (hasUsableGroups()) liveChannels else liveChannels.map { c ->
            c.copy(group = inferLiveGroup(c.name))
        }
        var shown = channels
        if (liveGroupFilter.isNotEmpty()) shown = shown.filter { it.group == liveGroupFilter }
        if (liveOnlyAlive) shown = shown.filter { liveProbeResult[it.url] == true }

        val dead = liveProbeResult.count { !it.value }
        val tail = buildString {
            append(host.getString(R.string.channel_count, shown.size, channels.size))
            if (liveProbeResult.isNotEmpty()) append(host.getString(R.string.dead_count, dead))
        }
        renderLivePage(shown, host.getString(R.string.live), tail, activeLabel)
    }

    /** 直播页统一的渲染：频道列表 + 顶部操作条，两种模式（当前源 / 收藏夹）共用 */
    internal fun renderLivePage(shown: List<Channel>, title: String, tail: String, activeLabel: String): Unit = host.run {
        liveShown = shown
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(40), dp(20), dp(40), dp(16))
        }
        col.addView(topBar(title, back = { showRecommend() }, tail = tail))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (liveShowFavorites) {
            bar.addView(button(host.getString(R.string.back_to_channels)) { liveShowFavorites = false; showLive() })
        } else {
            bar.addView(button(host.getString(R.string.source_prefix) + activeLabel.take(12)) { pickLiveSource() })
            bar.addView(button(host.getString(R.string.add_live_source)) { addLiveDialog() })
            bar.addView(button(host.getString(R.string.delete)) { removeLiveSourceDialog() })
            bar.addView(
                button(
                    if (liveGroupFilter.isEmpty()) host.getString(R.string.group) else host.getString(R.string.group_prefix) + liveGroupFilter.take(
                        10
                    )
                ) {
                    val groups = listOf(host.getString(R.string.all_groups)) + liveShown.map { it.group }.distinct().sorted()
                    AlertDialog.Builder(this)
                        .setTitle(host.getString(R.string.filter_by_group))
                        .setItems(groups.toTypedArray()) { _, which ->
                            liveGroupFilter = if (which == 0) "" else groups[which]
                            showLive()
                        }
                        .show()
                },
            )
        }
        bar.addView(button(if (liveShowFavorites) host.getString(R.string.in_favorites) else host.getString(R.string.favorites)) {
            if (!liveShowFavorites) liveShowFavorites = true
            showLive()
        })
        bar.addView(button(host.getString(R.string.probe)) { probeLiveChannels(liveShown) })
        if (!liveShowFavorites) {
            bar.addView(button(if (liveOnlyAlive) host.getString(R.string.only_alive_on) else host.getString(R.string.only_alive)) {
                if (!liveOnlyAlive && liveProbeResult.isEmpty()) {
                    // 还没测过就开筛选只会得到空列表，先提示去测活
                    toast(host.getString(R.string.probe_first))
                } else {
                    liveOnlyAlive = !liveOnlyAlive
                    showLive()
                }
            })
        }
        col.addView(hScroll(bar))

        col.addView(hintText(host.getString(R.string.live_key_hint)))

        val sorted = shown.sortedWith(compareBy({ it.group }, { it.name }))
        liveSorted = sorted
        val listView = newList()
        liveListView = listView
        // 单焦点遥控器上「先选中行、再挪到按钮点收藏」根本走不通，
        // 所以收藏/取消收藏直接绑在列表的左右键上，按完原地刷新星标
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = liveSorted.size
            override fun getItem(position: Int): Any = liveSorted[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(host).apply {
                    textSize = 17f
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                val ch = liveSorted[position]
                tv.text = liveRowLabel(ch)
                tv.setOnClickListener { playLive(liveSorted, position) }
                applyFocusStyle(tv, Color.TRANSPARENT, tv)
                return tv
            }
        }
        listView.adapter = adapter
        listView.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                livePos = position
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        // 原地刷新某一行的文字：既保留焦点，也避免 notifyDataSetChanged 把选中位置打回 0
        fun refreshRow(pos: Int) {
            val child = listView.getChildAt(pos - listView.firstVisiblePosition) as? TextView
            liveSorted.getOrNull(pos)?.let { child?.text = liveRowLabel(it) }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            playLive(liveSorted, position)
        }
        listView.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            // 用自己记的 livePos：selectedItemPosition 在数据刷新后会失效
            val pos = livePos
            val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            when {
                // 有些遥控器的 OK 不走 onItemClick，这里兜一下
                isOk -> {
                    playLive(liveSorted, pos)
                    true
                }

                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val ch = liveSorted.getOrNull(pos) ?: return@setOnKeyListener false
                    if (!prefs.isFavorite(ch.url)) {
                        prefs.toggleFavorite(FavLive(ch.name, ch.url, ch.group))
                        toast(host.getString(R.string.favorited, ch.name))
                        refreshRow(pos)
                    } else {
                        toast(host.getString(R.string.already_favorited))
                    }
                    true
                }

                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val ch = liveSorted.getOrNull(pos) ?: return@setOnKeyListener false
                    if (prefs.isFavorite(ch.url)) {
                        prefs.toggleFavorite(FavLive(ch.name, ch.url, ch.group))
                        toast(host.getString(R.string.unfavorited, ch.name))
                        if (liveShowFavorites) showLive() else refreshRow(pos)
                    } else {
                        toast(host.getString(R.string.not_favorited))
                    }
                    true
                }

                else -> false
            }
        }
        col.addView(
            listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        setScreen(col)
        listView.requestFocus()
    }

    /** 行首色点：绿=测活通过，红=连不上，没有点=还没测；收藏的再加一颗星 */
    internal fun liveRowLabel(c: Channel): CharSequence = host.run {
        val fav = prefs.isFavorite(c.url)
        val color = when (liveProbeResult[c.url]) {
            true -> 0xFF22C55E.toInt()
            false -> 0xFFEF4444.toInt()
            null -> 0
        }
        val text = "${c.group}  ·  ${c.name}"
        if (color == 0 && !fav) return@run text
        val prefix = StringBuilder()
        if (fav) prefix.append("★ ")
        val dotIndex = if (color != 0) {
            prefix.append("● "); prefix.length - 2
        } else -1
        val sp = SpannableString(prefix.toString() + text)
        if (dotIndex >= 0) {
            sp.setSpan(ForegroundColorSpan(color), dotIndex, dotIndex + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (fav) {
            sp.setSpan(ForegroundColorSpan(0xFFFBBF24.toInt()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        sp
    }

    internal fun favoritesAsChannels(): List<Channel> = host.run {
        prefs.favorites().map { Channel(it.name, it.url, it.group.ifEmpty { host.getString(R.string.favorite) }, "") }
    }

    /** 换源时把「分组筛选」和「只看可用」一起清掉，否则新源里可能一个都筛不出来 */
    internal fun resetLiveFilters(): Unit = host.run {
        liveGroupFilter = ""
        liveOnlyAlive = false
        liveProbeResult.clear()
        liveChannels = emptyList()
        liveChannelSource = ""
    }

    /** 当前源的分组信息是否可用：全都空或全是一个「其他」就说明 m3u 里没带分组 */
    internal fun hasUsableGroups(): Boolean = host.run {
        liveChannels.map { it.group.trim() }.filter { it.isNotEmpty() && it != host.getString(R.string.other) }.distinct().size > 1
    }

    /** 没有分组的源，按频道名粗分类 —— 只是让列表能看，不追求精确 */
    internal fun inferLiveGroup(name: String): String = when {
        name.contains("CCTV", true) || name.contains(host.getString(R.string.group_cctv), true) -> host.getString(R.string.group_cctv)
        name.contains(host.getString(R.string.group_satellite)) -> host.getString(R.string.group_satellite)
        name.contains(host.getString(R.string.group_gala)) -> host.getString(R.string.group_gala)
        name.contains("4K", true) || name.contains("8K", true) -> "4K/8K"
        name.contains(host.getString(R.string.movie)) || name.contains(host.getString(R.string.group_movie_tv)) || name.contains(host.getString(R.string.kw_theater)) -> host.getString(
            R.string.group_movie_tv
        )

        name.contains(host.getString(R.string.group_kids)) || name.contains(host.getString(R.string.kw_anime)) || name.contains(host.getString(R.string.kw_cartoon)) -> host.getString(
            R.string.group_kids
        )

        name.contains(host.getString(R.string.group_documentary)) || name.contains(host.getString(R.string.kw_documentary_alt)) -> host.getString(R.string.group_documentary)
        name.contains(host.getString(R.string.group_sports)) || name.contains(host.getString(R.string.kw_football)) || name.contains(host.getString(R.string.kw_basketball)) -> host.getString(
            R.string.group_sports
        )

        name.contains(host.getString(R.string.group_news)) -> host.getString(R.string.group_news)
        name.contains(host.getString(R.string.group_music)) || name.contains("MV", true) -> host.getString(R.string.group_music)
        name.contains(host.getString(R.string.group_local)) || name.contains(host.getString(R.string.kw_urban)) -> host.getString(R.string.group_local)
        else -> {
            // 关键词都没命中时：中文名归「其他」，英文名按首字母分桶
            // （iptv-org 的 cn.m3u 全是英文台名，不这么做就是 500 多行挤在一个「其他」里）
            val c = name.firstOrNull()
            if (c != null && c.code < 128 && c.isLetter()) c.uppercaseChar().toString() else host.getString(R.string.other)
        }
    }

    /**
     * 给当前列表逐个探活（并发 8 路，单个 4 秒超时）。
     * 一次最多测 80 个：500 多个频道全测要等太久，先把当前分组测明白更实用。
     */
    internal fun probeLiveChannels(list: List<Channel>): Unit = host.run {
        if (list.isEmpty()) {
            toast(host.getString(R.string.no_channels_to_probe))
            return
        }
        val target = list.take(80)
        scope.launch {
            progress(host.getString(R.string.probing_channels, target.size))
            val results = withContext(Dispatchers.IO) {
                val out = mutableListOf<Pair<Channel, Boolean>>()
                for (chunk in target.chunked(8)) {
                    out += chunk.map { ch ->
                        async(Dispatchers.IO) { ch to runCatching { api.probe(ch.url) }.getOrDefault(false) }
                    }.awaitAll()
                }
                out
            }
            dismissProgress()
            results.forEach { (ch, ok) -> liveProbeResult[ch.url] = ok }
            val ok = results.count { it.second }
            toast(host.getString(R.string.probe_done, ok, results.size))
            showLive()
        }
    }

    internal fun pickLiveSource(): Unit = host.run {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            addLiveDialog()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.select_live_source))
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                prefs.activeLiveUrl = sources[which].url
                resetLiveFilters()
                showLive()
            }
            .setPositiveButton(host.getString(R.string.add_new)) { _, _ -> addLiveDialog() }
            .show()
    }
}
