package com.dpadtv.client.player

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.dpadtv.client.PlayerActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.episodeLabels
import com.dpadtv.client.data.hasLongEpisodeLabels
import com.dpadtv.client.ui.color

/**
 * 选集面板控制器：网格视图、显示/隐藏与选集状态。
 *
 * 从 PlayerActivity 拆出来；播放状态读 host.session，操作栏/控制条由
 * host.chrome 负责收放。
 */
class EpisodePicker(private val host: PlayerActivity) {

    private val session: PlaybackSession get() = host.session
    private val chrome: PlayerChrome get() = host.chrome
    private val handler get() = host.handler

    private fun dp(v: Int): Int = host.dp(v)

    private lateinit var pickerOverlay: FrameLayout
    private lateinit var pickerGrid: GridView
    private lateinit var pickerTitle: TextView
    internal var pickerVisible = false

    /** 源站集名优先、缺失回退序号；播放列表在 Activity 生命周期内不变，算一次即可 */
    private val labels: List<String> by lazy { episodeLabels(session.itemTitles, session.urls.size) }
    private val columns: Int by lazy { if (hasLongEpisodeLabels(labels)) 4 else 8 }

    /* ------------------------------------------------------------ 选集面板 */

    /**
     * 选集网格。原先只能靠「上集 / 下集」一个个跳，40 集的剧想直接看第 30 集
     * 要按 29 次遥控器。这里给一个可 D-pad 浏览的网格，OK 直接跳转、返回关闭。
     */
    internal fun buildPicker(root: FrameLayout) {
        pickerOverlay = FrameLayout(host).apply {
            setBackgroundColor(0xCC000000.toInt())
            visibility = View.GONE
        }
        val panel = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(20), dp(28), dp(20))
            background = ContextCompat.getDrawable(host, R.drawable.bg_surface_stroke)
        }
        pickerTitle = TextView(host).apply {
            textSize = 17f
            setTextColor(host.color(R.color.text))
            setPadding(0, 0, 0, dp(14))
        }
        panel.addView(pickerTitle)

        pickerGrid = GridView(host).apply {
            // 长集名（综艺期数）用宽列，纯序号保持 8 列
            numColumns = columns
            horizontalSpacing = dp(6)
            verticalSpacing = dp(6)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isFocusable = true
            isFocusableInTouchMode = true
            // 选中格：淡蓝填充 + 2dp 描边，和主界面列表同一套
            setSelector(ContextCompat.getDrawable(host, R.drawable.list_selector))
            adapter = object : BaseAdapter() {
                override fun getCount() = session.urls.size
                override fun getItem(position: Int): Any = position
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val tv = (convertView as? TextView)
                        ?: TextView(host).apply {
                            gravity = Gravity.CENTER
                            textSize = 15f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(dp(6), 0, dp(6), 0)
                            layoutParams = android.widget.AbsListView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(40),
                            )
                        }
                    tv.text = labels[position]
                    // 正在播放的这一集常亮，方便一眼看到自己在哪
                    tv.setTextColor(
                        if (position == session.currentIndex) host.color(R.color.accent) else host.color(R.color.text_dim),
                    )
                    return tv
                }
            }
        }
        pickerGrid.setOnItemClickListener { _, _, position, _ ->
            if (position != session.currentIndex || session.hasError) {
                session.jumpToItem(position)
            }
            hideEpisodePicker()
        }
        panel.addView(
            pickerGrid,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40) * 3 + dp(12),
            ),
        )

        pickerOverlay.addView(
            panel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                leftMargin = dp(120)
                rightMargin = dp(120)
            },
        )
        root.addView(
            pickerOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    internal fun showEpisodePicker() {
        if (session.urls.size <= 1) return
        chrome.setActionBarVisible(false)
        pickerTitle.text = host.getString(R.string.picker_title, session.seriesTitle.ifEmpty { host.getString(R.string.episodes) }, session.urls.size)
        // 高度跟着集数走：3 集就是一行，200 集就滚动，别让空面板占满屏幕
        val rows = ((session.urls.size + columns - 1) / columns).coerceIn(1, 5)
        pickerGrid.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, rows * dp(46),
        )
        pickerOverlay.visibility = View.VISIBLE
        pickerVisible = true
        chrome.progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(chrome.hideUi)
        pickerGrid.setSelection(session.currentIndex)
        pickerGrid.requestFocus()
        chrome.updateChrome()
    }

    internal fun hideEpisodePicker() {
        pickerOverlay.visibility = View.GONE
        pickerVisible = false
        chrome.showProgress()
    }
}
