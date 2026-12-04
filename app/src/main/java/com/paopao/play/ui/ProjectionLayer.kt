package com.paopao.play.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import com.paopao.play.core.CarPlaySession
import com.shilapi.xcertplay.media.CarPlayVideoLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * CarPlay 画面层：一块 SurfaceView，解码器直接往上画，窗口里不叠任何东西。
 * 只有一个区域时画布按比例缩进来、居中留黑边；在跑跑分区里声明了多个区域时画布贴左上角，
 * 改分区大小只换区域。尺寸稳定 500ms 后才通知外面（换区域或重连）。
 */
@SuppressLint("ViewConstructor")
class ProjectionLayer(
    context: Context,
    private val onSizeSettled: (Int, Int) -> Unit,
    private val onSettingsGesture: () -> Unit,
) : FrameLayout(context) {
    private val surfaceView = SurfaceView(context)
    private val settle = Runnable { if (width > 0 && height > 0) onSizeSettled(width, height) }
    private var gestureActive = false
    private var gestureStartY = 0f
    private var gestureStartX = 0f

    init {
        setBackgroundColor(Color.BLACK)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = CarPlaySession.attachMain(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = CarPlaySession.detachMain(holder.surface)
        })
        addView(surfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /** 画布尺寸变了（新的连接）时重新摆放 SurfaceView。 */
    fun relayoutVideo() = requestLayout()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        removeCallbacks(settle)
        postDelayed(settle, if (oldw == 0 && oldh == 0) 0L else 500L)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        val state = CarPlaySession.state
        if (state.frameWidth > 0 && state.frameHeight > 0) {
            // 多区域：整块画布 1:1 贴左上角，iPhone 只在当前分区那块区域里画，超出分区的部分被裁掉。
            surfaceView.measure(MeasureSpec.makeMeasureSpec(state.frameWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(state.frameHeight, MeasureSpec.EXACTLY))
            surfaceView.layout(0, 0, state.frameWidth, state.frameHeight)
            return
        }
        val fit = CarPlayVideoLayout.fit(CarPlaySession.canvasWidth, CarPlaySession.canvasHeight, w, h)
        val l = fit.left.roundToInt()
        val t = fit.top.roundToInt()
        val r = (fit.left + fit.width).roundToInt()
        val b = (fit.top + fit.height).roundToInt()
        surfaceView.measure(MeasureSpec.makeMeasureSpec(r - l, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(b - t, MeasureSpec.EXACTLY))
        surfaceView.layout(l, t, r, b)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 三指下滑打开设置（全屏单独使用时的入口；在跑跑分区里由分区菜单进设置）。
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> gestureActive = false
            MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount == 3) {
                gestureActive = true
                gestureStartX = centroid(event, true)
                gestureStartY = centroid(event, false)
                CarPlaySession.releaseTouches()
                return true
            }
        }
        if (gestureActive) {
            if (event.actionMasked == MotionEvent.ACTION_MOVE && event.pointerCount == 3) {
                val dy = centroid(event, false) - gestureStartY
                val dx = abs(centroid(event, true) - gestureStartX)
                if (dy > 72 * resources.displayMetrics.density && dy > dx * 1.15f) {
                    gestureActive = false
                    onSettingsGesture()
                }
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                gestureActive = false
            }
            return true
        }
        CarPlaySession.touch(event, width, height)
        return true
    }

    private fun centroid(event: MotionEvent, horizontal: Boolean): Float {
        var total = 0f
        for (i in 0 until event.pointerCount) total += if (horizontal) event.getX(i) else event.getY(i)
        return total / event.pointerCount
    }
}
