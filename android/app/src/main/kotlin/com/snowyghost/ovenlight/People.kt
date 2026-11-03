package com.snowyghost.ovenlight

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.format.DateTimeFormatter
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A person on one computer. */
internal data class PersonRef(val machineID: String, val person: String)

/**
 * Everyone the owner shares with, across apps, those who opened one most recently first. People
 * who stopped gather at the end, where selecting removes several at once (touch and hold a row,
 * or Select in the menu), and their devices leave the owner's Tailscale network.
 */
@Composable
internal fun SharingPeopleList(state: SharingState, place: SharingPlace, scroll: ScrollState, open: (SharingPage) -> Unit, back: () -> Unit, scope: CoroutineScope) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val machines by state.machines.collectAsState()
    val computers by state.computers.collectAsState()
    val groups = machines.map { it to GuestPerson.byActivity(it.guests) }.filter { it.second.isNotEmpty() }
    // On the screen's place, so the lock keeps a selection.
    var selecting by place::selecting
    val selection = place.selection
    var removing by remember { mutableStateOf(emptyList<PersonRef>()) }
    var openLinks by remember { mutableStateOf(emptyList<OpenLinks>()) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { state.refreshIfStale() }
    // Whoever left the list (removed elsewhere, say) can't stay selected.
    LaunchedEffect(groups) {
        val listed = groups.flatMap { (machine, people) -> people.map { PersonRef(machine.id, it.id) } }.toSet()
        selection.retainAll(listed)
    }
    val stopSelecting = {
        selecting = false
        selection.clear()
    }
    BackHandler(selecting, stopSelecting)

    fun name(ref: PersonRef): String = state.machines.value.firstOrNull { it.id == ref.machineID }
        ?.let { machine -> GuestPerson.all(machine.guests.guests).firstOrNull { it.id == ref.person }?.name } ?: resources.getString(R.string.people_them)

    /** The group links still open that these people, on one computer, joined through. */
    fun openGroups(refs: List<PersonRef>, machine: OwnerSharing.Machine): List<AdminRevokeResult.Group> {
        val people = refs.filter { it.machineID == machine.id }.map { it.person }.toSet()
        return machine.guests.openGroups(machine.guests.guests.filter { it.isActive && it.person in people })
    }

    suspend fun remove(refs: List<PersonRef>, stopping: Boolean) {
        val reason = if (refs.size == 1) {
            resources.getString(R.string.sharing_remove_person, name(refs[0]))
        } else {
            context.englishQuantity(R.plurals.people_reason_several, refs.size, refs.size)
        }
        if (refs.isEmpty() || !state.confirm(reason)) return
        working = true
        val problems = mutableListOf<String>()
        val left = mutableListOf<OpenLinks>()
        for (machine in state.machines.value) {
            val theirs = refs.filter { it.machineID == machine.id }
            if (theirs.isEmpty()) continue
            val offered = openGroups(theirs, machine)
            state.send(machine) { client ->
                val answered = mutableListOf<AdminRevokeResult.Group>()
                val errors = mutableListOf<String>()
                for (ref in theirs) {
                    try {
                        val result = client.removePerson(ref.person)
                        errors += result.errors.orEmpty()
                        answered += result.openGroups.filter { it !in answered }
                    } catch (failure: AdminError) {
                        errors += failure.message
                    }
                }
                OpenLinks.settle(AdminRevokeResult(emptyList(), errors, answered), offered, stopping, client) { left += OpenLinks(machine, it) }
            }?.let { problems += it }
        }
        error = problems.firstOrNull()
        openLinks = left
        state.refresh()
        working = false
        stopSelecting()
    }

    val title = if (selecting && selection.isNotEmpty()) englishPluralResource(R.plurals.people_selected, selection.size, selection.size) else stringResource(R.string.sharing_people)
    GroupedScreen(
        title, onBack = if (selecting) stopSelecting else back, scroll = scroll, refresh = state.refresh,
        navigationIcon = if (selecting) R.drawable.ic_close else R.drawable.ic_arrow_back,
        navigationLabel = stringResource(if (selecting) R.string.people_done_selecting else R.string.back),
        actions = {
            when {
                working -> {
                    val label = stringResource(R.string.people_removing)
                    Box(Modifier.size(48.dp).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    }
                }
                selecting -> IconButton(onClick = { removing = selection.toList() }, enabled = selection.isNotEmpty()) {
                    Icon(painterResource(R.drawable.ic_person_remove), contentDescription = stringResource(R.string.sharing_remove))
                }
                groups.isNotEmpty() -> {
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menu = true }) {
                            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.launcher_more))
                        }
                        RoundedMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.people_select)) }, onClick = {
                                menu = false
                                selecting = true
                            })
                        }
                    }
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            (error ?: machines.firstNotNullOfOrNull { it.problem })?.let { SharingError(it) }
            if (groups.isEmpty()) Unavailable(stringResource(R.string.sharing_no_one_yet), stringResource(R.string.people_no_one))
            for ((machine, people) in groups) {
                val last = machine.id == groups.last().first.id
                // A connector that doesn't note opens can't order them.
                val footer = listOfNotNull(
                    if (machine.guests.openedSince != null) stringResource(R.string.people_recent_first) else null,
                    stringResource(R.string.people_removing_footer),
                ).joinToString(" ")
                SettingsGroup(header = if (groups.size > 1) machine.title(computers) else null, footer = if (last) ({ Footer(footer) }) else null) {
                    for (person in people) {
                        val ref = PersonRef(machine.id, person.id)
                        // Removing them would cancel App Review's open review invites: never in passing.
                        val selectable = !machine.guests.hasOpenInvites(person.id, review = true)
                        val selected = ref in selection
                        row(person.id) { shape ->
                            SettingsRow(
                                shape, person.name,
                                // The checkbox is off for them: while choosing, the row says why.
                                supporting = if (selecting && !selectable) SharingCopy.cancelReview else person.summary(machine.guests.openedSince),
                                leading = if (selecting) ({ Checkbox(checked = selected, onCheckedChange = null, enabled = selectable) }) else null,
                                selected = if (selecting) selected else null,
                                trailing = if (selecting) {
                                    null
                                } else {
                                    {
                                        RowMenu(person.name) { close ->
                                            AppMenuItem(close, stringResource(R.string.sharing_remove_person, person.name), R.drawable.ic_person_remove, destructive = true) {
                                                removing = listOf(ref)
                                            }
                                        }
                                    }
                                },
                                onLongClick = if (!selecting && selectable && !working) ({
                                    selecting = true
                                    selection += ref
                                }) else null,
                                onLongClickLabel = stringResource(R.string.people_select),
                                onClick = when {
                                    !selecting -> ({ open(SharingPage.Person(machine.id, person.id)) })
                                    selectable -> ({ if (selected) selection -= ref else selection += ref })
                                    else -> null
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (removing.isNotEmpty()) {
        val refs = removing
        val who = if (refs.size == 1) name(refs[0]) else stringResource(R.string.people_they)
        fun invited(review: Boolean) = refs.any { ref -> machines.any { it.id == ref.machineID && it.guests.hasOpenInvites(ref.person, review = review) } }
        val copies = machines.any { machine ->
            SharingCopy.keepsCopies(machine.guests.guests.filter { guest -> guest.isActive && refs.any { it.machineID == machine.id && it.person == guest.person } }, machine.apps)
        }
        val message = stringResource(SharingCopy.removal(copies), who) + if (invited(review = false)) SharingCopy.invitesCanceled(review = invited(review = true)) else ""
        val links = machines.flatMap { openGroups(refs, it) }.toSet().size
        RemoveConfirmation(
            if (refs.size == 1) stringResource(R.string.remove_title, name(refs[0])) else englishPluralResource(R.plurals.people_remove_several_title, refs.size, refs.size),
            message, links, onDismiss = { removing = emptyList() },
        ) { stopping -> scope.launch { remove(refs, stopping) } }
    }
    OfferToStopLinks(openLinks, state, scope, onDone = { openLinks = emptyList() }, failed = { error = it })
}

/** What to remove from one person's page. */
private sealed interface Removal {
    data class App(val app: AdminApp) : Removal

    data class Device(val id: String) : Removal

    data object Everything : Removal
}

/**
 * One person: when they last opened each app, and on each device when they have more than one,
 * with removing them from an app, a device they no longer use, or everything.
 */
@Composable
internal fun SharingPersonView(state: SharingState, page: SharingPage.Person, place: SharingPlace, scroll: ScrollState, back: () -> Unit, scope: CoroutineScope) {
    val resources = LocalResources.current
    val machines by state.machines.collectAsState()
    fun person(machines: List<OwnerSharing.Machine>) =
        machines.firstOrNull { it.id == page.machineID }?.let { machine -> GuestPerson.all(machine.guests.guests).firstOrNull { it.id == page.personID } }
    val machine = machines.firstOrNull { it.id == page.machineID }
    // On the screen's place, so the lock keeps the move sheet open.
    var moving by place::moving
    // While the move sheet is up, the person as it was when it opened: a move can take them off the list.
    val person = person(machines) ?: moving?.person
    var removing by remember { mutableStateOf<Removal?>(null) }
    var openLinks by remember { mutableStateOf(emptyList<OpenLinks>()) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    /** The group links still open that the guests a removal takes joined through. */
    fun openGroups(removal: Removal): List<AdminRevokeResult.Group> {
        val found = person ?: return emptyList()
        val guests = when (removal) {
            is Removal.App -> found.guests.filter { it.app == removal.app.slug }
            is Removal.Device -> found.guests.filter { it.deviceId == removal.id }
            Removal.Everything -> found.guests
        }
        return machine?.guests?.openGroups(guests).orEmpty()
    }

    fun remove(removal: Removal, stopping: Boolean) = scope.launch {
        val found = person ?: return@launch
        val reason = when (removal) {
            is Removal.App -> resources.getString(R.string.person_reason_from, found.name, removal.app.name)
            is Removal.Device -> resources.getString(R.string.person_reason_device, found.name)
            Removal.Everything -> resources.getString(R.string.sharing_remove_person, found.name)
        }
        if (machine == null || !state.confirm(reason)) return@launch
        working = true
        val offered = openGroups(removal)
        error = state.change(machine) { client ->
            val result = when (removal) {
                is Removal.App -> client.removeGuest(found, removal.app.slug)
                is Removal.Device -> client.removeDevice(removal.id)
                Removal.Everything -> client.removePerson(found.id)
            }
            OpenLinks.settle(result, offered, stopping, client) { openLinks = listOf(OpenLinks(machine, it)) }
        }
        working = false
        // Gone from every app: back to the list, unless there's a problem to read here or links to offer to stop.
        if (person(state.machines.value) == null && error == null && openLinks.isEmpty()) back()
    }

    GroupedScreen(person?.name.orEmpty(), onBack = back, scroll = scroll, refresh = state.refresh) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            (error ?: machine?.problem)?.let { SharingError(it) }
            if (machine == null || person == null) {
                if (!working) state.problem?.let { Unavailable(stringResource(R.string.sharing_no_computers), it) } ?: Unavailable(stringResource(R.string.person_not_shared))
                return@Column
            }
            val since = machine.guests.openedSince
            SettingsGroup(header = stringResource(R.string.sharing_apps)) {
                for (app in machine.apps.filter { app -> person.guests.any { it.app == app.slug } }) {
                    row(app.slug) { shape ->
                        SettingsRow(
                            shape, app.name, supporting = GuestActivity(person.guests.filter { it.app == app.slug }, since).caption,
                            leading = { AdminAppIcon(state, app) },
                            trailing = {
                                RowMenu(app.name) { close ->
                                    AppMenuItem(close, stringResource(R.string.sharing_remove), R.drawable.ic_person_remove, destructive = true) { removing = Removal.App(app) }
                                }
                            },
                        )
                    }
                }
            }
            val hours24 = hours24()
            val devices = person.guests.groupBy { it.deviceId }.values.sortedBy { guests -> guests.minOf { it.claimedAt } }
            if (devices.size > 1) {
                SettingsGroup(header = stringResource(R.string.person_devices), footer = { Footer(stringResource(R.string.person_devices_footer)) }) {
                    // Two devices that joined the same day would read alike, so those also say the time.
                    val days = devices.groupingBy { guests -> joinedDay.format(guests.minOf { it.claimedAt }.atZone(ZoneId.systemDefault())) }.eachCount()
                    for (guests in devices) {
                        row(guests.first().deviceId) { shape ->
                            val at = guests.minOf { it.claimedAt }.atZone(ZoneId.systemDefault())
                            val joined = stringResource(R.string.person_joined, joinedWhen(at, days.getValue(joinedDay.format(at)) > 1, hours24))
                            SettingsRow(
                                shape, joined, supporting = GuestActivity(guests, since).caption,
                                trailing = {
                                    RowMenu(joined) { close ->
                                        if (machine.guests.canMove(guests)) {
                                            AppMenuItem(close, SharingCopy.thisIsSomeoneElse, R.drawable.ic_edit) {
                                                moving = Moving(machine, person, guests[0].deviceId, guests.minOf { it.claimedAt })
                                            }
                                        }
                                        AppMenuItem(close, stringResource(R.string.sharing_remove), R.drawable.ic_delete, destructive = true) { removing = Removal.Device(guests[0].deviceId) }
                                    }
                                },
                            )
                        }
                    }
                }
            }
            SettingsGroup {
                val only = devices.singleOrNull()?.takeIf(machine.guests::canMove)?.first()?.deviceId
                if (only != null && !working) {
                    row { shape -> SettingsRow(shape, SharingCopy.thisIsSomeoneElse, color = MaterialTheme.colorScheme.primary, onClick = { moving = Moving(machine, person, only) }) }
                }
                row { shape ->
                    if (working) {
                        // In the row's place, its size and on its background.
                        Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape).background(LocalOvenColors.current.groupedRow), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                        }
                    } else {
                        SettingsRow(shape, stringResource(R.string.sharing_remove_person, person.name), color = MaterialTheme.colorScheme.error, onClick = { removing = Removal.Everything })
                    }
                }
            }
        }
    }

    val removal = removing
    if (removal != null && person != null) {
        val name = person.name
        val title = when (removal) {
            is Removal.App -> stringResource(R.string.person_remove_from_title, name, removal.app.name)
            is Removal.Device -> stringResource(R.string.person_remove_device_title)
            Removal.Everything -> stringResource(R.string.remove_title, name)
        }
        val message = when (removal) {
            is Removal.App -> stringResource(SharingCopy.removalFromApp(removal.app.guestsKeepCopies), name, removal.app.name) +
                SharingCopy.invitesCanceled(machine?.guests, page.personID, removal.app.slug, removal.app.name)
            is Removal.Device -> stringResource(SharingCopy.removalOfDevice(SharingCopy.keepsCopies(person.guests.filter { it.deviceId == removal.id }, machine?.apps.orEmpty())), name)
            Removal.Everything -> stringResource(SharingCopy.removal(SharingCopy.keepsCopies(person.guests, machine?.apps.orEmpty())), name) +
                SharingCopy.invitesCanceled(machine?.guests, page.personID)
        }
        RemoveConfirmation(title, message, openGroups(removal).size, onDismiss = { removing = null }) { stopping -> remove(removal, stopping) }
    }
    OfferToStopLinks(
        openLinks, state, scope, failed = { error = it },
        onDone = {
            openLinks = emptyList()
            // Gone from every app, once the links it left are dealt with: back to the list.
            if (person(state.machines.value) == null && error == null) back()
        },
    )
    val move = moving
    if (move != null) {
        MoveDeviceSheet(state, move.machine, move.person, move, scope, onMoved = { moving = move.copy(movedWith = it) }) {
            moving = null
            // A person whose only device moved is gone from the list: back to it.
            if (person(state.machines.value) == null && error == null) back()
        }
    }
}

/**
 * A device "This is someone else" moves, with the machine and person as they were when the sheet
 * opened (the move can take the person off the list), and when it joined when they have several.
 * [movedWith]: moved, with what didn't go as it should, which the sheet then shows with Done.
 */
internal data class Moving(val machine: OwnerSharing.Machine, val person: GuestPerson, val deviceID: String, val joined: Instant? = null, val movedWith: String? = null)

/**
 * "This is someone else": a guest device, with every app it has, goes to someone the owner
 * shares with or someone new, as when an invite meant for one person was opened by another.
 * [machine] and [person] are as they were when it opened. A move that went with errors goes to
 * [onMoved], for the screen's place to keep through the lock.
 */
@Composable
private fun MoveDeviceSheet(
    state: SharingState, machine: OwnerSharing.Machine, person: GuestPerson, moving: Moving, scope: CoroutineScope, onMoved: (String) -> Unit, onDismiss: () -> Unit,
) {
    val name = rememberTextFieldState()
    // Gone with the keyboard up, say at the lock, its stale back callback would swallow the next Back.
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(Unit) { onDispose { keyboard?.hide() } }
    val choices = remember(machine) { GuestPerson.invitable(machine.guests).filter { it.id != person.id } }
    var chosenID by rememberSaveable { mutableStateOf<String?>(null) }
    val chosen = choices.firstOrNull { it.id == chosenID }
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    val done = moving.movedWith != null
    // Once moved, what didn't go as it should stays.
    val error = moving.movedWith ?: failed
    val typed = InviteLink.guestName(name.text.toString())
    // Typing a name is choosing someone new. An error says why Move failed for the person it was for.
    LaunchedEffect(name) {
        snapshotFlow { name.text.toString() }.collect {
            if (it.isNotEmpty()) chosenID = null
            failed = null
        }
    }
    // Someone already shared with who has the typed name: the connector would refuse the move, after the screen lock.
    val namesake = if (chosen == null) GuestPerson.namesake(name.text.toString(), machine.guests) else null
    val target = chosen?.let { AdminMoveTarget.Person(it.id) } ?: typed?.takeIf { namesake == null }?.let { AdminMoveTarget.New(it) }
    val device = SharingCopy.device(person.name, moving.joined)
    fun move() {
        val to = target ?: return
        if (working || done) return
        failed = null
        // From the first tap, so a second one during the screen lock can't move it twice.
        working = true
        scope.launch {
            if (state.confirm(SharingCopy.moveReason(device, chosen?.name ?: typed.orEmpty()))) {
                var moved = false
                val problem = state.send(machine) { client -> client.moveDevice(moving.deviceID, to).also { moved = true }.errors }
                if (moved) state.refresh()
                when {
                    problem == null -> onDismiss()
                    // Moved, but the connector says what didn't go as it should, as a removal does.
                    moved -> onMoved(problem)
                    else -> failed = problem
                }
            }
            working = false
        }
    }
    Dialog(
        onDismissRequest = { if (!working) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnBackPress = !working),
    ) {
        FullScreenDialogBars()
        GroupedScreen(
            SharingCopy.moveTitle(device), onBack = { if (!working) onDismiss() }, scroll = rememberScrollState(),
            navigationIcon = R.drawable.ic_close, navigationLabel = stringResource(R.string.close),
            actions = {
                if (working) {
                    val label = stringResource(R.string.people_moving)
                    Box(Modifier.size(48.dp).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    }
                } else if (done) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.join_done)) }
                } else {
                    TextButton(onClick = ::move, enabled = target != null) { Text(SharingCopy.move) }
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                if (choices.isNotEmpty()) {
                    SettingsGroup(header = SharingCopy.someoneYouShareWith, choices = true) {
                        for (choice in choices) {
                            row(choice.id) { shape ->
                                val picked = chosenID == choice.id
                                SettingsRow(
                                    shape, choice.name, leading = { RadioButton(selected = picked, onClick = null) }, picked = picked,
                                    onClick = {
                                        chosenID = choice.id
                                        name.clearText()
                                        failed = null
                                    },
                                )
                            }
                        }
                    }
                }
                Column {
                    Text(
                        SharingCopy.someoneNew, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).semantics { heading() },
                    )
                    // Or why Move waits for another name.
                    val problem = error ?: ConnectionCopy.nameProblem(name.text.toString())
                    OutlinedTextField(
                        name,
                        label = { Text(stringResource(R.string.sharing_their_name)) },
                        lineLimits = TextFieldLineLimits.SingleLine,
                        isError = problem != null || namesake != null,
                        // A failed move is announced: the connector's words, such as a name already taken.
                        supportingText = {
                            if (problem != null) FieldWarning(problem)
                            else if (namesake != null) Text(
                                if (namesake.id == person.id) SharingCopy.ownNameWarning(person) else SharingCopy.namesakeWarning(namesake, listed = choices.any { it.id == namesake.id }, place = "above"),
                            )
                            else Text(SharingCopy.moveFooter(device, moving.deviceID, person, chosen, machine.guests))
                        },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                        onKeyboardAction = { move() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** "Oct 14, 2026", as iOS's abbreviated date; the app isn't localized, so it's English as the rest. */
private val joinedDay = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

/** The day [at] a device joined, and with [withTime] (two devices of one person that joined the same day) its time on the phone's clock: "Oct 14, 2026, 3:42 PM", or "15:42" on a 24-hour one. */
internal fun joinedWhen(at: ZonedDateTime, withTime: Boolean, hours24: Boolean): String =
    joinedDay.format(at) + if (withTime) ", " + clockTime(at.toLocalTime(), hours24) else ""
