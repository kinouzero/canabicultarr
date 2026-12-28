import SwiftUI

struct ConnectionView: View {
    private let close: () -> Void
    @Environment(\.scenePhase) private var phase
    @Binding private var appearance: NativeAppearance
    @State private var account: ServerAccount
    @AppStorage("openServer") private var openServer = false
    @State private var saved = true
    @State private var profile: ConnectionState?
    @State private var job: Task<Void, Never>?
    @State private var error: String?
    @State private var confirming = false
    @State private var localOnly = false
    @State private var path: [WorkspaceRoute] = []
    @State private var section: ConnectionSection?
    @State private var menuHome: WorkspacePanel?
    @State private var showMenu = false
    @State private var revision = 0
    @State private var workspaceChanged = false

    init(directory: URL, appearance: Binding<NativeAppearance>, close: @escaping () -> Void) {
        self.close = close
        _appearance = appearance
        let bridge = ConnectionBridge(directory: directory)
        _account = State(initialValue: ServerAccount(store: KeychainStore(), call: bridge.call))
    }

    private func workspace(_ profile: ConnectionState) -> WorkspaceSource {
        .connected(account, origin: profile.origin, changed: { workspaceChanged = true }, denied: denied)
    }

    var body: some View {
        NavigationStack(path: $path) {
            Group {
                if let profile, profile.error == nil {
                    ConnectedHome(account: account, state: profile, appearance: $appearance,
                                  revision: revision, busy: job != nil,
                                  open: { path.append($0) }, section: { section = $0 },
                                  refresh: refresh, denied: denied, home: $menuHome, showMenu: $showMenu)
                        .workspaceDestinations(source: workspace(profile), path: $path, root: "serverHome") { path = [] }
                        .navigationDestination(item: $section) { selected in
                            if let current = self.profile { companion(selected, state: current) }
                        }
                } else {
                    signIn.frame(maxWidth: 620).frame(maxWidth: .infinity)
                }
            }
            .background(CultivationBackground())
            .onChange(of: path) { _, next in
                if next.isEmpty && workspaceChanged {
                    workspaceChanged = false
                    refresh()
                }
            }
        }
        .environment(\.connectedMenu, menuHome == nil ? nil : $showMenu)
        .connectedDrawer(isPresented: $showMenu, home: menuHome, state: profile, appearance: $appearance,
                         current: section == nil ? path.last : nil, companion: section,
                         signOut: { localOnly = false; confirming = true }, dashboard: { section = nil; path = [] },
                         open: { section = nil; path = [$0] },
                         // Push device tools over the current page. Popping that page in the
                         // same transaction would also discard the new SwiftUI destination.
                         section: { section = $0 })
        .environment(\.connectedSource, profile.map(workspace))
        #if os(macOS)
        .frame(minWidth: 480, idealWidth: 1120, minHeight: 520, idealHeight: 800)
        #endif
        .onAppear { unlock() }
        .onDisappear { lock() }
        .onChange(of: phase) { _, phase in
            #if os(macOS)
            let left = phase != .active && (profile != nil || (!saved && job != nil))
            #else
            let left = phase == .background && (saved || job != nil)
            #endif
            if left {
                lock()
                close()
            }
        }
        .alert(label(localOnly ? "forget" : "disconnect"), isPresented: $confirming) {
            Button(label("cancel"), role: .cancel) {}
            Button(label(localOnly ? "forget" : "disconnect"), role: .destructive) {
                let pending = profile?.pending != 0
                perform {
                    try await account.disconnect(localOnly: localOnly, confirmPending: pending)
                    return nil
                }
            }
        } message: {
            let warning = profile?.pending == 0 ? "" : "\n\n" + label("pendingWarning")
            Text(label(localOnly ? "forgetWarning" : "disconnectWarning") + warning)
        }
    }

