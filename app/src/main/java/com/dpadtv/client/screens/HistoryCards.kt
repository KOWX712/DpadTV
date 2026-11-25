package com.dpadtv.client.screens

import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import com.dpadtv.client.MainActivity
import com.dpadtv.client.data.HistoryEntry
import com.dpadtv.client.ui.PosterHolder
import com.dpadtv.client.ui.bindPoster
import com.dpadtv.client.ui.buildPoster
import com.dpadtv.client.ui.button
import com.dpadtv.client.ui.dp
import com.dpadtv.client.ui.hintText
import com.dpadtv.client.ui.posterGrid
import com.dpadtv.client.ui.screen
import com.dpadtv.client.ui.sectionLabel
import com.dpadtv.client.ui.topBar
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
                    withContext(Dispatchers.Main) {
                        if (currentScreen == "history") showHistoryCards()
                    }
                }
            }
        }
        currentScreen = "history"
        val items2 = prefs.history()
        val col = screen()
        col.addView(
            topBar(
                "继续观看",
                back = { showRecommend() },
                tail = "${items2.size} 条",
            )
        )

        if (items2.isEmpty()) {
            col.addView(hintText("还没有观看记录。播过的片子会出现在这里，方便接着看。"))
            setScreen(col)
            return
        }

        col.addView(sectionLabel("选中即从上次位置继续播放 · 长按删除"))
        val grid = posterGrid(6)
        grid.adapter = object : BaseAdapter() {
            override fun getCount() = items2.size
            override fun getItem(position: Int): Any = items2[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val holder = (convertView?.tag as? PosterHolder) ?: buildPoster()
                val h = items2[position]
                bindPoster(
                    holder,
                    h.cover,
                    h.title,
                    meta = formatTime(h.positionMs) + " / " + formatTime(h.durationMs),
                )
                holder.cell.setOnClickListener { resume(h) }
                return holder.cell
            }
        }
        grid.setOnItemClickListener { _, _, pos, _ ->
            items2.getOrNull(pos)?.let { resume(it) }
        }
        grid.setOnItemLongClickListener { _, _, pos, _ ->
            prefs.removeHistory(items2[pos].playUrl)
            toast("已删除该条")
            showHistoryCards()
            true
        }
        col.addView(
            grid, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        col.addView(
            button("清空观看历史") {
                prefs.clearHistory()
                toast("已清空")
                showHistoryCards()
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(10) },
        )

        setScreen(col)
        col.post { col.findFocus() ?: col.requestFocus() }
    }

    private fun resume(h: HistoryEntry) = host.run {
        if (h.itemUrls.size > 1 && h.episodeIndex in h.itemUrls.indices) {
            playFromList(
                urls = h.itemUrls,
                index = h.episodeIndex,
                title = h.seriesTitle.ifEmpty { h.title },
                cover = h.cover,
                itemTitles = h.itemTitles,
            )
        } else {
            play(h.playUrl, h.title)
        }
    }

    internal fun formatTime(ms: Long): String = host.run {
        val total = ms / 1000
        return "%d:%02d".format(total / 60, total % 60)
    }
}
