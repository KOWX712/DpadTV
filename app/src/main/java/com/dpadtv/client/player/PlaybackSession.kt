package com.dpadtv.client.player

import android.util.Log
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import com.dpadtv.client.PlayerActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.HistoryEntry
import com.dpadtv.client.ui.color
import com.dpadtv.client.util.MeteredDataSource
import com.dpadtv.client.util.PlaybackCache
import java.io.IOException

/**
 * 播放会话控制器：ExoPlayer 的创建、播放状态与进度持久化。
 *
 * 从 PlayerActivity 拆出来：播放列表 / 当前集 / 直播标记 / 错误重连等
 * 「播放本身」的状态归本类；覆盖层 UI 归 PlayerChrome，选集面板归
 * EpisodePicker。三者都持有 PlayerActivity 引用，通过 host 互相访问。
 */
class PlaybackSession(private val host: PlayerActivity) {

    private val chrome: PlayerChrome get() = host.chrome
    private val handler get() = host.handler
    private val prefs get() = host.prefs

    private fun toast(msg: String) = host.toast(msg)

    internal var player: ExoPlayer? = null

    internal var urls: List<String> = emptyList()
    /** 逐项标题：直播是频道名，点播是源站集名（回退序号的集为空串） */
    internal var itemTitles: List<String> = emptyList()
    internal var currentIndex = 0
    internal var seriesTitle = ""
    internal var baseText = ""
    internal var pendingSeek = -1L
    internal var hasError = false
    private var fromStart = false
    internal var isLive = false

    /** 直播/点播自动重连的已尝试次数；直播进 STATE_READY 清零，点播稳定播放 30s 后清零 */
    private var retryCount = 0

    /** 当前这一集是否至少进入过一次 STATE_READY（用于区分起播即 404 死链与播到一半出错） */
    private var hasReachedReady = false

    /** 点播连续重试期间保留的目标进度，避免中间某次 prepare 失败把进度冲回 0 */
    private var vodResumePositionMs = -1L

    /** 挂起中的延迟重连任务：切集、切台、刷新、退后台或销毁时必须取消，防止串台/后台偷播 */
    private var pendingRetry: Runnable? = null

    private val resetVodRetry = Runnable {
        retryCount = 0
        vodResumePositionMs = -1L
    }

    private var cookieHeader = ""
    internal var seekStepMs = 15_000L
    private var coverUrl: String = ""

    init {
        urls = host.intent.getStringArrayListExtra(PlayerActivity.EXTRA_URLS)?.toList().orEmpty()
        currentIndex = host.intent.getIntExtra(PlayerActivity.EXTRA_INDEX, 0).coerceIn(0, (urls.size - 1).coerceAtLeast(0))
        seriesTitle = host.intent.getStringExtra(PlayerActivity.EXTRA_TITLE).orEmpty()
        itemTitles = host.intent.getStringArrayListExtra(PlayerActivity.EXTRA_ITEM_TITLES)?.toList().orEmpty()
        coverUrl = host.intent.getStringExtra(PlayerActivity.EXTRA_COVER).orEmpty()
        fromStart = host.intent.getBooleanExtra(PlayerActivity.EXTRA_FROM_START, false)
        isLive = host.intent.getBooleanExtra(PlayerActivity.EXTRA_IS_LIVE, false)
        cookieHeader = host.intent.getStringExtra(PlayerActivity.EXTRA_COOKIE).orEmpty()
        seekStepMs = prefs.seekStepSeconds.coerceIn(5, 120) * 1000L
        if (com.dpadtv.client.BuildConfig.DEBUG) {
            Log.d("DpadTV", "onCreate urls=$urls live=$isLive cookie=${cookieHeader.isNotEmpty()}")
        }
    }

    internal val saveTick = object : Runnable {
        override fun run() {
            persistProgress()
            handler.postDelayed(this, PlayerActivity.SAVE_INTERVAL_MS)
        }
    }

    internal val clearPendingSeek = Runnable { pendingSeek = -1L }

    /** 创建播放器：缓冲策略 / 数据源 / 渲染器 / 事件监听，最后装载播放列表 */
    @OptIn(UnstableApi::class)
    internal fun createPlayer() {
        // 直播和点播的缓冲目标不能共用一套。点播 20s/60s 是「多缓一点更稳」，
        // 但芒果这类直播 HLS 的窗口只有 3 个分片（6 秒一段 ≈ 18 秒）：
        // 缓冲目标比整个窗口还大，播放器永远追不上，还得被窗口一路推着走。
        // 直播改成小缓冲（约两个分片），贴着直播边缘走，回边/换台也更快。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (isLive) 3_000 else 20_000,
                if (isLive) 15_000 else 60_000,
                if (isLive) 800 else 1_500,
                if (isLive) 1_500 else 3_000,
            )
            .build()

