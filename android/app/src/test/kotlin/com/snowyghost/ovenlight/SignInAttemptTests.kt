package com.snowyghost.ovenlight

import com.snowyghost.ovenlight.NodeManager.SignInAttempt
import com.snowyghost.ovenlight.NodeManager.SignInAttempt.Effect
import com.snowyghost.ovenlight.NodeManager.SignInAttempt.Event
import com.snowyghost.ovenlight.NodeManager.SignInStage
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every way a sign-in attempt can move, as one table: each state it can be in, against each event. */
class SignInAttemptTests {
    private val states = mapOf(
        "none" to SignInAttempt(),
        "start" to SignInAttempt(SignInStage.Starting),
        "start*" to SignInAttempt(SignInStage.Starting, offered = true),
        "slow" to SignInAttempt(SignInStage.Slow),
        "slow*" to SignInAttempt(SignInStage.Slow, offered = true),
        "failed" to SignInAttempt(SignInStage.Failed),
        "failed*" to SignInAttempt(SignInStage.Failed, offered = true),
        "open" to SignInAttempt(SignInStage.PageOpen, offered = true),
        "open+" to SignInAttempt(SignInStage.PageOpen, offered = true, keptAlive = true),
    )

    private val effects = mapOf("offer" to Effect.OfferPage, "back" to Effect.BackOut, "back?" to Effect.BackOutUnlessSignedIn)

    /** `*` the page has been offered, `+` it opened with the keep-alive; after a slash, what the manager does. */
    private val table = listOf(
        //          Tapped  PageArrived     Opened  OpenedKeptAlive PageGone Returned    Cancelled  Over  NodeFailed Slow     Limit
        "none       start   none            none    none            none     none        none       none  none       none     none",
        "start      start   start*/offer    start   start           start    start       none/back  none  failed     slow     start",
        "start*     start   start*          open    open+           none     start*      none/back  none  failed*    slow*    start*",
        "slow       start   slow*/offer     slow    slow            slow     slow        none/back  none  failed     slow     failed",
        "slow*      start   slow*           open    open+           none     slow*       none/back  none  failed*    slow*    failed*",
        "failed     start   failed*/offer   failed  failed          failed   failed      none/back  none  failed     failed   failed",
        "failed*    start   failed*         open    open+           none     failed*     none/back  none  failed*    failed*  failed*",
        "open       start   open            open    open            none     none        none/back  none  failed*    open     open",
        "open+      start   open+           open+   open+           none     none/back?  none/back  none  failed*    open+    open+",
    )

    @Test
    fun testEveryStateAgainstEveryEvent() {
        assertEquals(states.keys, table.map { it.split(Regex(" +")).first() }.toSet())
        for (row in table) {
            val cells = row.split(Regex(" +"))
            assertEquals(row, Event.entries.size + 1, cells.size)
            val from = states.getValue(cells.first())
            for ((event, cell) in Event.entries.zip(cells.drop(1))) {
                val next = states.getValue(cell.substringBefore('/'))
                val effect = if ('/' in cell) effects.getValue(cell.substringAfter('/')) else Effect.None
                assertEquals("${cells.first()} on $event", next to effect, from.on(event))
            }
        }
    }
}
