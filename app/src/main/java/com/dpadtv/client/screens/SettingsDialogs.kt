package com.dpadtv.client.screens

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import androidx.media3.common.util.UnstableApi
import com.dpadtv.client.BuildConfig
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R
import com.dpadtv.client.data.Api
import com.dpadtv.client.data.DoubanCategories
import com.dpadtv.client.data.DoubanCategory
import com.dpadtv.client.data.HomeBar
import com.dpadtv.client.data.LiveSource
import com.dpadtv.client.databinding.DialogAddLiveBinding
import com.dpadtv.client.databinding.ItemTextRowBinding
import com.dpadtv.client.databinding.ScreenDoubanCategoriesBinding
import com.dpadtv.client.databinding.ScreenHomeBarSettingsBinding
import com.dpadtv.client.databinding.ScreenPlaySettingsBinding
import com.dpadtv.client.databinding.ScreenQrAddBinding
import com.dpadtv.client.databinding.ScreenServerSettingsBinding
import com.dpadtv.client.util.ImageLoader
import com.dpadtv.client.util.PlaybackCache
import com.dpadtv.client.util.QrAddServer

class SettingsDialogs(private val host: MainActivity) {

    /** 输入框：值必须在首次布局完成后再写（EditText 宽度为 0 时会算错滚动偏移） */
    private fun setupField(field: EditText, value: String = "") {
        if (value.isNotEmpty()) {
            field.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View, left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                ) {
                    v.removeOnLayoutChangeListener(this)
                    (v as EditText).setText(value)
                    v.setSelection(value.length)
                    v.scrollTo(0, 0)
                }
            })
        }
        // 输入框聚焦时主动弹软键盘（原来 field() 里的 applyFocusStyle 附带的行为）
        field.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                v.postDelayed({
                    (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.showSoftInput(v, 0)
                }, 120)
            }
        }
    }

    /** 纯文字列表：行从 item_text_row.xml 填充，替代已移除的 simpleAdapter/bindList */
    private fun bindTextList(
        listView: ListView,
        items: List<CharSequence>,
        onItem: (Int) -> Unit,
    ) {
        listView.adapter = object : BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(position: Int): Any = items[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView?.tag as? ItemTextRowBinding)
                    ?: ItemTextRowBinding.inflate(host.layoutInflater, parent, false).also {
                        it.root.tag = it
                    }
                row.textRow.text = items[position]
                row.textRow.setOnClickListener { onItem(position) }
                return row.root
            }
        }
        listView.setOnItemClickListener { _, _, position, _ -> onItem(position) }
    }

    /** 首页顶部按钮排序：移动靠方向键连续挪，OK 才写回；隐藏 / 恢复默认即时写回 */
    internal fun showHomeBarSettings() = host.run {
        currentScreen = "homebar"
        val order = HomeBar.merge(prefs.homeBarOrder())
        val hidden = prefs.homeBarHidden().toMutableSet()
        var moving: Int? = null

        val binding = ScreenHomeBarSettingsBinding.inflate(layoutInflater)
        binding.topBackButton.setOnClickListener { showSetup() }
        val hintView = binding.hintText.root
        hintView.text = getString(R.string.homebar_hint)
        val listView = binding.homeBarList

        fun persist() {
            prefs.saveHomeBarOrder(order)
            prefs.saveHomeBarHidden(hidden)
        }

        // onItem 里要回调 render，render 里又要用 onItem，用 lateinit 解开这个环
        lateinit var onItem: (Int) -> Unit

        /** 重绘列表；focusRow 不为空时把焦点和选中行一起带到那一行 */
        fun render(focusRow: Int? = null) {
            bindTextList(listView, order.mapIndexed { i, id ->
                val label = HomeBar.label(id, this)
                val shown = if (moving == i) getString(R.string.name_moving, label) else label
                val hiddenMark = if (hidden.contains(id)) getString(R.string.hidden_mark) else ""
                getString(R.string.homebar_row, i + 1, shown, hiddenMark)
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
                                toast(getString(R.string.already_first))
                            }
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (cur < order.size - 1) {
                                val tmp = order[cur]; order[cur] = order[cur + 1]; order[cur + 1] = tmp
                                moving = cur + 1
                                render(cur + 1)
                            } else {
                                toast(getString(R.string.already_last))
                            }
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            moving = null
                            persist()
                            hintView.text = getString(R.string.homebar_hint)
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
                hintView.text = getString(R.string.homebar_hint)
                render(cur)
            } else {
                val id = order[idx]
                val isHidden = hidden.contains(id)
                AlertDialog.Builder(this)
                    .setTitle(HomeBar.label(id, this) + if (isHidden) getString(R.string.hidden_suffix) else "")
                    .setItems(
                        arrayOf(
                            getString(R.string.move),
                            if (isHidden) getString(R.string.show) else getString(R.string.hide),
                            getString(R.string.reset_order)
                        ),
                    ) { _, which ->
                        when (which) {
                            0 -> {
                                moving = idx
                                hintView.text = getString(R.string.move_hint)
                                render(idx)
                            }

                            1 -> {
                                if (isHidden) {
                                    hidden.remove(id)
                                } else if (order.size - hidden.size <= 1) {
                                    toast(getString(R.string.keep_one_button))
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
                    .setNegativeButton(getString(R.string.cancel), null)
                    .show()
            }
        }
        render()
        setScreen(binding.root)
    }

    /**
     * 自定义豆瓣推荐栏目：栏目名 + 电影/剧集 + 豆瓣标签，按列表顺序在首页顶部展示。
     * 留空即沿用内置分类；编辑走 inputPage / 弹窗，与其它设置页同一套交互。
     */
    internal fun showDoubanCategorySettings(): Unit = host.run {
        currentScreen = "doubancategories"
        val categories = prefs.doubanCategories()
        val binding = ScreenDoubanCategoriesBinding.inflate(layoutInflater)
        binding.topBackButton.setOnClickListener { showSetup() }
        binding.hintText.root.text = getString(R.string.douban_categories_hint)
        val listView = binding.doubanCategoryList

        // render 与行点击互相引用，用 lateinit 解开这个环（同首页按钮排序页）
        lateinit var render: (Int?) -> Unit

        fun persistAndRender(focusRow: Int? = null) {
            prefs.saveDoubanCategories(categories)
            // 保存时已归一化（限长/去空），本地列表同步成落盘的样子
            val saved = prefs.doubanCategories()
            categories.clear()
            categories.addAll(saved)
            render(focusRow)
        }

        fun typeLabel(type: String) =
            if (type == "tv") getString(R.string.tv) else getString(R.string.movie)

        fun editCategory(idx: Int) {
            val category = categories[idx]
            AlertDialog.Builder(this)
                .setTitle(category.name)
                .setItems(
                    arrayOf(
                        getString(R.string.douban_category_edit_name),
                        getString(R.string.douban_category_edit_tag),
                        getString(R.string.douban_category_switch_type, typeLabel(category.type)),
                        getString(R.string.douban_category_move_up),
                        getString(R.string.douban_category_move_down),
                        getString(R.string.delete),
                    ),
                ) { _, which ->
                    when (which) {
                        0 -> inputPage(
                            getString(R.string.douban_category_name),
                            getString(R.string.douban_category_name_hint),
                            category.name,
                            backTo = { showDoubanCategorySettings() },
                        ) { name ->
                            if (name.isEmpty()) {
                                toast(getString(R.string.douban_category_name_empty))
                                showDoubanCategorySettings()
                            } else {
                                categories[idx] = category.copy(name = name)
                                prefs.saveDoubanCategories(categories)
                                showDoubanCategorySettings()
                            }
                        }

                        1 -> inputPage(
                            getString(R.string.douban_category_tag),
                            getString(R.string.douban_category_tag_hint),
                            category.tag,
                            backTo = { showDoubanCategorySettings() },
                        ) { tag ->
                            if (tag.isEmpty()) {
                                toast(getString(R.string.douban_category_tag_empty))
                                showDoubanCategorySettings()
                            } else {
                                categories[idx] = category.copy(tag = tag)
                                prefs.saveDoubanCategories(categories)
                                showDoubanCategorySettings()
                            }
                        }

                        2 -> {
                            categories[idx] =
                                category.copy(type = if (category.type == "tv") "movie" else "tv")
                            persistAndRender(idx)
                        }

                        3 -> if (idx == 0) {
                            toast(getString(R.string.already_first))
                        } else {
                            val tmp = categories[idx]
                            categories[idx] = categories[idx - 1]
                            categories[idx - 1] = tmp
                            persistAndRender(idx - 1)
                        }

                        4 -> if (idx == categories.size - 1) {
                            toast(getString(R.string.already_last))
                        } else {
                            val tmp = categories[idx]
                            categories[idx] = categories[idx + 1]
                            categories[idx + 1] = tmp
                            persistAndRender(idx + 1)
                        }

                        else -> {
                            categories.removeAt(idx)
                            persistAndRender(idx.coerceAtMost(categories.size - 1).coerceAtLeast(0))
                        }
                    }
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
        }

        fun addCategory() {
            if (categories.size >= DoubanCategories.MAX_CATEGORIES) {
                toast(getString(R.string.douban_categories_full))
                return
            }
            // 名称 → 标签 → 类型，三步填完才落盘，中途返回不留半成品
            inputPage(
                getString(R.string.douban_category_name),
                getString(R.string.douban_category_name_hint),
                backTo = { showDoubanCategorySettings() },
            ) { name ->
                if (name.isEmpty()) {
                    toast(getString(R.string.douban_category_name_empty))
                    showDoubanCategorySettings()
                    return@inputPage
                }
                inputPage(
                    getString(R.string.douban_category_tag),
                    getString(R.string.douban_category_tag_hint),
                    backTo = { showDoubanCategorySettings() },
                ) { tag ->
                    if (tag.isEmpty()) {
                        toast(getString(R.string.douban_category_tag_empty))
                        showDoubanCategorySettings()
                        return@inputPage
                    }
                    chooseOption(
                        getString(R.string.douban_category_type),
                        listOf(getString(R.string.movie), getString(R.string.tv)),
                        0,
                    ) { which ->
                        categories.add(
                            DoubanCategory(
                                id = "cat-" + System.currentTimeMillis(),
                                name = name,
                                type = if (which == 1) "tv" else "movie",
                                tag = tag,
                            )
                        )
                        prefs.saveDoubanCategories(categories)
                        showDoubanCategorySettings()
                    }
                }
            }
        }

        fun clearCategories() {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.douban_categories_clear_title))
                .setMessage(getString(R.string.douban_categories_clear_msg))
                .setPositiveButton(getString(R.string.clear)) { _, _ ->
                    categories.clear()
                    persistAndRender(0)
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .show()
        }

        render = { focusRow ->
            val rows = ArrayList<String>()
            if (categories.isEmpty()) rows.add(getString(R.string.douban_categories_empty))
            categories.forEachIndexed { i, c ->
                rows.add(
                    getString(
                        R.string.douban_category_row,
                        i + 1, c.name, typeLabel(c.type), c.tag
                    )
                )
            }
            if (categories.size < DoubanCategories.MAX_CATEGORIES) {
                rows.add(getString(R.string.douban_category_add))
            }
            if (categories.isNotEmpty()) rows.add(getString(R.string.douban_categories_clear))
            bindTextList(listView, rows) { idx ->
                // 空列表时第一行是说明文字，后面才是添加行
                val categoryIdx = idx - if (categories.isEmpty()) 1 else 0
                when {
                    categoryIdx in categories.indices -> editCategory(categoryIdx)
                    categoryIdx == categories.size &&
                            categories.size < DoubanCategories.MAX_CATEGORIES -> addCategory()

                    categories.isNotEmpty() -> clearCategories()
                    else -> addCategory()
                }
            }
            if (focusRow != null) {
                listView.post {
                    listView.requestFocus()
                    if (focusRow in 0 until listView.count) listView.setSelection(focusRow)
                }
            }
        }
        render(null)
        setScreen(binding.root)
    }

    @OptIn(UnstableApi::class)
    internal fun showClearCache() = host.run {
        val imgs = if (imageLoaderInitialized()) imageLoader.cacheSize() else 0
        val hist = prefs.history().size
        val search = prefs.searchHistory().size
        val progress = prefs.progressCount()
        val diskMb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        val diskText = String.format(java.util.Locale.US, "%.1f MB", diskMb)
        val msg = getString(R.string.cache_msg_1, imgs, hist, search) +
                getString(R.string.cache_msg_2, progress, diskText)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.clear_cache))
            .setMessage(msg)
            .setPositiveButton(getString(R.string.clear_cache_action)) { _, _ ->
                val n = imageLoader.clearCache()
                prefs.clearHistory()
                prefs.clearSearchHistory()
                prefs.clearAllProgress()
                syncTvHome()
                toast(getString(R.string.cache_cleared, n, hist, search, progress))
                showSetup()
            }
            .setNegativeButton(getString(R.string.cancel), null)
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
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    /** 播放设置：每项一行，右侧直接显示当前值，点开即选 */
    @OptIn(UnstableApi::class)
    internal fun showPlaySettings(): Unit = host.run {
        currentScreen = "playsettings"

        fun decodeLabel(): String = when (prefs.decodeMode) {
            1 -> getString(R.string.force_soft_decode)
            2 -> getString(R.string.force_hard_decode)
            else -> getString(R.string.auto)
        }

        fun cacheLabel(): String = when (prefs.cacheLimitMb) {
            512 -> getString(R.string.cache_512mb)
            1024 -> getString(R.string.cache_1gb)
            4096 -> getString(R.string.cache_4gb)
            else -> getString(R.string.cache_2gb)
        }

        val binding = ScreenPlaySettingsBinding.inflate(layoutInflater)
        binding.topBackButton.setOnClickListener { showSetup() }
        binding.hintText.root.text = getString(R.string.play_settings_hint)

        binding.seekStepRow.rowTitle.text = getString(R.string.seek_step)
        binding.seekStepRow.rowValue.text = getString(R.string.seconds_value, prefs.seekStepSeconds)
        binding.seekStepRow.root.setOnClickListener {
            chooseOption(
                getString(R.string.seek_step),
                listOf(getString(R.string.sec_10), getString(R.string.sec_15), getString(R.string.sec_30)),
                listOf(10, 15, 30).indexOf(prefs.seekStepSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.seekStepSeconds = listOf(10, 15, 30)[i]
                showPlaySettings()
            }
        }

        binding.autoNextRow.rowTitle.text = getString(R.string.auto_next)
        binding.autoNextRow.rowValue.text = if (prefs.autoNext) getString(R.string.on) else getString(R.string.off)
        binding.autoNextRow.root.setOnClickListener {
            chooseOption(
                getString(R.string.auto_next),
                listOf(getString(R.string.on), getString(R.string.off)),
                if (prefs.autoNext) 0 else 1
            ) { i ->
                prefs.autoNext = (i == 0)
                showPlaySettings()
            }
        }

        binding.rememberProgressRow.rowTitle.text = getString(R.string.remember_progress)
        binding.rememberProgressRow.rowValue.text =
            if (prefs.resumeEnabled) getString(R.string.on) else getString(R.string.off)
        binding.rememberProgressRow.root.setOnClickListener {
            chooseOption(
                getString(R.string.remember_progress),
                listOf(getString(R.string.on), getString(R.string.off)),
                if (prefs.resumeEnabled) 0 else 1
            ) { i ->
                prefs.resumeEnabled = (i == 0)
                showPlaySettings()
            }
        }

        binding.resumePositionRow.rowTitle.text = getString(R.string.resume_position)
        binding.resumePositionRow.rowValue.text = getString(R.string.over_seconds, prefs.resumeThresholdSeconds)
        binding.resumePositionRow.root.setOnClickListener {
            chooseOption(
                getString(R.string.resume_position),
                listOf(getString(R.string.over_5_seconds), getString(R.string.over_30_seconds), getString(R.string.over_60_seconds)),
                listOf(5, 30, 60).indexOf(prefs.resumeThresholdSeconds).coerceAtLeast(0),
            ) { i ->
                prefs.resumeThresholdSeconds = listOf(5, 30, 60)[i]
                showPlaySettings()
            }
        }

        binding.decodeModeRow.rowTitle.text = getString(R.string.decode_mode)
        binding.decodeModeRow.rowValue.text = decodeLabel()
        binding.decodeModeRow.root.setOnClickListener {
            chooseOption(
                getString(R.string.decode_mode_hint_settings),
                listOf(getString(R.string.auto), getString(R.string.force_soft_decode), getString(R.string.force_hard_decode)),
                prefs.decodeMode.coerceIn(0, 2),
            ) { i ->
                prefs.decodeMode = i
                showPlaySettings()
            }
        }

        binding.cacheLimitRow.rowTitle.text = getString(R.string.cache_limit)
        binding.cacheLimitRow.rowValue.text = cacheLabel()
        binding.cacheLimitRow.root.setOnClickListener {
            val options = listOf(512, 1024, 2048, 4096)
            chooseOption(
                getString(R.string.cache_limit),
                listOf(
                    getString(R.string.cache_512mb),
                    getString(R.string.cache_1gb),
                    getString(R.string.cache_2gb),
                    getString(R.string.cache_4gb)
                ),
                options.indexOf(prefs.cacheLimitMb).coerceAtLeast(2),
            ) { i ->
                prefs.cacheLimitMb = options[i]
                PlaybackCache.recreate(this)
                toast(
                    getString(
                        R.string.cache_limit_set, listOf(
                            getString(R.string.cache_512mb),
                            getString(R.string.cache_1gb),
                            getString(R.string.cache_2gb),
                            getString(R.string.cache_4gb),
                        )[i]
                    )
                )
                showPlaySettings()
            }
        }

        binding.backSettingsButton.setOnClickListener { showSetup() }
        setScreen(binding.root)
    }


    /** 设置页右侧的「当前值」摘要：一行字说清现在是什么状态，省得点进去才知道 */
    internal fun playSettingsSummary(): String = host.run {
        val decode = when (prefs.decodeMode) {
            1 -> getString(R.string.soft_decode)
            2 -> getString(R.string.hard_decode)
            else -> getString(R.string.auto_decode)
        }
        return (if (prefs.autoNext) getString(R.string.continuous_play) else getString(R.string.single_episode)) + " · " + decode +
                " · " + prefs.seekStepSeconds + getString(R.string.seconds_suffix)
    }


    @OptIn(UnstableApi::class)
    internal fun cacheSummary(): String = host.run {
        val mb = PlaybackCache.sizeBytes(this) / 1024.0 / 1024.0
        return String.format(java.util.Locale.US, "%.0f MB", mb)
    }


    /** 服务器设置：只负责地址与密码，其他入口都在设置摘要页 */
    internal fun showServerSettings() = host.run {
        currentScreen = "serversettings"
        val binding = ScreenServerSettingsBinding.inflate(layoutInflater)

        // 首次启动时没有「上一页」可回：直接退出应用，而不是原地重绘同一个页面
        val backFromServer: () -> Unit = {
            if (prefs.serverUrl.isEmpty()) finish() else showSetup()
        }
        binding.topBackButton.setOnClickListener { backFromServer() }
        binding.hintText.root.text = getString(R.string.server_settings_hint)
        binding.urlLabel.root.text = getString(R.string.server_address)
        binding.pwdLabel.root.text = getString(R.string.access_password)

        val urlField = binding.urlField.root
        val pwdField = binding.passwordField.root
        urlField.hint = getString(R.string.server_url_hint)
        pwdField.hint = getString(R.string.password_hint)
        pwdField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setupField(urlField, prefs.serverUrl.ifEmpty { BuildConfig.DEFAULT_URL })
        setupField(pwdField, prefs.password)

        binding.statusLine.text =
            if (prefs.serverUrl.isEmpty()) getString(R.string.not_connected) else getString(R.string.last_connected_prefix) + prefs.serverUrl

        binding.connectButton.setOnClickListener {
            val url = urlField.text.toString().trim()
            val pwd = pwdField.text.toString()
            if (url.isEmpty()) {
                toast(getString(R.string.enter_server_address))
                return@setOnClickListener
            }
            api = Api(url, this)
            api.restoreCookie(prefs.cookie)
            imageLoader = ImageLoader(api)
            runApi(getString(R.string.connecting), {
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
                toast(if (verified) getString(R.string.connected_version, st.version) else getString(R.string.connected_not_verified))
                seedFromServer(st)
                showSetup()
            })
        }
        binding.backButton.setOnClickListener {
            // 改了没提交也要存下来，避免白填
            if (urlField.text.toString().trim().isNotEmpty()) {
                prefs.serverUrl = urlField.text.toString().trim()
            }
            if (pwdField.text.toString().isNotEmpty()) {
                prefs.password = pwdField.text.toString()
            }
            showSetup()
        }

        setScreen(binding.root)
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

        val binding = ScreenQrAddBinding.inflate(layoutInflater)
        // 返回时一定要把局域网服务停掉，否则端口一直被占着，下次进来会启动失败
        binding.topBackButton.setOnClickListener {
            qrServer?.stop()
            qrServer = null
            showSources()
        }
        binding.hintText.root.text =
            if (qrServer == null) getString(R.string.qr_server_failed) else getString(R.string.qr_hint)

        if (qrServer != null) {
            binding.qrBox.visibility = View.VISIBLE
            val sizePx = (240f * resources.displayMetrics.density).toInt()
            val bmp = runCatching {
                val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
                    url, com.google.zxing.BarcodeFormat.QR_CODE, sizePx, sizePx,
                )
                createBitmap(sizePx, sizePx).also { b ->
                    for (x in 0 until sizePx) {
                        for (y in 0 until sizePx) {
                            b[x, y] = if (matrix.get(x, y)) getColor(R.color.on_accent) else getColor(R.color.white)
                        }
                    }
                }
            }.getOrNull()
            if (bmp != null) binding.qrImage.setImageBitmap(bmp)
            binding.qrUrl.text = url
        }

        setScreen(binding.root)
    }

    internal fun addLiveDialog() = host.run {
        val binding = DialogAddLiveBinding.inflate(layoutInflater)
        binding.hintText.root.text = getString(R.string.live_source_hint)
        val nameField = binding.nameField.root
        val urlField = binding.urlField.root
        setupField(nameField)
        setupField(urlField)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.add_live_source))
            .setView(binding.root)
            .setPositiveButton(getString(R.string.add)) { _, _ ->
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
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }


    /** 直播源删除：列出已添加的 M3U 订阅，选一个确认后删掉 */
    internal fun removeLiveSourceDialog(): Unit = host.run {
        val sources = prefs.liveSources()
        if (sources.isEmpty()) {
            toast(getString(R.string.no_live_sources))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_live_source))
            .setItems(sources.map { it.label }.toTypedArray()) { _, which ->
                confirmRemoveLiveSource(sources[which].url)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }


    internal fun confirmRemoveLiveSource(url: String) = host.run {
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.confirm_delete_live_source))
            .setMessage(url)
            .setPositiveButton(getString(R.string.delete)) { _, _ ->
                val left = prefs.liveUrls().filter { it != url }
                prefs.saveLiveUrls(left)
                if (prefs.activeLiveUrl == url) prefs.activeLiveUrl = left.firstOrNull().orEmpty()
                resetLiveFilters()
                toast(if (left.isEmpty()) getString(R.string.deleted_no_live_sources) else getString(R.string.deleted))
                if (left.isEmpty()) addLiveDialog() else showLive()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        // 遥控器上 AlertDialog 的按钮默认没有焦点，不主动 requestFocus 的话按 OK 毫无反应，
        // 必须先按一次方向键才能选中 —— 删除这种确认框尤其容易被当成「删不掉」
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

}
