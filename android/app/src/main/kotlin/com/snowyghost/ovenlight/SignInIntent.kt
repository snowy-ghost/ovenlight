package com.snowyghost.ovenlight

import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch

/**
 * One tap from Use my own computers to Tailscale's sign-in page (SignInIntent on iPhone): owner
 * mode goes on, and the page opens as soon as the owner's node has its address. It gives up,
 * opening nothing, once the node fails or is past signing in already, owner mode goes off, or the
 * person moves on first: another screen or an app opens, the screen it began on closes, or
 * Ovenlight locks or is left ([giveUp]). Settings' switch turns owner mode on without it, so the
 * page never opens by itself from there.
 */
class SignInIntent(
    private val scope: CoroutineScope,
    private val ownerEnabled: StateFlow<Boolean>,
    private val ownerState: StateFlow<NodeState>,
    private val enableOwner: () -> Unit,
    private val router: Router,
    private val locked: StateFlow<Boolean>,
) {
    enum class Phase { Idle, AwaitingURL }

    private sealed interface Step {
        data object Wait : Step
        data object GiveUp : Step
        data class Open(val url: URI) : Step
    }

    private val mutablePhase = MutableStateFlow(Phase.Idle)
    val phase: StateFlow<Phase> = mutablePhase.asStateFlow()
    private var waiting: Job? = null
    private var turns = 0

    fun begin() {
        waiting?.cancel()
        val screen = router.sheet.value?.id
        val wasOff = !ownerEnabled.value
        // With owner mode just on, what the node said before is left behind until it says
        // something else, so a failure or a sign-in page from an earlier start can't end the wait.
        val before = ownerState.value
        val heard: Flow<NodeState?> = if (wasOff) ownerState.dropWhile { it == before }.onStart<NodeState?> { emit(null) } else ownerState
        if (wasOff) enableOwner()
        mutablePhase.value = Phase.AwaitingURL
        // A cancelled wait ends after the next has begun, and leaves its phase alone.
        val turn = ++turns
        waiting = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val step = combine(ownerEnabled, heard, router.sheet, router.openApp, locked) { enabled, state, sheet, app, locked ->
                    when {
                        !enabled || locked || app != null || sheet?.id != screen -> Step.GiveUp
                        state is NodeState.NeedsLogin -> Step.Open(state.url)
                        state == NodeState.Ready || state == NodeState.AwaitingApproval || state is NodeState.Failed -> Step.GiveUp
                        else -> Step.Wait
                    }
                }.first { it != Step.Wait }
                if (step is Step.Open) router.present(RootSheet.Login(step.url))
            } finally {
                if (turn == turns) mutablePhase.value = Phase.Idle
            }
        }
    }

    /** Ovenlight was left while it waited, which counts as moving on. */
    fun giveUp() {
        waiting?.cancel()
    }
}
