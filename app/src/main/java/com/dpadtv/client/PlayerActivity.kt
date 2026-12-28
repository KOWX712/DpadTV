package com.dpadtv.client

import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.dpadtv.client.data.Prefs
import com.dpadtv.client.player.EpisodePicker
import com.dpadtv.client.player.PlaybackSession
import com.dpadtv.client.player.PlayerChrome
import com.dpadtv.client.tv.TvHomeBridge
import com.dpadtv.client.ui.attachFullscreenInsets
import com.dpadtv.client.ui.prepareFullscreenWindow
import com.dpadtv.client.ui.syncSystemBars

/**
 * 原生播放页（Media3 / ExoPlayer）。
 *
 * 按键逻辑（电视遥控器）：
 *   · OK           暂停 / 播放
 *   · 上           打开倍速菜单
 *   · 下 / 菜单键   呼出底部操作栏（选集/上下集/倍速/解码/画幅/重播/刷新）
 *   · 左右         按设置里的步长快退 / 快进，按住连发
 *   · 返回         退出播放
 *
 * 操作栏出现时，按键交给操作栏自己处理（左右移动、OK 执行），不再触发 seek。
 * 选集面板打开时，按键交给网格（方向键选择、OK 跳转、返回关闭）。
 *
 * 片名默认隐藏，只在暂停、操作栏打开、或出错时出现；切集时会短暂闪一下。
 * 缓冲时在「缓冲中…」下面显示实时网速（DataSource 层实测网络吞吐，见 NetSpeed.kt）。
 *
 * 播放状态（PlaybackSession）、覆盖层 UI（PlayerChrome）、选集面板（EpisodePicker）
 * 拆在 com.dpadtv.client.player 包里，本类只负责编排：建控制器、挂视图、路由按键、
 * 退出时释放播放器与回调。
 */
class PlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URLS = "urls"
        const val EXTRA_INDEX = "index"
        const val EXTRA_TITLE = "title"
        const val EXTRA_COVER = "cover"

        /** 「从头播放」：忽略续播记录，从 0 开始 */
        const val EXTRA_FROM_START = "from_start"

        /** 直播频道：不走磁盘缓存，出错自动重连 */
        const val EXTRA_IS_LIVE = "is_live"

        /** 直播走服务端代理时要带的会话 cookie */
        const val EXTRA_COOKIE = "cookie"

        /** 每一集 / 每个频道各自的标题，切台后片名跟着变 */
        const val EXTRA_ITEM_TITLES = "item_titles"

        internal const val SAVE_INTERVAL_MS = 5_000L
        internal const val HIDE_UI_DELAY_MS = 4_000L
        internal const val HIDE_ACTIONS_DELAY_MS = 6_000L
        internal const val TITLE_HOLD_MS = 3_000L
    }

    internal lateinit var prefs: Prefs
    internal lateinit var playerView: PlayerView
    internal lateinit var session: PlaybackSession
    internal lateinit var chrome: PlayerChrome
    internal lateinit var picker: EpisodePicker

    internal val handler = Handler(Looper.getMainLooper())

    @OptIn(UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = Prefs(this)
        session = PlaybackSession(this)
        chrome = PlayerChrome(this)
        picker = EpisodePicker(this)

        val root = FrameLayout(this)
        root.setBackgroundColor(android.graphics.Color.BLACK)
        playerView = PlayerView(this).apply {
            useController = false
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        }
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        chrome.buildViews(root)
        picker.buildPicker(root)

        prepareFullscreenWindow()
        setContentView(root)
        attachFullscreenInsets(root)

        // onKeyDown 里不再拦截 BACK，避免按键与手势各处理一次导致直接退出。
        onBackPressedDispatcher.addCallback(this) {
            when {
                picker.pickerVisible -> picker.hideEpisodePicker()
                chrome.isActionBarVisible() -> chrome.collapseToProgress()
                else -> finish()
            }
        }

        if (session.urls.isEmpty()) {
            Toast.makeText(this, getString(R.string.no_playback_url), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        session.createPlayer()

        chrome.updateSpeedAction()
        if (!session.isLive && kotlin.math.abs(prefs.playbackSpeed - 1f) > 0.01f) {
            toast(getString(R.string.current_speed_notice, chrome.speedLabel(prefs.playbackSpeed)))
        }
        handler.postDelayed(session.saveTick, SAVE_INTERVAL_MS)
        chrome.updatePlayPauseIcon()
        chrome.updateChrome()
        chrome.flashTitle()
    }

    internal fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    internal fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 选集面板打开时：菜单键收起，方向键 / OK 交给网格；返回统一走 OnBackPressedDispatcher
        if (picker.pickerVisible) {
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_M)
            ) {
                picker.hideEpisodePicker()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        val p = session.player ?: return super.onKeyDown(keyCode, event)

        // 操作栏打开时：按键全部交给菜单（按钮可聚焦、可点击）
        if (chrome.isActionBarVisible()) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                handler.removeCallbacks(chrome.hideActions)
                handler.postDelayed(chrome.hideActions, HIDE_ACTIONS_DELAY_MS)
                when (keyCode) {
                    KeyEvent.KEYCODE_MENU,
                    KeyEvent.KEYCODE_M,
                        -> {
                        chrome.collapseToProgress()
                        return true
                    }

                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        // 已经在操作栏上，再按下键就收起
                        chrome.collapseToProgress()
                        return true
                    }
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE,
                -> {
                session.togglePlayPause()
                chrome.showProgress()
                true
            }

            KeyEvent.KEYCODE_DPAD_UP -> {
                // 直播没有倍速：上键和一众「呼出操作栏」的键一样用
                if (session.isLive) {
                    chrome.showActions()
                    toast(getString(R.string.live_no_speed))
                } else {
                    chrome.showSpeedMenu()
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_DOWN -> {
                chrome.showActions()
                true
            }

            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> {
                chrome.showActions()
                true
            }
            // 步长取自「播放设置」：原来这里写死 10/15 秒，那个设置项其实一直是失效的
            // 直播不能跳转（没有可比对的时间轴），左右键改成切台，正好对上电视遥控器的习惯
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (session.isLive) session.switchLiveChannel(1) else session.seekBy(session.seekStepMs)
                true
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (session.isLive) session.switchLiveChannel(-1) else session.seekBy(-session.seekStepMs)
                true
            }

            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (session.isLive) session.switchLiveChannel(1) else session.seekBy(session.seekStepMs * 3)
                true
            }

            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (session.isLive) session.switchLiveChannel(-1) else session.seekBy(-session.seekStepMs * 3)
                true
            }

            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (session.isLive) {
                    session.switchLiveChannel(1)
                } else if (p.hasNextMediaItem()) {
                    session.jumpToItem(session.currentIndex + 1)
                    chrome.showProgress()
                }
                true
            }

            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (session.isLive) {
                    session.switchLiveChannel(-1)
                } else if (p.hasPreviousMediaItem()) {
                    session.jumpToItem(session.currentIndex - 1)
                    chrome.showProgress()
                }
                true
            }

            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onResume() {
        super.onResume()
        syncSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) syncSystemBars()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        syncSystemBars()
    }

    override fun onStop() {
        super.onStop()
        session.onStop()
        TvHomeBridge.syncAsync(this)
    }

    override fun onDestroy() {
        handler.removeCallbacks(chrome.uiTick)
        handler.removeCallbacks(chrome.hideUi)
        handler.removeCallbacks(chrome.speedTick)
        handler.removeCallbacks(chrome.hideActions)
        handler.removeCallbacks(chrome.hideSeekHint)
        handler.removeCallbacks(chrome.hideTitle)
        session.release()
        super.onDestroy()
    }
}
