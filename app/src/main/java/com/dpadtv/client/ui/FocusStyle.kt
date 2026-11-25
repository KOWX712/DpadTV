package com.dpadtv.client.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.View
import android.widget.TextView

/* 全站焦点/文字颜色别名：从 MainActivity 抽出来后各处（ui/screens）共用一份 */

const val ACCENT = Ui.ACCENT
const val BRIGHT = Ui.BRIGHT
const val INK = Ui.ON_ACCENT
const val TEXT_COLOR = Ui.TEXT
const val PANEL = Ui.SURFACE_HI
const val BRIGHTER_TEXT = 0xFFCBD5E1.toInt()

/** 首页当前选中的分类页签的 tag，按返回时据此还原焦点 */
const val TAG_ACTIVE_TAB = "navTabActive"

/**
 * 给任意可聚焦控件装上焦点视觉。
 *
 * 关键点（踩过坑）：海报格子整块被 ImageView 占满，如果只改 background，
 * 焦点色会被图片盖住 —— 真机上看起来就是「焦点还是黑的」。
 * 所以额外用 **foreground** 画一圈亮色描边，它画在内容之上，
 * 图片加载成功、失败、纯色占位都能看见焦点。
 *
 * 另外用 InsetDrawable 内缩 3dp，让相邻按钮/行之间天然有缝，
 * 不会因为 LinearLayout 没设 margin 而连成一片。
 *
 * @param textView 需要跟着变色的文字（控件本身就是文字时传它自己）
 * @param focusedBg 聚焦时的填充色（主按钮本身就是蓝色，需要更亮一档才看得出变化）
 */
fun Context.applyFocusStyle(
    view: View,
    normalBg: Int,
    textView: TextView? = null,
    normalText: Int = TEXT_COLOR,
    focusedBg: Int = ACCENT,
    onFocusChanged: ((Boolean) -> Unit)? = null,
    focusScale: Float = 1.03f,
    inset: Int = 3,
    focusedOutline: Int = ACCENT,
    radiusDp: Int = Ui.R_BTN,
) {
    val normal = InsetDrawable(
        GradientDrawable().apply {
            setColor(normalBg)
            cornerRadius = dp(radiusDp).toFloat()
        },
        dp(inset),
    )
    // 焦点态 = 原填充 + 2dp 亮色描边。描边放在背景里而不是 foreground：
    // 实测 Button 上 foreground 不渲染（放大截图里 5 个按钮完全一样），
    // 画进背景则一定能画出来，卡片和按钮也就能共用同一套样式。
    //
    // 描边从早期的 5dp 收到 2dp：5dp 在 1080p 电视上像一圈「相框」，
    // 反而盖住了控件本身的边界；2dp 足够在 3 米外看清，也更接近成品应用的手感。
    val focused = InsetDrawable(
        GradientDrawable().apply {
            setColor(normalBg)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(2), focusedOutline)
        },
        dp(inset),
    )

    // View.setBackground() 会用背景 drawable 的 padding 覆盖控件自身的 padding！
    // InsetDrawable 会报告 inset 的 padding，于是我们设的 16dp 内边距被无声吃掉，
    // 文字直接顶到边框（真机上表现为「左边距没了、开头几个字符被裁」）。
    // 所以先把原始 padding 存下来，每次换背景后立刻还回去。
    val padLeft = view.paddingLeft
    val padTop = view.paddingTop
    val padRight = view.paddingRight
    val padBottom = view.paddingBottom

    fun render(focusedNow: Boolean) {
        // 焦点只用亮色外框表示：不改填充、不反转文字颜色。
        // （早期用蓝底+深色字，深色主题下反而显得脏；白框在深色背景上已经足够醒目）
        view.background = if (focusedNow) focused else normal
        view.setPadding(padLeft, padTop, padRight, padBottom)
        val s = if (focusedNow) focusScale else 1f
        view.scaleX = s
        view.scaleY = s
    }

    // 立刻按当前状态渲染一次：Adapter 复用时控件可能本来就是聚焦的，
    // 只挂监听不会触发，焦点框就会丢
    render(view.isFocused)
    view.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
        render(hasFocus)
        // 额外回调（例如输入框聚焦时弹软键盘）必须走这里，
        // 否则会被这里 setOnFocusChangeListener 覆盖掉
        onFocusChanged?.invoke(hasFocus)
    }
}
