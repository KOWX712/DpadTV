package com.dpadtv.client.screens

import android.app.AlertDialog
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import androidx.media3.common.util.UnstableApi
import com.dpadtv.client.BuildConfig
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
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
    /** 首页顶部按钮排序：移动靠方向键连续挪，OK 才写回；隐藏 / 恢复默认即时写回 */
    internal fun showHomeBarSettings() = host.run {
        currentScreen = "homebar"
        val order = HomeBar.merge(prefs.homeBarOrder())
        val hidden = prefs.homeBarHidden().toMutableSet()
        var moving: Int? = null

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(22), dp(48), dp(18))
        }
        col.addView(topBar(host.getString(R.string.homebar_settings), back = { showSetup() }))
        val hintView = hintText(host.getString(R.string.homebar_hint))
        col.addView(hintView)

        val listView = newList()

        fun persist() {
            prefs.saveHomeBarOrder(order)
            prefs.saveHomeBarHidden(hidden)
        }

        // onItem 里要回调 render，render 里又要用 onItem，用 lateinit 解开这个环
        lateinit var onItem: (Int) -> Unit

        /** 重绘列表；focusRow 不为空时把焦点和选中行一起带到那一行 */
        fun render(focusRow: Int? = null) {
            bindList(listView, order.mapIndexed { i, id ->
                val label = HomeBar.label(id, this)
                val shown = if (moving == i) host.getString(R.string.name_moving, label) else label
                val hiddenMark = if (hidden.contains(id)) host.getString(R.string.hidden_mark) else ""
                host.getString(R.string.homebar_row, i + 1, shown, hiddenMark)
            }, onItem = { onItem(it) })

            // bindList 自带 OK 兜底，但 setOnKeyListener 只能装一个：这里整体接管，
            // 非移动模式保持原来的 OK 行为，移动模式则把 OK 改成「落位」。
            listView.setOnKeyListener { v, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val cur = moving
                if (cur == null) {
                    val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                            keyCode == KeyEvent.KEYCODE_ENTER ||
                            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                    if (!isOk) return@setOnKeyListener false
                    val pos = (v as ListView).selectedItemPosition
                    if (pos < 0) false else {
                        onItem(pos)
                        true
                    }
                } else {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (cur > 0) {
                                val tmp = order[cur]; order[cur] = order[cur - 1]; order[cur - 1] = tmp
                                moving = cur - 1
                                render(cur - 1)
                            } else {
                                toast(host.getString(R.string.already_first))
                            }
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (cur < order.size - 1) {
                                val tmp = order[cur]; order[cur] = order[cur + 1]; order[cur + 1] = tmp
                                moving = cur + 1
                                render(cur + 1)
                            } else {
                                toast(host.getString(R.string.already_last))
                            }
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            moving = null
                            persist()
                            hintView.text = host.getString(R.string.homebar_hint)
                            render(cur)
                            true
                        }

                        else -> false
                    }
                }
            }

            if (focusRow != null) {
                listView.post {
                    listView.requestFocus()
                    if (focusRow in 0 until listView.count) listView.setSelection(focusRow)
                }
            }
        }

        onItem = { idx ->
            // 移动中触屏点到别的行也只让正在移动的那行落位
            val cur = moving
            if (cur != null) {
                moving = null
                persist()
                hintView.text = host.getString(R.string.homebar_hint)
                render(cur)
            } else {
                val id = order[idx]
                val isHidden = hidden.contains(id)
                AlertDialog.Builder(this)
                    .setTitle(HomeBar.label(id, this) + if (isHidden) host.getString(R.string.hidden_suffix) else "")
                    .setItems(
                        arrayOf(
                            host.getString(R.string.move),
                            if (isHidden) host.getString(R.string.show) else host.getString(R.string.hide),
                            host.getString(R.string.reset_order)
                        ),
                    ) { _, which ->
                        when (which) {
                            0 -> {
                                moving = idx
                                hintView.text = host.getString(R.string.move_hint)
                                render(idx)
                            }

                            1 -> {
                                if (isHidden) {
                                    hidden.remove(id)
                                } else if (order.size - hidden.size <= 1) {
                                    toast(host.getString(R.string.keep_one_button))
                                } else {
                                    hidden.add(id)
                                }
                                persist()
                                render(idx)
                            }

                            else -> {
                                order.clear()
                                order.addAll(HomeBar.DEFAULT)
                                hidden.clear()
                                persist()
                                render(0)
                            }
                        }
                    }
                    .setNegativeButton(host.getString(R.string.cancel), null)
                    .show()
            }
        }
        render()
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
        val msg = host.getString(R.string.cache_msg_1, imgs, hist, search) +
                host.getString(R.string.cache_msg_2, progress, diskText)
        AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.clear_cache))
            .setMessage(msg)
            .setPositiveButton(host.getString(R.string.clear_cache_action)) { _, _ ->
                val n = imageLoader.clearCache()
                prefs.clearHistory()
                prefs.clearSearchHistory()
                prefs.clearAllProgress()
                toast(host.getString(R.string.cache_cleared, n, hist, search, progress))
                showSetup()
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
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
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }

    /** 播放设置：每项一行，右侧直接显示当前值，点开即选 */
    @OptIn(UnstableApi::class)
    internal fun showPlaySettings(): Unit = host.run {
        currentScreen = "playsettings"

        fun decodeLabel(): String = when (prefs.decodeMode) {
            1 -> host.getString(R.string.force_soft_decode)
            2 -> host.getString(R.string.force_hard_decode)
            else -> host.getString(R.string.auto)
        }

        fun cacheLabel(): String = when (prefs.cacheLimitMb) {
            512 -> host.getString(R.string.cache_512mb)
            1024 -> host.getString(R.string.cache_1gb)
            4096 -> host.getString(R.string.cache_4gb)
            else -> host.getString(R.string.cache_2gb)
        }

        val col = screen(padH = 48, padV = 22)
        col.addView(topBar(host.getString(R.string.playback_settings), back = { showSetup() }))
        col.addView(hintText(host.getString(R.string.play_settings_hint)))

        val c = card()
        c.addView(settingRow(host.getString(R.string.seek_step), host.getString(R.string.seconds_value, prefs.seekStepSeconds)) {
            chooseOption(
                host.getString(R.string.seek_step),
                listOf(host.getString(R.string.sec_10), host.getString(R.string.sec_15), host.getString(R.string.sec_30)),
                listOf(10, 15, 30).indexOf(prefs.seekStepSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.seekStepSeconds = listOf(10, 15, 30)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow(host.getString(R.string.auto_next), if (prefs.autoNext) host.getString(R.string.on) else host.getString(R.string.off)) {
            chooseOption(
                host.getString(R.string.auto_next),
                listOf(host.getString(R.string.on), host.getString(R.string.off)),
                if (prefs.autoNext) 0 else 1
            ) { i ->
                prefs.autoNext = (i == 0)
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(
            settingRow(
                host.getString(R.string.remember_progress),
                if (prefs.resumeEnabled) host.getString(R.string.on) else host.getString(R.string.off)
            ) {
                chooseOption(
                    host.getString(R.string.remember_progress),
                    listOf(host.getString(R.string.on), host.getString(R.string.off)),
                    if (prefs.resumeEnabled) 0 else 1
                ) { i ->
                    prefs.resumeEnabled = (i == 0)
                    showPlaySettings()
                }
            })
        c.addView(divider())
        c.addView(settingRow(host.getString(R.string.resume_position), host.getString(R.string.over_seconds, prefs.resumeThresholdSeconds)) {
            chooseOption(
                host.getString(R.string.resume_position),
                listOf(host.getString(R.string.over_5_seconds), host.getString(R.string.over_30_seconds), host.getString(R.string.over_60_seconds)),
                listOf(5, 30, 60).indexOf(prefs.resumeThresholdSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.resumeThresholdSeconds = listOf(5, 30, 60)[i]
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow(host.getString(R.string.decode_mode), decodeLabel()) {
            chooseOption(
                host.getString(R.string.decode_mode_hint_settings),
                listOf(host.getString(R.string.auto), host.getString(R.string.force_soft_decode), host.getString(R.string.force_hard_decode)),
                prefs.decodeMode.coerceIn(0, 2),
            ) { i ->
                prefs.decodeMode = i
                showPlaySettings()
            }
        })
        c.addView(divider())
        c.addView(settingRow(host.getString(R.string.cache_limit), cacheLabel()) {
            val options = listOf(512, 1024, 2048, 4096)
            chooseOption(
                host.getString(R.string.cache_limit),
                listOf(
                    host.getString(R.string.cache_512mb),
                    host.getString(R.string.cache_1gb),
                    host.getString(R.string.cache_2gb),
                    host.getString(R.string.cache_4gb)
                ),
                options.indexOf(prefs.cacheLimitMb).coerceAtLeast(2),
            ) { i ->
                prefs.cacheLimitMb = options[i]
                PlaybackCache.recreate(this)
                toast(
                    host.getString(
                        R.string.cache_limit_set, listOf(
                            host.getString(R.string.cache_512mb),
                            host.getString(R.string.cache_1gb),
                            host.getString(R.string.cache_2gb),
                            host.getString(R.string.cache_4gb),
                        )[i]
                    )
                )
                showPlaySettings()
            }
        })
        col.addView(c)

        col.addView(
            button(host.getString(R.string.back_settings)) { showSetup() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44),
            ).apply { topMargin = dp(20) },
        )
        setScreen(ScrollView(this).apply { addView(col) })
    }


    /** 设置页右侧的「当前值」摘要：一行字说清现在是什么状态，省得点进去才知道 */
    internal fun playSettingsSummary(): String = host.run {
        val decode = when (prefs.decodeMode) {
            1 -> host.getString(R.string.soft_decode)
            2 -> host.getString(R.string.hard_decode)
            else -> host.getString(R.string.auto_decode)
        }
        return (if (prefs.autoNext) host.getString(R.string.continuous_play) else host.getString(R.string.single_episode)) + " · " + decode +
                " · " + prefs.seekStepSeconds + host.getString(R.string.seconds_suffix)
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
        col.addView(topBar(host.getString(R.string.server_settings), back = backFromServer))
        col.addView(hintText(host.getString(R.string.server_settings_hint)))

        // 输入框的 hint 依赖 BuildConfig.DEFAULT_URL，开源版里它是空的 ——
        // 所以字段名必须显式写在框上方，不能指望占位文字。
        col.addView(sectionLabel(host.getString(R.string.server_address)))
        val urlField = field(
            host.getString(R.string.server_url_hint),
            prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL },
        )
        col.addView(urlField)
        col.addView(sectionLabel(host.getString(R.string.access_password)))
        val pwdField = field(host.getString(R.string.password_hint), prefs.password, password = true)
        col.addView(pwdField)

        val statusLine = TextView(this).apply {
            text =
                if (prefs.serverUrl.isEmpty()) host.getString(R.string.not_connected) else host.getString(R.string.last_connected_prefix) + prefs.serverUrl
            setTextColor(Ui.TEXT_FAINT)
            textSize = 13f
            setPadding(0, dp(14), 0, dp(6))
        }
        col.addView(statusLine)

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button(host.getString(R.string.connect_login), primary = true) {
            val url = urlField.text.toString().trim()
            val pwd = pwdField.text.toString()
            if (url.isEmpty()) {
                toast(host.getString(R.string.enter_server_address))
                return@button
            }
            api = Api(url, this)
            api.restoreCookie(prefs.cookie)
            imageLoader = ImageLoader(api)
            runApi(host.getString(R.string.connecting), {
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
                toast(if (verified) host.getString(R.string.connected_version, st.version) else host.getString(R.string.connected_not_verified))
                seedFromServer(st)
                showSetup()
            })
        })
        bar.addView(button(host.getString(R.string.back)) {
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
        val server = QrAddServer.forAddSources(this, 8765) { text ->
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
        col.addView(topBar(host.getString(R.string.qr_add_source), back = {
            qrServer?.stop()
            qrServer = null
            showSources()
        }))
        col.addView(
            hintText(
                if (qrServer == null) {
                    host.getString(R.string.qr_server_failed)
                } else {
                    host.getString(R.string.qr_hint)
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
        box.addView(hintText(host.getString(R.string.live_source_hint)))
        val nameField = field(host.getString(R.string.name_optional))
        box.addView(nameField)
        val urlField = field(host.getString(R.string.live_url_hint))
        box.addView(urlField)
        AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.add_live_source))
            .setView(box)
            .setPositiveButton(host.getString(R.string.add)) { _, _ ->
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
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }


    /** 直播源删除：列出已添加的 M3U 订阅，选一个确认后删掉 */
    internal fun removeLiveSourceDialog(): Unit = host.run {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            toast(host.getString(R.string.no_live_sources))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.delete_live_source))
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                confirmRemoveLiveSource(sources[which].url)
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
            .show()
    }


    internal fun confirmRemoveLiveSource(url: String) = host.run {
        val dialog = AlertDialog.Builder(this)
            .setTitle(host.getString(R.string.confirm_delete_live_source))
            .setMessage(url)
            .setPositiveButton(host.getString(R.string.delete)) { _, _ ->
                val left = prefs.liveUrls().filter { it != url }
                prefs.saveLiveUrls(left)
                if (prefs.activeLiveUrl == url) prefs.activeLiveUrl = left.firstOrNull().orEmpty()
                resetLiveFilters()
                toast(if (left.isEmpty()) host.getString(R.string.deleted_no_live_sources) else host.getString(R.string.deleted))
                if (left.isEmpty()) addLiveDialog() else showLive()
            }
            .setNegativeButton(host.getString(R.string.cancel), null)
            .create()
        // 遥控器上 AlertDialog 的按钮默认没有焦点，不主动 requestFocus 的话按 OK 毫无反应，
        // 必须先按一次方向键才能选中 —— 删除这种确认框尤其容易被当成「删不掉」
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

}
