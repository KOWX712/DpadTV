package com.dpadtv.client.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.toColorInt
import com.dpadtv.client.MainActivity
import com.dpadtv.client.R

/** dp 转像素。Ui.dp 的短别名，抽到 ui 包后所有控件组装共用一份。 */
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/** 横向工具栏放进可滚动容器：按钮再多也不会被挤出屏幕 */
fun Context.hScroll(row: View): HorizontalScrollView =
    HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        // 关键：容器自己不能抢焦点，否则焦点会停在滚动容器上，
        // 里面一排按钮一个都不高亮（真机表现为「焦点是灰的、看不出选中哪个」）
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        addView(row)
    }

/** 进界面时若没有任何元素获得焦点，主动聚焦第一个可聚焦控件。 */
fun MainActivity.focusFirstAvailable(container: View) {
    container.post {
        if (root.findFocus() != null) return@post
        firstFocusable(container)?.requestFocus()
    }
}

fun Context.firstFocusable(v: View): View? {
    if (v.visibility != View.VISIBLE) return null
    if (v.isFocusable && v !is ViewGroup) return v
    if (v is ViewGroup) {
        for (i in 0 until v.childCount) {
            firstFocusable(v.getChildAt(i))?.let { return it }
        }
    }
    return null
}

/**
 * DpadTV wordmark。刻意用文字 + 形状拼出来（不引图片资源）：
 * 任意分辨率都清晰，也不给 APK 增加体积。
 */
fun Context.brandRow(showTagline: Boolean = true): LinearLayout {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(6))
    }

    // 方块标记：播放三角
    row.addView(
        TextView(this).apply {
            text = "▶"
            textSize = 17f
            setTextColor(INK)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(ACCENT)
                cornerRadius = dp(10).toFloat()
            }
        },
    )

    // 字标：Dpad 白 + TV 高亮
    row.addView(
        TextView(this).apply {
            val text = SpannableString("DpadTV")
            text.setSpan(ForegroundColorSpan(TEXT_COLOR), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(ForegroundColorSpan(ACCENT), 4, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(StyleSpan(Typeface.BOLD), 0, 6, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setText(text)
            textSize = 23f
            setPadding(dp(10), 0, dp(12), 0)
            gravity = Gravity.CENTER_VERTICAL
        },
    )

    return row
}

fun Context.hintText(text: String): TextView =
    TextView(this).apply {
        setText(text)
        textSize = 15f
        setTextColor("#94a3b8".toColorInt())
        setPadding(0, dp(6), 0, dp(10))
    }

fun Context.field(
    hint: String,
    value: String = "",
    password: Boolean = false,
    /** 附加焦点回调：走 applyFocusStyle 的口子，避免覆盖焦点框和软键盘逻辑 */
    onFocusChanged: ((Boolean) -> Unit)? = null,
): EditText =
    NoScrollEditText(this).apply {
        // 我们的焦点框会替换掉系统输入框背景，连带丢掉它自带的内边距 ——
        // 不显式给高度和内边距的话，输入框会塌成一条细线（真机已复现）
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(52)
        )
        minHeight = dp(52)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        gravity = Gravity.CENTER_VERTICAL
        setHint(hint)
        setTextColor("#e5e7eb".toColorInt())
        setHintTextColor("#94a3b8".toColorInt())
        textSize = 18f
        setSingleLine(true)
        inputType = if (password)
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT
        // 时序坑（真机与模拟器都复现过）：首次布局前控件宽度是 0，此时 setText 会让
        // TextView 按「文字比容器宽」算出横向滚动偏移；布局撑开宽度后这个偏移不归零，
        // 表现为开头 1~2 个字符被裁掉。post{} 无效（它在布局之前执行），
        // 所以改成**等第一次布局真正完成后再写入文字**。
        if (value.isNotEmpty()) {
            addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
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
        // 输入框不放大：放大后它会比父容器宽出 46px，实测会导致聚焦状态首字符渲染异常
        applyFocusStyle(
            view = this,
            normalBg = 0xFF111827.toInt(),
            focusedBg = 0xFF1E3A5F.toInt(),
            focusScale = 1f,
            onFocusChanged = { hasFocus ->
                if (hasFocus) {
                    postDelayed({
                        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                            ?.showSoftInput(this, 0)
                    }, 120)
                }
                onFocusChanged?.invoke(hasFocus)
            },
        )
    }

fun Context.button(label: String, primary: Boolean = false, onClick: () -> Unit): Button =
    Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        isSingleLine = true
        setTextColor(if (primary) INK else TEXT_COLOR)
        // 按内容自适应宽度：固定 dp 宽度在低分辨率电视上会被挤出屏幕
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)
        ).apply { rightMargin = dp(8) }
        minWidth = dp(72)
        minimumWidth = dp(72)
        // 替换背景后按钮自带的内边距会丢，显式补上，避免文字贴边
        setPadding(dp(18), dp(8), dp(18), dp(8))
        // 去掉 Material 默认的按下抬升阴影：全站是扁平深色，阴影反而显脏
        stateListAnimator = null
        setOnClickListener { onClick() }
        applyFocusStyle(
            this,
            if (primary) ACCENT else PANEL,
            this,
            if (primary) INK else TEXT_COLOR,
            if (primary) ACCENT else PANEL,
            focusScale = 1.03f,
            inset = 3,
            focusedOutline = if (primary) BRIGHT else ACCENT,
        )
    }

