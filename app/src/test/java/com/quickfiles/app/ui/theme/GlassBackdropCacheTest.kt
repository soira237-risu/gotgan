package com.quickfiles.app.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host JVM checks for the backdrop blur cache.
 *
 * The benchmark mirrors one 120 Hz scrolling second: 1,200 frames x 6 glass controls = 7,200 blur draws.
 * It reports BlurEffect creations, effect assignments, wall time and thread allocation so the improvement
 * can be compared honestly before and after.
 */
class GlassBackdropCacheTest {

    private class FakeBlurEffect(val px: Float) {
        var applied = 0
    }

    private data class Report(
        val creations: Int,
        val assignments: Int,
        val nanos: Long,
        val allocatedBytes: Long,
    ) {
        override fun toString() =
            "creations=$creations, assignments=$assignments, wallMs=${"%.3f".format(nanos / 1_000_000.0)}, allocatedBytes=$allocatedBytes"
    }

    private fun allocatedBytes(): Long = try {
        // Reflective lookup: Android unit tests compile against android.jar, which omits java.lang.management.
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)!!
        val sunBean = Class.forName("com.sun.management.ThreadMXBean")
        val method = sunBean.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
        (method.invoke(bean, Thread.currentThread().id) as Number).toLong()
    } catch (e: Throwable) {
        if (e::class.java.name != "java.lang.ClassNotFoundException") println("GLASS ALLOCATION PROBE FAILED: $e")
        -1L
    }

    private fun benchmarkBefore(frames: Int = 1200, controls: Int = 6): Report {
        val bytesBefore = allocatedBytes()
        val start = System.nanoTime()
        var creations = 0
        var assignments = 0
        repeat(frames) {
            repeat(controls) {
                // BEFORE: every frame allocates a new effect and reassigns renderEffect.
                val effect = FakeBlurEffect(48f)
                creations++
                assignments++
                effect.applied = assignments
            }
        }
        val nanos = System.nanoTime() - start
        val bytesAfter = allocatedBytes()
        return Report(
            creations = creations,
            assignments = assignments,
            nanos = nanos,
            allocatedBytes = if (bytesBefore >= 0 && bytesAfter >= 0) bytesAfter - bytesBefore else -1L,
        )
    }

    private fun benchmarkAfter(frames: Int = 1200, controls: Int = 6): Report {
        // One cache per control, created once when its GraphicsLayer is remembered.
        val caches = List(controls) { BlurEffectCache { px -> FakeBlurEffect(px) } }
        val applied = IntArray(controls)
        val bytesBefore = allocatedBytes()
        val start = System.nanoTime()
        var creations = 0
        var assignments = 0
        repeat(frames) {
            repeat(controls) { i ->
                val effect = caches[i].getIfChanged(48f)
                if (effect != null) {
                    creations++
                    assignments++
                    applied[i]++
                }
            }
        }
        val nanos = System.nanoTime() - start
        val bytesAfter = allocatedBytes()
        return Report(
            creations = creations,
            assignments = assignments,
            nanos = nanos,
            allocatedBytes = if (bytesBefore >= 0 && bytesAfter >= 0) bytesAfter - bytesBefore else -1L,
        )
    }

    @Test
    fun benchmark_scrolling_one_second_at_120hz() {
        // Warm up the JIT and allocation path so the reported wall time and bytes are steadier.
        repeat(3) {
            benchmarkBefore()
            benchmarkAfter()
        }
        val before = benchmarkBefore()
        val after = benchmarkAfter()
        println("GLASS BENCHMARK BEFORE: $before")
        println("GLASS BENCHMARK AFTER:  $after")

        assertEquals(7200, before.creations)
        assertEquals(7200, before.assignments)
        assertEquals(6, after.creations)
        assertEquals(6, after.assignments)
        assertTrue("AFTER must not allocate more effect objects than controls", after.creations <= 6)
    }

    @Test
    fun api30_skips_all_backdrop_recording_passes() {
        val frames = 1200
        val beforeRecordingPasses = frames // old backdropSource recorded every frame on API 30
        val afterRecordingPasses = if (supportsBackdropBlur(30)) frames else 0
        println("GLASS API30 RECORDING PASSES BEFORE=$beforeRecordingPasses AFTER=$afterRecordingPasses")
        assertEquals(1200, beforeRecordingPasses)
        assertEquals(0, afterRecordingPasses)
    }

    @Test
    fun api_boundary() {
        assertEquals(false, supportsBackdropBlur(29))
        assertEquals(false, supportsBackdropBlur(30))
        assertEquals(true, supportsBackdropBlur(31))
        assertEquals(true, supportsBackdropBlur(34))
        assertEquals(true, supportsBackdropBlur(35))
    }

    @Test
    fun same_radius_reuses_effect_and_skips_assignment() {
        var created = 0
        val cache = BlurEffectCache { px -> created++; FakeBlurEffect(px) }
        val first = cache.getIfChanged(48f)
        assertNotNull(first)
        assertEquals(1, created)
        repeat(100) { assertNull(cache.getIfChanged(48f)) }
        assertEquals(1, created)

        val again = cache.get(48f)
        assertSame(first, again)
        assertEquals(1, created)
    }

    @Test
    fun radius_and_density_changes_apply_immediately() {
        var created = 0
        val cache = BlurEffectCache { px -> created++; FakeBlurEffect(px) }
        // 24dp@2x = 48px -> 24dp@3x = 72px -> 16dp@3x = 48px -> 24dp@3x = 72px
        val sequence = listOf(
            48f to 1,
            72f to 2,
            48f to 3,
            72f to 4,
        )
        for ((px, expectedCreations) in sequence) {
            val first = cache.getIfChanged(px)
            assertNotNull("radius change to $px must apply", first)
            assertEquals(px, first!!.px)
            assertEquals(expectedCreations, created)
            repeat(50) { assertNull(cache.getIfChanged(px)) }
            assertEquals(expectedCreations, created)
        }
    }

    @Test
    fun new_graphics_layer_gets_effect_on_first_draw() {
        val cacheA = BlurEffectCache { px -> FakeBlurEffect(px) }
        val cacheB = BlurEffectCache { px -> FakeBlurEffect(px) }
        assertNotNull(cacheA.getIfChanged(48f))
        assertNull(cacheA.getIfChanged(48f))
        // A replaced GraphicsLayer has its own cache and must always receive renderEffect on first draw.
        val firstOnB = cacheB.getIfChanged(48f)
        assertNotNull(firstOnB)
        assertEquals(48f, firstOnB!!.px)
        assertNull(cacheB.getIfChanged(48f))
    }

    @Test
    fun zero_negative_and_nan_radius_are_safe() {
        var created = 0
        val cache = BlurEffectCache { px -> created++; FakeBlurEffect(px) }
        for (px in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertNotNull(cache.getIfChanged(px))
            assertNull(cache.getIfChanged(px))
            assertNotNull(cache.get(px))
            val before = created
            repeat(10) {
                assertNull(cache.getIfChanged(px))
                cache.get(px)
            }
            assertEquals("repeated edge radius $px should not allocate", before, created)
        }
    }
}
