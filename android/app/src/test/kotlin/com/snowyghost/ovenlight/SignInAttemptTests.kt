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
        "close0" to SignInAttempt(SignInStage.Closing),
        "close1" to SignInAttempt(SignInStage.Closing, polls = 1),
        "close2" to SignInAttempt(SignInStage.Closing, polls = 2),
        "~start" to SignInAttempt(SignInStage.Starting, quiet = true),
        "~start*" to SignInAttempt(SignInStage.Starting, offered = true, quiet = true),
        "~slow" to SignInAttempt(SignInStage.Slow, quiet = true),
        "~slow*" to SignInAttempt(SignInStage.Slow, offered = true, quiet = true),
        "~open" to SignInAttempt(SignInStage.PageOpen, offered = true, quiet = true),
        "~open+" to SignInAttempt(SignInStage.PageOpen, offered = true, keptAlive = true, quiet = true),
    )

    private val effects = mapOf("offer" to Effect.OfferPage, "back" to Effect.BackOut)

    /**
     * `*` the page has been offered, `+` it opened with the keep-alive, `~` begun from an app's
     * Connect cover, and closeN back from a kept-alive page with N polls since that still read
     * the sign-in; after a slash, what the manager does.
     */
    private val table = listOf(
        //          Tapped  OnCover  PageArrived     Opened   KeptAlive PageGone Returned Cancelled  Over  NodeFailed  Slow     Limit      StillAt    SurfaceGone
        "none       start   ~start   none            none     none      none     none     none       none  none        none     none       none       none",
        "start      start   ~start   start*/offer    start    start     start    start    none/back  none  failed      slow     start      start      start",
        "start*     start   ~start   start*          open     open+     none     start*   none/back  none  failed*     slow*    start*     start*     start*",
        "slow       start   ~start   slow*/offer     slow     slow      slow     slow     none/back  none  failed      slow     failed     slow       slow",
        "slow*      start   ~start   slow*           open     open+     none     slow*    none/back  none  failed*     slow*    failed*    slow*      slow*",
        "failed     start   ~start   failed*/offer   failed   failed    failed   failed   none/back  none  failed      failed   failed     failed     failed",
        "failed*    start   ~start   failed*         open     open+     none     failed*  none/back  none  failed*     failed*  failed*    failed*    failed*",
        "open       start   ~start   open            open     open      none     none     none/back  none  failed*     open     open       open       open",
        "open+      start   ~start   open+           open+    open+     none     close0   none/back  none  failed*     open+    open+      open+      open+",
        "close0     start   ~start   close0          close0   close0    close0   close0   none/back  none  none/back   close0   close0     close1     close0",
        "close1     start   ~start   close1          close1   close1    close1   close1   none/back  none  none/back   close1   close1     close2     close1",
        "close2     start   ~start   close2          close2   close2    close2   close2   none/back  none  none/back   close2   close2     none/back  close2",
        "~start     start   ~start   ~start*/offer   ~start   ~start    ~start   ~start   none/back  none  none/back   ~slow    ~start     ~start     none/back",
        "~start*    start   ~start   ~start*         ~open    ~open+    none     ~start*  none/back  none  none/back   ~slow*   ~start*    ~start*    none/back",
        "~slow      start   ~start   ~slow*/offer    ~slow    ~slow     ~slow    ~slow    none/back  none  none/back   ~slow    none/back  ~slow      none/back",
        "~slow*     start   ~start   ~slow*          ~open    ~open+    none     ~slow*   none/back  none  none/back   ~slow*   none/back  ~slow*     none/back",
        "~open      start   ~start   ~open           ~open    ~open     none     none     none/back  none  none/back   ~open    ~open      ~open      ~open",
        "~open+     start   ~start   ~open+          ~open+   ~open+    none     close0   none/back  none  none/back   ~open+   ~open+     ~open+     ~open+",
    )

    @Test
    fun testEveryPhaseMeetsEveryEvent() {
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