/** 页面骨架：统一留白，省得每个页面各写一遍 setPadding */
fun Context.screen(padH: Int = Ui.PAD_H, padV: Int = Ui.PAD_V): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

/**
 * 二级页顶栏：返回 + 页面名 + 右侧计数。
 * 原先每个页面都在左上角挂一遍 logo —— 对用户没有信息量，还占掉一行高度。
 * 现在只有首页保留 logo，二级页统一成「返回 + 你在哪一页」。
 */
fun Context.topBar(title: String, back: (() -> Unit)? = null, tail: String = ""): LinearLayout {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, dp(12))
    }
    if (back != null) {
        row.addView(button(getString(R.string.back)) { back() })
    } else {
        row.addView(brandRow(false))
    }
    row.addView(
        TextView(this).apply {
            text = title
            textSize = if (back == null) 16f else 19f
            setTextColor(TEXT_COLOR)
            setPadding(dp(14), 0, 0, 0)
            isSingleLine = true
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    if (tail.isNotEmpty()) {
        row.addView(TextView(this).apply {
            text = tail
            textSize = 13f
            setTextColor(Ui.TEXT_FAINT)
        })
    }
    return row
}

/** 分组小标题：字号小、颜色弱，只用来分段，不跟内容抢注意力 */
fun Context.sectionLabel(text: String): TextView = TextView(this).apply {
    // 必须写 this.text：参数名 text 会遮蔽 TextView.text，
    // 直接写 text = text 会被解析成「给参数赋值」→ 'val' cannot be reassigned
    this.text = text
    textSize = 13f
    setTextColor(Ui.TEXT_FAINT)
    setPadding(0, dp(16), 0, dp(8))
}

/**
 * 分组卡片：圆角面板 + 1dp 描边，里面放若干 settingRow。
 *
 * 描边画在**前景层**（foreground），不画在背景里：行是铺满的矩形，画在背景上的描边
 * 会被行整段盖住，只从行与行之间的 1dp 缝里露出一个孤立竖点（就是之前那条「短白条」）。
 * 画在前景则永远压在子 View 之上，整圈描边稳定可见。
 *
 * 圆角交给 clipToOutline 裁，行本身用直角（radiusDp = 0）：否则行自己再画一遍圆弧，
 * 会和卡片圆弧错开 1dp，看着就是「转角虚化」。
 */
fun Context.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = Ui.bg(this@card, Ui.SURFACE, Ui.R_CARD)
    clipToOutline = true
    foreground = Ui.bg(this@card, Color.TRANSPARENT, Ui.R_CARD, 0, 1, Ui.STROKE)
}

/**
 * 卡片内的行间分隔线。
 *
 * 不要左右内缩：内缩后线两头会和卡片描边之间空出 20dp，那截被孤立的竖边
 * 在暗底上看着就像「两端各贴了一个短白条」。通到卡片边缘后是一条完整的线，
 * 和卡片边框接成 T 形，视觉上才连续。
 */
fun Context.divider(): View = View(this).apply {
    setBackgroundColor(Ui.STROKE)
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(1),
    )
}

/**
 * 设置行：左标题、右当前值、最右箭头，整行可聚焦。
 * 取代原来「一列宽度参差的按钮」——那些按钮既看不出当前值，也看不出点进去会怎样。
 */
