package com.paopao.play.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewAreaPlanTest {
    private val hints = listOf(803 to 1251, 1622 to 1251, 2450 to 1251)

    @Test
    fun declaresEveryPaneSizeOnTheLargestCanvas() {
        val plan = ViewAreaPlan.build(hints, 803, 1251)!!
        assertEquals(2450, plan.frameWidth)
        assertEquals(1251, plan.frameHeight)
        assertEquals(hints, plan.areas)
        assertEquals(0, plan.current)
    }

    @Test
    fun nearlyEqualSizesShareTheSmallerArea() {
        val plan = ViewAreaPlan.build(hints + (810 to 1251), 1622, 1251)!!
        assertEquals(3, plan.areas.size)
        assertEquals(803 to 1251, plan.areas[0])
        assertEquals(1, plan.current)
        assertEquals(0, ViewAreaPlan.match(plan.areas, 810, 1251))
    }

    @Test
    fun anUnknownSizeHasNoArea() {
        val plan = ViewAreaPlan.build(hints, 803, 1251)!!
        assertEquals(-1, ViewAreaPlan.match(plan.areas, 1200, 1251))
        assertEquals(-1, ViewAreaPlan.match(plan.areas, 790, 1251))
    }

    @Test
    fun withoutHintsThereIsASingleArea() {
        assertNull(ViewAreaPlan.build(emptyList(), 803, 1251))
    }
}
