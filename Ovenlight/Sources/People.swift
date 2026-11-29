import SwiftUI

/// A person or one of their apps or devices in a sharing list: a name, then a caption such
/// as "2 devices · opened today".
struct GuestPersonRow: View {
    let name: String
    let detail: String

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(name)
            Text(detail).font(.caption).foregroundStyle(Color.secondaryText)
        }
        .accessibilityElement(children: .combine)
    }
}

/// Everyone the owner shares with, across apps, those who opened one most recently first.
/// People who stopped gather at the end, where Select removes several at once, and their
/// devices leave the owner's Tailscale network.
struct SharingPeopleList: View {
    @EnvironmentObject private var registry: AppRegistry
    @ObservedObject private var sharing = OwnerSharing.shared
    @ObservedObject private var pilotLight = PilotLightStore.shared
    @State private var editMode = EditMode.inactive
    @State private var selection = Set<Ref>()
    @State private var removing: [Ref] = []
    @State private var working = false
    @State private var error: String?

    /// A person on one machine.
    struct Ref: Hashable {
        var machineID: String
        var person: String
    }

    private struct MachinePeople: Identifiable {
        var machine: OwnerSharing.Machine
        var people: [GuestPerson]
        var id: String { machine.id }
    }

    /// A person App Review's invite protects can't be chosen, and says why while choosing.
    static func detail(_ summary: String, selecting: Bool, reviewed: Bool) -> String {
        selecting && reviewed ? SharingCopy.cancelReview : summary
    }

    private var groups: [MachinePeople] {
        sharing.machines.map { MachinePeople(machine: $0, people: GuestPerson.byActivity($0.guests)) }.filter { !$0.people.isEmpty }
    }

