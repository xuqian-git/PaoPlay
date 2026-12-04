package com.paopao.play.core

import android.content.Context
import android.util.Log

/**
 * PaoPlay 跑在哪：原车系统不让随便装应用，正常情况下它装在跑跑桌面的容器里，开在某个分区。
 * 容器里 APK 和数据实际落在跑跑自己的 `blackbox/` 下面；数据目录可能被容器改写成普通路径，
 * 所以几处路径都看，再加上跑跑发来的仪表投屏通知兜底。
 */
object HostEnvironment {
    @Volatile private var cached: Boolean? = null

    /** 是否运行在跑跑的容器里：仪表屏要听跑跑的安排，不能自己申请悬浮窗。 */
    fun inContainer(context: Context): Boolean = cached ?: detect(context).also { cached = it }

    /** 收到跑跑的仪表投屏通知，说明一定在容器里。 */
    fun markContainer() {
        cached = true
    }

    private fun detect(context: Context): Boolean {
        val info = context.applicationInfo
        val paths = listOf(
            info.sourceDir, info.publicSourceDir, info.nativeLibraryDir, info.dataDir,
            context.filesDir.absolutePath,
        )
        // 主线容器目录叫 blackbox，通用版 PaoBox 叫 paobox。
        val hit = paths.any { it?.contains("/blackbox/") == true || it?.contains("/paobox/") == true }
        Log.i("PaoPlay", "container=$hit paths=$paths")
        return hit
    }
}