    private var signIn: some View {
        Form {
            if let failure = error ?? profile?.error ?? profile?.issue {
                Label(label(failure), webIcon: "warning")
                    .foregroundStyle(.red)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let profile {
                connectionDetails(profile)
            } else if saved {
                if job == nil {
                    Button(label("unlock")) { unlock() }
                    forget
                } else {
                    ProgressView(label("busy"))
                }
            } else {
                LoginForm(account: account) { input, pairing, email, password, name, lock in
                    perform {
                        try await account.connect(
                            input: input, pairing: pairing, email: email,
                            password: password, label: name, biometric: lock
                        )
                    }
                }
            }
        }
        .formStyle(.grouped)
        .scrollContentBackground(.hidden)
        .disabled(job != nil)
        .navigationTitle(label(saved ? "connectedSession" : "server"))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button { close() } label: {
                    Label(label("modeServerReturn"), webIcon: "close")
                }.labelStyle(.iconOnly)
            }
        }
    }

    private var forget: some View {
        Button(label("forget"), role: .destructive) {
            localOnly = true
            confirming = true
        }
    }

    @ViewBuilder private func connectionDetails(_ state: ConnectionState) -> some View {
        Section {
            Label(state.origin, webIcon: "shield")
            if let date = try? Date(state.expiresAt, strategy: .iso8601) {
                LabeledContent(label("expiry")) { Text(date.appFormatted()) }
            }
            ConnectedPendingStatus(total: state.pending, breakdown: state.pendingBreakdown)
            HStack {
                Button(action: refresh) {
                    Label(label("refresh"), webIcon: "refresh")
                }
                Spacer()
                Button(label("disconnect"), role: .destructive) {
                    localOnly = false
                    confirming = true
                }
            }
            .buttonStyle(.bordered)
            if state.error != nil || error != nil { forget }
        }
        if state.error == nil {
            Section {
                if state.sites.isEmpty { Text(label("serverEmpty")) }
                ForEach(state.sites.indices, id: \.self) { index in
                    Label(state.sites[index], webIcon: "building")
                }
            } header: {
                Text(label("connectedSites"))
            } footer: {
                if state.truncated { Text(label("truncatedSites")) }
            }
        }
    }

    private func companion(_ selected: ConnectionSection, state: ConnectionState) -> some View {
        Group {
            switch selected {
            case .tools: NativeTools()
            case .light: NativeTools(heads: false)
            case .sensors: SensorView()
            case .about: NativeAbout()
            default: transferForm(selected, state: state)
            }
        }
        .toolbar { ToolbarItem(placement: .primaryAction) { ConnectedMenuButton() } }
    }

    private func transferForm(_ selected: ConnectionSection, state: ConnectionState) -> some View {
        Form {
            if let issue = state.issue {
                Label(label(issue), webIcon: "warning").foregroundStyle(.orange)
            }
            switch selected {
            case .tools, .light, .sensors, .about: EmptyView()
            case .connection:
                connectionDetails(state)
                Button { close() } label: {
                    Label(label("modeServerReturn"), webIcon: "arrowLeft")
                }
            case .plants, .files:
                if let media = state.media {
                    TransferView(media: media, filesOnly: selected == .files) { action, data, accepted in
                        perform {
                            let result = try await account.refresh(media: action, photo: data)
                            if result.accepted { accepted() }
                            return result
                        }
                    }
                }
            case .inventory:
                if let stock = state.stock {
                    StockView(stock: stock) { action, accepted in
                        perform {
                            let result = try await account.refresh(stock: action)
                            if result.accepted { accepted() }
                            return result
                        }
                    }
                }
            case .journal:
                if let journal = state.journal {
                    JournalView(journal: journal) { action, accepted in
                        perform {
                            let result = try await account.refresh(action)
                            if result.accepted { accepted() }
                            return result
                        }
                    }
                }
            }
        }
        .formStyle(.grouped)
        .scrollContentBackground(.hidden)
        .background(CultivationBackground())
        .disabled(job != nil)
        .navigationTitle(label(selected.rawValue))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                if job != nil {
                    ProgressView().accessibilityLabel(label("busy"))
                } else if selected != .connection {
                    Button(action: refresh) { Label(label("refresh"), webIcon: "refresh") }
                }
            }
        }
    }

    private func refresh() { perform { try await account.refresh() } }

    private func denied(_ key: String) {
        lock()
        error = key
    }

    private func resetNavigation() {
        showMenu = false
        menuHome = nil
        section = nil
        path = []
    }

    private func lock() {
        resetNavigation()
        workspaceChanged = false
        job?.cancel()
        profile = nil
        Task { await account.lock() }
    }

    private func unlock() {
        perform {
            guard try await account.saved() else { return nil }
            return try await account.unlock(reason: label("unlockReason"))
        }
    }

    private func perform(_ action: @escaping @MainActor () async throws -> ConnectionState?) {
        guard job == nil else { return }
        error = nil
        job = Task {
            defer { job = nil }
            do {
                let next = try await action()
                try Task.checkCancellation()
                if next?.error != nil || next == nil {
                    resetNavigation()
                }
                revision += 1
                profile = next
                saved = next != nil
                openServer = saved
            } catch {
                guard !Task.isCancelled else { return }
                self.error = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
                saved = (try? await account.saved()) ?? true
                resetNavigation()
                profile = nil
            }
        }
    }
}

