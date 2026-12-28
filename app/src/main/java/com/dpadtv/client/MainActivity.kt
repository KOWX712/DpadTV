package com.dpadtv.client

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.dpadtv.client.data.Api
import com.dpadtv.client.data.AppStatus
import com.dpadtv.client.data.Channel
import com.dpadtv.client.data.Detail
import com.dpadtv.client.data.HistoryEntry
import com.dpadtv.client.data.HttpError
import com.dpadtv.client.data.Prefs
import com.dpadtv.client.data.QualityProbe
import com.dpadtv.client.data.SearchItem
import com.dpadtv.client.data.SourceConfig
import com.dpadtv.client.databinding.ActivityMainBinding
import com.dpadtv.client.screens.BootSetup
import com.dpadtv.client.screens.HistoryCards
import com.dpadtv.client.screens.HomeFeed
import com.dpadtv.client.screens.LiveTv
import com.dpadtv.client.screens.SearchResults
import com.dpadtv.client.screens.SettingsDialogs
import com.dpadtv.client.screens.SourcesManager
import com.dpadtv.client.screens.UpdateInfo
import com.dpadtv.client.tv.TvHomeBridge
import com.dpadtv.client.ui.attachFullscreenInsets
import com.dpadtv.client.ui.focusFirstAvailable
import com.dpadtv.client.ui.prepareFullscreenWindow
import com.dpadtv.client.ui.syncSystemBars
import com.dpadtv.client.util.ImageLoader
import com.dpadtv.client.util.QrAddServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 原生客户端主界面。刻意不用 XML 布局、不引 AppCompat/Leanback：
 * 只用框架控件，D-pad 焦点是系统原生支持的，老设备上行为最可预测。
 *
 * 屏幕：设置 → 片源 → 首页（搜索 + 结果）→ 详情（选集）→ 播放器（独立 Activity）
 */
class MainActivity : ComponentActivity() {

    internal lateinit var prefs: Prefs
    internal lateinit var api: Api
    internal lateinit var imageLoader: ImageLoader
    private lateinit var binding: ActivityMainBinding
    internal lateinit var root: FrameLayout
    internal lateinit var historyCards: HistoryCards
    internal lateinit var updateInfo: UpdateInfo
    internal lateinit var bootSetup: BootSetup
    internal lateinit var sourcesManager: SourcesManager
    internal lateinit var searchResults: SearchResults
    internal lateinit var liveTv: LiveTv
    internal lateinit var homeFeed: HomeFeed

    /** 全局画质探测：详情页换源与搜索页卡片共用缓存与限流队列 */
    internal lateinit var qualityProbe: QualityProbe
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal var job: Job? = null

    internal var liveChannels: List<Channel> = emptyList()
    internal var liveChannelSource: String = ""

    private var busyDialog: AlertDialog? = null

