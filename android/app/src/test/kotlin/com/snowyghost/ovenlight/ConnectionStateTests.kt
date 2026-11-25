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
            node: NodeState = NodeState.Ready,
            answers: Map<String, Boolean>? = mapOf(coach to true),
        ) = NodeManager.isOffline(host, hasConnector = true, node, answers, listedOffline = false)
        assertFalse(tile())
        assertFalse("hosts compare normalized", tile("Interview-Coach.tailabc123.ts.net"))
        assertTrue(tile(answers = mapOf(coach to false)))
        assertTrue("not probed: its computer is offline", tile(answers = mapOf("other.tailabc123.ts.net" to true)))
        assertTrue("what a node records when nothing was left to probe", tile(answers = emptyMap()))
        assertFalse("nothing before the first probe", tile(answers = null))
        assertFalse("the launcher shows the connection itself", tile(node = NodeState.Connecting, answers = mapOf(coach to false)))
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