        // 分片级磁盘缓存：看过的片段落盘，回拖/重看不再重复下载
        val httpFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent("DpadTV-Android")
            .setConnectTimeoutMs(if (isLive) 20_000 else 15_000)
            .setReadTimeoutMs(if (isLive) 30_000 else 15_000)
            // 直播地址大量存在 http→https 的 302 跳转，Media3 默认禁止跨协议重定向，
            // 被拒绝时抛的就是 ERROR_CODE_IO_UNSPECIFIED —— 这是这个错误最常见的一种来源
            .setAllowCrossProtocolRedirects(true)
            .apply {
                // 直播分片走 /api/proxy，需要会话 cookie
                if (cookieHeader.isNotEmpty()) {
                    setDefaultRequestProperties(mapOf("Cookie" to cookieHeader))
                }
            }
        val networkFactory = MeteredDataSource.Factory(httpFactory, chrome.netSpeedMeter)
        val cacheFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(PlaybackCache.get(host))
            .setUpstreamDataSourceFactory(networkFactory)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val loadErrorPolicy = PlaybackLoadErrorHandlingPolicy(isLive)
        // 直播不挂磁盘缓存：直播分片写进缓存既没用，分片被回收/304 时还会抛 IO 错，
        // 表现出来就是正在看的时候突然 ERROR_CODE_IO_UNSPECIFIED。
        // 点播只缓存媒体分片（.ts/.m4s），HLS 清单（m3u8）与密钥强制走网络直连，
        // 这样分片签名过期触发 re-prepare() 或点「刷新」时才能真正拿到新鲜的 m3u8。
        val mediaSourceFactory = if (isLive) {
            androidx.media3.exoplayer.source.DefaultMediaSourceFactory(networkFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)
                .apply {
                    // HlsMediaSource 默认把播放起点放在「窗口最老端 + 3×分片时长」，
                    // 6 秒分片就是 18 秒 —— 恰好是短窗口的全部内容。一刷新清单就掉出窗口。
                    // 改成离直播边缘 2 秒，并允许以 1.5 倍速追赶、0.9 倍速退让
                    setLiveTargetOffsetMs(2_000L)
                    setLiveMinOffsetMs(1_000L)
                    setLiveMaxOffsetMs(8_000L)
                    setLiveMinSpeed(0.9f)
                    setLiveMaxSpeed(1.5f)
                }
        } else {
            VodMediaSourceFactory(networkFactory, cacheFactory, loadErrorPolicy)
        }

