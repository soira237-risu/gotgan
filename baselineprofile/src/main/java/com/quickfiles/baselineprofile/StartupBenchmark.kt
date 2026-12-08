package com.quickfiles.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Compares the app without ahead-of-time compilation (a fresh sideloaded install) to the app with its
 * Baseline Profile applied, on the same device in the same run. Results land in
 * baselineprofile/build/outputs/connected_android_test_additional_output.
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {
    @get:Rule val rule = MacrobenchmarkRule()

    @Before fun fixture() = Fixture.prepare()

    @Test fun coldStartNoCompilation() = coldStart(CompilationMode.None())
    @Test fun coldStartBaselineProfile() = coldStart(CompilationMode.Partial(BaselineProfileMode.Require))

    @Test fun openFolderNoCompilation() = openFolder(CompilationMode.None())
    @Test fun openFolderBaselineProfile() = openFolder(CompilationMode.Partial(BaselineProfileMode.Require))

    @Test fun scrollFolderNoCompilation() = scrollFolder(CompilationMode.None())
    @Test fun scrollFolderBaselineProfile() = scrollFolder(CompilationMode.Partial(BaselineProfileMode.Require))

    private fun coldStart(mode: CompilationMode) = rule.measureRepeated(
        packageName = TARGET, metrics = startupMetrics, compilationMode = mode,
        startupMode = StartupMode.COLD, iterations = ITERATIONS,
        setupBlock = { Fixture.grantApp(); pressHome() },
    ) {
        startActivityAndWait()
        awaitHome()
    }

    /** Cold start straight into the large folder: time until the folder's first frame. */
    private fun openFolder(mode: CompilationMode) = rule.measureRepeated(
        packageName = TARGET, metrics = listOf(StartupTimingMetric()), compilationMode = mode,
        startupMode = StartupMode.COLD, iterations = ITERATIONS,
        setupBlock = { Fixture.grantApp(); pressHome() },
    ) {
        openFixture()
    }

    /**
     * The first flings through the large folder in a freshly started process, while code is still cold.
     * The folder opens in the untimed setup, so only scrolling frames are counted. Phones only: the CI
     * emulator's software renderer reports no frames, neither in Perfetto's frame timeline (FrameTimingMetric
     * fails) nor in `dumpsys gfxinfo` (FrameTimingGfxInfoMetric counts 0).
     */
    private fun scrollFolder(mode: CompilationMode) {
        Assume.assumeFalse("Frame timing needs a phone", isEmulator)
        rule.measureRepeated(
            packageName = TARGET, metrics = listOf(FrameTimingMetric()), compilationMode = mode,
            // StartupMode.COLD would kill the process after the setup that opened the folder; kill it first instead.
            startupMode = null, iterations = ITERATIONS,
            setupBlock = { killProcess(); Fixture.grantApp(); pressHome(); openFixture() },
        ) {
            scrollFolder()
        }
    }

    private companion object {
        const val ITERATIONS = 10
        val isEmulator = android.os.Build.HARDWARE == "ranchu" || android.os.Build.HARDWARE == "goldfish" || android.os.Build.FINGERPRINT.contains("generic")
        /** Time to first frame, plus the app's own sections: building the AppGraph and MainActivity.onCreate. */
        @OptIn(ExperimentalMetricApi::class)
        val startupMetrics = listOf(StartupTimingMetric(), TraceSectionMetric("Gotgan.AppGraph"), TraceSectionMetric("Gotgan.MainActivity.onCreate"))
    }
}