private struct LoginForm: View {
    let account: ServerAccount
    let submit: (String, Bool, String, String, String, Bool) -> Void
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var phase
    @State private var pairing = true
    @State private var address = ""
    @State private var link = ""
    @State private var name = pairingDeviceName()
    @State private var email = ""
    @State private var password = ""
    @State private var lock = false
    @State private var browserFailed = false
    @State private var validated: String?
    @State private var origin: String?
    private var input: String { pairing ? link : address }
    private var reviewed: Bool { validated == input && origin != nil }
    private var ready: Bool {
        reviewed && !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            name.utf16.count <= 80 && (pairing || !email.isEmpty && !password.isEmpty && password.count <= 128)
    }

    var body: some View {
        Section {
            Picker(label("connectionMethod"), selection: $pairing) {
                Text(label("pairMode")).tag(true)
                Text(label("loginMode")).tag(false)
            }
            .pickerStyle(.segmented)
            .onChange(of: pairing) { _, _ in
                password = ""
                link = ""
                browserFailed = false
            }
        } footer: {
            Text(label("serverHelp"))
        }
        Section {
            if pairing {
                #if os(iOS)
                Text(label("pairHelp"))
                #else
                Text(label("desktopPairHelp"))
                #endif
                PairingCodePicker(link: $link)
                SecureField(label("link"), text: $link)
                    .autocorrectionDisabled()
            } else {
                TextField(label("origin"), text: $address)
                    .autocorrectionDisabled()
                    #if os(iOS)
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    #endif
                Button {
                    if let origin, let url = URL(string: origin + "/account/security") {
                        openURL(url) { success in browserFailed = !success }
                    }
                } label: {
                    Label(label("openBrowser"), webIcon: "externalLink")
                }
                .disabled(!reviewed)
                if browserFailed { Text(label("noBrowser")).foregroundStyle(.red) }
            }
            if validated == input && !input.isEmpty {
                if let origin {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(label(pairing ? "reviewServer" : "connectionCheck"))
                            .font(.caption).foregroundStyle(.secondary)
                        Label(origin, systemImage: "lock").font(.headline)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                } else {
                    Text(label("invalidLink")).foregroundStyle(.red)
                }
            }
        }
        .onChange(of: phase) { _, phase in
            if phase == .background {
                password = ""
                link = ""
            }
        }
        .task(id: input) {
            let candidate = input
            let resolved = candidate.isEmpty ? nil : try? await account.resolve(candidate, pairing: pairing)
            guard !Task.isCancelled else { return }
            origin = resolved
            validated = candidate
        }
        Section {
            if !pairing {
                TextField(label("email"), text: $email)
                    .textContentType(.username)
                    .autocorrectionDisabled()
                    #if os(iOS)
                    .keyboardType(.emailAddress)
                    .textInputAutocapitalization(.never)
                    #endif
                SecureField(label("password"), text: $password).textContentType(.password)
            }
            TextField(label("deviceLabel"), text: $name)
            if KeychainStore.biometricsAvailable {
                Toggle(label("biometricLock"), isOn: $lock)
            }
        }
        Section {
            Button {
                submit(input, pairing, email, password, name, lock)
                link = ""
                password = ""
            } label: {
                Label(label(pairing ? "connect" : "signIn"), webIcon: "login")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(!ready)
        }
    }
}
