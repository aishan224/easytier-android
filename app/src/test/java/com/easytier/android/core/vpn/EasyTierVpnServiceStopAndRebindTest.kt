package com.easytier.android.core.vpn

import android.app.Service
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.ParcelFileDescriptor
import com.easytier.android.data.store.SplitTunnelMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EasyTierVpnServiceStopAndRebindTest {
    private fun sampleSpec(instanceGeneration: Long = 1L): TunSpec =
        TunSpec(
            instanceName = "mesh",
            ipv4Cidr = "10.144.144.2/24",
            routes = listOf("10.144.144.0/24"),
            magicDns = true,
            dnsZone = "mesh.et.net",
            mtu = 1380,
            splitTunnelMode = SplitTunnelMode.Off,
            splitTunnelApps = emptyList(),
            instanceGeneration = instanceGeneration,
        )

    private fun startIntentFor(
        service: EasyTierVpnService,
        spec: TunSpec,
    ): Intent =
        Intent(service, EasyTierVpnService::class.java)
            .putExtra(EasyTierVpnService.EXTRA_INSTANCE_NAME, spec.instanceName)
            .putExtra(EasyTierVpnService.EXTRA_IPV4, spec.ipv4Cidr)
            .putExtra(EasyTierVpnService.EXTRA_MAGIC_DNS, spec.magicDns)
            .putExtra(EasyTierVpnService.EXTRA_DNS_ZONE, spec.dnsZone)
            .putExtra(EasyTierVpnService.EXTRA_MTU, spec.mtu)
            .putExtra(EasyTierVpnService.EXTRA_SPLIT_TUNNEL_MODE, spec.splitTunnelMode.wireValue)
            .putExtra(EasyTierVpnService.EXTRA_INSTANCE_GENERATION, spec.instanceGeneration)
            .putStringArrayListExtra(
                EasyTierVpnService.EXTRA_SPLIT_TUNNEL_APPS,
                ArrayList(spec.splitTunnelApps),
            ).putStringArrayListExtra(
                EasyTierVpnService.EXTRA_PROXY_CIDRS,
                ArrayList(spec.routes),
            )

    @Test
    fun `stopTun immediately closes tun fd clears appliedSpec and stops self without onDestroy`() {
        val service = Robolectric.buildService(EasyTierVpnService::class.java).create().get()
        val tmp = File.createTempFile("easytier-tun-stop", ".tmp")
        val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            ReflectionHelpers.setField(service, "stopped", false)
            ReflectionHelpers.setField(service, "vpnInterface", pfd)
            ReflectionHelpers.setField(service, "appliedSpec", sampleSpec(instanceGeneration = 1L))

            // Simulate system_server holding BIND_AUTO_CREATE: onDestroy() is NOT invoked.
            EasyTierVpnService.stopTun(service)

            assertFalse("TUN file descriptor must be closed immediately", pfd.fileDescriptor.valid())
            assertNull(ReflectionHelpers.getField<ParcelFileDescriptor?>(service, "vpnInterface"))
            assertNull(ReflectionHelpers.getField<TunSpec?>(service, "appliedSpec"))
            assertTrue(ReflectionHelpers.getField<Boolean>(service, "stopped"))
            assertTrue(Shadows.shadowOf(service).isStoppedBySelf)
        } finally {
            runCatching { pfd.close() }
            service.onDestroy()
            tmp.delete()
        }
    }

    @Test
    fun `stopTun while foreground start is pending closes old tun immediately and defers stopSelf`() {
        val service = Robolectric.buildService(EasyTierVpnService::class.java).create().get()
        val tmp = File.createTempFile("easytier-tun-pending", ".tmp")
        val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
        val spec = sampleSpec(instanceGeneration = 1L)
        try {
            ReflectionHelpers.setField(service, "stopped", false)
            ReflectionHelpers.setField(service, "vpnInterface", pfd)
            ReflectionHelpers.setField(service, "appliedSpec", spec)

            // Queue a foreground start without running onStartCommand yet.
            EasyTierVpnService.start(service, spec.copy(instanceGeneration = 2L))
            EasyTierVpnService.stopTun(service)

            assertFalse("Old TUN fd must be closed immediately even when stop is deferred", pfd.fileDescriptor.valid())
            assertFalse("stopSelf must wait for onStartCommand to satisfy FGS contract", Shadows.shadowOf(service).isStoppedBySelf)

            val result = service.onStartCommand(startIntentFor(service, spec.copy(instanceGeneration = 2L)), 0, 1)
            assertEquals(Service.START_NOT_STICKY, result)
            assertTrue(Shadows.shadowOf(service).isStoppedBySelf)
        } finally {
            runCatching { pfd.close() }
            service.onDestroy()
            tmp.delete()
        }
    }

    @Test
    fun `onStartCommand re-establishes when instanceGeneration changes and clears startGate when unchanged`() =
        runBlocking {
            val service = Robolectric.buildService(EasyTierVpnService::class.java).create().get()
            val tmp = File.createTempFile("easytier-tun-rebind", ".tmp")
            val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            val baseSpec = sampleSpec(instanceGeneration = 1L)
            val tunMutex = ReflectionHelpers.getField<Mutex>(service, "tunMutex")
            try {
                ReflectionHelpers.setField(service, "stopped", false)
                ReflectionHelpers.setField(service, "vpnInterface", pfd)
                ReflectionHelpers.setField(service, "appliedSpec", baseSpec)

                // Same generation + identical spec: skip rebuild, but clear startGate pending start.
                EasyTierVpnService.start(service, baseSpec)
                val sameGenResult = service.onStartCommand(startIntentFor(service, baseSpec), 0, 1)
                assertEquals(Service.START_STICKY, sameGenResult)
                assertNull(ReflectionHelpers.getField<Job?>(service, "applyJob"))

                // Hold tunMutex so the launched applyJob suspends deterministically before establish()/JNI.
                tunMutex.withLock {
                    val bumpedSpec = baseSpec.copy(instanceGeneration = 2L)
                    val bumpedResult = service.onStartCommand(startIntentFor(service, bumpedSpec), 0, 2)
                    assertEquals(Service.START_STICKY, bumpedResult)

                    val launchedJob = ReflectionHelpers.getField<Job?>(service, "applyJob")
                    assertNotNull("New Rust instance generation must trigger TUN establish/setTunFd", launchedJob)
                    assertTrue(launchedJob!!.isActive)

                    // Cancel cleanly before releasing tunMutex so establish() never touches JNI.
                    service.stopVpn()
                    assertTrue(launchedJob.isCancelled)
                }
            } finally {
                runCatching { pfd.close() }
                service.onDestroy()
                tmp.delete()
            }
        }

    @Test
    fun `start rethrows foreground start failure and clears pending startGate`() {
        val service = Robolectric.buildService(EasyTierVpnService::class.java).create().get()
        val failingContext =
            object : ContextWrapper(service) {
                override fun startForegroundService(service: Intent): ComponentName? {
                    throw IllegalStateException("background FGS start blocked")
                }
            }
        try {
            var caught: Throwable? = null
            try {
                EasyTierVpnService.start(failingContext, sampleSpec(instanceGeneration = 1L))
            } catch (err: IllegalStateException) {
                caught = err
            }
            assertNotNull("EasyTierVpnService.start must rethrow FGS launch failure", caught)

            // startGate must be cleared so subsequent stopTun stops immediately rather than deferring.
            ReflectionHelpers.setField(service, "stopped", false)
            EasyTierVpnService.stopTun(service)
            assertTrue(Shadows.shadowOf(service).isStoppedBySelf)
        } finally {
            service.onDestroy()
        }
    }
}
