package com.openrs.dash

import com.openrs.dash.ui.LinkUi
import com.openrs.dash.ui.headerLinkLabel
import com.openrs.dash.ui.linkTransport
import org.junit.Assert.assertEquals
import org.junit.Test

/** The header link pill's text (#787): the connection type joins LIVE, CONN and RCN only. */
class HeaderLinkLabelTest {
    @Test fun `the two connection methods`() {
        assertEquals("WiFi", linkTransport("WIFI"))
        assertEquals("BT", linkTransport("BLUETOOTH"))
    }

    @Test fun `LIVE, CONN and RCN carry the type`() {
        assertEquals("LIVE · WiFi", headerLinkLabel(LinkUi.LIVE, false, false, true, "WiFi"))
        assertEquals("CONN · BT", headerLinkLabel(LinkUi.CONNECTING, false, false, false, "BT"))
        assertEquals("RCN · WiFi", headerLinkLabel(LinkUi.RECONNECTING, false, false, false, "WiFi"))
    }

    @Test fun `OFF, a failed connect and an update download carry none`() {
        assertEquals("OFF", headerLinkLabel(LinkUi.OFFLINE, false, false, false, "WiFi"))
        assertEquals("OFF", headerLinkLabel(LinkUi.FAILED, false, false, false, "BT"))
        assertEquals("UPD", headerLinkLabel(LinkUi.LIVE, true, false, true, "WiFi"))
    }

    @Test fun `demo is always labelled and carries no type`() {
        assertEquals("DEMO", headerLinkLabel(LinkUi.LIVE, false, true, true, "WiFi"))
        assertEquals("DEMO · RCN", headerLinkLabel(LinkUi.RECONNECTING, false, true, false, "BT"))
    }

    @Test fun `no type when the header has no room`() {
        assertEquals("LIVE", headerLinkLabel(LinkUi.LIVE, false, false, true, null))
    }
}
