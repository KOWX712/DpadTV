package com.dpadtv.client.player

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.dpadtv.client.PlayerActivity
import com.dpadtv.client.R
import com.dpadtv.client.ui.color
import com.dpadtv.client.util.NetSpeedMeter

/**
 * 播放页覆盖层 UI 控制器：片名胶囊、倍速角标、进度条、缓冲提示、操作栏与各菜单。
 *
 * 视图由 buildViews() 挂到 PlayerActivity 的根布局上；播放状态读
 * host.session，选集面板状态读 host.picker。
 */
class PlayerChrome(private val host: PlayerActivity) {

    private val session: PlaybackSession get() = host.session
    private val picker: EpisodePicker get() = host.picker
    private val handler get() = host.handler
    private val prefs get() = host.prefs
    private val player get() = session.player
    private val playerView get() = host.playerView

    private fun dp(v: Int): Int = host.dp(v)
    private fun toast(msg: String) = host.toast(msg)

    internal lateinit var titleText: TextView
    private lateinit var speedBadge: TextView
    internal lateinit var progressRow: LinearLayout
    private lateinit var playPauseIcon: ImageView
    private lateinit var seekBar: ProgressBar
    private lateinit var timeText: TextView
    internal lateinit var bufferingBox: LinearLayout
    private lateinit var bufferingText: TextView
    internal lateinit var speedText: TextView
    private lateinit var actionBar: LinearLayout
    private lateinit var speedActionBtn: TextView
    private lateinit var decodeActionBtn: TextView
    private lateinit var aspectActionBtn: TextView
    private lateinit var actionScroll: HorizontalScrollView
    internal lateinit var seekHint: TextView

    private var aspectMode = 0

    /** 片名胶囊的「临时展示」计时：切集时闪 3 秒，之后跟着暂停/控制条状态走 */
    private var titleHold = 0L

    /** 网速实测：统计真正走网络（缓存未命中）的读取吞吐，见 NetSpeed.kt */
    internal val netSpeedMeter = NetSpeedMeter()

    /** 快进气泡是否已建好（PlaybackSession.flashSeekHint 用） */
    internal val seekHintInitialized: Boolean
        get() = ::seekHint.isInitialized

