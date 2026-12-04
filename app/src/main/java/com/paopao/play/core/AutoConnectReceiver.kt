package com.paopao.play.core

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.paopao.play.ui.MainActivity

/**
 * 上车自动连接（无线）：选好的那台 iPhone 蓝牙一连上就把 PaoPlay 拉起来开始连。
 * 有线由 USB 插入时系统直接拉起 MainActivity，不经过这里。
 * Android 10 起后台拉界面要有悬浮窗权限，向导里仪表屏那一步会顺带要到。
 */
class AutoConnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val prefs = PaoPrefs(context)
        if (!prefs.setupDone || !prefs.autoConnect || !prefs.linkMode.wireless || CarPlaySession.running) return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
        val address = runCatching { device.address }.getOrNull() ?: return
        if (!address.equals(prefs.phoneAddress, ignoreCase = true)) return
        Log.i("PaoPlay", "saved iPhone connected over Bluetooth; opening PaoPlay")
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(MainActivity.EXTRA_AUTO_CONNECT, true))
        }.onFailure { Log.w("PaoPlay", "auto open failed", it) }
    }
}
