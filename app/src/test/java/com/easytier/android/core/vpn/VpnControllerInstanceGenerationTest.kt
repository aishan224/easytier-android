package com.easytier.android.core.vpn

import android.content.Intent
import com.easytier.android.core.engine.EasyTierEngine
import com.easytier.android.core.engine.NativeEngineBridge
import com.easytier.android.data.model.Ipv4Addr
import com.easytier.android.data.model.Ipv4Inet
import com.easytier.android.data.model.MyNodeInfo
import com.easytier.android.data.model.NetworkConfig
import com.easytier.android.data.model.NetworkInstanceRunningInfo
import com.easytier.android.data.model.NetworkingMethod
import com.easytier.android.data.model.SavedNetwork
import com.easytier.android.data.store.AppSettings
import com.easytier.android.data.store.NetworksSource
import com.easytier.android.data.store.SettingsSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VpnControllerInstanceGenerationTest {
    private class FakeSettingsSource(
        initial: AppSettings,
    ) : SettingsSource {
        val state = MutableStateFlow(initial)
        override val settings: Flow<AppSettings> = state

        override suspend fun setServiceDesiredRunning(running: Boolean) {
            state.value = state.value.copy(serviceDesiredRunning = running)
        }
    }

    private class FakeNetworksSource(
        initial: List<SavedNetwork> = emptyList(),
    ) : NetworksSource {
        val state = MutableStateFlow(initial)
        override val networks: Flow<List<SavedNetwork>> = state
    }

    private class FakeConnectivityMonitor : ConnectivityMonitorPort {
        private val _hasPhysicalNetwork = MutableStateFlow(true)
        override val hasPhysicalNetwork: StateFlow<Boolean> = _hasPhysicalNetwork.asStateFlow()

        override fun querySnapshot() = NetworkConnectivityMonitor.ConnectivitySnapshot(true, true)

        override fun start() = Unit

        override fun stop() = Unit

        override fun triggerDiscoveryBurst() = Unit

        override fun cancelDiscoveryBurst() = Unit
    }

    private class FakeScreenSleepMonitor : ScreenSleepMonitorPort {
        override var isStarted: Boolean = false
        override val screenInteractive: Boolean = true

        override fun currentSnapshot() =
            ScreenSleepSnapshot(
                screenInteractive = true,
                isCharging = false,
                isWirelessDebugging = false,
            )

        override fun refresh() = currentSnapshot()

        override fun start() {
            isStarted = true
        }

        override fun stop() {
            isStarted = false
        }
    }

    private class RecordingPlatformBridge : VpnPlatformBridge {
        val tunSpecs = CopyOnWriteArrayList<TunSpec>()
        val stopTunCalls = AtomicInteger(0)
        val fgStopCalls = AtomicInteger(0)
        val errorLogs = CopyOnWriteArrayList<String>()
        val elapsedMs = AtomicLong(1_000L)

        @Volatile
        var failNextStartVpnTun: Throwable? = null

        override fun prepareVpn(): Intent? = null

        override fun startVpnTun(spec: TunSpec) {
            failNextStartVpnTun?.let { throw it }
            tunSpecs.add(spec)
        }

        override fun stopVpnTun() {
            stopTunCalls.incrementAndGet()
        }

        override fun startForegroundService(text: String) = Unit

        override fun stopForegroundService() {
            fgStopCalls.incrementAndGet()
        }

        override fun showToast(message: String) = Unit

        override fun getString(
            resId: Int,
            vararg formatArgs: Any,
        ): String = "res:$resId"

        override fun currentElapsedRealtimeMs(): Long = elapsedMs.get()

        override fun currentTimeMillis(): Long = 1_700_000_000_000L

        override fun scheduleIdleSleepAlarm(triggerAtElapsedMs: Long) = Unit

        override fun cancelIdleSleepAlarm() = Unit

        override fun scheduleBoundaryAlarm(triggerAtWallClockMs: Long) = Unit

        override fun cancelBoundaryAlarm() = Unit

        override fun logD(
            tag: String,
            msg: String,
        ) = Unit

        override fun logI(
            tag: String,
            msg: String,
        ) = Unit

        override fun logW(
            tag: String,
            msg: String,
        ) = Unit

        override fun logE(
            tag: String,
            msg: String,
            throwable: Throwable?,
        ) {
            errorLogs.add(msg)
        }
    }

    private class RunningInfoNativeBridge(
        private val instanceName: String,
    ) : NativeEngineBridge {
        private val runningJson =
            """
            {
              "map": {
                "$instanceName": {
                  "running": true,
                  "my_node_info": {
                    "virtual_ipv4": {
                      "address": { "addr": 177246210 },
                      "network_length": 24
                    }
                  },
                  "routes": [],
                  "peers": []
                }
              }
            }
            """.trimIndent()

        override fun runNetworkInstance(config: String): Int = 0

        override fun retainNetworkInstance(instanceNames: Array<String>?): Int = 0

        override fun collectNetworkInfos(maxLength: Int): String = runningJson

        override fun getLastError(): String = ""
    }

    private suspend fun awaitCondition(
        timeoutMs: Long = 3_000L,
        predicate: () -> Boolean,
    ) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(15L)
            }
        }
    }

    @Test
    fun `restarting service or reloading engine bumps instanceGeneration even when TUN spec fields are identical`() =
        runBlocking {
            val baseNet =
                SavedNetwork(
                    id = "mesh",
                    config =
                        NetworkConfig(
                            networkName = "mesh",
                            networkingMethod = NetworkingMethod.Standalone,
                            listenerUrls = listOf("tcp://0.0.0.0:11010"),
                        ),
                    enabled = true,
                )
            val engine =
                EasyTierEngine(
                    appContext = null,
                    nativeBridge = RunningInfoNativeBridge("mesh"),
                    ioDispatcher = Dispatchers.IO,
                )
            val settingsSource =
                FakeSettingsSource(
                    AppSettings(
                        enableVpn = true,
                        idleSleepMinutes = 0,
                    ),
                )
            val networksSource = FakeNetworksSource(listOf(baseNet))
            val platform = RecordingPlatformBridge()
            val controller =
                VpnController(
                    engine = engine,
                    settingsSource = settingsSource,
                    networksSource = networksSource,
                    platform = platform,
                    connectivityMonitorFactory = { _, _ -> FakeConnectivityMonitor() },
                    screenSleepMonitorFactory = { _ -> FakeScreenSleepMonitor() },
                    dispatcher = Dispatchers.IO,
                    globalNetReloadDebounceMs = 30L,
                    selfPackageName = "com.easytier.android.native",
                )
            try {
                // 1. Initial start
                assertTrue(controller.startServiceWithNetworksAndAwait(listOf(baseNet)).isSuccess)
                awaitCondition { platform.tunSpecs.size >= 1 }
                val firstSpec = platform.tunSpecs.last()
                assertTrue(firstSpec.instanceGeneration > 0L)

                // 2. Stop service -> restart service with identical network (simulates manual stop or sleep/wake)
                controller.stopService()
                awaitCondition { platform.stopTunCalls.get() >= 1 && !controller.serviceRunning.value }

                assertTrue(controller.startServiceWithNetworksAndAwait(listOf(baseNet)).isSuccess)
                awaitCondition { platform.tunSpecs.size >= 2 }
                val secondSpec = platform.tunSpecs.last()
                assertEquals(firstSpec.ipv4Cidr, secondSpec.ipv4Cidr)
                assertEquals(firstSpec.routes, secondSpec.routes)
                assertEquals(firstSpec.mtu, secondSpec.mtu)
                assertTrue(
                    "Restarted engine instance must have strictly newer instanceGeneration",
                    secondSpec.instanceGeneration > firstSpec.instanceGeneration,
                )
                assertNotEquals(firstSpec, secondSpec)

                // 3. Reload single network with non-TUN config change (latencyFirst) -> new Rust instance, same TUN fields
                val updatedNet =
                    baseNet.copy(
                        config = baseNet.config.copy(latencyFirst = true),
                    )
                networksSource.state.value = listOf(updatedNet)
                controller.startNetwork(updatedNet)
                awaitCondition { platform.tunSpecs.size >= 3 }
                val thirdSpec = platform.tunSpecs.last()
                assertEquals(secondSpec.ipv4Cidr, thirdSpec.ipv4Cidr)
                assertEquals(secondSpec.routes, thirdSpec.routes)
                assertTrue(
                    "Reloaded engine instance must bump instanceGeneration so setTunFd is re-invoked",
                    thirdSpec.instanceGeneration > secondSpec.instanceGeneration,
                )
                assertNotEquals(secondSpec, thirdSpec)
            } finally {
                controller.shutdown()
                engine.shutdown()
            }
        }

    @Test
    fun `TunPlanInputSnapshot rejects stale cache entry when instanceGeneration changes`() {
        val config =
            NetworkConfig(
                networkName = "mesh",
                networkingMethod = NetworkingMethod.Standalone,
            )
        val ipv4 = Ipv4Inet(address = Ipv4Addr(177246210), networkLength = 24)
        val info =
            NetworkInstanceRunningInfo(
                myNodeInfo = MyNodeInfo(virtualIpv4 = ipv4),
                running = true,
            )
        val snapshot =
            VpnController.TunPlanInputSnapshot(
                config = config,
                virtualIpv4 = ipv4,
                routes = emptyList(),
                planned = TunRoutePlanner.plan("mesh", config, info, instanceGeneration = 1L),
                instanceGeneration = 1L,
            )

        assertTrue(snapshot.matches(config, info, instanceGeneration = 1L))
        assertFalse(snapshot.matches(config, info, instanceGeneration = 2L))
    }

    @Test
    fun `failed background startVpnTun preserves foreground service logs error and recovers onAppForeground`() =
        runBlocking {
            val baseNet =
                SavedNetwork(
                    id = "mesh",
                    config =
                        NetworkConfig(
                            networkName = "mesh",
                            networkingMethod = NetworkingMethod.Standalone,
                            listenerUrls = listOf("tcp://0.0.0.0:11010"),
                        ),
                    enabled = true,
                )
            val engine =
                EasyTierEngine(
                    appContext = null,
                    nativeBridge = RunningInfoNativeBridge("mesh"),
                    ioDispatcher = Dispatchers.IO,
                )
            val settingsSource =
                FakeSettingsSource(
                    AppSettings(
                        enableVpn = true,
                        idleSleepMinutes = 0,
                    ),
                )
            val networksSource = FakeNetworksSource(listOf(baseNet))
            val platform =
                RecordingPlatformBridge().apply {
                    failNextStartVpnTun = IllegalStateException("ForegroundServiceStartNotAllowed")
                }
            val controller =
                VpnController(
                    engine = engine,
                    settingsSource = settingsSource,
                    networksSource = networksSource,
                    platform = platform,
                    connectivityMonitorFactory = { _, _ -> FakeConnectivityMonitor() },
                    screenSleepMonitorFactory = { _ -> FakeScreenSleepMonitor() },
                    dispatcher = Dispatchers.IO,
                    globalNetReloadDebounceMs = 30L,
                    selfPackageName = "com.easytier.android.native",
                )
            try {
                assertTrue(controller.startServiceWithNetworksAndAwait(listOf(baseNet)).isSuccess)
                awaitCondition { platform.errorLogs.isNotEmpty() }

                assertFalse("Failed startVpnTun must roll back establishedTunSpecs", controller.isTunEstablished())
                assertEquals("Foreground keepalive must remain active when startVpnTun fails", 0, platform.fgStopCalls.get())
                assertTrue(platform.tunSpecs.isEmpty())

                // App returns to foreground where FGS start is permitted -> automatically reconciles missing TUN.
                platform.failNextStartVpnTun = null
                controller.onAppForeground()
                awaitCondition {
                    controller.isTunEstablished() &&
                        platform.tunSpecs.size == 1 &&
                        platform.fgStopCalls.get() >= 1
                }
            } finally {
                controller.shutdown()
                engine.shutdown()
            }
        }
}