        player = ExoPlayer.Builder(host)
            .setLoadControl(loadControl)
            .setRenderersFactory(buildRenderers())
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .also { exo ->
                host.playerView.player = exo
                // 直播恒为 1.0：上回点播开的 1.5 倍不该带到直播里
                exo.setPlaybackSpeed(if (isLive) 1f else prefs.playbackSpeed)
                exo.pauseAtEndOfMediaItems = !prefs.autoNext
                // 始终记录 HTTP 非 2xx / 放弃加载的底层错误，便于区分 403 签名过期、404 与 503
                exo.addAnalyticsListener(object : AnalyticsListener {
                    override fun onLoadError(
                        eventTime: AnalyticsListener.EventTime,
                        loadEventInfo: LoadEventInfo,
                        mediaLoadData: MediaLoadData,
                        error: IOException,
                        wasCanceled: Boolean,
                    ) {
                        if (wasCanceled || findInvalidResponseCodeException(error) != null) {
                            Log.w(
                                "DpadTV",
                                formatLoadErrorLog(
                                    isLive = isLive,
                                    dataType = mediaLoadData.dataType,
                                    url = loadEventInfo.uri.toString(),
                                    error = error,
                                    wasCanceled = wasCanceled,
                                ),
                            )
                        }
                    }
                })
                // 调试包挂 EventLogger：直播这种短窗口源出问题时，光一个错误码没法定位，
                // 得知道出错前发生了什么（清单刷新 / 分片加载 / 时间轴变化 / seek）。
                if (com.dpadtv.client.BuildConfig.DEBUG) {
                    exo.addAnalyticsListener(androidx.media3.exoplayer.util.EventLogger())
                }

                exo.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        cancelPendingRetry()
                        handler.removeCallbacks(resetVodRetry)
                        retryCount = 0
                        hasReachedReady = false
                        vodResumePositionMs = -1L
                        currentIndex = exo.currentMediaItemIndex
                        clearErrorUi()
                        chrome.bufferingBox.visibility = View.VISIBLE
                        chrome.updateChrome()
                        // 切集时把片名闪一下：不然自动连播时用户不知道放到第几集了
                        chrome.flashTitle()
                        if (urls.size > 1 && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                            val epName = itemTitles.getOrNull(currentIndex)?.takeIf { it.isNotBlank() }
                            toast(
                                if (epName != null) {
                                    host.getString(R.string.auto_play_episode_named, epName)
                                } else {
                                    host.getString(R.string.auto_play_episode, currentIndex + 1)
                                },
                            )
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) {
                            hasReachedReady = true
                            if (isLive) retryCount = 0
                            if (hasError) clearErrorUi()
                        }
                        val buffering = playbackState == Player.STATE_BUFFERING
                        val retrying = pendingRetry != null
                        chrome.bufferingBox.visibility = if (buffering || retrying) View.VISIBLE else View.GONE
                        chrome.speedText.visibility = if (buffering) View.VISIBLE else View.GONE
                        handler.removeCallbacks(chrome.speedTick)
                        if (buffering) {
                            handler.post(chrome.speedTick)
                        }
                        if (playbackState == Player.STATE_ENDED) {
                            handler.removeCallbacks(resetVodRetry)
                            retryCount = 0
                            vodResumePositionMs = -1L
                            prefs.clearProgress(currentUrl())
                            // 全部放完后把操作栏亮出来，直接就能选集/换片
                            chrome.showActions()
                        }
                        chrome.updateChrome()
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (!isLive) {
                            handler.removeCallbacks(resetVodRetry)
                            if (isPlaying && (retryCount > 0 || vodResumePositionMs >= 0L)) {
                                handler.postDelayed(resetVodRetry, PlaybackRetryPolicy.VOD_RETRY_RESET_MS)
                            }
                        }
                        chrome.updatePlayPauseIcon()
                        chrome.updateChrome()
                        // 缓冲时 isPlaying 同样会变 false：那种时刻只要中央的转圈 + 网速，
                        // 不要把进度条和标题也拉起来。只有用户主动暂停才展示控制条。
                        val pausedByUser = player?.playWhenReady == false && pendingRetry == null
                        if (!isPlaying && pausedByUser) chrome.showProgress()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        cancelPendingRetry()
                        handler.removeCallbacks(resetVodRetry)
                        val info = inspectPlaybackError(error)
                        val p = player
                        val posMs = if (isLive) {
                            0L
                        } else if (pendingSeek >= 0L) {
                            pendingSeek
                        } else {
                            p?.currentPosition?.coerceAtLeast(0L) ?: 0L
                        }
                        val decision = PlaybackRetryPolicy.decide(
                            isLive = isLive,
                            info = info,
                            currentRetries = retryCount,
                            hasReachedReady = hasReachedReady,
                        )
                        if (decision.shouldRetry) {
                            retryCount = decision.nextAttempt
                            Log.w(
                                "DpadTV",
                                formatPlaybackErrorLog(
                                    isLive = isLive,
                                    index = currentIndex,
                                    positionMs = posMs,
                                    info = info,
                                    attemptLabel = "${decision.nextAttempt}/${decision.maxAttempts}",
                                ),
                            )
                            if (!isLive && (posMs > 0L || vodResumePositionMs < 0L)) {
                                vodResumePositionMs = posMs
                            }
                            // 前两次几乎无感（用户顶多看到一下缓冲圈），从第三次起才提示
                            if (decision.showToast) {
                                toast(
                                    if (isLive) {
                                        host.getString(R.string.live_reconnecting, decision.nextAttempt)
                                    } else {
                                        host.getString(
                                            R.string.vod_reconnecting,
                                            decision.nextAttempt,
                                            decision.maxAttempts,
                                        )
                                    },
                                )
                            }
                            chrome.bufferingBox.visibility = View.VISIBLE
                            chrome.speedText.visibility = View.GONE
                            val targetIndex = currentIndex
                            val task = Runnable {
                                pendingRetry = null
                                val activePlayer = player ?: return@Runnable
                                if (currentIndex != targetIndex) return@Runnable
                                // 不能 setMediaItem：那会把整条列表替换成单条，
                                // currentIndex 归零、片名跳回第一项，上下集/上下频道随之失效。
                                // 直播必须 seekToDefaultPosition() 跳回直播边缘，避开坏分片死循环；
                                // 点播按原进度 seekTo + prepare()，重新拉取新鲜的 m3u8 清单无感续播。
                                if (isLive) {
                                    activePlayer.prepare()
                                    runCatching { activePlayer.seekToDefaultPosition() }
                                } else {
                                    val resumePos = vodResumePositionMs.takeIf { it >= 0L }
                                        ?: activePlayer.currentPosition.coerceAtLeast(0L)
                                    activePlayer.seekTo(targetIndex, resumePos)
                                    activePlayer.prepare()
                                }
                                activePlayer.playWhenReady = true
                            }
                            pendingRetry = task
                            handler.postDelayed(task, decision.delayMs)
                            return
                        }
                        Log.w(
                            "DpadTV",
                            formatPlaybackErrorLog(
                                isLive = isLive,
                                index = currentIndex,
                                positionMs = posMs,
                                info = info,
                                attemptLabel = "exhausted($retryCount/${decision.maxAttempts})",
                            ),
                            error,
                        )
                        showPlaybackError(info)
                    }

