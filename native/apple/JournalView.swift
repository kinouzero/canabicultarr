import SwiftUI

struct JournalView: View {
    let journal: ConnectedJournal
    let send: (JournalAction, @escaping @MainActor () -> Void) -> Void
    @State private var selected: String?
    @State private var title = ""
    @State private var bodyText = ""
    @State private var backupPassword = ""
    @State private var discard: ConnectedJournal.Item?

    private func timestamp(_ ms: Int64) -> String {
        Date(timeIntervalSince1970: Double(ms) / 1000).appFormatted()
    }

    var body: some View {
        Section(label("serverJournal")) {
            if journal.offline {
                Label(label("offlineJournal"), systemImage: "wifi.slash")
            }
            LabeledContent(label("lastSync"), value: timestamp(journal.lastSync))
            if let uploaded = journal.lastUpload {
                LabeledContent(label("lastUpload"), value: timestamp(uploaded))
            }
            if !journal.targets.isEmpty { composer }
        }
        .onChange(of: journal.creatingFirstSite) { _, _ in
            selected = nil
            backupPassword = ""
        }
        if !journal.offline { transferSection }
        if !journal.drafts.isEmpty {
            Section(label("pendingNotes")) {
                ForEach(journal.drafts) { item in note(item) }
            }
            .alert(label("discard"), isPresented: Binding(
                get: { discard != nil }, set: { if !$0 { discard = nil } }
            ), presenting: discard) { item in
                Button(label("cancel"), role: .cancel) {}
                Button(label("discard"), role: .destructive) { send(item.action("discard")) {} }
            } message: { _ in
                Text(label("discardWarning"))
            }
        }
        Section(label("recentNotes")) {
            if journal.entries.isEmpty { Text(label("emptyServerJournal")).foregroundStyle(.secondary) }
            ForEach(journal.entries) { item in note(item) }
        }
    }

    private var transferSection: some View {
        let target = selected ?? journal.targets.first?.id
        return Section(label("transferTitle")) {
            if let site = journal.targets.first(where: { $0.id == target }) {
                Text(label(journal.creatingFirstSite ? "transferInitialize" : "transferInfo")).font(.callout)
                let kinds = journal.creatingFirstSite ? ["copyToNewSite"] : ["copyToLocal", "copyToServer"]
                ForEach(kinds, id: \.self) { kind in
                    Button {
                        backupPassword = ""
                        send(JournalAction(kind: kind, siteId: site.id)) {}
                    } label: {
                        Label(label(kind), systemImage: "doc.text.magnifyingglass")
                    }
                    .buttonStyle(.bordered)
                }
                if let plan = journal.transfer, plan.siteId == site.id {
                    Text("\(site.name) · \(label(plan.kind))").font(.headline)
                    LabeledContent(label("transferIncoming"), value: String(plan.incoming))
                    LabeledContent(label("transferDuplicates"), value: String(plan.duplicates))
                    LabeledContent(label("transferConflicts"), value: String(plan.conflicts))
                    if plan.completed {
                        Label(label("transferDone"), webIcon: "check")
                    } else if plan.conflicts > 0 {
                        Text(label("transferBlocked"))
                    } else if let proof = plan.proof {
                        if plan.createSite && !journal.creatingFirstSite { Text(label("transferCreate")) }
                        TransferConfirmation(password: $backupPassword, creatingSite: journal.creatingFirstSite) { secret in
                            send(JournalAction(kind: plan.kind, siteId: site.id, proof: proof, backupPassword: secret)) {}
                        }
                    }
                }
            } else {
                Text(label(journal.creatingFirstSite ? "transferNoSource" : "transferNoTarget"))
            }
        }
        .onChange(of: target) { _, _ in backupPassword = "" }
    }

    @ViewBuilder private var composer: some View {
        let target = selected ?? journal.targets.first?.id
        let available = journal.targets.contains { $0.id == target }
        Picker(label(journal.creatingFirstSite ? "standaloneSource" : "journalSite"), selection: Binding(
            get: { available ? target : nil }, set: { selected = $0 }
        )) {
            if !available { Text(label("siteUnavailable")).tag(nil as String?) }
            ForEach(journal.targets) { site in Text(site.name).tag(Optional(site.id)) }
        }
        .onAppear { if selected == nil { selected = target } }
        if !journal.creatingFirstSite {
            TextField(label("noteTitle"), text: $title)
            TextField(label("noteBody"), text: $bodyText, axis: .vertical).lineLimit(2...6)
            Button {
                send(JournalAction(kind: "add", siteId: target, title: title, body: bodyText)) {
                    title = ""
                    bodyText = ""
                }
            } label: {
                Label(label("queueNote"), systemImage: "square.and.arrow.up")
            }
            .disabled(!available || [title, bodyText].contains { $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty })
        }
    }

    private func note(_ item: ConnectedJournal.Item) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text((item.site ?? label("siteUnavailable")) + " · " + timestamp(item.occurredAt))
                .font(.caption).foregroundStyle(.secondary)
            if item.site != nil {
                Text(item.title).font(.headline)
                Text(item.body).textSelection(.enabled)
                if let error = item.error { Text(label(error)).foregroundStyle(.red) }
            }
            if let next = item.retryAt { Text(label("retryAt") + " " + timestamp(next)).font(.caption) }
            if item.paused {
                if item.site != nil && item.error != "draftDamaged" {
                    Button(label("retry")) { send(item.action("retry")) {} }
                }
                Button(label("discard"), role: .destructive) { discard = item }
            }
        }
        .buttonStyle(.bordered)
    }
}

struct TransferConfirmation: View {
    @Binding var password: String
    var creatingSite = false
    let confirm: (String) -> Void

    var body: some View {
        Text(label("transferReady")).font(.callout)
        SecureField(label("transferPassword"), text: $password)
        Button(label(creatingSite ? "transferConfirmSite" : "transferConfirm")) {
            let secret = password
            password = ""
            confirm(secret)
        }
        .buttonStyle(.borderedProminent)
        .disabled(!(12...256).contains(password.utf16.count) || password.allSatisfy { $0.isWhitespace })
    }
}
