package com.dpadtv.client.screens

import android.app.AlertDialog
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import androidx.media3.common.util.UnstableApi
import com.dpadtv.client.BuildConfig
import com.dpadtv.client.MainActivity
import com.dpadtv.client.data.Api
import com.dpadtv.client.data.HomeBar
import com.dpadtv.client.data.LiveSource
import com.dpadtv.client.ui.BRIGHTER_TEXT
import com.dpadtv.client.ui.Ui
import com.dpadtv.client.ui.bindList
import com.dpadtv.client.ui.button
import com.dpadtv.client.ui.card
import com.dpadtv.client.ui.divider
import com.dpadtv.client.ui.dp
import com.dpadtv.client.ui.field
import com.dpadtv.client.ui.hScroll
import com.dpadtv.client.ui.hintText
import com.dpadtv.client.ui.newList
import com.dpadtv.client.ui.roundClip
import com.dpadtv.client.ui.screen
import com.dpadtv.client.ui.sectionLabel
import com.dpadtv.client.ui.settingRow
import com.dpadtv.client.ui.topBar
import com.dpadtv.client.util.ImageLoader
import com.dpadtv.client.util.PlaybackCache
import com.dpadtv.client.util.QrAddServer

class SettingsDialogs(private val host: MainActivity) {
    /** 首页顶部按钮排序：上移 / 下移 / 恢复默认，改完立刻写回并重绘首页 */
    internal fun showHomeBarSettings() = host.run {
        currentScreen = "homebar"
        val order = HomeBar.merge(prefs.homeBarOrder())
        val hidden = prefs.homeBarHidden().toMutableSet()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar("首页按钮排序", back = { showSetup() }))
        col.addView(hintText("选中一条按 OK：上移 / 下移 / 隐藏 / 恢复默认"))