fun Context.settingRow(
    title: String,
    value: String = "",
    onClick: () -> Unit,
): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(20), 0, dp(20), 0)
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, dp(56)
    )
    isFocusable = true
    isFocusableInTouchMode = true
    setOnClickListener { onClick() }
    addView(
        TextView(this@settingRow).apply {
            text = title
            textSize = 16f
            setTextColor(TEXT_COLOR)
            isSingleLine = true
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    if (value.isNotEmpty()) {
        addView(TextView(this@settingRow).apply {
            text = value
            textSize = 14f
            setTextColor(Ui.TEXT_DIM)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(380)
            setPadding(dp(12), 0, dp(10), 0)
        })
    }
    addView(TextView(this@settingRow).apply {
        text = "›"
        textSize = 20f
        setTextColor(Ui.TEXT_FAINT)
    })
    // 行的圆角必须和卡片一致（Ui.R_CARD）：不一样的话卡片弧和行弧错开，
    // 聚焦时外面一圈圆角、里面一圈直角，看着就是「焦点态把圆角弄没了」。
    applyFocusStyle(this, Ui.SURFACE, null, focusScale = 1f, inset = 0, radiusDp = Ui.R_CARD)
}

/** 分类页签：选中态是实心强调色，一眼能看出「现在看的是哪一类」 */
fun Context.navTab(text: String, active: Boolean, onClick: () -> Unit): TextView =
    TextView(this).apply {
        this.text = text
        textSize = 17f
        isSingleLine = true
        gravity = Gravity.CENTER
        setPadding(dp(26), 0, dp(26), 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)
        ).apply { rightMargin = dp(8) }
        setTextColor(if (active) INK else Ui.TEXT_DIM)
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        // 打上标记：首页按返回时要把焦点还给「当前选中的那个分类」，
        // 而不是永远跳回第一个页签（正看剧集却回到电影会很懵）
        if (active) tag = TAG_ACTIVE_TAB
        applyFocusStyle(
            this,
            if (active) ACCENT else Color.TRANSPARENT,
            this,
            focusScale = 1.02f,
            inset = 2,
            focusedOutline = if (active) BRIGHT else ACCENT,
        )
    }

/** 小胶囊：热门词、来源筛选这类「可选可不选」的次级操作 */
fun Context.chip(text: String, active: Boolean = false, onClick: () -> Unit): TextView =
    TextView(this).apply {
        this.text = text
        textSize = 14f
        isSingleLine = true
        gravity = Gravity.CENTER
        setPadding(dp(16), 0, dp(16), 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)
        ).apply { rightMargin = dp(8) }
        setTextColor(if (active) INK else Ui.TEXT_DIM)
        isFocusable = true
        isFocusableInTouchMode = true
        setOnClickListener { onClick() }
        applyFocusStyle(
            this,
            if (active) ACCENT else Ui.SURFACE,
            this,
            focusScale = 1.02f,
            inset = 2,
            focusedOutline = if (active) BRIGHT else ACCENT,
        )
    }

/** 海报卡的三个可变部分；用 tag 挂在根布局上，比 getChildAt 下标稳 */
class PosterHolder(
    val cell: LinearLayout,
    val img: ImageView,
    val badge: TextView,
    val title: TextView,
    val meta: TextView,
)

/**
 * 海报卡：圆角封面 + 评分角标 + 两行标题。
 * 首页、搜索结果、继续观看共用同一套，三处的观感才一致。
 * 圆角靠 clipToOutline 裁剪图片本身（给图片设背景圆角是没用的，图会盖住圆角）。
 */
fun Context.buildPoster(): PosterHolder {
    val cell = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    val frame = FrameLayout(this)
    val img = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setBackgroundColor(Ui.SURFACE_HI)
        clipToOutline = true
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(
                    0, 0, view.width, view.height, dp(Ui.R_CARD).toFloat(),
                )
            }
        }
    }
    frame.addView(
        img, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
    )
    val badge = TextView(this).apply {
        textSize = 11f
        setTextColor(INK)
        setPadding(dp(7), dp(2), dp(7), dp(3))
        background = Ui.bg(this@buildPoster, ACCENT, 6)
        visibility = View.GONE
    }
    frame.addView(
        badge, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = dp(6)
            rightMargin = dp(6)
        })
    cell.addView(
        frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(206)
        )
    )
    val title = TextView(this).apply {
        textSize = 13f
        setTextColor(TEXT_COLOR)
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(0, dp(7), 0, 0)
    }
    cell.addView(title)
    val meta = TextView(this).apply {
        textSize = 12f
        setTextColor(Ui.TEXT_FAINT)
        maxLines = 1
        setPadding(0, dp(2), 0, 0)
        visibility = View.GONE
    }
    cell.addView(meta)
    val holder = PosterHolder(cell, img, badge, title, meta)
    cell.tag = holder
    return holder
}

fun MainActivity.bindPoster(
    holder: PosterHolder,
    cover: String,
    title: String,
    meta: String = "",
    rating: String = "",
) {
    holder.title.text = title
    holder.meta.text = meta
    holder.meta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
    if (rating.isEmpty()) {
        holder.badge.visibility = View.GONE
    } else {
        holder.badge.text = getString(R.string.rating_badge, rating)
        holder.badge.visibility = View.VISIBLE
    }
    // 复用时要校验 URL，否则快速滚动会把上一张图贴到新卡片上
    holder.img.tag = cover
    holder.img.setImageBitmap(null)
    imageLoader.load(cover, dp(200), dp(300)) { bmp ->
        if (holder.img.tag == cover) holder.img.setImageBitmap(bmp)
    }
}

