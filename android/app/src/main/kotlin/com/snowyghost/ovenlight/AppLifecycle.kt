package com.snowyghost.ovenlight

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coming and going, Android only: iOS suspends Ovenlight itself. An excursion is a trip out
 * that hands something back (Ovenlight's own Custom Tab, a picker, a lock prompt): for its first
 * five minutes polling goes on and no node closes, so a sign-in or a file pick finds everything
 * as it left it. Leaving (anything else, or an excursion past five minutes) pauses polling, and
 * after a minute away closes every node, whose state stays on disk.
 *
 * Android may freeze a cached process, so a timer can't be trusted to fire on time: the close
 * works from timestamps, and a return finishes a close that came due while frozen before
 * starting the nodes again.
 */
class AppLifecycle(
    private val scope: CoroutineScope,
    /** Milliseconds on a clock that counts while the phone sleeps. */
    private val now: () -> Long,
    /** Ovenlight left (true) or came back (false): nodes stop polling and pages' timers pause. */
    private val setAway: (Boolean) -> Unit,
    /** Ovenlight left: every page's microphone and camera streams end. An excursion (a file pick, the sign-in tab) keeps them for up to five minutes. */
    private val stopCapture: () -> Unit,
    private val closeNodes: suspend () -> Unit,
    /** Back in front: start closed nodes, look for apps and icons. */
    private val cameToFront: suspend () -> Unit,
) {
    private var excursionStartedAt: Long? = null
    private var forScreenLock = false
    private var leftAt: Long? = null
    /** The close of this time away has begun; it always runs to the end. */
    private var closing = false

    /** The activity is started: between [activityStarted] and [activityStopped]. */
    var started = false
        private set

    /** Away, by the leaving rules: an excursion's first five minutes don't count. */
    val isAway: Boolean get() = leftAt != null

    /** On a trip out that hands something back, within its five minutes. */
    val inExcursion: Boolean get() = excursionStartedAt != null && leftAt == null
    private var away: Job? = null

    /**
     * Ovenlight is about to send the person somewhere that hands a result back. [forScreenLock]
     * is the screen lock's own screen, which stops Ovenlight without the person leaving it, as a
     * fingerprint prompt drawn over it doesn't: back from it within its five minutes is no
     * return to the front.
     */
    fun beginExcursion(forScreenLock: Boolean = false) {
        excursionStartedAt = now()
        this.forScreenLock = forScreenLock
    }

    /**
     * A trip out handed its result back. One that never stopped the activity (a picker drawn
     * over it) ends here, since no return will; one that stopped it ends with that return.
     */
    fun excursionEnded() {
        if (away == null && leftAt == null) excursionStartedAt = null
    }

    /** The activity is in front again, which ends any excursion. */
    fun activityStarted() {
        started = true
        away?.cancel()
        away = null
        val closeDue = !closing && closeIsDue()
        val returned = !forScreenLock || leftAt != null || closeDue
        forScreenLock = false
        excursionStartedAt = null
        leftAt = null
        setAway(false)
        scope.launch {
            if (closeDue) close()
            if (returned) cameToFront()
        }
    }

    /** The activity stopped, not for a configuration change. */
    fun activityStopped() {
        started = false
        away?.cancel()
        // A close from an earlier time away says nothing about this one.
        closing = false
        val excursion = excursionStartedAt
        if (excursion == null) {
            leave(from = now())
            return
        }
        away = scope.launch {
            delay((excursion + EXCURSION_MILLIS - now()).coerceAtLeast(0))
            // From the excursion's five minutes, even when a freeze makes this run late.
            leave(from = excursion + EXCURSION_MILLIS)
        }
    }

    private fun leave(from: Long) {
        leftAt = from
        setAway(true)
        stopCapture()
        away = scope.launch {
            // A frozen process wakes here late or not at all, so the clock decides, not the timer.
            while (!closeIsDue()) delay(from + CLOSE_AFTER_MILLIS - now())
            close()
        }
    }

    /** Closes every node, all the way even if Ovenlight comes back meanwhile; the return then starts them again. */
    private suspend fun close() {
        closing = true
        withContext(NonCancellable) { closeNodes() }
    }

    private fun closeIsDue(): Boolean {
        val left = leftAt ?: excursionStartedAt?.let { it + EXCURSION_MILLIS } ?: return false
        return now() - left >= CLOSE_AFTER_MILLIS
    }

    companion object {
        const val EXCURSION_MILLIS = 5 * 60_000L
        const val CLOSE_AFTER_MILLIS = 60_000L
    }
}