    var body: some View {
        let groups = groups
        List(selection: $selection) {
            // With no one to list, the problem shows in the list's place instead.
            if let error = error ?? (groups.isEmpty && sharing.problem != nil ? nil : sharing.machines.lazy.compactMap(\.problem).first) {
                Section { ProblemLabel(error) }
                    .ovenlightRows()
            }
            if groups.isEmpty {
                if let problem = sharing.problem {
                    SharingProblemView(problem: problem)
                } else {
                    ContentUnavailableView {
                        Label("No One Yet", systemImage: "person.2")
                    } description: {
                        FormFooter { Text("People you share apps with appear here.") }
                    }
                    .ovenlightRows()
                }
            }
            ForEach(groups) { group in
                Section {
                    ForEach(group.people) { person in
                        let ref = Ref(machineID: group.machine.id, person: person.id)
                        let reviewed = group.machine.guests.hasOpenInvites(person.id, review: true)
                        let row = GuestPersonRow(name: person.name,
                                                 detail: Self.detail(person.summary(since: group.machine.guests.openedSince),
                                                                     selecting: editMode.isEditing, reviewed: reviewed))
                        // While selecting, a plain row: a link there shows dimmed.
                        Group {
                            if editMode.isEditing {
                                row
                            } else {
                                NavigationLink { SharingPersonView(machineID: group.machine.id, personID: person.id) } label: { row }
                            }
                        }
                        .tag(ref)
                        // Removing them would cancel App Review's unused invites: never in passing.
                        .selectionDisabled(reviewed)
                        .swipeActions {
                            // Not destructive, so the row stays while the confirmation asks.
                            Button("Remove") { removing = [ref] }
                                .tint(.red)
                        }
                    }
                } header: {
                    if groups.count > 1 { FormHeader { Text(group.machine.title(computers: pilotLight.computers)) } }
                } footer: {
                    FormFooter {
                        if group.id == groups.last?.id {
                            // A connector that doesn't note opens can't order them.
                            Text((group.machine.guests.openedSince == nil ? "" : "Those who opened your apps most recently come first. ")
                                 + "Removing someone also removes their devices from your Tailscale network.")
                        }
                    }
                }
                .ovenlightRows()
            }
        }
        .environment(\.editMode, $editMode)
        .ovenlightGroupedBackground()
        .navigationTitle(editMode.isEditing && !selection.isEmpty ? "\(selection.count) Selected" : "People")
        .announcing(error)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if !groups.isEmpty {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(editMode.isEditing ? "Done" : "Select") {
                        withAnimation {
                            editMode = editMode.isEditing ? .inactive : .active
                            selection = []
                        }
                    }
                    .disabled(working)
                }
            }
            if editMode.isEditing {
                ToolbarItem(placement: .bottomBar) {
                    if working {
                        WorkingIndicator("Removing")
                    } else {
                        Button("Remove", role: .destructive) { removing = Array(selection) }
                            .tint(.red)
                            .disabled(selection.isEmpty)
                    }
                }
            }
        }
        .refreshable {
            error = nil
            await sharing.refresh(apps: registry.apps)
        }
        .task { await sharing.refreshIfStale(apps: registry.apps) }
        .animation(.default, value: sharing.machines)
        // Whoever left the list (removed elsewhere, say) can't stay selected.
        .onChange(of: sharing.machines) {
            let listed = Set(groups.flatMap { group in group.people.map { Ref(machineID: group.id, person: $0.id) } })
            selection.formIntersection(listed)
        }
        .alert(removalTitle, isPresented: Binding(get: { !removing.isEmpty }, set: { if !$0 { removing = [] } })) {
            Button("Cancel", role: .cancel) {}
            Button("Remove", role: .destructive) {
                let refs = removing
                Task { await remove(refs) }
            }
        } message: {
            Text(removalMessage)
        }
    }

    /// The group links still open that these people, on one machine, joined through.
    private func openGroups(of refs: [Ref], on machine: OwnerSharing.Machine) -> [AdminInvite] {
        let people = Set(refs.filter { $0.machineID == machine.id }.map(\.person))
        return machine.guests.openGroups(of: machine.guests.guests.filter { $0.isActive && people.contains($0.person) })
    }

    private func name(_ ref: Ref) -> String {
        sharing.machines.first { $0.id == ref.machineID }
            .flatMap { GuestPerson.all($0.guests.guests).first { $0.id == ref.person }?.name } ?? "Them"
    }

    private var removalTitle: String {
        removing.count == 1 ? "Remove \(name(removing[0]))?" : "Remove \(removing.count) People?"
    }

    private var removalMessage: String {
        let who = removing.count == 1 ? name(removing[0]) : "They"
        func invited(review: Bool) -> Bool {
            removing.contains { ref in
                sharing.machines.contains { $0.id == ref.machineID && $0.guests.hasOpenInvites(ref.person, review: review) }
            }
        }
        let copies = sharing.machines.contains { machine in
            SharingCopy.keepsCopies(machine.guests.guests.filter { guest in
                guest.isActive && removing.contains { $0.machineID == machine.id && $0.person == guest.person }
            }, apps: machine.apps)
        }
        let links = sharing.machines.map { openGroups(of: removing, on: $0).count }.reduce(0, +)
        return SharingCopy.removal(who, copies: copies) + SharingCopy.groupLinksCanceled(links)
            + (invited(review: false) ? SharingCopy.invitesCanceled(review: invited(review: true)) : "")
    }

    private func remove(_ refs: [Ref]) async {
        guard !refs.isEmpty, await OwnerAuth.confirm(refs.count == 1 ? "Remove \(name(refs[0]))" : "Remove \(refs.count) people") else { return }
        working = true
        var problems: [String] = []
        if refs.contains(where: { ref in !sharing.machines.contains { $0.id == ref.machineID } }) {
            problems.append(AdminError.unreachable.message)
        }
        for machine in sharing.machines {
            let theirs = refs.filter { $0.machineID == machine.id }
            guard !theirs.isEmpty else { continue }
            guard let client = sharing.client(for: machine) else {
                problems.append(AdminError.unreachable.message)
                continue
            }
            for ref in theirs {
                do {
                    problems += try await client.removePerson(ref.person).errors ?? []
                } catch {
                    problems.append(AdminError.message(for: error))
                }
            }
            client.session.finishTasksAndInvalidate()
        }
        error = problems.first
        await sharing.refresh(apps: registry.apps)
        working = false
        withAnimation {
            selection = []
            editMode = .inactive
        }
    }
}

/// One person: when they last opened each app, and on each device when they have more than
/// one, with removing them from an app, a device they no longer use, or everything.
struct SharingPersonView: View {
    let machineID: String
    let personID: String

    @EnvironmentObject private var registry: AppRegistry
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var sharing = OwnerSharing.shared
    @State private var removing: Removal?
    @State private var moving: Moving?
    @State private var working = false
    /// Said and shown while a removal is under way.
    private static let removalLabel = "Removing"
    @State private var error: String?

