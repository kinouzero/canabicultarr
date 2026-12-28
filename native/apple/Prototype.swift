import SwiftUI

private func catalog<T: Decodable>(_ resource: String, fallback: T) -> T {
    guard let source = Bundle.main.url(forResource: resource, withExtension: "json"),
          let data = try? Data(contentsOf: source),
          let entries = try? JSONDecoder().decode(T.self, from: data)
    else { return fallback }
    return entries
}

private let english: [String: String] = catalog("en", fallback: [:])
private let french: [String: String] = catalog("fr", fallback: [:])
let localStageKeys: [String] = catalog("stages", fallback: [])

func label(_ key: String) -> String {
    if appLanguage == "fr", let text = french[key] { return text }
    return english[key] ?? key
}

@main
struct Prototype: App {
    @Environment(\.scenePhase) private var phase
    @AppStorage("nativeAppearance") private var appearance: NativeAppearance = .system
    @AppStorage("nativePalette") private var palette: NativePalette = .botanical
    @AppStorage(CustomPalette.storageKey) private var customPalette = CustomPalette()
    @State private var alerts = ReminderAlerts(
        sites: Sites(directory: URL.applicationSupportDirectory.appending(path: "Canabicultarr Prototype"))
    )
    private var sites: Sites { alerts.sites }
    #if os(macOS)
    @State private var sharing = SiteSharing()
    @State private var controlError: String?

    private func checkSchedules() async {
        let clock = DateFormatter()
        clock.locale = Locale(identifier: "en_US_POSIX")
        clock.dateFormat = "yyyyMMddHHmm"
        clock.timeZone = .autoupdatingCurrent
        while !Task.isCancelled {
            do {
                let result = try await sites.workspace(screen: "desktopControlTick", id: clock.string(from: Date()))
                if let error = result.error { controlError = error }
            } catch {
                if Task.isCancelled { return }
                controlError = "desktopUnavailable"
            }
            do { try await Task.sleep(for: .seconds(20)) } catch { return }
        }
    }
    #endif

    private var root: some View {
        SitesView(sites: sites, directory: sites.directory, appearance: $appearance)
            .preferredColorScheme(appearance.colorScheme)
            .environment(\.locale, appLocale)
            .tint(CultivationTint())
            .environment(\.nativePalette, AppliedPalette(palette, custom: customPalette))
            .environment(alerts)
            .onChange(of: appLanguage) { alerts.refresh() }
            .task(id: phase) {
                guard phase == .active else { return }
                while !Task.isCancelled {
                    #if os(macOS)
                    if sharing.site == nil { _ = try? await sites.configureBackups("scheduleTick") }
                    #else
                    _ = try? await sites.configureBackups("scheduleTick")
                    #endif
                    do { try await Task.sleep(for: .seconds(900)) } catch { return }
                }
            }
            .onChange(of: phase, initial: true) {
                if phase == .active { alerts.refresh() }
            }
            .onReceive(NotificationCenter.default.publisher(for: .NSSystemTimeZoneDidChange)) { _ in
                alerts.refresh()
            }
            #if os(macOS)
            .environment(sharing)
            .task { await checkSchedules() }
            .alert(label("desktopControl"), isPresented: Binding(
                get: { controlError != nil }, set: { if !$0 { controlError = nil } }
            )) {} message: { Text(label(controlError ?? "desktopUnavailable")) }
            .onDisappear { sharing.stop() }
            #endif
    }

    var body: some Scene {
        #if os(macOS)
        Window(Text(verbatim: "Canabicultarr"), id: "sites") { root }
            .defaultSize(width: 1240, height: 840)
        #else
        WindowGroup(Text(verbatim: "Canabicultarr")) { root }
        #endif
    }
}

struct DeviceTools: View {
    @Binding var appearance: NativeAppearance
    let compact: Bool

    var body: some View {
        NavigationLink {
            SensorView()
        } label: {
            Label(label(compact ? "bleOpen" : "bleTitle"), webIcon: "bluetooth")
        }
        NavigationLink {
            NativeTools()
        } label: {
            Label(compact ? label("nativeTools") : label("trichomeTool") + " · " + label("lightTool"),
                  webIcon: "tools")
        }
        AppearanceMenu(appearance: $appearance)
        NavigationLink {
            NativeAbout()
        } label: {
            Label(label("aboutNative"), webIcon: "info")
        }
    }
}

struct LocalSiteLink: View {
    let sites: Sites
    let site: Site
    var strain: LocalStrain?

