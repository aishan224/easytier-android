package com.easytier.android.core.vpn

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import androidx.core.content.ContextCompat
import java.util.Calendar
import java.util.TimeZone

internal data class ScreenSleepSnapshot(
    val screenInteractive: Boolean,
    val userUnlocked: Boolean = screenInteractive,
    val isCharging: Boolean,
    val isWirelessDebugging: Boolean,
    val wakeSource: String? = null,
) {
    /** 仅当屏幕处于交互态且锁屏已解除时，才视为用户正在主动使用设备。 */
    val isUserEngaged: Boolean
        get() = screenInteractive && userUnlocked
}

internal sealed interface SleepDecision {
    data object Awake : SleepDecision

    data object SleepNow : SleepDecision

    data class SleepAfter(
        val delayMs: Long,
    ) : SleepDecision
}

/** 纯函数：判断给定分钟数 [minuteOfDay] (0..1439) 是否落在生效时段内（支持跨午夜，如 23:00 → 07:00）。 */
internal fun isInSleepSchedule(
    minuteOfDay: Int,
    startMinutes: Int,
    endMinutes: Int,
): Boolean {
    if (startMinutes == endMinutes) return false
    val m = ((minuteOfDay % 1440) + 1440) % 1440
    val s = ((startMinutes % 1440) + 1440) % 1440
    val e = ((endMinutes % 1440) + 1440) % 1440
    return if (s < e) {
        m in s until e
    } else {
        m >= s || m < e
    }
}

/** 格式化当日分钟数为 `HH:mm`。 */
internal fun formatMinutesOfDay(minutes: Int): String {
    val normalized = ((minutes % 1440) + 1440) % 1440
    return "%02d:%02d".format(normalized / 60, normalized % 60)
}

/** 计算给定墙钟时间在 [zone] 下的当日分钟数 (0..1439)。 */
internal fun currentMinuteOfDay(
    nowMillis: Long,
    zone: TimeZone = TimeZone.getDefault(),
): Int {
    val cal = Calendar.getInstance(zone).apply { timeInMillis = nowMillis }
    return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
}

/** 计算距离下一个生效时段边界（开始或结束时刻）的毫秒数。 */
internal fun millisUntilNextScheduleBoundary(
    nowMillis: Long,
    startMinutes: Int,
    endMinutes: Int,
    zone: TimeZone = TimeZone.getDefault(),
): Long? {
    if (startMinutes == endMinutes) return null
    val candidates =
        listOf(
            nextOccurrenceMillis(nowMillis, startMinutes, zone),
            nextOccurrenceMillis(nowMillis, endMinutes, zone),
        )
    return candidates.minOrNull()?.let { (it - nowMillis).coerceAtLeast(1_000L) }
}

private fun nextOccurrenceMillis(
    nowMillis: Long,
    targetMinutes: Int,
    zone: TimeZone,
): Long {
    val normalized = ((targetMinutes % 1440) + 1440) % 1440
    val cal =
        Calendar.getInstance(zone).apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, normalized / 60)
            set(Calendar.MINUTE, normalized % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    if (cal.timeInMillis <= nowMillis) {
        cal.add(Calendar.DAY_OF_YEAR, 1)
    }
    return cal.timeInMillis
}

/**
 * 纯函数：评估「息屏状态下无流量休眠 + 可选生效时段」的下一步决策。
 *
 * 规则：
 * 1. 服务未运行、未开启无流量休眠、当前亮屏且已解锁、启用了「充电时不休眠」且正在充电，
 *    或启用了「无线调试时不休眠」且检测到无线调试已开启 → [SleepDecision.Awake]；
 * 2. 若启用了生效时段且当前不在该时段内 → [SleepDecision.Awake]；
 * 3. 若无有效流量时长已达到阈值 → [SleepDecision.SleepNow]；否则返回剩余等待时间 [SleepDecision.SleepAfter]。
 */
internal fun isKeepAwakeHeld(
    keepAwakeWhileCharging: Boolean,
    isCharging: Boolean,
    keepAwakeOnWirelessDebugging: Boolean,
    isWirelessDebugging: Boolean,
): Boolean =
    (keepAwakeWhileCharging && isCharging) ||
        (keepAwakeOnWirelessDebugging && isWirelessDebugging)

