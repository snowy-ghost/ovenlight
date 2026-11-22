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
        "close0" to SignInAttempt(SignInStage.Closing, offered = true),
        "close1" to SignInAttempt(SignInStage.Closing, offered = true, polls = 1),
        "close2" to SignInAttempt(SignInStage.Closing, offered = true, polls = 2),
        "land" to SignInAttempt(SignInStage.Starting, offered = true, landed = true),
        "lslow" to SignInAttempt(SignInStage.Slow, offered = true, landed = true),
        "~start" to SignInAttempt(SignInStage.Starting, quiet = true),
        "~start*" to SignInAttempt(SignInStage.Starting, offered = true, quiet = true),
        "~slow" to SignInAttempt(SignInStage.Slow, quiet = true),
        "~slow*" to SignInAttempt(SignInStage.Slow, offered = true, quiet = true),
        "~open" to SignInAttempt(SignInStage.PageOpen, offered = true, quiet = true),
        "~open+" to SignInAttempt(SignInStage.PageOpen, offered = true, keptAlive = true, quiet = true),
        "out" to SignInAttempt(backingOut = true),
    )

    /** Begun with owner mode already on, which a back-out leaves on. */
    private val flagged = mapOf(
        "!start" to SignInAttempt(SignInStage.Starting, ownerWasEnabled = true),
        "!~start" to SignInAttempt(SignInStage.Starting, quiet = true, ownerWasEnabled = true),
    )

    private val effects = mapOf("offer" to Effect.OfferPage, "back" to Effect.BackOut, "wait" to Effect.Wait)

    /**
     * `*` the page has been offered, `+` it opened with the keep-alive, `~` begun from an app's
     * Connect cover, `!` begun with owner mode on, and closeN back from a kept-alive page with N
     * polls since that read no login, land a login control took that waits on the node and lslow
     * the same past its 8 second mark, out a back-out whose logout isn't settled; after a slash,
     * what the manager does. Tapped! and OnCover! are the taps with owner mode on; out takes them
     * as off, since its logout may still come.
     */
    private val table = listOf(
        //        Tapped  OnCover  PageArrived    Opened  KeptAlive  PageGone  Returned  Cancelled  Over  NodeFailed  Slow     Limit     StillAt   Holds    SurfaceGone  BackOutDone  Landed     Tapped!  OnCover!
        "none     start   ~start   none           none    none       none      none      none       none  none        none     none      none      none     none         none         none       !start   !~start",
        "start    start   ~start   start*/offer   start   start      start     start     out/back   none  failed      slow     start     start     start    start        start        start      start    ~start",
        "start*   start   ~start   start*         open    open+      none      start*    out/back   none  failed*     slow*    start*    start*    start*   start*       start*       start*     start    ~start",
        "slow     start   ~start   slow*/offer    slow    slow       slow      slow      out/back   none  failed      slow     failed    slow      slow     slow         slow         slow       start    ~start",
        "slow*    start   ~start   slow*          open    open+      none      slow*     out/back   none  failed*     slow*    failed*   slow*     slow*    slow*        slow*        slow*      start    ~start",
        "failed   start   ~start   failed*/offer  failed  failed     failed    failed    out/back   none  failed      failed   failed    failed    failed   failed       failed       failed     start    ~start",
        "failed*  start   ~start   failed*        open    open+      none      failed*   out/back   none  failed*     failed*  failed*   failed*   failed*  failed*      failed*      failed*    start    ~start",
        "open     start   ~start   open           open    open       none      none      out/back   none  failed*     open     open      open      open     open         open         open       start    ~start",
        "open+    start   ~start   open+          open+   open+      none      close0    out/back   none  failed*     open+    open+     open+     open+    open+        open+        open+      start    ~start",
        "close0   start   ~start   close0         close0  close0     close0    close0    out/back   none  out/back    close0   close0    close1    none     close0       close0       land/wait  start    ~start",
        "close1   start   ~start   close1         close1  close1     close1    close1    out/back   none  out/back    close1   close1    close2    none     close1       close1       land/wait  start    ~start",
        "close2   start   ~start   close2         close2  close2     close2    close2    out/back   none  out/back    close2   close2    out/back  none     close2       close2       land/wait  start    ~start",
        "~start   start   ~start   ~start*/offer  ~start  ~start     ~start    ~start    out/back   none  out/back    ~slow    ~start    ~start    ~start   out/back     ~start       ~start     start    ~start",
        "~start*  start   ~start   ~start*        ~open   ~open+     none      ~start*   out/back   none  out/back    ~slow*   ~start*   ~start*   ~start*  out/back     ~start*      ~start*    start    ~start",
        "~slow    start   ~start   ~slow*/offer   ~slow   ~slow      ~slow     ~slow     out/back   none  out/back    ~slow    out/back  ~slow     ~slow    out/back     ~slow        ~slow      start    ~start",
        "~slow*   start   ~start   ~slow*         ~open   ~open+     none      ~slow*    out/back   none  out/back    ~slow*   out/back  ~slow*    ~slow*   out/back     ~slow*       ~slow*     start    ~start",
        "~open    start   ~start   ~open          ~open   ~open      none      none      out/back   none  out/back    ~open    ~open     ~open     ~open    ~open        ~open        ~open      start    ~start",
        "~open+   start   ~start   ~open+         ~open+  ~open+     none      close0    out/back   none  out/back    ~open+   ~open+    ~open+    ~open+   ~open+       ~open+       ~open+     start    ~start",
        "land     start   ~start   land           land    land       land      land      out/back   none  none        lslow    land      land      land     land         land         land       start    ~start",
        "lslow    start   ~start   lslow          lslow   lslow      lslow     lslow     out/back   none  none        lslow    none      lslow     lslow    lslow        lslow        lslow      start    ~start",
        "out      start   ~start   out            out     out        out       out       out        none  out         out      out       out       out      out          none         out        start    ~start",
    )

    @Test
    fun testEveryPhaseMeetsEveryEvent() {
        assertEquals(states.keys, table.map { it.split(Regex(" +")).first() }.toSet())
        val columns = Event.entries.map { it to false } + listOf(Event.Tapped to true, Event.TappedOnCover to true)
        for (row in table) {
            val cells = row.split(Regex(" +"))
            assertEquals(row, columns.size + 1, cells.size)
            val from = states.getValue(cells.first())
            for ((column, cell) in columns.zip(cells.drop(1))) {
                val (event, ownerOn) = column
                val next = (states + flagged).getValue(cell.substringBefore('/'))
                val effect = if ('/' in cell) effects.getValue(cell.substringAfter('/')) else Effect.None
                assertEquals("${cells.first()} on $event, owner mode on: $ownerOn", next to effect, from.on(event, ownerOn))
            }
        }
    }

    /**
     * Begun with owner mode on, an attempt makes every move it would have made otherwise, still
     * marked, but a back-out only ends it: it undoes only what its tap turned on.
     */
    @Test
    fun testABackOutUndoesOnlyWhatTheTapTurnedOn() {
        for ((name, from) in states - "none" - "out") {
            val marked = from.copy(ownerWasEnabled = true)
            for (event in Event.entries) for (ownerOn in listOf(false, true)) {
                val (next, effect) = from.on(event, ownerOn)
                val expected = when {
                    effect == Effect.BackOut -> SignInAttempt() to Effect.None
                    next.stage == SignInStage.None -> next to effect
                    else -> next.copy(ownerWasEnabled = true) to effect
                }
                assertEquals("!$name on $event, owner mode on: $ownerOn", expected, marked.on(event, ownerOn))
            }
        }
    }
}