    internal val uiTick = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 500)
        }
    }

    internal val speedTick = object : Runnable {
        override fun run() {
            if (!::speedText.isInitialized || speedText.visibility != View.VISIBLE) return
            val bps = netSpeedMeter.bitsPerSecond()
            speedText.text = if (bps != null) host.getString(R.string.speed_prefix) + formatSpeed(bps) else host.getString(R.string.measuring_speed)
            handler.postDelayed(this, 500)
        }
    }

    internal val hideTitle = Runnable {
        titleHold = 0L
        updateChrome()
    }

    internal val hideSeekHint = Runnable {
        if (::seekHint.isInitialized) seekHint.visibility = View.GONE
    }

    internal val hideUi = Runnable {
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        // 暂停时控制条常驻；操作栏/选集中也不隐藏
        if (!paused && !isActionBarVisible() && !picker.pickerVisible) {
            progressRow.visibility = View.GONE
            // 只有进度条真的收起来，500ms 刷新循环才能停 ——
            // 暂停时条子常驻，后台还在继续缓冲，secondaryProgress 得跟着长
            handler.removeCallbacks(uiTick)
        }
        updateChrome()
    }

    internal val hideActions = Runnable {
        // 操作栏到点只收自己；进度条/标题走 collapseToProgress() 再挂 4 秒
        if (isActionBarVisible()) collapseToProgress()
    }

    /** 把所有覆盖层视图挂到根布局上（顺序与拆分前一致） */
    internal fun buildViews(root: FrameLayout) {
        // 片名：默认隐藏，暂停 / 操作栏 / 出错时才显示。做成半透明胶囊，
        // 直接铺白字在亮画面上会看不清（原来的做法）。
        titleText = TextView(host).apply {
            session.baseText = session.labelFor(session.currentIndex)
            text = session.baseText
            setTextColor(host.color(R.color.text))
            textSize = 15f
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = ContextCompat.getDrawable(host, R.drawable.bg_overlay)
            visibility = View.GONE
        }
        val titleWrap = FrameLayout(host).apply {
            isFocusable = false
            setPadding(dp(28), dp(24), dp(28), 0)
            addView(
                titleText, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            )
        }
        root.addView(
            titleWrap,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )

        // 右上角倍速角标：非 1.0 倍速时常驻，避免用户忘了自己开过倍速
        speedBadge = TextView(host).apply {
            setTextColor(host.color(R.color.accent))
            textSize = 13f
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = ContextCompat.getDrawable(host, R.drawable.bg_overlay)
            visibility = View.GONE
        }
        root.addView(
            speedBadge,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(24)
                rightMargin = dp(28)
            },
        )

        // 进度条：左播放/暂停图标 + 进度 + 时间 + 倍速标签（都不可聚焦）
        progressRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(28), dp(10), dp(28), dp(10))
            setBackgroundColor(0xB3000000.toInt())
            visibility = View.GONE
        }
        playPauseIcon = ImageView(host).apply {
            setPadding(0, 0, dp(12), 0)
        }
        seekBar = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable = host.getDrawable(R.drawable.player_progress)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        timeText = TextView(host).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            setPadding(24, 0, 0, 0)
        }
        progressRow.addView(
            playPauseIcon,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        progressRow.addView(seekBar)
        progressRow.addView(timeText)
        root.addView(
            progressRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )

        // 底部操作栏（默认隐藏）。单集影片没有「选集/上下集」，只留播放相关的项，
        // 免得点了一圈都是「已是最后一集」的提示。
        actionBar = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (session.urls.size > 1) {
            if (session.isLive) {
                // 直播没有「集」，逐项就是频道。选集面板也不给：频道列表在直播页，
                // 播放器里只需要前后切
                actionBar.addView(actionButton(host.getString(R.string.prev_channel_btn)) {
                    session.switchLiveChannel(-1)
                    showActions()
                })
                actionBar.addView(actionButton(host.getString(R.string.next_channel_btn)) {
                    session.switchLiveChannel(1)
                    showActions()
                })
            } else {
                actionBar.addView(actionButton(host.getString(R.string.episodes)) { picker.showEpisodePicker() })
                actionBar.addView(actionButton(host.getString(R.string.prev_episode)) {
                    if (player?.hasPreviousMediaItem() == true) {
                        player?.seekToPreviousMediaItem()
                    } else {
                        toast(host.getString(R.string.first_episode))
                    }
                    showActions()
                })
                actionBar.addView(actionButton(host.getString(R.string.next_episode)) {
                    if (player?.hasNextMediaItem() == true) {
                        player?.seekToNextMediaItem()
                    } else {
                        toast(host.getString(R.string.last_episode))
                    }
                    showActions()
                })
            }
        }
        // 直播不生成倍速按钮：直播流倍速没有意义（有些台还会因此音画不同步/直接断）
        if (!session.isLive) {
            speedActionBtn = actionButton(host.getString(R.string.speed_button_initial)) { showSpeedMenu() }
            actionBar.addView(speedActionBtn)
        }
        decodeActionBtn = actionButton(decodeLabel()) { showDecodeMenu() }
        actionBar.addView(decodeActionBtn)
        aspectActionBtn = actionButton(aspectLabel()) { showAspectMenu() }
        actionBar.addView(aspectActionBtn)
        actionBar.addView(actionButton(host.getString(R.string.replay)) {
            player?.seekTo(session.currentIndex, 0L)
            player?.play()
            showActions()
        })
        actionBar.addView(actionButton(host.getString(R.string.refresh)) {
            player?.let {
                it.seekTo(session.currentIndex, it.currentPosition)
                it.prepare()
            }
            toast(host.getString(R.string.reloaded))
            showActions()
        })

        actionScroll = HorizontalScrollView(host).apply {
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            setPadding(dp(28), 0, dp(28), 0)
            addView(actionBar)
            visibility = View.GONE
        }
        root.addView(
            actionScroll,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply { bottomMargin = dp(56) },
        )

        // 缓冲提示：转圈 + 文案 + 网速。原来只有一行字，看不出「是在转还是卡死了」
        bufferingText = TextView(host).apply {
            text = host.getString(R.string.buffering)
            setTextColor(host.color(R.color.text))
            textSize = 17f
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.VISIBLE
        }
        speedText = TextView(host).apply {
            text = host.getString(R.string.measuring_speed)
            setTextColor(host.color(R.color.text_dim))
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.VISIBLE
        }
        bufferingBox = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                ProgressBar(host).apply {
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(host.color(R.color.accent))
                },
                LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                },
            )
            // 必须显式给 WRAP_CONTENT：LinearLayout 竖直方向的默认 LayoutParams 宽度是
            // MATCH_PARENT，会让两行文字被按上面转圈的 40dp 宽度裁掉（实测只剩两个字）
            val wrap = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            addView(bufferingText, wrap)
            addView(speedText, LinearLayout.LayoutParams(wrap))
        }
        root.addView(
            bufferingBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        // 快进/快退提示：屏幕正中的大号气泡
        seekHint = TextView(host).apply {
            textSize = 22f
            setTextColor(host.color(R.color.bright))
            setPadding(dp(30), dp(16), dp(30), dp(16))
            background = ContextCompat.getDrawable(host, R.drawable.bg_overlay_strong)
            visibility = View.GONE
        }
        root.addView(
            seekHint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply { bottomMargin = dp(90) },   // 抬高一点，别和中央的「缓冲中」叠在一起
        )
    }

    /* ------------------------------------------------------------ 显示逻辑 */

    /** 片名可见性：出错 / 暂停 / 控制条或操作栏显示中 / 切集后的 3 秒 */
    internal fun updateChrome() {
        if (!::titleText.isInitialized) return
        val p = player
        val paused = p != null && !p.playWhenReady && p.playbackState != Player.STATE_IDLE
        val chromeVisible = (::progressRow.isInitialized && progressRow.isVisible) ||
                isActionBarVisible() || picker.pickerVisible || titleHold > 0
        titleText.visibility = if (session.hasError || paused || chromeVisible) View.VISIBLE else View.GONE
        updateSpeedBadge()
    }

    /** 切集时把片名胶囊亮 3 秒，然后交回给 updateChrome 的常态判断 */
    internal fun flashTitle() {
        if (!::titleText.isInitialized) return
        titleHold = PlayerActivity.TITLE_HOLD_MS
        titleText.visibility = View.VISIBLE
        handler.removeCallbacks(hideTitle)
        handler.postDelayed(hideTitle, PlayerActivity.TITLE_HOLD_MS)
    }

    private fun updateSpeedBadge() {
        if (!::speedBadge.isInitialized) return
        // 直播恒 1.0，不显示倍速角标
        if (session.isLive) {
            speedBadge.visibility = View.GONE
            return
        }
        val s = player?.playbackParameters?.speed ?: prefs.playbackSpeed
        val show = kotlin.math.abs(s - 1f) > 0.01f
        speedBadge.text = speedLabel(s)
        speedBadge.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun updateProgress() {
        val p = player ?: return
        if (session.isLive) {
            // 直播没有可跳转的时间轴：不画进度条，时间位改成「直播」。
            // 之前这里显示的是 m3u8 滑动窗口的长度（0:00/0:09），看着像能拖
            seekBar.visibility = View.GONE
            timeText.text = host.getString(R.string.live)
            updatePlayPauseIcon()
            return
        }
        seekBar.visibility = View.VISIBLE
        val dur = p.duration
        // 连续快进时进度条要跟着目标点走，否则按三下右键、条子才挪一下
        val pos = if (session.pendingSeek >= 0) session.pendingSeek else p.currentPosition
        if (dur > 0) {
            seekBar.progress = (pos * 1000 / dur).toInt().coerceIn(0, 1000)
            // 已缓冲部分画在已播放之后（secondaryProgress）
            seekBar.secondaryProgress = (p.bufferedPosition * 1000 / dur).toInt().coerceIn(0, 1000)
            timeText.text = host.getString(R.string.time_display, formatTime(pos), formatTime(dur))
        } else {
            seekBar.progress = 0
            seekBar.secondaryProgress = 0
            timeText.text = host.getString(R.string.time_display_unknown, formatTime(pos))
        }
        updatePlayPauseIcon()
    }

    /** 用 Canvas 画播放/暂停图标，省掉两张 png */
    private fun drawPauseIcon(paused: Boolean): android.graphics.Bitmap {
        val size = dp(16)
        val bmp = createBitmap(size, size)
        val c = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = host.color(R.color.text)
            style = android.graphics.Paint.Style.FILL
        }
        if (paused) {
            val w = size * 0.20f
            val gap = size * 0.18f
            val top = size * 0.10f
            c.drawRect(size / 2f - gap / 2f - w, top, size / 2f - gap / 2f, size - top, paint)
            c.drawRect(size / 2f + gap / 2f, top, size / 2f + gap / 2f + w, size - top, paint)
        } else {
            val path = android.graphics.Path()
            path.moveTo(size * 0.26f, size * 0.12f)
            path.lineTo(size * 0.84f, size * 0.5f)
            path.lineTo(size * 0.26f, size * 0.88f)
            path.close()
            c.drawPath(path, paint)
        }
        return bmp
    }

    internal fun updatePlayPauseIcon() {
        if (!::playPauseIcon.isInitialized) return
        val playing = player?.isPlaying == true
        playPauseIcon.setImageBitmap(drawPauseIcon(paused = playing))
    }

    private fun formatSpeed(bitsPerSecond: Long): String {
        if (bitsPerSecond <= 0L) return host.getString(R.string.measuring_speed)
        val kbps = bitsPerSecond / 1000.0
        return if (kbps < 1000) "${kbps.toInt()} KB/s"
        else String.format(java.util.Locale.US, "%.1f MB/s", kbps / 1000.0)
    }

    /* ------------------------------------------------------------ 控制条 */

    internal fun showProgress() {
        progressRow.visibility = View.VISIBLE
        updateProgress()
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        if (!isActionBarVisible() && !picker.pickerVisible) {
            handler.postDelayed(hideUi, PlayerActivity.HIDE_UI_DELAY_MS)
        }
        updateChrome()
    }

    internal fun isActionBarVisible(): Boolean =
        ::actionScroll.isInitialized && actionScroll.isVisible

    internal fun setActionBarVisible(visible: Boolean) {
        if (!::actionScroll.isInitialized) return
        actionScroll.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            actionBar.clearFocus()
        }
    }

    /** 下键 / 菜单键：呼出操作栏，焦点落到第一个按钮 */
    internal fun showActions() {
        if (picker.pickerVisible) return
        setActionBarVisible(true)
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideUi)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        updateChrome()
        if (actionBar.isNotEmpty()) {
            actionBar.post {
                actionBar.getChildAt(0).requestFocus()
            }
        }
        handler.removeCallbacks(hideActions)
        handler.postDelayed(hideActions, PlayerActivity.HIDE_ACTIONS_DELAY_MS)
    }

    /**
     * 收起操作栏，控制条退到「只显示进度条」的中间态 —— 也就是按 OK 暂停后那种状态，
     * 4 秒后由 hideUi 把进度条和标题一起收掉。
     *
     * 之前的 bug：菜单键/返回键收起操作栏时只藏了操作栏，而 hideUi 在 showActions()
     * 里被移除后没人再排上，进度条和标题从此常驻屏幕（6 秒超时路径同样中招）。
     */
    internal fun collapseToProgress() {
        setActionBarVisible(false)
        progressRow.visibility = View.VISIBLE
        handler.removeCallbacks(hideActions)
        handler.removeCallbacks(uiTick)
        handler.post(uiTick)
        handler.removeCallbacks(hideUi)
        handler.postDelayed(hideUi, PlayerActivity.HIDE_UI_DELAY_MS)
        updateChrome()
    }

    private fun actionButton(label: String, onClick: () -> Unit): TextView = TextView(host).apply {
        text = label
        setTextColor(host.color(R.color.text))
        textSize = 14f
        setPadding(dp(20), dp(11), dp(20), dp(11))
        // 常态深色胶囊，聚焦 = 亮蓝填充 + 深色文字。
        // 视频画面上背景是黑的，反色比细描边更容易在 3 米外看清焦点。
        val normal = ContextCompat.getDrawable(host, R.drawable.bg_control_normal)
        val focused = ContextCompat.getDrawable(host, R.drawable.bg_control_focused)
        background = normal
        isFocusable = true
        isFocusableInTouchMode = true
        setOnFocusChangeListener { v, has ->
            v.background = if (has) focused else normal
            (v as TextView).setTextColor(if (has) host.color(R.color.on_accent) else host.color(R.color.text))
        }
        setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        lp.rightMargin = dp(10)
        layoutParams = lp
    }

    /** 倍速显示成 X1.00 这种形式（大写 X + 两位小数） */
    internal fun speedLabel(v: Float): String =
        "X" + String.format(java.util.Locale.US, "%.2f", v)

    internal fun updateSpeedAction() {
        if (!::speedActionBtn.isInitialized) return
        val s = player?.playbackParameters?.speed ?: prefs.playbackSpeed
        speedActionBtn.text = host.getString(R.string.speed_action, speedLabel(s))
        updateSpeedBadge()
    }

    /** 把当前值写进按钮标签：不点开菜单也知道现在是「自动解码、适应屏幕」 */
    private fun decodeLabel(): String = host.getString(R.string.decode_prefix) + when (prefs.decodeMode) {
        1 -> host.getString(R.string.soft_decode)
        2 -> host.getString(R.string.hard_decode)
        else -> host.getString(R.string.auto)
    }

    private fun aspectLabel(): String = host.getString(R.string.aspect_prefix) + when (aspectMode) {
        1 -> host.getString(R.string.crop)
        2 -> host.getString(R.string.stretch)
        else -> host.getString(R.string.fit)
    }

    internal fun showSpeedMenu() {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { speedLabel(it) }
        val cur = speeds.indexOfFirst {
            kotlin.math.abs(it - (player?.playbackParameters?.speed ?: 1f)) < 0.01f
        }
        android.app.AlertDialog.Builder(host)
            .setTitle(host.getString(R.string.playback_speed_title))
            .setSingleChoiceItems(labels.toTypedArray(), cur.coerceAtLeast(-1)) { d, which ->
                player?.setPlaybackSpeed(speeds[which])
                prefs.playbackSpeed = speeds[which]
                updateSpeedAction()
                d.dismiss()
                showProgress()
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }

    private fun showDecodeMenu() {
        val names =
            arrayOf(host.getString(R.string.auto_recommended), host.getString(R.string.force_soft_decode), host.getString(R.string.force_hard_decode))
        android.app.AlertDialog.Builder(host)
            .setTitle(host.getString(R.string.decode_mode_hint_player))
            .setSingleChoiceItems(names, prefs.decodeMode.coerceIn(0, 2)) { d, which ->
                prefs.decodeMode = which
                decodeActionBtn.text = decodeLabel()
                d.dismiss()
                toast(host.getString(R.string.decode_set_notice, names[which]))
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }

    @OptIn(UnstableApi::class)
    private fun showAspectMenu() {
        val names = arrayOf(
            host.getString(R.string.aspect_fit_screen),
            host.getString(R.string.aspect_crop_fill),
            host.getString(R.string.aspect_stretch_fill)
        )
        android.app.AlertDialog.Builder(host)
            .setTitle(host.getString(R.string.aspect_ratio))
            .setSingleChoiceItems(names, aspectMode) { d, which ->
                aspectMode = which
                playerView.resizeMode = when (which) {
                    1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                aspectActionBtn.text = aspectLabel()
                d.dismiss()
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }

    /** 超过一小时要显示 1:23:20，否则「83:20」这种分钟数会让人读不出来 */
    internal fun formatTime(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", m, s)
        }
    }

    internal fun hideSystemUi() {
        @Suppress("DEPRECATION")
        host.window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
    }
}