internal fun computeSleepDecision(
    serviceRunning: Boolean,
    screenInteractive: Boolean,
    userUnlocked: Boolean = screenInteractive,
    keepAwakeWhileCharging: Boolean,
    isCharging: Boolean,
    keepAwakeOnWirelessDebugging: Boolean = true,
    isWirelessDebugging: Boolean = false,
    idleSleepMinutes: Int,
    lastActiveTrafficAtMs: Long,
    nowElapsedMs: Long,
    sleepScheduleEnabled: Boolean,
    sleepScheduleStartMinutes: Int,
    sleepScheduleEndMinutes: Int,
    minuteOfDay: Int,
): SleepDecision {
    val userEngaged = screenInteractive && userUnlocked
    if (!serviceRunning || idleSleepMinutes <= 0 || userEngaged) return SleepDecision.Awake
    if (
        isKeepAwakeHeld(
            keepAwakeWhileCharging = keepAwakeWhileCharging,
            isCharging = isCharging,
            keepAwakeOnWirelessDebugging = keepAwakeOnWirelessDebugging,
            isWirelessDebugging = isWirelessDebugging,
        )
    ) {
        return SleepDecision.Awake
    }

    if (sleepScheduleEnabled &&
        !isInSleepSchedule(minuteOfDay, sleepScheduleStartMinutes, sleepScheduleEndMinutes)
    ) {
        return SleepDecision.Awake
    }

    if (lastActiveTrafficAtMs <= 0L) return SleepDecision.Awake
    val thresholdMs = idleSleepMinutes.coerceIn(1, 240) * 60_000L
    val elapsedIdleMs = (nowElapsedMs - lastActiveTrafficAtMs).coerceAtLeast(0L)
    val remainingMs = thresholdMs - elapsedIdleMs
    return if (remainingMs <= 0L) {
        SleepDecision.SleepNow
    } else {
        SleepDecision.SleepAfter(remainingMs)
    }
}

internal interface ScreenSleepController {
    val isStarted: Boolean
    val screenInteractive: Boolean
    val userUnlocked: Boolean
        get() = screenInteractive
    val isUserEngaged: Boolean
        get() = screenInteractive && userUnlocked

    fun start()

    fun stop()

    fun currentSnapshot(): ScreenSleepSnapshot

    fun refresh(): ScreenSleepSnapshot
}

/**
 * 亮屏、充电与时间变更监听器。
 *
 * 动态注册系统受保护广播（`ACTION_SCREEN_ON` 无法静态注册），
 * 为 [VpnController] 提供休眠唤醒与时段/充电重评信号。
 */
internal typealias ScreenSleepMonitorPort = ScreenSleepController