    /// A device "This Is Someone Else" moves, and when it joined when they have several, with
    /// the machine and the person as they were when the sheet opened: the move can take the
    /// person off the list while the sheet still has its answer to show.
    struct Moving: Identifiable {
        var machine: OwnerSharing.Machine
        var person: GuestPerson
        var deviceID: String
        var joined: Date?
        var id: String { deviceID }
    }

    enum Removal: Equatable {
        case app(AdminApp)
        case device(String)
        case everything
    }

    /// `working`: a removal already under way, as a test starts one.
    init(machineID: String, personID: String, working: Bool = false) {
        self.machineID = machineID
        self.personID = personID
        _working = State(initialValue: working)
    }

    private var machine: OwnerSharing.Machine? { sharing.machines.first { $0.id == machineID } }
    private var person: GuestPerson? {
        machine.flatMap { machine in GuestPerson.all(machine.guests.guests).first { $0.id == personID } }
    }

    var body: some View {
        List {
            if let error = error ?? machine?.problem {
                Section { ProblemLabel(error) }
                    .ovenlightRows()
            }
            if let machine, let person {
                let since = machine.guests.openedSince
                Section {
                    ForEach(machine.apps.filter { app in person.guests.contains { $0.app == app.slug } }) { app in
                        let guests = person.guests.filter { $0.app == app.slug }
                        HStack(spacing: 12) {
                            AdminAppIcon(app: app)
                            GuestPersonRow(name: app.name, detail: GuestActivity(guests, since: since).caption)
                                .alignmentGuide(.listRowSeparatorLeading) { $0[.leading] }
                        }
                        // While a removal runs, the row waits for it, as the Remove button does.
                        .swipeActions {
                            if !working {
                                Button("Remove") { removing = .app(app) }
                                    .tint(.red)
                            }
                        }
                        .contextMenu {
                            if !working {
                                Button("Remove from \(app.name)", systemImage: "person.fill.xmark", role: .destructive) { removing = .app(app) }
                            }
                        }
                    }
                } header: {
                    FormHeader { Text("Apps") }
                }
                .ovenlightRows()
                let devices = Dictionary(grouping: person.guests, by: \.deviceId).values
                    .sorted { $0.map(\.claimedAt).min()! < $1.map(\.claimedAt).min()! }
                if devices.count > 1 {
                    Section {
                        let labels = SharingCopy.joinedLabels(devices.map { $0.map(\.claimedAt).min()! })
                        ForEach(Array(devices.enumerated()), id: \.element.first!.deviceId) { index, guests in
                            let joined = guests.map(\.claimedAt).min()!
                            let moves = machine.guests.canMove(guests)
                            GuestPersonRow(name: labels[index],
                                           detail: GuestActivity(guests, since: since).caption)
                                .swipeActions {
                                    if !working {
                                        Button("Remove") { removing = .device(guests[0].deviceId) }
                                            .tint(.red)
                                        if moves {
                                            Button(SharingCopy.someoneElse) {
                                                moving = Moving(machine: machine, person: person, deviceID: guests[0].deviceId, joined: joined)
                                            }
                                                .tint(.accentColor)
                                        }
                                    }
                                }
                                .contextMenu {
                                    if moves, !working {
                                        Button(SharingCopy.thisIsSomeoneElse, systemImage: "person.crop.circle.badge.questionmark") {
                                            moving = Moving(machine: machine, person: person, deviceID: guests[0].deviceId, joined: joined)
                                        }
                                    }
                                }
                        }
                    } header: {
                        FormHeader { Text("Devices") }
                    } footer: {
                        FormFooter {
                            Text("Swipe to remove a device they no longer use, such as an old phone. It leaves your Tailscale network.")
                        }
                    }
                    .ovenlightRows()
                }
                Section {
                    if working {
                        HStack { Spacer(); WorkingIndicator(Self.removalLabel, announces: false); Spacer() }
                    } else {
                        if devices.count == 1, let device = devices.first?.first?.deviceId, machine.guests.canMove(devices[0]) {
                            Button(SharingCopy.thisIsSomeoneElse) { moving = Moving(machine: machine, person: person, deviceID: device) }
                        }
                        Button("Remove \(person.name)", role: .destructive) { removing = .everything }
                    }
                }
                .ovenlightRows()
            } else if let problem = sharing.problem {
                SharingProblemView(problem: problem)
            } else if !working {
                ContentUnavailableView("Not Shared Anymore", systemImage: "person.slash")
                    .ovenlightRows()
            }
        }
        .ovenlightGroupedBackground()
        .navigationTitle(person?.name ?? "")
        .announcing(error)
        // The page says it, since the row with the spinner may be scrolled off and not built.
        .announcing(working ? Self.removalLabel : nil)
        .navigationBarTitleDisplayMode(.inline)
        .refreshable {
            error = nil
            await sharing.refresh(apps: registry.apps)
        }
        // A person whose only device moved is gone from the list: back to it.
        .sheet(item: $moving, onDismiss: { if person == nil, error == nil { dismiss() } }) { moving in
            MoveDeviceSheet(machine: moving.machine, person: moving.person, deviceID: moving.deviceID, joined: moving.joined) {
                await sharing.refresh(apps: registry.apps)
            }
        }
        .alert(removalTitle, isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } })) {
            Button("Cancel", role: .cancel) {}
            Button("Remove", role: .destructive) {
                if let removal = removing { Task { await remove(removal) } }
            }
        } message: {
            Text(removalMessage)
        }
    }

    /// The group links still open that the guests a removal takes joined through.
    private func openGroups(_ removal: Removal) -> [AdminInvite] {
        guard let machine, let person else { return [] }
        let guests = switch removal {
        case .app(let app): person.guests.filter { $0.app == app.slug }
        case .device(let id): person.guests.filter { $0.deviceId == id }
        case .everything: person.guests
        }
        return machine.guests.openGroups(of: guests)
    }

    private var name: String { person?.name ?? "" }

    private var removalTitle: String {
        switch removing {
        case .app(let app): SharingCopy.removeTitle(name, from: app.name)
        case .device: "Remove This Device?"
        case .everything, nil: "Remove \(name)?"
        }
    }

    private var removalMessage: String {
        let links = SharingCopy.groupLinksCanceled(removing.map { openGroups($0).count } ?? 0)
        return switch removing {
        case .app(let app):
            SharingCopy.removal(name, from: app.name, copies: app.guestsKeepCopies) + links
                + SharingCopy.invitesCanceled(machine?.guests, person: personID, app: app.slug, appName: app.name)
        case .device(let id):
            SharingCopy.removal(deviceOf: name, copies: keepsCopies(person?.guests.filter { $0.deviceId == id })) + links
        case .everything, nil:
            SharingCopy.removal(name, copies: keepsCopies(person?.guests)) + links + SharingCopy.invitesCanceled(machine?.guests, person: personID)
        }
    }

    private func keepsCopies(_ guests: [AdminGuest]?) -> Bool {
        SharingCopy.keepsCopies(guests ?? [], apps: machine?.apps ?? [])
    }

    private func remove(_ removal: Removal) async {
        guard let machine, let person else { return }
        let reason = switch removal {
        case .app(let app): SharingCopy.remove(person.name, from: app.name)
        case .device: "Remove \(person.name)’s device"
        case .everything: "Remove \(person.name)"
        }
        guard await OwnerAuth.confirm(reason) else { return }
        guard let client = sharing.client(for: machine) else {
            error = AdminError.unreachable.message
            return
        }
        defer { client.session.finishTasksAndInvalidate() }
        working = true
        do {
            let result = switch removal {
            case .app(let app): try await client.removeGuest(person, app: app.slug)
            case .device(let id): try await client.removeDevice(id)
            case .everything: try await client.removePerson(person.id)
            }
            error = result.errors?.first
        } catch {
            self.error = AdminError.message(for: error)
        }
        await sharing.refresh(apps: registry.apps)
        working = false
        // Gone from every app: back to the list, unless there's a problem to read here.
        if self.person == nil, error == nil { dismiss() }
    }
}

