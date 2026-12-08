package com.quickfiles.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Records the classes and methods used while starting, browsing a large folder and opening a photo.
 * Run with `./gradlew :app:generateReleaseBaselineProfile` on a device or emulator (API 33+ or rooted);
 * the result is written to app/src/main/generated/baselineProfiles.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val rule = BaselineProfileRule()

    @Before fun fixture() = Fixture.prepare()

    @Test fun generate() = rule.collect(packageName = TARGET, includeInStartupProfile = true) {
        Fixture.grantApp()
        pressHome()
        startActivityAndWait()
        awaitHome()
        openFixture()
        scrollFolder()
        openPhotoAndBack()
        scrollFolder(flings = 2)
    }
}
