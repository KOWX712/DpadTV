package com.dpadtv.client.ui

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.widget.FrameLayout

/**
 * 主界面的根容器，布局在 res/layout/activity_main.xml 里声明。
 *
 * 首页顶部按钮栏的左右键拦截放在根 View 里做，而不是 override Activity.dispatchKeyEvent：
 * ComponentActivity 继承自 androidx.core 的受限实现，直接调用 super.dispatchKeyEvent
 * 会触发 RestrictedApi（library group prefix）警告。根 View 的 super 是 ViewGroup，
 * 不受该限制，按键到达子 View 之前仍能拦住越界焦点。
 */
class RootFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** 由 MainActivity 注入拦截逻辑；返回 true 表示消费该按键。 */
    var onArrowKey: ((event: KeyEvent) -> Boolean)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return onArrowKey?.invoke(event) == true || super.dispatchKeyEvent(event)
    }
}
