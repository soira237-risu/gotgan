package com.quickfiles.app

import androidx.compose.animation.core.SpringSpec
import androidx.compose.ui.unit.dp
import com.quickfiles.app.ui.MaterialMotion
import com.quickfiles.app.ui.morphRadius
import com.quickfiles.app.ui.viewSegmentWidth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpressiveMotionTest {
    private fun spring(spec: Any?) = spec as SpringSpec<*>

    @Test fun appSpringsAreTheMaterialExpressiveTokens() {
        // Expressive spatial springs overshoot (damping below 1); the earlier Standard ones were 0.9 / 700 and 0.9 / 1400.
        listOf(
            Triple(MaterialMotion.spatial<Float>(), .8f, 380f),
            Triple(MaterialMotion.spatialFast<Float>(), .6f, 800f),
            Triple(MaterialMotion.spatialSlow<Float>(), .8f, 200f),
            Triple(MaterialMotion.effects<Float>(), 1f, 1600f),
        ).forEach { (spec, damping, stiffness) ->
            assertEquals(damping, spring(spec).dampingRatio, 1e-4f)
            assertEquals(stiffness, spring(spec).stiffness, 1e-2f)
        }
    }

    @Test fun roundButtonsAreCirclesAtRestSquareWhilePlayingAndTighterWhilePressed() {
        val size = 44.dp
        assertEquals(22.dp, morphRadius(size, pressed = false, checked = false))
        assertEquals(size * .3f, morphRadius(size, pressed = false, checked = true))
        // Pressing wins over the playing shape, so a press always reads as a squeeze.
        assertEquals(size * .2f, morphRadius(size, pressed = true, checked = true))
        assertEquals(size * .2f, morphRadius(size, pressed = true, checked = false))
        assertTrue(morphRadius(size, true, false) < morphRadius(size, false, true))
    }

    @Test fun pressedViewHalfWidensWhileTheGroupKeepsItsWidth() {
        val rest = viewSegmentWidth(false, false) * 2
        assertEquals(rest, viewSegmentWidth(true, false) + viewSegmentWidth(false, true))
        assertEquals(rest, viewSegmentWidth(true, true) * 2)
        assertTrue(viewSegmentWidth(true, false) > viewSegmentWidth(false, false))
        assertTrue(viewSegmentWidth(false, true) < viewSegmentWidth(false, false))
        // Every half stays a comfortable touch target.
        assertTrue(viewSegmentWidth(false, true) >= 44.dp)
    }
}
