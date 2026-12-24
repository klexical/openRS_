package com.openrs.dash

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import com.openrs.dash.diagnostics.DiagnosticLogger
import com.openrs.dash.service.CanDataService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * #324 at the service's seam (real CanDataService under Robolectric, no adapter): readiness is "a Wi-Fi network is joined",
 * whichever network is the default, so a manual Connect starts while mobile data is the default; and only the network the
 * connection is bound to ends it when it goes away.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = OpenRSDashApp::class)
class AdapterNetworkServiceTest {
    private val controller = TestServices.controller()
    private val service get() = controller.get()
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val cm get() = ctx.getSystemService(ConnectivityManager::class.java)
    private fun lines(type: String) = DiagnosticLogger.sessionEvents.filter { it.type == type }.map { it.message }
    private fun field(name: String) = CanDataService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun connectionRunning() = (field("connectionJob").get(service) as kotlinx.coroutines.Job?)?.isActive == true

    private fun wifiMethod() {
        ctx.getSharedPreferences("openrs_settings", Context.MODE_PRIVATE).edit().putString("connection_method", "WIFI").commit()
    }

    /** Mobile data is the default network; [wifiIds] are joined Wi-Fi networks with no internet (an adapter's access point). */
    private fun networks(vararg wifiIds: Int): List<Network> {
        val shadow = shadowOf(cm)
        shadow.clearAllNetworks()
        val mobile = ShadowNetwork.newInstance(100)
        val mobileInfo = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_MOBILE, 0, true,
            NetworkInfo.State.CONNECTED)
        shadow.addNetwork(mobile, mobileInfo)
        shadow.setNetworkCapabilities(mobile, ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR) })
        shadow.setActiveNetworkInfo(mobileInfo)
        return wifiIds.map { id ->
            ShadowNetwork.newInstance(id).also { net ->
                shadow.addNetwork(net, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0,
                    true, NetworkInfo.State.CONNECTED))
                shadow.setNetworkCapabilities(net, ShadowNetworkCapabilities.newInstance().also {
                    shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI) })
            }
        }
    }

    @Before fun fresh() { DiagnosticLogger.sessionStart("test", 0, prefs = null) }
    @org.junit.After fun destroyServices() { TestServices.destroyAll() }

    @Test fun `a manual Connect starts while mobile data is the default network and a Wi-Fi network is joined`() {
        wifiMethod(); networks(7)
        controller.create()
        DiagnosticLogger.sessionStart("test", 0, prefs = null)
        val shown = service.startConnection()
        assertNull("nothing to show on screen", shown)
        assertTrue("a connection job runs", connectionRunning())
        assertTrue(lines(DiagnosticLogger.EVENT_LINK_START_REFUSED).toString(),
            lines(DiagnosticLogger.EVENT_LINK_START_REFUSED).none { "Connect" in it })
    }

    @Test fun `a manual Connect with no Wi-Fi network says so on screen`() {
        wifiMethod(); networks()
        controller.create()
        assertEquals(CanDataService.NO_WIFI_MESSAGE, service.startConnection())
        assertTrue(lines(DiagnosticLogger.EVENT_LINK_START_REFUSED).any { it == "not started (Connect): no Wi-Fi network" })
    }

    @Test fun `another Wi-Fi network going away leaves the connection running`() {
        wifiMethod(); val (adapter, other) = networks(7, 8)
        controller.create()
        field("boundNetwork").set(service, adapter)
        DiagnosticLogger.sessionStart("test", 0, prefs = null)
        (field("wifiCallback").get(service) as ConnectivityManager.NetworkCallback).onLost(other)
        assertTrue(lines(DiagnosticLogger.EVENT_LINK_STOP_IDLE).toString(), lines(DiagnosticLogger.EVENT_LINK_STOP_IDLE).none { "WIFI_LOST" in it })
        assertEquals(adapter, field("boundNetwork").get(service))
    }

    @Test fun `requests to the adapter use the connection's adapter network, not another joined Wi-Fi network (#751)`() {
        wifiMethod(); val (other, adapter) = networks(7, 8)
        controller.create()
        field("boundNetwork").set(service, adapter)              // the adapter network found for this connection (a retry keeps it)
        assertNull(service.startConnection())
        assertTrue("a connection job runs", connectionRunning())
        // Drive-mode, ESC and start-stop requests, the adapter status request and the reboot all take their socket here
        assertEquals("the connection's network", adapter, com.openrs.dash.can.FirmwareApi.findWifiNetwork(ctx))
        service.stopConnection(com.openrs.dash.service.LinkStopReason.USER_DISCONNECT)
        assertEquals("with no connection: a joined Wi-Fi network, as before", other, com.openrs.dash.can.FirmwareApi.findWifiNetwork(ctx))
    }

    @Test fun `the bound network going away stops the connection with WIFI_LOST`() {
        wifiMethod(); val (adapter) = networks(7)
        controller.create()
        field("boundNetwork").set(service, adapter)
        (field("wifiCallback").get(service) as ConnectivityManager.NetworkCallback).onLost(adapter)
        assertTrue(lines(DiagnosticLogger.EVENT_LINK_STOP_IDLE).toString(), lines(DiagnosticLogger.EVENT_LINK_STOP_IDLE).any { "reason=WIFI_LOST" in it })
    }

    @Test fun `controls follow the verified retry or handover and expire before teardown finishes`() {
        wifiMethod()
        val network = networks(8).single()
        val settings = ctx.getSharedPreferences("openrs_settings", Context.MODE_PRIVATE)
        settings.edit().putString("wican_host", "127.0.0.1").commit()
        controller.create()
        // Build the service sender without starting a real reconnect job that races this controlled lifecycle.
        val factory = CanDataService::class.java.declaredMethods.single { it.name == "buildConnection" }
        factory.isAccessible = true
        val lost: (Long) -> Unit = {}
        val conn = factory.invoke(service, lost, null, network, null) as com.openrs.dash.can.SlcanConnection
        field("boundNetwork").set(service, network)
        field("connection").set(service, conn)
        val link = CanDataService.link
        link.publish(link.begin(), com.openrs.dash.can.LinkPhase.CONNECTED) {}
        // Keep all sockets closed. Reproduce the transport identities from a retry after a settings edit.
        fun bind(transport: com.openrs.dash.can.SlcanTransport): Pair<String, com.openrs.dash.can.CommandPermit> {
            for (key in listOf("_transport", "verifiedTransport")) {
                conn.javaClass.getDeclaredField(key).apply { isAccessible = true }.set(conn, transport)
            }
            val sender = requireNotNull(service.firmwareApi)
            val inner = sender.javaClass.getDeclaredField("inner").apply { isAccessible = true }.get(sender)
            val host = inner.javaClass.getDeclaredField("host").apply { isAccessible = true }.get(inner) as String
            val permit = sender.javaClass.getDeclaredField("permit").apply { isAccessible = true }.get(sender)
            return host to (permit as com.openrs.dash.can.CommandPermit)
        }
        fun peer(transport: com.openrs.dash.can.SlcanTransport, ip: String): com.openrs.dash.can.SlcanTransport {
            val socket = object : java.net.Socket() {
                override fun getInetAddress(): java.net.InetAddress = java.net.InetAddress.getByName(ip)
            }
            transport.javaClass.getDeclaredField("socket").apply { isAccessible = true }.set(transport, socket)
            return transport
        }
        val (first, old) = bind(peer(com.openrs.dash.can.TcpSlcanTransport("adapter.local"), "127.0.0.1"))
        assertEquals("127.0.0.1", first)
        assertTrue(old.valid())
        settings.edit().putString("wican_host", "127.0.0.2").commit()
        val retry = com.openrs.dash.can.AlreadyOpenTransport(
            peer(com.openrs.dash.can.WebSocketSlcanTransport("other.local"), "127.0.0.2"))
        val (second, current) = bind(retry)
        assertEquals("127.0.0.2", second)
        assertFalse(old.valid())
        assertTrue(current.valid())
        link.end(com.openrs.dash.can.LinkPhase.OFF)
        assertFalse(current.valid())
        service.stopConnection(com.openrs.dash.service.LinkStopReason.USER_DISCONNECT)
    }
}
