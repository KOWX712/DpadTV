package com.dpadtv.client.screens

import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.HistoryEntry
import com.dpadtv.client.databinding.ItemPosterBinding
import com.dpadtv.client.databinding.ScreenHistoryBinding
import com.dpadtv.client.ui.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HistoryCards(private val host: MainActivity) {
    /** 继续观看：卡片形式（封面 + 片名 + 进度） */
    internal fun showHistoryCards(): Unit = host.run {
        // 历史里缺封面的记录：用片名反查一次，拿到海报就写回（最多补 5 条）
        prefs.history().filter { it.cover.isEmpty() }.take(5).forEach { h ->
            scope.launch {
                val items = withContext(Dispatchers.IO) {
                    runCatching {
                        api.search(h.title, prefs.sources().filter { it.enabled }).items
                    }.getOrDefault(emptyList())
                }
                val cover = items.firstOrNull { it.name == h.title }?.pic
                    ?: items.firstOrNull()?.pic.orEmpty()
                if (cover.isNotEmpty()) {
                    prefs.updateHistoryCover(h.playUrl, cover)
                    syncTvHome()
                    withContext(Dispatchers.Main) {
                        if (currentScreen == "history") showHistoryCards()
                    }
                }
            }
        }
        currentScreen = "history"
        val items2 = prefs.history()
        val binding = ScreenHistoryBinding.inflate(layoutInflater)
        binding.topBack.setOnClickListener { showRecommend() }
        binding.topCount.text = getString(R.string.count_items, items2.size)

        if (items2.isEmpty()) {
            binding.hintText.apply {
                text = getString(R.string.no_history)
                visibility = View.VISIBLE
            }
            binding.sectionLabel.visibility = View.GONE
            binding.historyGrid.visibility = View.GONE
            binding.clearHistory.visibility = View.GONE
            setScreen(binding.root)
            return
        }

        binding.hintText.visibility = View.GONE
        binding.sectionLabel.text = getString(R.string.history_hint)
        binding.historyGrid.adapter = object : BaseAdapter() {
            override fun getCount() = items2.size
            override fun getItem(position: Int): Any = items2[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = (convertView?.tag as? ItemPosterBinding)
                    ?: ItemPosterBinding.inflate(layoutInflater, parent, false).also { vb ->
                        vb.posterCell.tag = vb
                    }
                val h = items2[position]
                bindHistoryPoster(
                    item,
                    h.cover,
                    h.title,
                    meta = formatTime(h.positionMs) + " / " + formatTime(h.durationMs),
                )
                item.posterCell.setOnClickListener { resume(h) }
                return item.posterCell
            }
        }
        binding.historyGrid.setOnItemClickListener { _, _, pos, _ ->
            items2.getOrNull(pos)?.let { resume(it) }
        }
        binding.historyGrid.setOnItemLongClickListener { _, _, pos, _ ->
            prefs.removeHistory(items2[pos].playUrl)
            toast(getString(R.string.history_deleted))
            syncTvHome()
            showHistoryCards()
            true
        }
        binding.clearHistory.setOnClickListener {
            prefs.clearHistory()
            toast(getString(R.string.cleared))
            syncTvHome()
            showHistoryCards()
        }

        setScreen(binding.root)
        binding.root.post { binding.root.findFocus() ?: binding.root.requestFocus() }
    }

    /**
     * 原 bindPoster 的等价实现（ViewBuilders 移除后由本页自持）：
     * 标题/进度文本 + 评分角标隐藏 + 带 URL 校验的图片异步加载。
     */
    private fun bindHistoryPoster(
        binding: ItemPosterBinding,
        cover: String,
        title: String,
        meta: String = "",
    ) = host.run {
        binding.posterTitle.text = title
        binding.posterMeta.text = meta
        binding.posterMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        // 历史页从不显示评分角标，回收复用时也必须保持隐藏
        binding.posterBadge.visibility = View.GONE
        // 复用时校验 URL，否则快速滚动会把上一张图贴到新卡片上
        binding.posterImg.tag = cover
        binding.posterImg.setImageBitmap(null)
        imageLoader.load(cover, dp(200), dp(300)) { bmp ->
            if (binding.posterImg.tag == cover) binding.posterImg.setImageBitmap(bmp)
        }
    }

    internal fun resume(h: HistoryEntry) = host.run {
        // 单集电影也走 playFromList：play(playUrl, h.title) 会把「片名 · HD中字」
        // 当 seriesTitle 传进播放器，续播落盘后覆盖真正的片名，跨源去重随之失效
        if (h.itemUrls.isNotEmpty() && h.episodeIndex in h.itemUrls.indices) {
            playFromList(
                urls = h.itemUrls,
                index = h.episodeIndex,
                title = h.seriesTitle.ifEmpty { h.title },
                cover = h.cover,
                itemTitles = h.itemTitles,
            )
        } else {
            playFromList(
                urls = listOf(h.playUrl),
                index = 0,
                title = h.seriesTitle.ifEmpty { h.title },
                cover = h.cover,
            )
        }
    }

    internal fun formatTime(ms: Long): String = host.run {
        val total = ms / 1000
        return "%d:%02d".format(total / 60, total % 60)
    }
}
