#if os(macOS)
import AppKit
import CoreImage
import SwiftUI
import UniformTypeIdentifiers

struct SharingButton: View {
    let sites: Sites
    var site: Site?
    @Environment(SiteSharing.self) private var sharing
    @State private var selected: Site?

    var body: some View {
        VStack(alignment: .leading) {
            if let target = sharing.site ?? site {
                Button { selected = target } label: {
                    if sharing.site != nil {
                        Label(label("sharingOn") + " · " + target.name, systemImage: "network")
                            .lineLimit(1)
                    } else {
                        Label(label("shareSite"), systemImage: "square.and.arrow.up")
                    }
                }
            } else {
                Text(label("hint")).foregroundStyle(.secondary)
            }
            if sharing.failed { Text(label("sharingFailed")).foregroundStyle(.red) }
        }
        .sheet(item: $selected) { SharingView(sites: sites, site: $0) }
    }
}

struct SharingView: View {
    let sites: Sites
    let site: Site
    @Environment(SiteSharing.self) private var sharing
    @Environment(\.dismiss) private var dismiss
    @State private var tab = "sharingNetwork"
    @State private var addresses: [String] = []
    @State private var address = ""
    @State private var port = "8420"
    @State private var journal: SharedJournal?
    @State private var device: SharedJournal.Device?
    @State private var workspaceDevice: SharedJournal.Device?
    @State private var hidingPlants: SharedJournal.Device?
    @State private var renaming: SharedJournal.Device?
    @State private var newName = ""
    @State private var title = ""
    @State private var bodyText = ""
    @State private var operation = UUID()
    @State private var busy = false
    @State private var errorKey: String?
    @State private var message: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(site.name).lineLimit(1).font(.title2.bold())
                Spacer()
                if busy { ProgressView().controlSize(.small) }
                Button(label("close")) { dismiss() }.keyboardShortcut(.cancelAction)
            }
            Label(sharing.origin.map { label("sharingOn") + " · " + $0 } ?? label("sharingOff"),
                  systemImage: sharing.origin == nil ? "network.slash" : "network")
                .textSelection(.enabled)
            Picker(label("shareSite"), selection: $tab) {
                ForEach(["sharingNetwork", "sharingDevices", "journal"], id: \.self) { Text(label($0)) }
            }
            .labelsHidden()
            .pickerStyle(.segmented)
            if let errorKey { Text(label(errorKey)).foregroundStyle(.red) }
            if let message { Text(label(message)).foregroundStyle(.secondary) }
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    switch tab {
                    case "sharingNetwork": network
                    case "sharingDevices": devices
                    default: notes
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(4)
            }
            .id(tab)
        }
        .disabled(busy)
        .padding(20)
        .frame(width: 490, height: 560)
        .interactiveDismissDisabled(busy)
        .onAppear { perform("view") }
        .onChange(of: tab) { perform(journal?.code == nil ? "view" : "cancel") }
        .onChange(of: sharing.failed) {
            if sharing.failed { perform("cancel") }
        }
        .onDisappear {
            if journal?.code != nil {
                Task { _ = try? await sites.manage(site, "cancel") }
            }
        }
        .task(id: journal?.code) {
            guard let code = journal?.code else { return }
            try? await Task.sleep(for: .seconds(300))
            if !Task.isCancelled, journal?.code == code { perform("cancel") }
        }
        .alert(label("deviceLabel"), isPresented: Binding(
            get: { renaming != nil }, set: { if !$0 { renaming = nil } }
        ), presenting: renaming) { target in
            TextField(label("deviceLabel"), text: $newName)
            Button(label("cancel"), role: .cancel) {}
            Button(label("save")) {
                perform("renameDevice", ["id": target.id, "label": newName])
            }.disabled(newName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        } message: { target in Text(target.displayName) }
        .alert(label("sharingHidePlants"), isPresented: Binding(
            get: { hidingPlants != nil }, set: { if !$0 { hidingPlants = nil } }
        ), presenting: hidingPlants) { target in
            Button(label("cancel"), role: .cancel) {}
            Button(label("sharingHidePlants"), role: .destructive) { perform("hidePlants", ["id": target.id]) }
        } message: { target in
            Text(target.displayName + "\n\n" + label("sharingHidePlantsWorkspaceHint"))
        }
        .alert(label(workspaceDevice?.workspace == true ? "sharingHideWorkspace" : "sharingGrantWorkspace"), isPresented: Binding(
            get: { workspaceDevice != nil }, set: { if !$0 { workspaceDevice = nil } }
        ), presenting: workspaceDevice) { target in
            Button(label("cancel"), role: .cancel) {}
            if target.workspace == true {
                Button(label("sharingConfirmHideWorkspace"), role: .destructive) { perform("hideWorkspace", ["id": target.id]) }
            } else {
                Button(label("sharingConfirmWorkspace")) { perform("shareWorkspace", ["id": target.id]) }
            }
        } message: { target in
            Text(target.displayName + "\n\n" + label(target.workspace == true ? "sharingHideWorkspaceHint" : "sharingWorkspaceHint"))
        }
        .alert(label("sharingConfirm"), isPresented: Binding(
            get: { device != nil }, set: { if !$0 { device = nil } }
        ), presenting: device) { target in
            Button(label("cancel"), role: .cancel) {}
            Button(label("sharingRevoke"), role: .destructive) { perform("revoke", ["id": target.id]) }
        } message: { target in Text(target.displayName) }
    }

    @ViewBuilder private var network: some View {
        if let origin = sharing.origin {
            if let code = journal?.code {
                Text(label(journal?.plants == true ? "sharingWithPlants" : "sharingJournalOnly")).font(.headline)
                if let qr = SharingQR.image(origin: origin, code: code),
                   let image = CIContext().createCGImage(qr, from: qr.extent) {
                    Image(decorative: image, scale: 1).resizable().interpolation(.none)
                        .scaledToFit().frame(width: 248, height: 248)
                        .frame(maxWidth: .infinity)
                        .accessibilityLabel(label("sharingQRAlt"))
                    Text(label("sharingQR"))
                } else {
                    Text(label("sharingFailed")).foregroundStyle(.red)
                }
                Button(label("sharingCloseQR")) { perform("cancel") }
            } else {
                Text(label("sharingActiveHint"))
                Text(label("sharingTrust"))
                Button(label("sharingExport")) { export() }
                Text(label("sharingPair")).font(.headline)
                Text(label("sharingPlantHint")).foregroundStyle(.secondary)
                Button(label("sharingJournalOnly")) { perform("invite") }.buttonStyle(.borderedProminent)
                Button(label("sharingWithPlants")) { perform("invitePlants") }
            }
            Button(label("sharingStop"), role: .destructive) { perform("stop") }
        } else {
            if sharing.failed { Text(label("sharingFailed")).foregroundStyle(.red) }
            Text(label("sharingHint"))
            if !addresses.isEmpty {
                Picker(label("sharingAddress"), selection: $address) {
                    ForEach(addresses, id: \.self) { Text($0) }
                }
                LabeledContent(label("sharingPort")) {
                    TextField(label("sharingPort"), text: $port).frame(width: 100)
                }
                Button(label("sharingStart")) { perform("start") }.buttonStyle(.borderedProminent)
            } else if !busy && errorKey == nil {
                Text(label("sharingNoNetwork")).foregroundStyle(.secondary)
            }
            Button(label("refresh")) { perform("view") }
        }
    }

    @ViewBuilder private var devices: some View {
        if let page = journal?.resources {
            resources(page)
        } else {
            deviceList
        }
    }

    @ViewBuilder private func resources(_ page: SharedJournal.Resources) -> some View {
        let fields = ["id": page.id, "kind": page.kind]
        let name = journal?.devices.first { $0.id == page.id }?.displayName ?? ""
        HStack {
            Button(label("back")) { perform("view") }
            let title = page.kind == "plants" ? "sharingHistories" : (page.kind == "stock" ? "sharingItems" : "sharingFiles")
            Text(name + " · " + label(title)).font(.headline)
        }
        Text(label(page.kind == "plants" ? "sharingHistoryHint" : "sharingResourceHint")).font(.callout).foregroundStyle(.secondary)
        if page.kind == "stock" {
            Text(label("sharingStockHint")).font(.callout).foregroundStyle(.secondary)
        }
        if page.kind == "files" {
            Button(label("sharingImport")) {
                let picker = NSOpenPanel()
                picker.allowedContentTypes = [.pdf, .png, .jpeg, .webP]
                picker.canChooseDirectories = false
                if picker.runModal() == .OK, let url = picker.url {
                    perform("resources", fields, importing: url)
                }
            }
        }
        if page.entries.isEmpty { Text(label("sharingEmptyResources")) }
        ForEach(page.entries) { row in
            HStack {
                Text(row.label)
                Spacer()
                if let enabled = row.management {
                    Button(label(enabled ? "sharingDisableStock" : "sharingEnableStock")) {
                        var request = fields
                        request["page"] = String(page.page)
                        request[enabled ? "disable" : "enable"] = row.id
                        perform("resources", request)
                    }
                }
                Button(label(row.shared ? "sharingRemove" : "sharingAdd")) {
                    var request = fields
                    request["page"] = String(page.page)
                    request[row.shared ? "remove" : "grant"] = row.id
                    perform("resources", request)
                }
            }
        }
        HStack {
            ForEach([page.page - 1, page.page + 1], id: \.self) { number in
                if number > 0 && (number < page.page || page.more) {
                    Button(label(number < page.page ? "previous" : "next")) {
                        var request = fields
                        request["page"] = String(number)
                        perform("resources", request)
                    }
                }
            }
        }
    }

    @ViewBuilder private var deviceList: some View {
        Button(label("refresh")) { perform("view") }
        if journal?.devices.isEmpty == false {
            Text(label("sharingPlantHint")).font(.callout).foregroundStyle(.secondary)
        }
        if let journal, journal.devices.isEmpty { Text(label("sharingNoDevices")).foregroundStyle(.secondary) }
        ForEach(journal?.devices ?? []) { entry in
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(entry.displayName).font(.headline)
                    Button {
                        newName = entry.label
                        renaming = entry
                    } label: {
                        WebIcon("edit")
                    }
                    .accessibilityLabel(label("sharingRename") + " · " + entry.displayName)
                    .help(label("sharingRename"))
                }
                let date = (try? Date(entry.expiresAt, strategy: .iso8601))
                    ?? (try? Date(entry.expiresAt, strategy: .iso8601.time(includingFractionalSeconds: true)))
                Text(label("expiry") + " · " + (date?.appFormatted() ?? entry.expiresAt))
                    .font(.callout).foregroundStyle(.secondary)
                HStack {
                    Toggle(label("sharingGrantPlants"), isOn: Binding(
                        get: { entry.plants == true },
                        set: { allowed in
                            if !allowed && entry.workspace == true { hidingPlants = entry }
                            else { perform(allowed ? "sharePlants" : "hidePlants", ["id": entry.id]) }
                        }
                    ))
                    .toggleStyle(.switch)
                    .accessibilityLabel(label("sharingGrantPlants") + " · " + entry.displayName)
                    Spacer()
                    if entry.plants == true {
                        Button(label("sharingHistories")) { perform("resources", ["id": entry.id, "kind": "plants"]) }
                    }
                }
                if entry.plants == true {
                    Toggle(label("sharingGrantWorkspace"), isOn: Binding(
                        get: { entry.workspace == true },
                        set: { _ in workspaceDevice = entry }
                    ))
                    .toggleStyle(.switch)
                    .accessibilityLabel(label("sharingGrantWorkspace") + " · " + entry.displayName)
                }
                HStack {
                    Button(label("sharingItems")) { perform("resources", ["id": entry.id, "kind": "stock"]) }
                    Button(label("sharingFiles")) { perform("resources", ["id": entry.id, "kind": "files"]) }
                    Spacer()
                    Button(label("sharingRevoke"), role: .destructive) { device = entry }
                }
            }
        }
    }

    @ViewBuilder private var notes: some View {
        TextField(label("noteTitle"), text: $title)
        TextField(label("noteBody"), text: $bodyText, axis: .vertical).lineLimit(3...7)
        HStack {
            Button(label("queueNote")) {
                perform("write", ["operationId": operation.uuidString.lowercased(), "title": title, "body": bodyText])
            }
            .buttonStyle(.borderedProminent)
            .disabled(title.isEmpty || bodyText.isEmpty)
            Spacer()
            Button(label("refresh")) { perform("view") }
        }
        if let journal, journal.notes.isEmpty { Text(label("emptyServerJournal")).foregroundStyle(.secondary) }
        ForEach(journal?.notes ?? []) { entry in
            VStack(alignment: .leading, spacing: 4) {
                Text(entry.title).font(.headline)
                Text(Date(timeIntervalSince1970: Double(entry.occurredAt) / 1000).appFormatted())
                    .font(.callout).foregroundStyle(.secondary)
                Text(entry.body)
            }.textSelection(.enabled)
        }
    }

    private func export() {
        guard let certificate = sharing.certificate else { return }
        let picker = NSSavePanel()
        picker.nameFieldStringValue = "Canabicultarr.cer"
        guard picker.runModal() == .OK, let target = picker.url else { return }
        message = nil
        errorKey = nil
        do {
            try Data(contentsOf: certificate).write(to: target, options: .atomic)
            message = "copySaved"
        } catch { errorKey = "storageUnavailable" }
    }

    private func perform(_ action: String, _ fields: [String: String] = [:], importing: URL? = nil) {
        guard !busy else { return }
        busy = true
        errorKey = nil
        message = nil
        journal?.code = nil
        Task {
            defer { busy = false }
            do {
                if let importing { try await sites.importSharedDocument(importing) }
                var command = action
                if action == "start" {
                    try await sharing.start(sites: sites, site: site, address: address, port: Int(port) ?? 0)
                    command = "view"
                } else if action == "stop" {
                    sharing.stop()
                    command = "cancel"
                }
                journal = try await sites.manage(site, command, fields)
                if action == "write" {
                    title = ""
                    bodyText = ""
                    operation = UUID()
                    message = "sharingSaved"
                }
                if tab == "sharingNetwork", sharing.site == nil {
                    addresses = try await sharing.addresses()
                    if !addresses.contains(address) { address = addresses.first ?? "" }
                }
            } catch {
                errorKey = (error as? ConnectionFailure)?.key ?? "sharingFailed"
            }
        }
    }
}
#endif