                    /** 重连次数用尽（或不可恢复错误）：把带 HTTP 状态码的错误摆到画面上 */
                    private fun showPlaybackError(info: PlaybackErrorInfo) {
                        val msg = when {
                            info.isDecoderError ->
                                host.getString(R.string.decode_failed)
                            // 直播重试 8 次都连不上，基本就是台挂了/被地区限制，别甩错误码给用户。
                            // 带上频道名，用户才知道是哪个台的问题，切走了也认得回来
                            isLive -> host.getString(R.string.live_channel_unreachable, nameOf(currentIndex))
                            else -> host.getString(
                                R.string.playback_failed,
                                formatErrorDetail(info) { status, codeName ->
                                    host.getString(R.string.playback_error_http, status, codeName)
                                },
                            )
                        }
                        hasError = true
                        // 直播已经有左右键切台，不再提「按菜单键换集」
                        baseText = if (isLive) msg else host.getString(R.string.error_hint_menu, msg)
                        chrome.titleText.text = baseText
                        chrome.titleText.setTextColor(host.color(R.color.danger))
                        chrome.bufferingBox.visibility = View.GONE
                        chrome.speedText.visibility = View.GONE
                        chrome.updateChrome()
                        // 出错时把操作栏顶出来：用户不用先摸索按键就能换下一集
                        chrome.showActions()
                    }
                })

                val items = urls.map { liveItem(it) }
                // 「从头播放」要真的从头：清掉这一集的历史进度，否则下次还会续播
                if (fromStart) prefs.clearProgress(currentUrl())
                // 直播没有「上次位置」这回事，别弹「从上次位置继续」
                val resume = if (!isLive && prefs.resumeEnabled && !fromStart) prefs.progressOf(currentUrl()) else 0L
                val threshold = prefs.resumeThresholdSeconds * 1000L
                exo.setMediaItems(items, currentIndex, if (resume > threshold) resume else 0L)
                exo.prepare()
                if (resume > threshold) {
                    toast(host.getString(R.string.resume_from, chrome.formatTime(resume)))
                }
                exo.playWhenReady = true
            }
    }

    /** 解码方式：0 自动 / 1 强制软解 / 2 强制硬解 */
    @OptIn(UnstableApi::class)
    private fun buildRenderers(): DefaultRenderersFactory {
        val factory = DefaultRenderersFactory(host).setEnableDecoderFallback(true)
        val mode = prefs.decodeMode
        if (mode != 0) {
            factory.setMediaCodecSelector { mime, secure, tunneling ->
                val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
                if (mode == 1) {
                    all.filterNot { it.hardwareAccelerated }
                } else {
                    all.filter { it.hardwareAccelerated }.ifEmpty { all }
                }
            }
        }
        return factory
    }

    /* ------------------------------------------------------------ 恢复、进度与退出 */

    private fun clearErrorUi() {
        hasError = false
        baseText = labelFor(currentIndex)
        chrome.titleText.text = baseText
        chrome.titleText.setTextColor(host.color(R.color.text))
    }

    internal fun cancelPendingRetry() {
        pendingRetry?.let { handler.removeCallbacks(it) }
        pendingRetry = null
    }

    internal fun onStop() {
        persistProgress()
        val hadPendingRetry = pendingRetry != null
        cancelPendingRetry()
        handler.removeCallbacks(resetVodRetry)
        if (hadPendingRetry) {
            chrome.bufferingBox.visibility = View.GONE
            chrome.speedText.visibility = View.GONE
        }
        player?.pause()
    }

    internal fun release() {
        cancelPendingRetry()
        handler.removeCallbacks(resetVodRetry)
        handler.removeCallbacks(saveTick)
        handler.removeCallbacks(clearPendingSeek)
        player?.release()
        player = null
    }

    /** OK 键暂停/播放：处于出错后的 IDLE 或等待重连时，直接触发立刻重试 */
    internal fun togglePlayPause() {
        val p = player ?: return
        if (pendingRetry != null || p.playbackState == Player.STATE_IDLE) {
            reloadCurrent()
            return
        }
        if (p.isPlaying) p.pause() else p.play()
    }

    /**
     * 刷新当前条目：必须先 stop() 再 prepare()，否则 ExoPlayer 在非 IDLE 状态下会把 prepare() 当成空操作。
     * 点播保留当前进度重拉 m3u8 清单，直播回到直播边缘。
     */
    internal fun reloadCurrent() {
        val p = player ?: return
        cancelPendingRetry()
        handler.removeCallbacks(resetVodRetry)
        retryCount = 0
        hasReachedReady = false
        val pos = if (isLive) {
            0L
        } else {
            vodResumePositionMs.takeIf { it >= 0L }
                ?: p.currentPosition.coerceAtLeast(0L)
        }
        vodResumePositionMs = -1L
        clearErrorUi()
        p.stop()
        if (isLive) {
            p.prepare()
            runCatching { p.seekToDefaultPosition() }
        } else {
            p.seekTo(currentIndex, pos)
            p.prepare()
        }
        p.playWhenReady = true
        chrome.bufferingBox.visibility = View.VISIBLE
        chrome.updateChrome()
    }

    /** 重播当前集：出错进入 IDLE 后也能重新 prepare() 从头起播 */
    internal fun replayCurrent() {
        val p = player ?: return
        cancelPendingRetry()
        handler.removeCallbacks(resetVodRetry)
        retryCount = 0
        hasReachedReady = false
        vodResumePositionMs = -1L
        clearErrorUi()
        p.seekTo(currentIndex, 0L)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.playWhenReady = true
        chrome.updateChrome()
    }

    /** 跳转到指定集（选集面板 / 上一集 / 下一集）：出错处于 IDLE 时补调 prepare() 恢复播放 */
    internal fun jumpToItem(index: Int) {
        val p = player ?: return
        if (index !in urls.indices) return
        cancelPendingRetry()
        handler.removeCallbacks(resetVodRetry)
        retryCount = 0
        hasReachedReady = false
        vodResumePositionMs = -1L
        clearErrorUi()
        p.seekTo(index, 0L)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.playWhenReady = true
        chrome.bufferingBox.visibility = View.VISIBLE
        chrome.updateChrome()
    }

    internal fun seekBy(deltaMs: Long) {
        val p = player ?: return
        cancelPendingRetry()
        handler.removeCallbacks(resetVodRetry)
        retryCount = 0
        vodResumePositionMs = -1L
        if (hasError) clearErrorUi()
        val dur = p.duration.coerceAtLeast(0)
        val base = if (pendingSeek >= 0) pendingSeek else p.currentPosition
        val raw = base + deltaMs
        val target = if (dur > 0) raw.coerceIn(0, dur) else raw.coerceAtLeast(0)
        pendingSeek = target
        p.seekTo(target)
        if (p.playbackState == Player.STATE_IDLE) {
            p.prepare()
            p.playWhenReady = true
        }
        handler.removeCallbacks(clearPendingSeek)
        handler.postDelayed(clearPendingSeek, 1_500)
        chrome.showProgress()
        flashSeekHint(target, deltaMs)
    }

    /** 快进/快退时在屏幕正中给出「跳了多少、落到几分几秒」——底部小字 3 米外看不清 */
    private fun flashSeekHint(targetMs: Long, deltaMs: Long) {
        if (!chrome.seekHintInitialized) return
        val secs = kotlin.math.abs(deltaMs) / 1000
        val arrow = if (deltaMs >= 0) "▶▶" else "◀◀"
        val action = if (deltaMs >= 0) host.getString(R.string.fast_forward) else host.getString(R.string.rewind)
        chrome.seekHint.text = host.getString(R.string.seek_hint, arrow, action, secs, chrome.formatTime(targetMs))
        chrome.seekHint.visibility = View.VISIBLE
        handler.removeCallbacks(chrome.hideSeekHint)
        handler.postDelayed(chrome.hideSeekHint, 900L)
    }

    /**
     * 构造播放条目。直播必须显式声明是 HLS：
     * 直播走 /api/proxy?url=... 之后地址里没有 .m3u8 后缀，ExoPlayer 判断不出格式，
     * 会当普通文件去解，报 UnrecognizedInputFormatException（表现就是一播就"流中断"）。
     */
    private fun liveItem(url: String): MediaItem {
        val builder = MediaItem.Builder().setUri(url)
        if (isLive) builder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        return builder.build()
    }

    private fun currentUrl(): String = urls.getOrNull(currentIndex).orEmpty()

    internal fun labelFor(index: Int): String {
        // 有逐项标题（直播的频道名 / 源站集名）时优先用它，切台/切集后片名才会跟着变
        val own = itemTitles.getOrNull(index)?.takeIf { it.isNotBlank() }
        if (own != null) {
            // 点播保留剧名打头：集名（如综艺期数）单独看认不出是哪部片，历史卡片也靠它
            val base = if (!isLive && seriesTitle.isNotEmpty() && own != seriesTitle) {
                "$seriesTitle · $own"
            } else {
                own
            }
            return if (urls.size > 1) "$base · ${index + 1}/${urls.size}" else base
        }
        if (urls.size <= 1) return seriesTitle.ifEmpty { host.getString(R.string.now_playing) }
        return host.getString(R.string.episode_label, seriesTitle, index + 1, urls.size)
    }

    /** 列表里某一项的纯名字（不加序号），切台 toast 用 */
    private fun nameOf(index: Int): String =
        itemTitles.getOrNull(index)?.takeIf { it.isNotBlank() } ?: seriesTitle

    /**
     * 直播切台。播放列表在直播场景下就是频道列表（MainActivity.playLive 传的整表），
     * 所以直接 seekTo 即可；切台后重试计数清零，别把上一个台的失败次数带过来。
     */
    internal fun switchLiveChannel(delta: Int) {
        val p = player ?: return
        val target = currentIndex + delta
        if (target !in urls.indices) {
            toast(if (delta > 0) host.getString(R.string.last_channel) else host.getString(R.string.first_channel))
            return
        }
        cancelPendingRetry()
        retryCount = 0
        hasReachedReady = false
        clearErrorUi()
        // 播放器已 prepared 时只 seekTo：切 item 会自动重新准备；若再补调 prepare()
        // 会把刚发起的加载取消掉重建，HLS 加载器会抛 UnexpectedLoaderException。
        // 只有前一个台重连耗尽退到 STATE_IDLE 时，才需要补一次 prepare() 拉起新台。
        p.playWhenReady = true
        p.seekTo(target, 0L)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        chrome.bufferingBox.visibility = View.VISIBLE
        toast(if (delta > 0) host.getString(R.string.next_channel, nameOf(target)) else host.getString(R.string.prev_channel, nameOf(target)))
        chrome.showProgress()
    }

    internal fun persistProgress() {
        // 直播不记进度/历史：位置对直播没有意义，还会让下次进来续播
        if (isLive) return
        val p = player ?: return
        if (p.isPlaying || p.playbackState == Player.STATE_READY) {
            val url = currentUrl()
            if (url.isEmpty()) return
            prefs.saveProgress(url, p.currentPosition)
            if (p.currentPosition > 5_000L) {
                prefs.upsertHistory(
                    HistoryEntry(
                        title = labelFor(currentIndex),
                        playUrl = url,
                        positionMs = p.currentPosition,
                        durationMs = p.duration.coerceAtLeast(0L),
                        updatedAt = System.currentTimeMillis(),
                        cover = coverUrl,
                        seriesTitle = seriesTitle,
                        itemUrls = urls,
                        itemTitles = itemTitles,
                        episodeIndex = currentIndex,
                    ),
                )
            }
        }
    }
}