        val listView = newList()
        fun refresh() {
            prefs.saveHomeBarOrder(order)
            prefs.saveHomeBarHidden(hidden)
            bindList(listView, order.mapIndexed { i, id ->
                val mark = if (hidden.contains(id)) "   （已隐藏）" else ""
                "${i + 1}.  ${HomeBar.label(id)}$mark"
            }, onItem = { idx ->
                val id = order[idx]
                val isHidden = hidden.contains(id)
                AlertDialog.Builder(this)
                    .setTitle(HomeBar.label(id) + if (isHidden) "（已隐藏）" else "")
                    .setItems(
                        arrayOf("上移", "下移", if (isHidden) "显示" else "隐藏", "恢复默认顺序"),
                    ) { _, which ->
                        when (which) {
                            0 -> if (idx > 0) {
                                val tmp = order[idx]; order[idx] = order[idx - 1]; order[idx - 1] = tmp
                            } else {
                                toast("已经在最前")
                            }

                            1 -> if (idx < order.size - 1) {
                                val tmp = order[idx]; order[idx] = order[idx + 1]; order[idx + 1] = tmp
                            } else {
                                toast("已经在最后")
                            }

                            2 -> if (isHidden) {
                                hidden.remove(id)
                            } else if (order.size - hidden.size <= 1) {
                                toast("至少要保留一个按钮")
                            } else {
                                hidden.add(id)
                            }

                            else -> {
                                order.clear()
                                order.addAll(HomeBar.DEFAULT)
                                hidden.clear()
                            }
                        }
                        refresh()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            })
        }
        refresh()
        col.addView(
            listView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        setScreen(col)
    }

    @OptIn(UnstableApi::class)
    internal fun showClearCache() = host.run {
        val imgs = if (imageLoaderInitialized()) imageLoader.cacheSize() else 0
        val hist = prefs.history().size
        val search = prefs.searchHistory().size
        val progress = prefs.progressCount()
        val diskMb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        val diskText = String.format(java.util.Locale.US, "%.1f MB", diskMb)
        val msg = "图片缓存：$imgs 张\n观看历史：$hist 条\n搜索记录：$search 条\n" +
                "播放进度：$progress 条\n播放缓存（磁盘）：$diskText\n\n片源配置、直播源和服务器设置不会被清除。"
        AlertDialog.Builder(this)
            .setTitle("清理缓存")
            .setMessage(msg)
            .setPositiveButton("清理") { _, _ ->
                val n = imageLoader.clearCache()
                prefs.clearHistory()
                prefs.clearSearchHistory()
                prefs.clearAllProgress()
                toast("已清理（图片 $n 张、历史 $hist 条、搜索 $search 条、进度 $progress 条）")
                showSetup()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 单选弹窗（用全局对话框主题，和片源操作菜单同一套样式） */
    internal fun chooseOption(title: String, options: List<String>, current: Int, onPick: (Int) -> Unit) = host.run {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), current) { dialog, which ->
                dialog.dismiss()
                onPick(which)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 播放设置：每项一行，右侧直接显示当前值，点开即选 */
    @OptIn(UnstableApi::class)
    internal fun showPlaySettings(): Unit = host.run {
        currentScreen = "playsettings"

        fun decodeLabel(): String = when (prefs.decodeMode) {
            1 -> "强制软解"
            2 -> "强制硬解"
            else -> "自动"
        }

        fun cacheLabel(): String = when (prefs.cacheLimitMb) {
            512 -> "512 MB"
            1024 -> "1 GB"
            4096 -> "4 GB"
            else -> "2 GB"
        }

        val col = screen(padH = 48, padV = 22)
        col.addView(topBar("播放设置", back = { showSetup() }))
        col.addView(hintText("选中一行按 OK 修改，改完立刻生效"))

        val c = card()
        c.addView(settingRow("快进 / 快退步长", "${prefs.seekStepSeconds} 秒") {
            chooseOption(
                "快进 / 快退步长",
                listOf("10 秒", "15 秒", "30 秒"),
                listOf(10, 15, 30).indexOf(prefs.seekStepSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.seekStepSeconds = listOf(10, 15, 30)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("自动连播下一集", if (prefs.autoNext) "开" else "关") {
            chooseOption("自动连播下一集", listOf("开", "关"), if (prefs.autoNext) 0 else 1) { i ->
                prefs.autoNext = (i == 0)
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("记住播放进度", if (prefs.resumeEnabled) "开" else "关") {
            chooseOption("记住播放进度", listOf("开", "关"), if (prefs.resumeEnabled) 0 else 1) { i ->
                prefs.resumeEnabled = (i == 0)
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("续播起始位置", "超过 ${prefs.resumeThresholdSeconds} 秒") {
            chooseOption(
                "续播起始位置",
                listOf("超过 5 秒", "超过 30 秒", "超过 60 秒"),
                listOf(5, 30, 60).indexOf(prefs.resumeThresholdSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.resumeThresholdSeconds = listOf(5, 30, 60)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("解码方式", decodeLabel()) {
            chooseOption(
                "解码方式（下次播放生效）",
                listOf("自动", "强制软解", "强制硬解"),
                prefs.decodeMode.coerceIn(0, 2),
            ) { i ->
                prefs.decodeMode = i
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow("播放缓存上限", cacheLabel()) {
            val options = listOf(512, 1024, 2048, 4096)
            chooseOption(
                "播放缓存上限",
                listOf("512 MB", "1 GB", "2 GB", "4 GB"),
                options.indexOf(prefs.cacheLimitMb).coerceAtLeast(2),
            ) { i ->
                prefs.cacheLimitMb = options[i]
                PlaybackCache.recreate(this)
                toast("已设为 ${listOf("512 MB", "1 GB", "2 GB", "4 GB")[i]}，下次播放生效")
                showPlaySettings()
            }
        })
        col.addView(c)

        col.addView(
            button("返回设置") { showSetup() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(20) },
        )
        setScreen(ScrollView(this).apply { addView(col) })
    }


    /** 设置页右侧的「当前值」摘要：一行字说清现在是什么状态，省得点进去才知道 */
    internal fun playSettingsSummary(): String = host.run {
        val decode = when (prefs.decodeMode) {
            1 -> "软解"
            2 -> "硬解"
            else -> "自动解码"
        }
        return (if (prefs.autoNext) "连播" else "单集") + " · " + decode +
                " · " + prefs.seekStepSeconds + " 秒"
    }


    @OptIn(UnstableApi::class)
    internal fun cacheSummary(): String = host.run {
        val mb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        return String.format(java.util.Locale.US, "%.0f MB", mb)
    }


    /** 服务器设置：只负责地址与密码，其他入口都在设置摘要页 */
    internal fun showServerSettings() = host.run {
        currentScreen = "serversettings"
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(22))
        }
        // 首次启动时没有「上一页」可回：直接退出应用，而不是原地重绘同一个页面
        val backFromServer: () -> Unit = {
            if (prefs.serverUrl.isEmpty()) finish() else showSetup()
        }
        col.addView(topBar("服务器设置", back = backFromServer))
        col.addView(hintText("填写 LibreTV 服务端的地址与访问密码"))

        // 输入框的 hint 依赖 BuildConfig.DEFAULT_URL，开源版里它是空的 ——
        // 所以字段名必须显式写在框上方，不能指望占位文字。
        col.addView(sectionLabel("服务器地址"))
        val urlField = field(
            "http://192.168.1.10:8899",
            prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL },
        )
        col.addView(urlField)
        col.addView(sectionLabel("访问密码"))
        val pwdField = field("服务端设置的访问密码", prefs.password, password = true)
        col.addView(pwdField)

        val statusLine = TextView(this).apply {
            text = if (prefs.serverUrl.isEmpty()) "未连接" else "上次连接：" + prefs.serverUrl
            setTextColor(Ui.TEXT_FAINT)
            textSize = 13f
            setPadding(0, dp(14), 0, dp(6))
        }
        col.addView(statusLine)

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button("连接并登录", primary = true) {
            val url = urlField.text.toString().trim()
            val pwd = pwdField.text.toString()
            if (url.isEmpty()) {
                toast("请填服务器地址")
                return@button
            }
            api = Api(url)
            api.restoreCookie(prefs.cookie)
            imageLoader = ImageLoader(api)
            runApi("正在连接…", {
                val st = api.status()
                val verified = if (st.passwordRequired && !st.verified) {
                    api.login(pwd).verified
                } else {
                    st.verified
                }
                Triple(st, verified, pwd)
            }, { (st, verified, pw) ->
                prefs.serverUrl = url
                prefs.password = pw
                api.currentCookie()?.let { prefs.cookie = it }
                toast(if (verified) "已连接 v${st.version}" else "已连接，但登录未生效")
                seedFromServer(st)
                showSetup()
            })
        })
        bar.addView(button("返回") {
            // 改了没提交也要存下来，避免白填
            if (urlField.text.toString().trim().isNotEmpty()) {
                prefs.serverUrl = urlField.text.toString().trim()
            }
            if (pwdField.text.toString().isNotEmpty()) {
                prefs.password = pwdField.text.toString()
            }
            showSetup()
        })
        col.addView(hScroll(bar))

        setScreen(ScrollView(this).apply { addView(col) })
        urlField.requestFocus()
    }


    /** 扫码添加：App 起一个局域网小网页，二维码里就是这个地址，手机扫码后粘贴 sources.json */
    internal fun showQrAdd() = host.run {
        currentScreen = "qradd"
        qrServer?.stop()
        val server = QrAddServer(this, 8765) { text ->
            val list = api.parseSourceList(text)
            if (list.isEmpty()) throw IllegalArgumentException("no sources")
            prefs.addSources(list)
            val live = api.parseLiveFromExport(text)
            if (live.isNotEmpty()) {
                val cur = prefs.liveUrls()
                live.forEach { if (!cur.contains(it)) cur.add(it) }
                prefs.saveLiveUrls(cur)
                if (prefs.activeLiveUrl.isEmpty()) prefs.activeLiveUrl = cur.first()
            }
            list.size
        }
        qrServer = if (server.start()) server else null
        val url = server.url

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        // 返回时一定要把局域网服务停掉，否则端口一直被占着，下次进来会启动失败
        col.addView(topBar("扫码添加片源", back = {
            qrServer?.stop()
            qrServer = null
            showSources()
        }))
        col.addView(
            hintText(
                if (qrServer == null) {
                    "无法在 8765 端口启动接收服务（可能被占用）"
                } else {
                    "手机连着同一个 WiFi，扫码后把 sources.json 粘贴进网页，点提交即可导入。"
                },
            )
        )

        if (qrServer != null) {
            val sizePx = dp(240)
            val qr = ImageView(this).apply {
                setBackgroundColor(Color.WHITE)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                roundClip(this, 10)
            }
            val bmp = runCatching {
                val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                    url, com.google.zxing.BarcodeFormat.QR_CODE, sizePx, sizePx,
                )
                createBitmap(sizePx, sizePx).also { b ->
                    for (x in 0 until sizePx) {
                        for (y in 0 until sizePx) {
                            b[x, y] = if (matrix.get(x, y)) 0xFF04121B.toInt() else 0xFFFFFFFF.toInt()
                        }
                    }
                }
            }.getOrNull()
            if (bmp != null) qr.setImageBitmap(bmp)
            // 二维码居中：原来贴着左边，看着像没排好版
            val qrBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            qrBox.addView(qr, LinearLayout.LayoutParams(sizePx + dp(20), sizePx + dp(20)))
            qrBox.addView(TextView(this).apply {
                text = url
                setTextColor(BRIGHTER_TEXT)
                textSize = 16f
                setPadding(0, dp(14), 0, 0)
            })
            col.addView(qrBox)
        }

        setScreen(col)
    }

    internal fun addLiveDialog() = host.run {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
        }
        box.addView(hintText("填 M3U 播放列表地址。服务端会去抓这个地址，所以必须是公网可访问的（内网地址会被拒）。"))
        val nameField = field("名称（可留空）")
        box.addView(nameField)
        val urlField = field("https://iptv-org.github.io/iptv/countries/cn.m3u")
        box.addView(urlField)
        AlertDialog.Builder(this)
            .setTitle("添加直播源")
            .setView(box)
            .setPositiveButton("添加") { _, _ ->
                val u = urlField.text.toString().trim()
                if (u.isEmpty()) return@setPositiveButton
                val name = nameField.text.toString().trim()
                val list = prefs.liveSources()
                if (list.none { it.url == u }) list.add(LiveSource(name, u))
                prefs.saveLiveSources(list)
                prefs.activeLiveUrl = u
                resetLiveFilters()
                showLive()
            }
            .setNegativeButton("取消", null)
            .show()
    }


    /** 直播源删除：列出已添加的 M3U 订阅，选一个确认后删掉 */
    internal fun removeLiveSourceDialog(): Unit = host.run {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            toast("还没有直播源")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除直播源")
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                confirmRemoveLiveSource(sources[which].url)
            }
            .setNegativeButton("取消", null)
            .show()
    }


    internal fun confirmRemoveLiveSource(url: String) = host.run {
        val dialog = AlertDialog.Builder(this)
            .setTitle("删除这个直播源？")
            .setMessage(url)
            .setPositiveButton("删除") { _, _ ->
                val left = prefs.liveUrls().filter { it != url }
                prefs.saveLiveUrls(left)
                if (prefs.activeLiveUrl == url) prefs.activeLiveUrl = left.firstOrNull().orEmpty()
                resetLiveFilters()
                toast(if (left.isEmpty()) "已删除，没有直播源了" else "已删除")
                if (left.isEmpty()) addLiveDialog() else showLive()
            }
            .setNegativeButton("取消", null)
            .create()
        // 遥控器上 AlertDialog 的按钮默认没有焦点，不主动 requestFocus 的话按 OK 毫无反应，
        // 必须先按一次方向键才能选中 —— 删除这种确认框尤其容易被当成「删不掉」
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

}
