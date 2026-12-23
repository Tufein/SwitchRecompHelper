package com.tufein.switchrecomphelper

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Launch-path regression tests (Robolectric): onboarding gating and activity creation at min/target SDK. */
@RunWith(RobolectricTestRunner::class)
class LaunchTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun setOnboardingVersion(version: Int) {
        context.getSharedPreferences("app", Context.MODE_PRIVATE)
            .edit().putInt("onboarding_version", version).commit()
    }

    @Test
    @Config(sdk = [26])
    fun onboardingLaunchesOnSdk26() {
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java).setup()
        assertNotNull(controller.get())
        assertFalse(controller.get().isFinishing)
        controller.destroy()
    }

    @Test
    @Config(sdk = [35])
    fun onboardingLaunchesOnSdk35() {
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java).setup()
        assertNotNull(controller.get())
        assertFalse(controller.get().isFinishing)
        controller.destroy()
    }

    @Test
    @Config(sdk = [35])
    fun mainLaunchesOnboardingOnFreshInstall() {
        setOnboardingVersion(0)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val next = shadowOf(context.applicationContext as android.app.Application).nextStartedActivity
        assertNotNull(next)
        assertEquals(OnboardingActivity::class.java.name, next!!.component?.className)
        controller.destroy()
    }

    @Test
    @Config(sdk = [26])
    fun mainLaunchesOnboardingWhenGuideVersionIsStale() {
        setOnboardingVersion(2)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val next = shadowOf(context.applicationContext as android.app.Application).nextStartedActivity
        assertNotNull(next)
        assertEquals(OnboardingActivity::class.java.name, next!!.component?.className)
        controller.destroy()
    }

    @Test
    @Config(sdk = [35])
    fun mainDoesNotRelaunchOnboardingWhenSeenAndKeysAreStored() {
        setOnboardingVersion(3)
        File(context.filesDir, "prod.keys").writeText("header_key = " + "00".repeat(32) + "\n")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val next = shadowOf(context.applicationContext as android.app.Application).nextStartedActivity
        // No onboarding relaunch (any started activity, if Robolectric records one, must not be onboarding).
        if (next != null) assertFalse(next.component?.className == OnboardingActivity::class.java.name)
        controller.destroy()
    }

    @Test
    @Config(sdk = [35], qualifiers = "en-rUS-night")
    fun onboardingLaunchesInEnglishNight() {
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java).setup()
        assertNotNull(controller.get())
        controller.destroy()
    }

    @Test
    @Config(sdk = [35])
    fun mainSurvivesRecreate() {
        setOnboardingVersion(3)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        controller.recreate()
        assertNotNull(controller.get())
        assertFalse(controller.get().isFinishing)
        controller.destroy()
    }

    @Test
    fun onboardingIntentTargetsOnboardingActivity() {
        val intent = Intent(context, OnboardingActivity::class.java)
        assertEquals(OnboardingActivity::class.java.name, intent.component?.className)
    }
}