fun Context.posterGrid(columns: Int): GridView = newGrid().apply {
    numColumns = columns
    horizontalSpacing = dp(12)
    verticalSpacing = dp(6)
    setPadding(0, dp(4), 0, 0)
}

/** 把任意 View 裁成圆角（图片必须裁 View 本身，只给背景设圆角会被图盖住） */
fun Context.roundClip(v: View, radiusDp: Int = Ui.R_CARD) {
    v.clipToOutline = true
    v.outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp).toFloat())
        }
    }
}

/**
 * 列表选中高亮用 **状态选择器**：只有列表自己处于聚焦状态时才画描边。
 * 之前靠「失焦时把 selector 换成透明」不生效（AdapterView 会继续沿用旧的 drawable），
 * 导致「焦点在按钮上，集数行还亮着」两个框同时出现。
 */
fun Context.listSelector(): android.graphics.drawable.Drawable {
    val ring = InsetDrawable(
        GradientDrawable().apply {
            // 极淡的强调色填充 + 2dp 描边：比纯描边更容易看出「整行被选中」
            setColor(0x1A38BDF8)
            cornerRadius = dp(Ui.R_CARD).toFloat()
            setStroke(dp(2), ACCENT)
        },
        dp(2),
    )
    val empty = Color.TRANSPARENT.toDrawable()
    return android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), ring)
        addState(intArrayOf(), empty)
    }
}

fun Context.newList(dividers: Boolean = true): ListView = ListView(this).apply {
    isFocusable = true
    isFocusableInTouchMode = true
    // 行间细分割线：纯文字列表（搜索历史、按钮排序）没有分隔会糊成一片。
    // 卡片式的列表（片源管理、添加片源）每行自带底色和描边，再加线就重复了，传 false。
    if (dividers) {
        divider = Ui.STROKE.toDrawable()
        dividerHeight = dp(1)
    } else {
        divider = null
        dividerHeight = 0
    }
    // 焦点环只靠 ListView 自己的 selector 状态绘制：AbsListView.shouldShowSelector()
    // 本身就要求 hasFocus()，失焦后不会再画，**不需要**在焦点变化时替换 selector。
    // 之前那版在 OnFocusChangeListener 里调 setSelector()，而 AbsListView.setSelector()
    // 会 requestLayout() —— 焦点一进列表就整页重排一次，观感上是列表「抖一下」（实测
    // 列表顶边 284→282→284 闪一帧）。这里保持同一个 selector 实例，只在重绘时切状态。
    val ring = listSelector()
    setSelector(ring)
    setOnFocusChangeListener { v, hasFocus ->
        // 只改 drawable 的 alpha，不触发 requestLayout（setSelector 才会重排）
        ring.alpha = if (hasFocus) 255 else 0
        v.invalidate()
    }
}

fun Context.bindList(listView: ListView, items: List<CharSequence>, onItem: (Int) -> Unit) {
    listView.adapter = simpleAdapter(items, onItem)
    listView.setOnItemClickListener { _, _, position, _ -> onItem(position) }
    // 有些遥控器/模拟器的 OK 键不走 onItemClick，这里显式兜底，保证按下去一定有反应
    listView.setOnKeyListener { v, keyCode, event ->
        val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (event.action == KeyEvent.ACTION_DOWN && isOk) {
            val pos = (v as ListView).selectedItemPosition
            if (pos >= 0) {
                onItem(pos)
                true
            } else {
                false
            }
        } else {
            false
        }
    }
}

/**
 * 网格自己持有焦点（和 ListView 一致）。
 * 之前让子项获得焦点，结果方向键走的是系统焦点搜索，而屏幕外的行在 GridView 里
 * 根本还没有相应的 View，焦点找不到下一行 —— 表现为「遥控器无法向下滚动」。
 * 交给 GridView 自己处理，它知道总共有多少项，才能正常换行和滚动。
 */
fun Context.newGrid(): GridView = GridView(this).apply {
    isFocusable = true
    isFocusableInTouchMode = true
    setSelector(listSelector())
}

fun Context.simpleAdapter(items: List<CharSequence>, onItem: (Int) -> Unit): BaseAdapter {
    val ctx = this
    return object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val tv = (convertView as? TextView) ?: TextView(ctx).apply {
                textSize = 17f
                setPadding(dp(18), dp(12), dp(18), dp(12))
                isFocusable = true
                isFocusableInTouchMode = true
            }
            tv.text = items[position]
            tv.setOnClickListener { onItem(position) }
            ctx.applyFocusStyle(tv, Color.TRANSPARENT, tv)
            return tv
        }
    }
}
