package com.easytier.android.core.vpn

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenSleepMonitorTest {
    @Test
    fun lockedScreenOnKeepsUserDisengagedUntilUserPresent() {
        val app: Application = RuntimeEnvironment.getApplication()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowPower = shadowOf(powerManager)
        val shadowKeyguard = shadowOf(keyguardManager)

        shadowPower.setIsInteractive(false)
        shadowKeyguard.setKeyguardLocked(true)

        val snapshots = mutableListOf<ScreenSleepSnapshot>()
        val monitor = ScreenSleepMonitor(app) { snapshots.add(it) }
        monitor.start()
        try {
            assertTrue("ScreenSleepMonitor should register receiver", monitor.isStarted)
            assertFalse(monitor.currentSnapshot().screenInteractive)
            assertFalse(monitor.currentSnapshot().userUnlocked)
            assertFalse(monitor.currentSnapshot().isUserEngaged)

            // Brief lock-screen wake while keyguard is locked
            shadowPower.setIsInteractive(true)
            shadowKeyguard.setKeyguardLocked(true)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()

            val lockedWake = snapshots.last()
            assertTrue(lockedWake.screenInteractive)
            assertFalse(lockedWake.userUnlocked)
            assertFalse(lockedWake.isUserEngaged)

            // User unlocks the device -> ACTION_USER_PRESENT
            shadowKeyguard.setKeyguardLocked(false)
            app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()

            val unlocked = snapshots.last()
            assertTrue(unlocked.screenInteractive)
            assertTrue(unlocked.userUnlocked)
            assertTrue(unlocked.isUserEngaged)
            assertEquals(ScreenSleepMonitor.WAKE_SOURCE_USER_PRESENT, unlocked.wakeSource)

            // Screen turns off -> non-interactive and locked
            shadowPower.setIsInteractive(false)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()

            val screenOff = snapshots.last()
            assertFalse(screenOff.screenInteractive)
            assertFalse(screenOff.userUnlocked)
            assertFalse(screenOff.isUserEngaged)
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun noKeyguardScreenOnMarksUserUnlockedImmediately() {
        val app: Application = RuntimeEnvironment.getApplication()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowPower = shadowOf(powerManager)
        val shadowKeyguard = shadowOf(keyguardManager)

        shadowPower.setIsInteractive(false)
        shadowKeyguard.setKeyguardLocked(false)

        val snapshots = mutableListOf<ScreenSleepSnapshot>()
        val monitor = ScreenSleepMonitor(app) { snapshots.add(it) }
        monitor.start()
        try {
            assertTrue("ScreenSleepMonitor should register receiver", monitor.isStarted)
            assertFalse(monitor.currentSnapshot().isUserEngaged)

            shadowPower.setIsInteractive(true)
            shadowKeyguard.setKeyguardLocked(false)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()

            val wake = snapshots.last()
            assertTrue(wake.screenInteractive)
            assertTrue(wake.userUnlocked)
            assertTrue(wake.isUserEngaged)
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun refreshQueriesPowerManagerAndKeyguardManager() {
        val app: Application = RuntimeEnvironment.getApplication()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowPower = shadowOf(powerManager)
        val shadowKeyguard = shadowOf(keyguardManager)

        val monitor = ScreenSleepMonitor(app) {}

        shadowPower.setIsInteractive(true)
        shadowKeyguard.setKeyguardLocked(true)
        val lockedSnapshot = monitor.refresh()
        assertTrue(lockedSnapshot.screenInteractive)
        assertFalse(lockedSnapshot.userUnlocked)
        assertFalse(lockedSnapshot.isUserEngaged)

        shadowPower.setIsInteractive(true)
        shadowKeyguard.setKeyguardLocked(false)
        val unlockedSnapshot = monitor.refresh()
        assertTrue(unlockedSnapshot.screenInteractive)
        assertTrue(unlockedSnapshot.userUnlocked)
        assertTrue(unlockedSnapshot.isUserEngaged)

        shadowPower.setIsInteractive(false)
        shadowKeyguard.setKeyguardLocked(false)
        val offSnapshot = monitor.refresh()
        assertFalse(offSnapshot.screenInteractive)
        assertFalse(offSnapshot.userUnlocked)
        assertFalse(offSnapshot.isUserEngaged)
    }

    @Test
    fun missingUserPresentBroadcastIsRecoveredByKeyguardUnlockRecheck() {
        val app: Application = RuntimeEnvironment.getApplication()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowPower = shadowOf(powerManager)
        val shadowKeyguard = shadowOf(keyguardManager)

        shadowPower.setIsInteractive(false)
        shadowKeyguard.setKeyguardLocked(true)

        val snapshots = mutableListOf<ScreenSleepSnapshot>()
        val monitor = ScreenSleepMonitor(app) { snapshots.add(it) }
        monitor.start()
        try {
            // Screen turns on while lock screen is still active
            shadowPower.setIsInteractive(true)
            shadowKeyguard.setKeyguardLocked(true)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(snapshots.last().isUserEngaged)

            // User unlocks (e.g. fingerprint / OEM ROM drops ACTION_USER_PRESENT)
            shadowKeyguard.setKeyguardLocked(false)
            shadowOf(Looper.getMainLooper()).idleFor(300L, TimeUnit.MILLISECONDS)

            val recovered = snapshots.last()
            assertTrue(recovered.screenInteractive)
            assertTrue(recovered.userUnlocked)
            assertTrue(recovered.isUserEngaged)
            assertEquals(ScreenSleepMonitor.WAKE_SOURCE_KEYGUARD_RECHECK, recovered.wakeSource)
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun userPresentBeforeScreenOnIsNotRegressedByTransientKeyguardLock() {
        val app: Application = RuntimeEnvironment.getApplication()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowPower = shadowOf(powerManager)
        val shadowKeyguard = shadowOf(keyguardManager)

        shadowPower.setIsInteractive(false)
        shadowKeyguard.setKeyguardLocked(true)

        val snapshots = mutableListOf<ScreenSleepSnapshot>()
        val monitor = ScreenSleepMonitor(app) { snapshots.add(it) }
        monitor.start()
        try {
            // Biometric unlock from AOD may deliver ACTION_USER_PRESENT before ACTION_SCREEN_ON
            shadowPower.setIsInteractive(true)
            app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(snapshots.last().isUserEngaged)

            // Transient keyguardLocked=true during trailing ACTION_SCREEN_ON must not regress userUnlocked
            shadowKeyguard.setKeyguardLocked(true)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(snapshots.last().screenInteractive)
            assertTrue(snapshots.last().userUnlocked)
            assertTrue(snapshots.last().isUserEngaged)
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun defaultDisplayChangeWakesWithoutScreenOnOrUserPresentBroadcasts() {
        val app: Application = RuntimeEnvironment.getApplication()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowPower = shadowOf(powerManager)
        val shadowKeyguard = shadowOf(keyguardManager)

        shadowPower.setIsInteractive(false)
        shadowKeyguard.setKeyguardLocked(true)

        val snapshots = mutableListOf<ScreenSleepSnapshot>()
        val monitor = ScreenSleepMonitor(app) { snapshots.add(it) }
        monitor.start()
        try {
            // Screen wakes on lock screen with no ACTION_SCREEN_ON broadcast
            shadowPower.setIsInteractive(true)
            shadowKeyguard.setKeyguardLocked(true)
            monitor.onDefaultDisplayChanged()
            assertTrue(snapshots.last().screenInteractive)
            assertFalse(snapshots.last().userUnlocked)

            // User unlocks with no ACTION_USER_PRESENT broadcast -> recheck wakes monitor
            shadowKeyguard.setKeyguardLocked(false)
            shadowOf(Looper.getMainLooper()).idleFor(300L, TimeUnit.MILLISECONDS)
            assertTrue(snapshots.last().isUserEngaged)

            // Screen turns off without ACTION_SCREEN_OFF -> display callback marks disengaged
            shadowPower.setIsInteractive(false)
            monitor.onDefaultDisplayChanged()
            assertFalse(snapshots.last().screenInteractive)
            assertFalse(snapshots.last().isUserEngaged)

            // Screen wakes already unlocked -> display callback wakes immediately
            shadowPower.setIsInteractive(true)
            shadowKeyguard.setKeyguardLocked(false)
            monitor.onDefaultDisplayChanged()
            assertTrue(snapshots.last().isUserEngaged)
            assertEquals(ScreenSleepMonitor.WAKE_SOURCE_DISPLAY_LISTENER, snapshots.last().wakeSource)
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun screenOffCancelsPendingUnlockRecheck() {
        val app: Application = RuntimeEnvironment.getApplication()
        val powerManager = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val keyguardManager = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val shadowPower = shadowOf(powerManager)
        val shadowKeyguard = shadowOf(keyguardManager)

        shadowPower.setIsInteractive(false)
        shadowKeyguard.setKeyguardLocked(true)

        val snapshots = mutableListOf<ScreenSleepSnapshot>()
        val monitor = ScreenSleepMonitor(app) { snapshots.add(it) }
        monitor.start()
        try {
            shadowPower.setIsInteractive(true)
            shadowKeyguard.setKeyguardLocked(true)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
            shadowOf(Looper.getMainLooper()).idle()

            shadowPower.setIsInteractive(false)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()
            val countAfterOff = snapshots.size

            // Advancing looper after screen-off must not fire cancelled recheck or wake
            shadowKeyguard.setKeyguardLocked(false)
            shadowOf(Looper.getMainLooper()).idleFor(5_000L, TimeUnit.MILLISECONDS)
            assertEquals(countAfterOff, snapshots.size)
            assertFalse(monitor.currentSnapshot().isUserEngaged)
        } finally {
            monitor.stop()
        }
    }
}