/// "This Is Someone Else": a guest device, with every app it has, goes to someone the owner
/// shares with or someone new, as when an invite meant for one person was opened by another.
struct MoveDeviceSheet: View {
    /// As it was when the sheet opened.
    let machine: OwnerSharing.Machine
    let person: GuestPerson
    let deviceID: String
    /// When the device joined, to tell it from the person's others.
    var joined: Date?
    let moved: () async -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var chosen: GuestPerson?
    @State private var name = ""
    @State private var working = false
    @State private var error: String?
    /// Moved, with what didn't go as it should shown in `error`.
    @State private var done = false

    private var trimmed: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var choices: [GuestPerson] { GuestPerson.invitable(in: machine.guests).filter { $0.id != person.id } }

    /// Someone already shared with who has the typed name: the connector would refuse the move,
    /// after Face ID.
    private var namesake: GuestPerson? { chosen == nil ? GuestPerson.namesake(of: name, in: machine.guests) : nil }

    /// Why Move waits, under the name, while an error isn't showing there instead.
    private var namesakeWarning: String? {
        guard let namesake, error == nil else { return nil }
        return Self.warning(for: namesake, moving: person, choices: choices)
    }

    static func warning(for namesake: GuestPerson, moving person: GuestPerson, choices: [GuestPerson]) -> String {
        namesake.id == person.id
            ? SharingCopy.ownNameWarning(person)
            : SharingCopy.namesakeWarning(namesake, listed: choices.contains { $0.id == namesake.id }, where: "above")
    }