    var body: some View {
        NavigationLink { PlantDashboard(sites: sites, site: site, strain: strain) } label: {
            HStack(spacing: 12) {
                WebIcon("building")
                    .font(.title3)
                    .foregroundStyle(CultivationTint())
                    .padding(12)
                    .background(CultivationTint().opacity(0.1), in: .circle)
                VStack(alignment: .leading, spacing: 5) {
                    Text(site.name).lineLimit(2).font(.headline)
                    Text("#" + site.id.prefix(8)).font(.caption.monospaced()).foregroundStyle(.secondary)
                }
                Spacer()
                WebIcon("chevronRight", size: 15).foregroundStyle(.secondary)
            }
            .multilineTextAlignment(.leading)
            .cultivationPanel()
        }
    }
}

private struct SitesView: View {
    let sites: Sites
    let directory: URL
    @Binding var appearance: NativeAppearance
    @Environment(ReminderAlerts.self) private var alerts
    @AppStorage("openServer") private var openServer = false
    @State private var initialized = false
    @State private var choosing = true
    @State private var adding = false
    @Environment(\.colorScheme) private var scheme
    @State private var connecting = false
    @State private var backingUp = false
    #if os(macOS)
    @Environment(SiteSharing.self) private var sharing
    @State private var hosting = false
    @State private var sharedSite: Site?
    #endif
    @State private var name = ""
    @State private var rows: [Site] = []
    @State private var page = 1
    @State private var hasNext = false
    @State private var message = ""
    @State private var job: Task<Void, Never>?

    var body: some View {
        Group {
            #if os(macOS)
            if connecting { server } else { local }
            #else
            local.fullScreenCover(isPresented: $connecting) { server }
            #endif
        }
        .onAppear {
            guard !initialized else { return }
            initialized = true
            if openServer && !alerts.navigation.isPresented {
                connecting = true
            } else {
                choosing = !FileManager.default.fileExists(atPath: directory.appending(path: "profile.sqlite").path)
            }
        }
    }

    private var local: some View {
        NavigationStack { siteContent }
    }

    private var siteContent: some View {
        @Bindable var alerts = alerts
        return Group {
            if choosing { modePicker } else { localSites }
        }
        .background(CultivationBackground())
        .navigationDestination(isPresented: $alerts.navigation.isPresented) {
            LocalScheduleView(sites: sites)
                .padding(16)
                .frame(maxWidth: 1120)
        }
        .sheet(isPresented: $backingUp) { BackupView(sites: sites) }
        #if os(macOS)
        .sheet(item: $sharedSite, onDismiss: { hosting = false }) { SharingView(sites: sites, site: $0) }
        #endif
    }

    private var server: some View {
        ConnectionView(directory: directory, appearance: $appearance) { connecting = false }
            .preferredColorScheme(appearance.colorScheme)
    }

