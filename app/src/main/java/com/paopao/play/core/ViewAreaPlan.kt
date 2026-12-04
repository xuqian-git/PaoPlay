package com.paopao.play.core

/**
 * 跑跑的分区只有几种固定尺寸。连接时把它们都声明成 CarPlay 的画面区域，画布取最大的那块，
 * 每个区域都贴左上角；之后分区改大小只让 iPhone 换区域（不重连、不黑屏），PaoPlay 只露出左上角那一块。
 */
internal object ViewAreaPlan {
    /** 分区尺寸和区域差在这个像素以内算同一档：区域取小的，多出来的几像素是黑边。 */
    const val TOLERANCE_PX = 16

    data class Plan(
        /** 画布在分区里铺开的像素尺寸（所有区域的外接框）。 */
        val frameWidth: Int,
        val frameHeight: Int,
        /** 每个区域的像素尺寸（未乘清晰度），都从左上角开始。 */
        val areas: List<Pair<Int, Int>>,
        val current: Int,
    )

    /** 没有可声明的其它尺寸时返回 null，按单个区域连接。 */
    fun build(hints: List<Pair<Int, Int>>, width: Int, height: Int): Plan? {
        if (width <= 0 || height <= 0) return null
        val merged = ArrayList<Pair<Int, Int>>()
        for (size in (hints + (width to height)).sortedBy { it.first.toLong() * it.second }) {
            val index = merged.indexOfFirst { close(it, size) }
            if (index < 0) {
                merged += size
            } else {
                val kept = merged[index]
                merged[index] = minOf(kept.first, size.first) to minOf(kept.second, size.second)
            }
        }
        if (merged.size < 2) return null
        val current = match(merged, width, height)
        if (current < 0) return null
        return Plan(merged.maxOf { it.first }, merged.maxOf { it.second }, merged, current)
    }

    /** 当前分区尺寸能用哪个区域：区域不比分区大（差两三个像素的取整误差除外），也不比分区小太多。 */
    fun match(areas: List<Pair<Int, Int>>, width: Int, height: Int): Int = areas.indexOfFirst { (w, h) ->
        width - w in -2..TOLERANCE_PX && height - h in -2..TOLERANCE_PX
    }

    private fun close(a: Pair<Int, Int>, b: Pair<Int, Int>) =
        kotlin.math.abs(a.first - b.first) <= TOLERANCE_PX && kotlin.math.abs(a.second - b.second) <= TOLERANCE_PX
}
