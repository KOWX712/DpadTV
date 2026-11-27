package com.dpadtv.client.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.dpadtv.client.MainActivity
import com.dpadtv.client.data.Prefs

/**
 * 开机自动打开 App：只拉起自己的 Activity，不接管系统 Launcher。
 * 是否生效由设置页的「开机自动启动」开关控制，默认关闭。
 *
 * Android 10+ 会拦截后台发起的 Activity 启动。设备授予 SYSTEM_ALERT_WINDOW
 * 后，系统才允许开机广播里直接拉起 Activity。
 */
class BootLaunchReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs(context).launchOnBoot) return

        val launch = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(launch) }
            .onFailure { Log.e(TAG, "startActivity failed", it) }
    }

    private companion object {
        const val TAG = "BootLaunchReceiver"
    }
}