    private var modePicker: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 14) {
                    Image.appLogo(scheme)
                        .resizable().scaledToFit().frame(width: 60, height: 60)
                        .clipShape(.rect(cornerRadius: 14))
                        .accessibilityHidden(true)
                    Text(label("modeTitle")).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                }
                option("modeLocal", help: "modeLocalHelp", icon: "internaldrive") {
                    #if os(macOS)
                    hosting = false
                    #endif
                    openServer = false
                    choosing = false
                }
                option("server", help: "modeServerHelp", icon: "network") { connecting = true }
                #if os(macOS)
                option("modeHost", help: "modeHostHelp", icon: "desktopcomputer") {
                    if let site = sharing.site {
                        sharedSite = site
                    } else {
                        openServer = false
                        hosting = true
                        choosing = false
                    }
                }
                if sharing.site != nil {
                    SharingButton(sites: sites)
                    Text(label("backupSharing")).font(.callout)
                }
                #endif
                Button { backingUp = true } label: {
                    Label(label("backupOpen"), systemImage: "externaldrive")
                }
                #if os(macOS)
                .disabled(sharing.site != nil)
                #endif
                AppearanceMenu(appearance: $appearance)
                Text(label("modeHint")).font(.callout).foregroundStyle(Color.primary.opacity(0.75))
            }
            .padding(20)
            .frame(maxWidth: 620)
        }
        #if os(macOS)
        .frame(minWidth: 360, idealWidth: 540, minHeight: 360, idealHeight: 480)
        #endif
    }

    private func option(_ title: String, help: String, icon: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 6) {
                Label(label(title), systemImage: icon).font(.headline).foregroundStyle(Color.primary)
                Text(label(help)).font(.callout).foregroundStyle(Color.primary.opacity(0.8))
            }
            .lineLimit(nil)
            .multilineTextAlignment(.leading)
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            .cultivationPanel()
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label(title))
        .accessibilityHint(label(help))
    }

    @ViewBuilder private var localTools: some View {
        WorkspaceButton(sites: sites, screen: "home") { load(page) }
        Button { alerts.navigation.isPresented = true } label: {
            Label(label("agenda"), webIcon: "calendar")
        }
        NavigationLink {
            StrainCatalog(sites: sites)
        } label: {
            Label(label("strains"), webIcon: "strain")
        }
        NavigationLink {
            FileExplorer(sites: sites)
                .navigationTitle(label("fileExplorer"))
        } label: {
            Label(label("fileExplorer"), webIcon: "folder")
        }
        NavigationLink {
            PhotoLibrary(sites: sites)
                .padding(16)
                .frame(maxWidth: 1120)
                .navigationTitle(label("photoLibrary"))
        } label: {
            Label(label("photoLibrary"), webIcon: "image")
        }
        NavigationLink {
            LocalStockView(sites: sites)
        } label: {
            Label(label("inventory"), webIcon: "inventory")
        }
        DeviceTools(appearance: $appearance, compact: true)
    }

    private var localSites: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Label(label("title"), webIcon: "building").font(.title2.bold())
                    Spacer()
                    modeButton.labelStyle(.iconOnly).help(label("modeSettings"))
                    if let job {
                        Button(label("cancel")) { job.cancel() }
                    } else {
                        Button { load(page) } label: {
                            Label(label("refresh"), webIcon: "refresh")
                        }.buttonStyle(.bordered).labelStyle(.iconOnly).help(label("refresh"))
                        Button { name = ""; adding = true } label: {
                            Label(label("create"), webIcon: "plus")
                        }
                        .buttonStyle(.borderedProminent)
                        .labelStyle(.iconOnly)
                        .help(label("create"))
                    }
                }
                .controlSize(.large)
                #if os(macOS)
                if hosting && sharing.site == nil {
                    Text(label("modeHostNext")).foregroundStyle(.secondary)
                } else {
                    SharingButton(sites: sites)
                }
                #else
                Text(label("hint")).foregroundStyle(.secondary)
                #endif
                ViewThatFits(in: .horizontal) {
                    HStack { localTools }.fixedSize(horizontal: true, vertical: false)
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 135), spacing: 8)], alignment: .leading) {
                        localTools
                    }
                }
                .buttonStyle(.bordered)
                .disabled(job != nil)
                if !message.isEmpty {
                    if message == "busy" {
                        ProgressView(label("busy"))
                    } else if message == "empty" {
                        ContentUnavailableView {
                            Label(label("empty"), webIcon: "building", size: 40)
                        }
                    } else {
                        Text(label(message)).font(.callout)
                    }
                }
                DashboardGrid {
                    ForEach(rows) { site in
                        #if os(macOS)
                        if hosting {
                            Button { sharedSite = site } label: {
                                Label(site.name, systemImage: "square.and.arrow.up")
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .cultivationPanel()
                            }
                        } else {
                            LocalSiteLink(sites: sites, site: site)
                        }
                        #else
                        LocalSiteLink(sites: sites, site: site)
                        #endif
                    }
                }
                .buttonStyle(.plain)
                if page > 1 || hasNext {
                    HStack {
                        Button(label("previous")) { load(page - 1) }.disabled(page == 1)
                        Spacer()
                        Text(page, format: .number).monospacedDigit()
                        Spacer()
                        Button(label("next")) { load(page + 1) }.disabled(!hasNext)
                    }
                    .buttonStyle(.bordered)
                    .disabled(job != nil)
                }
            }
            .padding(16)
            .frame(maxWidth: DashboardLayout.maxWidth)
        }
        .alert(label("name"), isPresented: $adding) {
            TextField(label("name"), text: $name)
            Button(label("create")) { load(page, create: name) }
                .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            Button(label("cancel"), role: .cancel) {}
        }
        #if os(macOS)
        .frame(minWidth: 380, idealWidth: 820, minHeight: 420, idealHeight: 620)
        #endif
        .onAppear { load(page) }
        .onDisappear { job?.cancel() }
    }

    private var modeButton: some View {
        Button { choosing = true } label: {
            Label(label("modeSettings"), webIcon: "settings").foregroundStyle(Color.primary)
        }
        .buttonStyle(.bordered)
        .disabled(job != nil)
    }

    private func load(_ requested: Int, create: String? = nil) {
        guard job == nil else { return }
        message = "busy"
        job = Task {
            defer { job = nil }
            do {
                if let create {
                    let result = try await sites.execute(create: create)
                    if let error = result.error { message = error; return }
                    name = ""
                }
                let result = try await sites.execute(page: requested)
                if let error = result.error { message = error; return }
                rows = result.data
                page = requested
                hasNext = result.hasNext
                message = create != nil ? "created" : rows.isEmpty ? "empty" : ""
            } catch {
                message = "storageUnavailable"
            }
        }
    }
}