    /// A section's header. The first one carries the question above it, in full, since an
    /// inline title cuts a long device name short. As a header, its text lines up with the
    /// headers' on every iOS.
    @ViewBuilder
    private func header(_ text: String, first: Bool) -> some View {
        if first {
            VStack(alignment: .leading, spacing: 24) {
                Text(SharingCopy.moveTitle(SharingCopy.device(of: person.name, joined: joined, titled: true)))
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(Color.primary)
                    .textCase(nil)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                FormHeader { Text(text) }
            }
            .padding(.top, 8)
        } else {
            FormHeader { Text(text) }
        }
    }

    private var target: AdminMoveTarget? {
        if let chosen { return .person(chosen.id) }
        guard namesake == nil else { return nil }
        return InviteLink.guestName(name).map { .new($0) }
    }

    var body: some View {
        NavigationStack {
            Form {
                if !choices.isEmpty {
                    Section {
                        ForEach(choices) { choice in
                            Button {
                                chosen = choice
                                name = ""
                                if !done { error = nil }
                            } label: {
                                LabeledContent(choice.name) {
                                    if chosen?.id == choice.id { Image(systemName: "checkmark").foregroundStyle(Color.accentColor).accessibilityHidden(true) }
                                }
                            }
                            .tint(.primary)
                            .accessibilityAddTraits(chosen?.id == choice.id ? .isSelected : [])
                        }
                    } header: {
                        header(SharingCopy.someoneYouShareWith, first: true)
                    }
                    .ovenlightRows()
                }
                Section {
                    TextField("Their name, like Sam", text: $name)
                        // Once a name is typed, VoiceOver would read only the name.
                        .accessibilityLabel("Name")
                        .textContentType(.name)
                        .textInputAutocapitalization(.words)
                        .autocorrectionDisabled()
                        .submitLabel(.done)
                        .onChange(of: name) {
                            if !name.isEmpty { chosen = nil }
                            // An error says why Move failed for the person it was for. Once
                            // moved, it says what didn't go as it should, and stays.
                            if !done { error = nil }
                        }
                        .onSubmit { Task { await move() } }
                } header: {
                    header(SharingCopy.someoneNew, first: choices.isEmpty)
                } footer: {
                    FormFooter {
                        NameProblemLabel(name: name, error: error) {
                            if let namesakeWarning {
                                Label(namesakeWarning, systemImage: "person.2.fill")
                                    .labelStyle(.warning)
                            } else {
                                Text(SharingCopy.moveFooter(SharingCopy.device(of: person.name, joined: joined), deviceID: deviceID, of: person,
                                                            to: chosen, in: machine.guests))
                            }
                        }
                    }
                }
                .ovenlightRows()
            }
            .ovenlightGroupedBackground()
            .announcing(error)
            .announcing(namesakeWarning)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(done ? "Done" : "Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    if working {
                        WorkingIndicator("Moving")
                    } else {
                        Button(SharingCopy.move) { Task { await move() } }
                            .disabled(target == nil || done)
                    }
                }
            }
        }
        .holdingLinks(working)
        .interactiveDismissDisabled(working)
    }

    private func move() async {
        guard let target, !working, !done else { return }
        error = nil
        guard await OwnerAuth.confirm("Move \(SharingCopy.device(of: person.name, joined: joined)) to \(chosen?.name ?? trimmed)") else { return }
        working = true
        defer { working = false }
        guard let client = OwnerSharing.shared.client(for: machine) else {
            error = AdminError.unreachable.message
            return
        }
        defer { client.session.finishTasksAndInvalidate() }
        do {
            let result = try await client.moveDevice(deviceID, to: target)
            await moved()
            // Moved, but the connector says what didn't go as it should, as a removal does.
            if let problem = result.errors?.first {
                error = problem
                done = true
            } else {
                dismiss()
            }
        } catch {
            self.error = AdminError.message(for: error)
        }
    }
}