    // 现代 Activity Result API：替代已废弃的 onRequestPermissionsResult / onActivityResult。
    // registerForActivityResult 必须在 STARTED 之前调用，因此放在字段初始化里。
    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                toast(getString(R.string.error_no_storage_permission))
            } else
                showFileBrowser()
        }

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            importPickedDocument(uri)
        }

    internal fun requestStoragePermission() =
        storagePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)

    internal fun openDocument() = openDocumentLauncher.launch(arrayOf("*/*"))

    private fun importPickedDocument(uri: Uri) {
        runApi(getString(R.string.reading_file), {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
        }, { text -> importText(text) })
    }

    /** 当前界面名，用于实现遥控器 BACK 的层级回退（否则任何界面按返回都会直接退出应用）。 */
    internal var currentScreen = "setup"

    /** 设置页是否展开「服务器连接」区块。已连接时默认收起（低频操作不占首屏） */


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (prefs.serverUrl.isEmpty() && BuildConfig.DEFAULT_URL.isNotBlank() && BuildConfig.DEFAULT_PASSWORD.isNotBlank()) {
            prefs.serverUrl = BuildConfig.DEFAULT_URL
            prefs.password = BuildConfig.DEFAULT_PASSWORD
        }
        api = Api(prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL }, this)
        api.restoreCookie(prefs.cookie)
        imageLoader = ImageLoader(api)
        settingsDialogs = SettingsDialogs(this)
        historyCards = HistoryCards(this)
        updateInfo = UpdateInfo(this)
        bootSetup = BootSetup(this)
        sourcesManager = SourcesManager(this)
        searchResults = SearchResults(this)
        liveTv = LiveTv(this)
        homeFeed = HomeFeed(this)
        qualityProbe = QualityProbe(api, prefs, scope)
        maybeCheckUpdate()
        syncTvHome()

        prepareFullscreenWindow()
        binding = ActivityMainBinding.inflate(layoutInflater)
        root = binding.root
        setContentView(binding.root)
        binding.root.onArrowKey = { event -> interceptHomeBarArrow(event) }
        attachFullscreenInsets(binding.root)

        // 返回键统一走 AndroidX 的 OnBackPressedDispatcher：
        // Activity.onBackPressed() 已废弃，Android 13+ 的返回手势也不再调用它。
        // 绑定生命周期后回调会随 Activity 销毁自动移除，无需手动 unregister。
        onBackPressedDispatcher.addCallback(this) {
            when (currentScreen) {
                "files" -> showSources()
                "qradd" -> {
                    qrServer?.stop()
                    qrServer = null
                    showSources()
                }
                // 结果页回到发起搜索的那一页，而不是无条件回首页
                "results" -> backFromResults()
                "serversettings" -> if (prefs.serverUrl.isEmpty()) finish() else showSetup()
                "detail" -> backFromDetail()
                "live", "setup", "history" -> showRecommend()
                "sources" -> if (sourcesOrigin == "setup") showSetup() else showRecommend()
                "home" -> showRecommend()
                // 首页不再直接退出：卡片 → 顶部按钮 → 退出确认，逐级退
                "recommend" -> backFromRecommend()
                // 导入流程内的页面：逐级退回上一级，而不是退出 App
                "input" -> inputBackTo()
                "manualadd" -> showAddSource()
                "addsource" -> showSources()
                "import" -> showSources()
                "homebar", "playsettings", "doubancategories" -> showSetup()
                "boot" -> finish()
                else -> showRecommend()
            }
        }

        // 先把主界面准备好，再处理主屏幕「继续观看」的深链：
        if (prefs.serverUrl.isEmpty()) showSetup() else showBoot()
        handleTvDeepLink(intent)
    }

    /** singleTask：从主屏幕再次点卡片时走这里，而不是重走 onCreate。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTvDeepLink(intent)
    }

    private fun handleTvDeepLink(intent: Intent?): Boolean {
        val entry = TvHomeBridge.historyFromIntent(this, intent) ?: return false
        toast(getString(R.string.tv_resume_toast))
        resumeHistory(entry)
        return true
    }

    /** 历史发生变化时刷新频道与「继续观看」（写 TvProvider，切到进程级 IO 协程并串行去重）。 */
    internal fun syncTvHome() {
        TvHomeBridge.syncAsync(this)
    }

    override fun onDestroy() {
        qrServer?.stop()
        scope.cancel()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        syncSystemBars()
        // 从播放器返回时历史可能刚更新过，补一次同步
        syncTvHome()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) syncSystemBars()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        syncSystemBars()
    }

    internal fun imageLoaderInitialized(): Boolean = ::imageLoader.isInitialized

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSetup()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /**
     * 首页顶部按钮栏的左右键拦截：注入到 res/layout/activity_main.xml 声明的根 View，
     * 而不是 override Activity.dispatchKeyEvent。
     * ComponentActivity 继承自 androidx.core 的受限实现，直接调用 super.dispatchKeyEvent
     * 会触发 RestrictedApi（library group prefix）警告。根 View 的 super 是 ViewGroup，
     * 不受该限制，按键到达子 View 之前仍能拦住越界焦点。
     */
    private fun interceptHomeBarArrow(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            val bar = homeBar
            val focused = binding.root.rootView.findFocus()
            val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) View.FOCUS_RIGHT else View.FOCUS_LEFT
            val next = focused?.focusSearch(dir)
            if (bar != null && focused != null && focused.parent === bar) {
                if (next == null || next.parent !== bar) return true
            }
        }
        return false
    }

    /* ------------------------------------------------------------ 通用小工具 */

    internal fun setScreen(view: View, focusFirst: Boolean = true) {
        root.removeAllViews()
        root.addView(
            view, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        if (focusFirst) focusFirstAvailable(view)
    }


    internal fun progress(text: String? = null) {
        dismissProgress()
        busyDialog = AlertDialog.Builder(this)
            .setMessage(text ?: getString(R.string.loading))
            // 网络挂住时不能把用户锁死在弹窗里（公共采集站经常超时）
            .setCancelable(true)
            .setOnCancelListener {
                job?.cancel()
                busyDialog = null
                toast(getString(R.string.cancelled))
            }
            .show()
    }

    internal fun dismissProgress() {
        busyDialog?.dismiss()
        busyDialog = null
    }

    internal fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }


    /** 统一切到后台线程调用 API，异常在 UI 线程上提示。 */
    internal fun <T> runApi(loading: String? = null, block: () -> T, then: (T) -> Unit) {
        job?.cancel()
        if (loading != null) progress(loading) else progress()
        job = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { block() }
                dismissProgress()
                then(result)
            } catch (e: Exception) {
                dismissProgress()
                val msg = describe(e)
                // 以前失败只弹一个一秒就消失的 toast，网络抖动时用户会以为「点了没反应」
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(getString(R.string.request_failed))
                    .setMessage(msg)
                    .setPositiveButton(getString(R.string.retry)) { _, _ -> runApi(loading, block, then) }
                    .setNegativeButton(getString(R.string.cancel), null)
                    .show()
            }
        }
    }

    internal fun describe(e: Exception): String = when (e) {
        is HttpError -> {
            // 服务端的 error 文案比 "HTTP 403" 有用得多（例如防 SSRF 的说明）
            val serverMsg = try {
                org.json.JSONObject(e.body).optString("error", "")
            } catch (_: Exception) {
                ""
            }
            when {
                serverMsg.isNotEmpty() -> "$serverMsg（HTTP ${e.status}）"
                e.status == 401 -> getString(R.string.wrong_password)
                e.status == 429 -> getString(R.string.too_many_attempts)
                else -> getString(R.string.request_failed_http, e.status)
            }
        }

        else -> getString(R.string.network_failed, e.message ?: e.javaClass.simpleName)
    }

    /* --------------------------------------------------------- 启动与服务器配置 */

    /** 片源管理是从哪进来的：设置页或首页，返回时回到原处 */
    internal var sourcesOrigin = "home"

    /** 输入页的返回目标：inputPage 每次打开时写入，硬件返回键与页内返回按钮一致 */
    internal var inputBackTo: () -> Unit = { showAddSource() }

    /** 首页顶部按钮栏；用来拦截左右键，避免焦点跑到栏外 */
    internal var homeBar: LinearLayout? = null

    internal var qrServer: QrAddServer? = null

    /** 焦点是否落在顶部按钮栏内。按钮在 HorizontalScrollView 里，只比 parent 不够 */
    internal fun isInBar(view: View, bar: ViewGroup): Boolean {
        var p: android.view.ViewParent? = view.parent
        while (p != null) {
            if (p === bar) return true
            p = p.parent
        }
        return false
    }

    /** 退出确认：多一层确认，避免遥控器误触直接结束应用 */
    internal fun confirmExit() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.confirm_exit_title))
            .setMessage(getString(R.string.confirm_exit_message))
            .setPositiveButton(getString(R.string.exit)) { _, _ -> finish() }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
        }
        dialog.show()
    }


    /* ---------------- feature 控制器 ---------------- */
    internal lateinit var settingsDialogs: SettingsDialogs

    /* settingsDialogs 方法派发 */
    internal fun showHomeBarSettings() = settingsDialogs.showHomeBarSettings()
    internal fun showDoubanCategorySettings() = settingsDialogs.showDoubanCategorySettings()
    internal fun showClearCache() = settingsDialogs.showClearCache()
    internal fun chooseOption(title: String, options: List<String>, current: Int, onPick: (Int) -> Unit) =
        settingsDialogs.chooseOption(title, options, current, onPick)

    internal fun showPlaySettings() = settingsDialogs.showPlaySettings()
    internal fun playSettingsSummary() = settingsDialogs.playSettingsSummary()
    internal fun cacheSummary() = settingsDialogs.cacheSummary()
    internal fun showServerSettings() = settingsDialogs.showServerSettings()
    internal fun showQrAdd() = settingsDialogs.showQrAdd()
    internal fun addLiveDialog() = settingsDialogs.addLiveDialog()
    internal fun removeLiveSourceDialog() = settingsDialogs.removeLiveSourceDialog()
    internal fun confirmRemoveLiveSource(url: String) = settingsDialogs.confirmRemoveLiveSource(url)

    /* historyCards 方法派发 */
    internal fun showHistoryCards() = historyCards.showHistoryCards()
    internal fun formatTime(ms: Long): String = historyCards.formatTime(ms)
    internal fun resumeHistory(entry: HistoryEntry) = historyCards.resume(entry)

    /* updateInfo 方法派发 */
    internal fun githubFooter(): TextView = updateInfo.githubFooter()
    internal fun maybeCheckUpdate() = updateInfo.maybeCheckUpdate()
    internal fun refreshUpdateHints() = updateInfo.refreshUpdateHints()
    internal fun updateCapsule(): TextView? = updateInfo.updateCapsule()
    internal fun showUpdateDetail() = updateInfo.showUpdateDetail()

    /* bootSetup 方法派发 */
    internal fun showBoot() = bootSetup.showBoot()
    internal fun autoConnect() = bootSetup.autoConnect()
    internal fun seedFromServer(st: AppStatus, extraSources: List<SourceConfig> = emptyList()) = bootSetup.seedFromServer(st, extraSources)
    internal fun importText(text: String) = bootSetup.importText(text)
    internal fun pickJsonFile() = bootSetup.pickJsonFile()
    internal fun ensureReadPermission(): Boolean = bootSetup.ensureReadPermission()
    internal fun isImportableFile(name: String): Boolean = bootSetup.isImportableFile(name)
    internal fun findReadableStorageRoot(): String? = bootSetup.findReadableStorageRoot()
    internal fun showFileBrowser(path: String = bootSetup.browsePath) = bootSetup.showFileBrowser(path)
    internal fun showSetup() = bootSetup.showSetup()
    internal fun showSetupCompact() = bootSetup.showSetupCompact()
    internal fun inputPage(
        title: String,
        hint: String,
        value: String = "",
        multiline: Boolean = false,
        backTo: () -> Unit = { showAddSource() },
        onOk: (String) -> Unit,
    ) = bootSetup.inputPage(title, hint, value, multiline, backTo, onOk)

    internal fun importServerConfig() = bootSetup.importServerConfig()

    /* sourcesManager 方法派发 */
    internal fun showSources() = sourcesManager.showSources()
    internal fun showAddSource() = sourcesManager.showAddSource()
    internal fun showManualAdd() = sourcesManager.showManualAdd()
    internal fun testSource(s: SourceConfig) = sourcesManager.testSource(s)
    internal fun qrBitmap(text: String, sizePx: Int): android.graphics.Bitmap? = sourcesManager.qrBitmap(text, sizePx)
    internal fun isUsableSource(s: SourceConfig): Boolean = sourcesManager.isUsableSource(s)

    /* searchResults 方法派发 */
    internal fun showResults() = searchResults.showResults()
    internal fun doSearch(keyword: String) = searchResults.doSearch(keyword)
    internal fun ensureHotSearch() = searchResults.ensureHotSearch()
    internal fun confirmClearSearchHistory() = searchResults.confirmClearSearchHistory()
    internal fun stripHtml(text: String): String = searchResults.stripHtml(text)
    internal fun cleanKeyword(keyword: String): String = searchResults.cleanKeyword(keyword)

    /* liveTv 方法派发 */
    internal fun playLive(channels: List<Channel>, index: Int) = liveTv.playLive(channels, index)
    internal fun showLive() = liveTv.showLive()
    internal fun renderLivePage(shown: List<Channel>, title: String, tail: String, activeLabel: String) =
        liveTv.renderLivePage(shown, title, tail, activeLabel)

    internal fun liveRowLabel(c: Channel): CharSequence = liveTv.liveRowLabel(c)
    internal fun favoritesAsChannels(): List<Channel> = liveTv.favoritesAsChannels()
    internal fun resetLiveFilters() = liveTv.resetLiveFilters()
    internal fun hasUsableGroups(): Boolean = liveTv.hasUsableGroups()
    internal fun inferLiveGroup(name: String): String = liveTv.inferLiveGroup(name)
    internal fun probeLiveChannels(list: List<Channel>) = liveTv.probeLiveChannels(list)
    internal fun pickLiveSource() = liveTv.pickLiveSource()

    /* homeFeed 方法派发 */
    internal fun showHome() = homeFeed.showHome()
    internal fun openDetail(item: SearchItem) = homeFeed.openDetail(item)
    internal fun showDetail(item: SearchItem, detail: Detail?) = homeFeed.showDetail(item, detail)
    internal fun showDescDialog(title: String, text: String) = homeFeed.showDescDialog(title, text)
    internal fun backFromDetail() = homeFeed.backFromDetail()
    internal fun backFromResults() = homeFeed.backFromResults()
    internal fun labelOf(url: String): String = homeFeed.labelOf(url)
    internal fun play(url: String, title: String, isLive: Boolean = false) = homeFeed.play(url, title, isLive)
    internal fun playFromList(
        urls: List<String>,
        index: Int,
        title: String,
        cover: String = "",
        fromStart: Boolean = false,
        isLive: Boolean = false,
        itemTitles: List<String> = emptyList()
    ) = homeFeed.playFromList(urls, index, title, cover, fromStart, isLive, itemTitles)

    internal fun backFromRecommend() = homeFeed.backFromRecommend()
    internal fun showRecommend() = homeFeed.showRecommend()
    internal fun switchCategory(type: String, tag: String) = homeFeed.switchCategory(type, tag)
    internal fun loadRecommend(more: Boolean = false) = homeFeed.loadRecommend(more)
    internal fun recommendAdapter(): BaseAdapter = homeFeed.recommendAdapter()
}
