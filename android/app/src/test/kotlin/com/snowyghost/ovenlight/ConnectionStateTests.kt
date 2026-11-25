package com.snowyghost.ovenlight

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionStateTests {
    @Test
    fun testTilesFlagOnlyTailnetAppsThatDidNotAnswer() {
        val coach = "interview-coach.tailabc123.ts.net"
        fun tile(
            host: String = coach,
            connector: Boolean = true,
            node: NodeState = NodeState.Ready,
            answers: Map<String, Boolean>? = mapOf(coach to true),
            listed: Boolean = false,
            online: Boolean = true,
        ) = NodeManager.isOffline(host, connector, node, answers, listed, online)
        assertFalse(tile())
        assertFalse("hosts compare normalized", tile("Interview-Coach.tailabc123.ts.net"))
        assertTrue(tile(answers = mapOf(coach to false)))
        assertTrue("not probed: its computer is offline", tile(answers = mapOf("other.tailabc123.ts.net" to true)))
        assertTrue("what a node records when nothing was left to probe", tile(answers = emptyMap()))
        assertFalse("nothing before the first probe", tile(answers = null))
        assertFalse("the launcher shows the connection itself", tile(node = NodeState.Connecting, answers = mapOf(coach to false)))

        // An app with no connector, added by address: a look's answer says nothing of it.
        val nas = "nas.tailabc123.ts.net"
        assertFalse("its computer missing from the look", tile(nas, connector = false))
        assertFalse("its computer silent on the connector's port", tile(nas, connector = false, answers = mapOf(coach to true, nas to false)))
        assertFalse(tile(nas, connector = false, answers = null))
        assertTrue("the network lists its computer offline", tile(nas, connector = false, listed = true))
        assertTrue("the phone is offline", tile(nas, connector = false, online = false))
        assertFalse("the launcher shows the connection itself", tile(nas, connector = false, node = NodeState.Connecting, listed = true))
    }

    /** A phone with no network reaches none of its apps, though the node still reads ready and every computer answered its last probe: each tile shows it before the tap. */
    @Test
    fun testTilesFlagEveryAppWhileThePhoneIsOffline() {
        val coach = "interview-coach.tailabc123.ts.net"
        fun tile(node: NodeState, answers: Map<String, Boolean>?, phoneOnline: Boolean) =
            NodeManager.isOffline(coach, hasConnector = true, node, answers, listedOffline = false, phoneOnline)
        assertTrue(tile(NodeState.Ready, mapOf(coach to true), phoneOnline = false))
        assertTrue("nothing probed yet", tile(NodeState.Ready, null, phoneOnline = false))
        assertTrue("nor before the node is up", tile(NodeState.Connecting, null, phoneOnline = false))
        assertFalse(tile(NodeState.Ready, mapOf(coach to true), phoneOnline = true))
    }
}