internal class ScreenSleepMonitor(
    context: Context,
    private val onStateChanged: (state: ScreenSleepSnapshot) -> Unit,
) : ScreenSleepController {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    private val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

    private val stateLock = Any()

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var displayListenerRegistered = false

    @Volatile
    private var observerRegistered = false

    private var unlockRecheckScheduled = false
    private var unlockRecheckAttempt = 0

    override val isStarted: Boolean
        get() = receiverRegistered || displayListenerRegistered

    @Volatile
    override var screenInteractive: Boolean = true
        private set

    @Volatile
    override var userUnlocked: Boolean = true
        private set

    @Volatile
    var isCharging: Boolean = false
        private set

    @Volatile
    var isWirelessDebugging: Boolean = false
        private set

    override fun currentSnapshot(): ScreenSleepSnapshot =
        synchronized(stateLock) {
            currentSnapshotLocked()
        }

    private fun currentSnapshotLocked(wakeSource: String? = null) =
        ScreenSleepSnapshot(
            screenInteractive = screenInteractive,
            userUnlocked = userUnlocked,
            isCharging = isCharging,
            isWirelessDebugging = isWirelessDebugging,
            wakeSource = wakeSource,
        )

    private val unlockRecheckRunnable =
        Runnable {
            if (!isStarted) return@Runnable
            val interactive = queryScreenInteractive()
            val unlocked = interactive && !queryKeyguardLocked()
            val snapshotToEmit =
                synchronized(stateLock) {
                    unlockRecheckScheduled = false
                    if (!isStarted) {
                        unlockRecheckAttempt = 0
                        return@synchronized null
                    }
                    when {
                        !interactive -> {
                            unlockRecheckAttempt = 0
                            val changed = screenInteractive || userUnlocked
                            screenInteractive = false
                            userUnlocked = false
                            if (changed) currentSnapshotLocked() else null
                        }

                        unlocked -> {
                            unlockRecheckAttempt = 0
                            val changed = !screenInteractive || !userUnlocked
                            screenInteractive = true
                            userUnlocked = true
                            if (changed) currentSnapshotLocked(wakeSource = WAKE_SOURCE_KEYGUARD_RECHECK) else null
                        }

                        else -> {
                            screenInteractive = true
                            scheduleNextUnlockRecheckLocked()
                            null
                        }
                    }
                }
            if (snapshotToEmit != null) {
                onStateChanged(snapshotToEmit)
            }
        }

    private val displayListener =
        object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit

            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY || !isStarted) return
                onDefaultDisplayChanged()
            }
        }

    private val wirelessDebuggingObserver =
        object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                val enabled = queryWirelessDebugging()
                val snapshot =
                    synchronized(stateLock) {
                        if (enabled == isWirelessDebugging) {
                            null
                        } else {
                            isWirelessDebugging = enabled
                            currentSnapshotLocked(
                                wakeSource = if (enabled) WAKE_SOURCE_WIRELESS_DEBUGGING else null,
                            )
                        }
                    }
                if (snapshot != null) {
                    onStateChanged(snapshot)
                }
            }
        }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        handleScreenOff()
                    }

                    Intent.ACTION_SCREEN_ON -> {
                        handleScreenOn()
                    }

                    Intent.ACTION_USER_PRESENT -> {
                        handleUserPresent()
                    }

                    Intent.ACTION_POWER_CONNECTED -> {
                        val snapshot =
                            synchronized(stateLock) {
                                isCharging = true
                                currentSnapshotLocked(wakeSource = WAKE_SOURCE_POWER_CONNECTED)
                            }
                        onStateChanged(snapshot)
                    }

                    Intent.ACTION_POWER_DISCONNECTED -> {
                        val snapshot =
                            synchronized(stateLock) {
                                isCharging = false
                                currentSnapshotLocked()
                            }
                        onStateChanged(snapshot)
                    }

                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    -> {
                        val snapshot =
                            synchronized(stateLock) {
                                currentSnapshotLocked(wakeSource = WAKE_SOURCE_TIME_CHANGED)
                            }
                        onStateChanged(snapshot)
                    }
                }
            }
        }

    /** 开始监听（幂等）。 */
    override fun start() {
        if (isStarted) return
        refresh()
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
            receiverRegistered = true
        }.onFailure {
            Log.w(TAG, "注册亮屏/充电/时间广播监听失败: ${it.message}")
        }
        if (!displayListenerRegistered) {
            runCatching {
                displayManager?.registerDisplayListener(displayListener, mainHandler)
                displayListenerRegistered = displayManager != null
            }.onFailure {
                Log.w(TAG, "注册屏幕显示状态监听失败: ${it.message}")
            }
        }
        if (!observerRegistered) {
            runCatching {
                val uri = Settings.Global.getUriFor(ADB_WIFI_ENABLED)
                if (uri != null) {
                    appContext.contentResolver.registerContentObserver(
                        uri,
                        false,
                        wirelessDebuggingObserver,
                    )
                    observerRegistered = true
                }
            }.onFailure {
                Log.w(TAG, "注册无线调试状态监听失败: ${it.message}")
            }
        }
        synchronized(stateLock) {
            if (isStarted && screenInteractive && !userUnlocked) {
                scheduleNextUnlockRecheckLocked(resetAttempts = true)
            }
        }
    }

    /** 停止监听（幂等）。 */
    override fun stop() {
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching {
                appContext.unregisterReceiver(receiver)
            }.onFailure {
                Log.w(TAG, "注销亮屏/充电/时间广播监听失败: ${it.message}")
            }
        }
        if (displayListenerRegistered) {
            displayListenerRegistered = false
            runCatching {
                displayManager?.unregisterDisplayListener(displayListener)
            }.onFailure {
                Log.w(TAG, "注销屏幕显示状态监听失败: ${it.message}")
            }
        }
        if (observerRegistered) {
            observerRegistered = false
            runCatching {
                appContext.contentResolver.unregisterContentObserver(wirelessDebuggingObserver)
            }.onFailure {
                Log.w(TAG, "注销无线调试状态监听失败: ${it.message}")
            }
        }
        synchronized(stateLock) {
            cancelUnlockRecheckLocked()
        }
    }

    /** 主动刷新当前状态快照。 */
    override fun refresh(): ScreenSleepSnapshot {
        val interactive = queryScreenInteractive()
        val unlocked = interactive && !queryKeyguardLocked()
        val charging = queryCharging()
        val wirelessDebugging = queryWirelessDebugging()
        return synchronized(stateLock) {
            screenInteractive = interactive
            userUnlocked = unlocked
            isCharging = charging
            isWirelessDebugging = wirelessDebugging
            if (!interactive || unlocked) {
                cancelUnlockRecheckLocked()
            } else if (isStarted) {
                scheduleNextUnlockRecheckLocked(resetAttempts = false)
            }
            currentSnapshotLocked()
        }
    }

    internal fun onDefaultDisplayChanged() {
        val interactive = queryScreenInteractive()
        val keyguardLocked = if (interactive) queryKeyguardLocked() else true
        val snapshotToEmit =
            synchronized(stateLock) {
                if (!isStarted) return@synchronized null
                if (!interactive) {
                    val changed = screenInteractive || userUnlocked
                    screenInteractive = false
                    userUnlocked = false
                    cancelUnlockRecheckLocked()
                    if (changed) currentSnapshotLocked() else null
                } else {
                    val wasInteractive = screenInteractive
                    val wasUnlocked = userUnlocked
                    val unlockedNow = wasUnlocked || !keyguardLocked
                    screenInteractive = true
                    userUnlocked = unlockedNow
                    if (unlockedNow) {
                        cancelUnlockRecheckLocked()
                    } else {
                        scheduleNextUnlockRecheckLocked(resetAttempts = !wasInteractive)
                    }
                    if (!wasInteractive || unlockedNow != wasUnlocked) {
                        currentSnapshotLocked(
                            wakeSource = if (unlockedNow) WAKE_SOURCE_DISPLAY_LISTENER else null,
                        )
                    } else {
                        null
                    }
                }
            }
        if (snapshotToEmit != null) {
            onStateChanged(snapshotToEmit)
        }
    }

    private fun handleScreenOff() {
        val snapshot =
            synchronized(stateLock) {
                screenInteractive = false
                userUnlocked = false
                cancelUnlockRecheckLocked()
                currentSnapshotLocked()
            }
        onStateChanged(snapshot)
    }

    private fun handleScreenOn() {
        val keyguardLocked = queryKeyguardLocked()
        val snapshot =
            synchronized(stateLock) {
                screenInteractive = true
                // 息屏指纹/人脸直解场景下 ACTION_USER_PRESENT 可能先于 ACTION_SCREEN_ON 到达，
                // 此时不能用瞬时未收敛的 keyguardLocked 将已解锁状态覆盖回 false。
                if (!userUnlocked) {
                    userUnlocked = !keyguardLocked
                }
                if (userUnlocked) {
                    cancelUnlockRecheckLocked()
                } else {
                    scheduleNextUnlockRecheckLocked(resetAttempts = true)
                }
                currentSnapshotLocked(
                    wakeSource = if (userUnlocked) WAKE_SOURCE_SCREEN_ON else null,
                )
            }
        onStateChanged(snapshot)
    }

    private fun handleUserPresent() {
        val snapshot =
            synchronized(stateLock) {
                screenInteractive = true
                userUnlocked = true
                cancelUnlockRecheckLocked()
                currentSnapshotLocked(wakeSource = WAKE_SOURCE_USER_PRESENT)
            }
        onStateChanged(snapshot)
    }

    private fun scheduleNextUnlockRecheckLocked(resetAttempts: Boolean = false) {
        if (!isStarted) return
        if (resetAttempts) {
            mainHandler.removeCallbacks(unlockRecheckRunnable)
            unlockRecheckScheduled = false
            unlockRecheckAttempt = 0
        }
        if (unlockRecheckScheduled || unlockRecheckAttempt >= MAX_UNLOCK_RECHECK_ATTEMPTS) return
        val delayMs =
            UNLOCK_RECHECK_DELAYS_MS[unlockRecheckAttempt.coerceAtMost(UNLOCK_RECHECK_DELAYS_MS.lastIndex)]
        unlockRecheckAttempt++
        unlockRecheckScheduled = true
        mainHandler.postDelayed(unlockRecheckRunnable, delayMs)
    }

    private fun cancelUnlockRecheckLocked() {
        unlockRecheckScheduled = false
        unlockRecheckAttempt = 0
        mainHandler.removeCallbacks(unlockRecheckRunnable)
    }

    private fun queryScreenInteractive(): Boolean = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)

    private fun queryKeyguardLocked(): Boolean = runCatching { keyguardManager?.isKeyguardLocked ?: false }.getOrDefault(false)

    private fun queryCharging(): Boolean =
        runCatching {
            val battery =
                appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?: return false
            val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                plugged != 0
        }.getOrDefault(false)

    private fun queryWirelessDebugging(): Boolean =
        runCatching {
            Settings.Global.getInt(appContext.contentResolver, ADB_WIFI_ENABLED, 0) == 1
        }.getOrDefault(false)

    companion object {
        private const val TAG = "ScreenSleepMonitor"
        internal const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        internal const val WAKE_SOURCE_USER_PRESENT = "ACTION_USER_PRESENT"
        internal const val WAKE_SOURCE_SCREEN_ON = "ACTION_SCREEN_ON"
        internal const val WAKE_SOURCE_DISPLAY_LISTENER = "DisplayListener"
        internal const val WAKE_SOURCE_KEYGUARD_RECHECK = "KeyguardRecheck"
        internal const val WAKE_SOURCE_POWER_CONNECTED = "PowerConnected"
        internal const val WAKE_SOURCE_WIRELESS_DEBUGGING = "WirelessDebugging"
        internal const val WAKE_SOURCE_TIME_CHANGED = "TimeChanged"
        internal val UNLOCK_RECHECK_DELAYS_MS = longArrayOf(250L, 600L, 1_200L, 2_000L)
        internal const val MAX_UNLOCK_RECHECK_ATTEMPTS = 90
    }
}
