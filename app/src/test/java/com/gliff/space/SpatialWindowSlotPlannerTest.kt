package com.gliff.space

import com.gliff.space.core.SpatialWindowSlotPlanner
import com.gliff.space.core.WindowSide
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SpatialWindowSlotPlannerTest {

    @Before
    fun setUp() {
        SpatialWindowSlotPlanner.resetForTesting()
    }

    @After
    fun tearDown() {
        SpatialWindowSlotPlanner.resetForTesting()
    }

    @Test
    fun storesAndPeeksRequestedWingSizeAcrossRepeatedReads() {
        SpatialWindowSlotPlanner.setRequestedSize(WindowSide.LEFT, 1920f, 800f)
        val first = SpatialWindowSlotPlanner.peekRequestedSize(WindowSide.LEFT)
        val second = SpatialWindowSlotPlanner.peekRequestedSize(WindowSide.LEFT)
        assertEquals(1920f, first?.widthDp ?: 0f, 0.01f)
        assertEquals(800f, first?.heightDp ?: 0f, 0.01f)
        assertEquals(first, second)
        assertNull(SpatialWindowSlotPlanner.peekRequestedSize(WindowSide.RIGHT))
    }

    @Test
    fun tracksLeftAndRightOpenStateAndNotifiesListenersOnChanges() {
        var notifications = 0
        val listener: () -> Unit = { notifications += 1 }
        SpatialWindowSlotPlanner.addListener(listener)

        assertFalse(SpatialWindowSlotPlanner.isOpen(WindowSide.LEFT))
        assertFalse(SpatialWindowSlotPlanner.isOpen(WindowSide.RIGHT))

        SpatialWindowSlotPlanner.markOpen(WindowSide.LEFT)
        assertTrue(SpatialWindowSlotPlanner.isOpen(WindowSide.LEFT))
        assertEquals(1, notifications)

        // Duplicate markOpen should not double-notify
        SpatialWindowSlotPlanner.markOpen(WindowSide.LEFT)
        assertEquals(1, notifications)

        SpatialWindowSlotPlanner.markOpen(WindowSide.RIGHT)
        assertTrue(SpatialWindowSlotPlanner.isOpen(WindowSide.RIGHT))
        assertEquals(2, notifications)

        // Closing left frees it for reuse
        SpatialWindowSlotPlanner.markClosed(WindowSide.LEFT)
        assertFalse(SpatialWindowSlotPlanner.isOpen(WindowSide.LEFT))
        assertTrue(SpatialWindowSlotPlanner.isOpen(WindowSide.RIGHT))
        assertEquals(3, notifications)

        SpatialWindowSlotPlanner.removeListener(listener)
    }

    @Test
    fun parsesWindowSideNamesAndMapsDistinctContainerTags() {
        assertEquals(WindowSide.LEFT, WindowSide.fromNameOrNull("LEFT"))
        assertEquals(WindowSide.RIGHT, WindowSide.fromNameOrNull("right"))
        assertNull(WindowSide.fromNameOrNull("TOP"))
        assertNull(WindowSide.fromNameOrNull(null))
        assertEquals("wing-left", WindowSide.LEFT.containerTag)
        assertEquals("wing-right", WindowSide.RIGHT.containerTag)
    }
}
