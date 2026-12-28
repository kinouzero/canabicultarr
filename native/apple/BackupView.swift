import SwiftUI
import UniformTypeIdentifiers

private struct BackupFile: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(exportedContentType: .data) { file in
            SentTransferredFile(file.url)
        }
    }
}

extension Sites {
    func configureBackups(_ action: String, password: String = "") async throws -> BackupSchedule {
        let current = try schedule("scheduleStatus")
        let vault = KeychainStore(service: "app.canabicultarr.prototype.backups.v1")
        switch action {
        case "scheduleTick":
            guard current.due else { return current }
            guard let data = try? await vault.load(reason: "Canabicultarr"),
                  let secret = String(data: data, encoding: .utf8) else { throw ConnectionFailure("backupScheduleVault") }
            return try schedule(action, password: secret)
        case "scheduleOff":
            do { try vault.remove() } catch { throw ConnectionFailure("backupScheduleVault") }
            return try schedule(action)
        case "scheduleDaily", "scheduleWeekly":
            guard current.days == 0 else { throw ConnectionFailure("busy") }
            guard (12...256).contains(password.utf16.count), !password.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            else { throw ConnectionFailure("transferPasswordLength") }
            do {
                try vault.remove()
                try vault.save(Data(password.utf8), biometric: false)
            } catch { throw ConnectionFailure("backupScheduleVault") }
            do { return try schedule(action, password: password) }
            catch {
                try vault.remove()
                throw error
            }
        default:
            return current
        }
    }
}

struct BackupView: View {
    private enum ImportAction { case verify, restore }

    let sites: Sites
    @Environment(ReminderAlerts.self) private var alerts
    @Environment(\.dismiss) private var dismiss
    @AppStorage("openServer") private var openServer = false
    @State private var password = ""
    @State private var importing = false
    @State private var importAction = ImportAction.verify
    @State private var verified: BackupCounts?
    @State private var exporting = false
    @State private var archive: BackupFile?
    @State private var message = ""
    @State private var job: Task<Void, Never>?
    @State private var schedule: BackupSchedule?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(label("backupTitle")).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                Text(label("backupInfo"))
                SecureField(label("backupPassword"), text: $password)
                    .textFieldStyle(.roundedBorder).disabled(job != nil)
                Text(label("backupHint")).font(.callout)
                Label(label("backupWarning"), systemImage: "lock.open").font(.callout)
                if job != nil {
                    ProgressView(label("busy"))
                    Button(label("cancel")) { job?.cancel() }
                } else {
                    Button { run(nil) } label: {
                        Label(label("backupExport"), systemImage: "square.and.arrow.up")
                    }.buttonStyle(.borderedProminent)
                    if FileManager.default.fileExists(atPath: sites.directory.appending(path: "before-transfer.cana").path) {
                        Button { run(nil, previous: true) } label: {
                            Label(label("backupPrevious"), webIcon: "clock")
                        }.buttonStyle(.bordered)
                    }
                    automaticBackups
                    Text(label("backupVerifyHint")).font(.callout)
                    Button { choose(.verify) } label: {
                        Label(label("backupVerify"), systemImage: "checkmark.shield")
                    }.buttonStyle(.bordered)
                    Button { choose(.restore) } label: {
                        Label(label("backupRestore"), webIcon: "download")
                    }.buttonStyle(.bordered)
                }
                if let verified {
                    VStack(alignment: .leading, spacing: 6) {
                        Label(label("backupVerified"), webIcon: "check").font(.headline)
                        LabeledContent(label("backupStatsSites"), value: verified.sites.formatted(.number.locale(appLocale)))
                        LabeledContent(label("backupStatsPlants"), value: verified.plants.formatted(.number.locale(appLocale)))
                        LabeledContent(label("backupStatsDocuments"), value: verified.documents.formatted(.number.locale(appLocale)))
                    }
                } else if !message.isEmpty {
                    Text(label(message)).fixedSize(horizontal: false, vertical: true)
                }
                Button(label("close")) { dismiss() }.disabled(job != nil)
            }
            .padding(20)
            .frame(maxWidth: 560, alignment: .leading)
        }
        #if os(macOS)
        .frame(minWidth: 400, idealWidth: 500, minHeight: 350, idealHeight: 580)
        #endif
        .onAppear { configure("scheduleStatus") }
        .interactiveDismissDisabled(job != nil || exporting)
        .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
            switch result {
            case .success(let url): run(url)
            case .failure: message = "storageUnavailable"
            }
        }
        .fileExporter(isPresented: $exporting, item: archive, defaultFilename: "Canabicultarr.cana") { result in
            switch result {
            case .success: message = "backupSaved"
            case .failure: message = "storageUnavailable"
            }
            cleanUp()
        } onCancellation: { cleanUp() }
    }

    @ViewBuilder private var automaticBackups: some View {
        Divider()
        Label(label("serverBackupSchedule"), webIcon: "clock").font(.headline)
        Text(label("backupScheduleHelp")).font(.callout)
        if let schedule {
            if schedule.days == 0 {
                HStack {
                    Button(label("serverBackupDaily")) { configure("scheduleDaily") }
                    Button(label("serverBackupWeekly")) { configure("scheduleWeekly") }
                }.buttonStyle(.bordered)
            } else {
                Text(label(schedule.days == 1 ? "serverBackupDaily" : "serverBackupWeekly"))
                if schedule.due {
                    Text(label("backupScheduleDue"))
                    Button(label("backupScheduleRetry")) { configure("scheduleTick") }
                }
                Button(label("backupScheduleStop")) { configure("scheduleOff") }.buttonStyle(.bordered)
            }
            ForEach(schedule.archives, id: \.self) { date in
                let stamp = Date(timeIntervalSince1970: Double(date) / 1000)
                Button {
                    run(nil, scheduled: date)
                } label: {
                    Label(label("backupScheduleCopy") + " · " + stamp.formatted(
                        Date.FormatStyle(date: .abbreviated, time: .shortened).locale(appLocale)
                    ), systemImage: "square.and.arrow.up")
                }.buttonStyle(.bordered)
            }
        } else {
            Button(label("backupScheduleRetry")) { configure("scheduleStatus") }
        }
        Divider()
    }

    private func configure(_ action: String) {
        guard job == nil else { return }
        verified = nil
        message = ""
        job = Task {
            defer { job = nil }
            do {
                schedule = try await sites.configureBackups(action, password: password)
                if action != "scheduleStatus" { password = "" }
                switch action {
                case "scheduleDaily", "scheduleWeekly": message = "backupScheduleEnabled"
                case "scheduleOff": message = "backupScheduleStopped"
                case "scheduleTick": message = "backupSaved"
                default: break
                }
            } catch {
                message = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
            }
        }
    }

    private func choose(_ action: ImportAction) {
        verified = nil
        message = ""
        importAction = action
        importing = true
    }

    private func cleanUp() {
        if let archive { try? FileManager.default.removeItem(at: archive.url) }
        archive = nil
    }

    private func run(_ source: URL?, previous: Bool = false, scheduled: Int64? = nil) {
        guard job == nil else { return }
        let url = source ?? FileManager.default.temporaryDirectory.appending(path: "\(UUID()).cana")
        verified = nil
        message = ""
        job = Task {
            let scoped = source?.startAccessingSecurityScopedResource() == true
            defer {
                if scoped { url.stopAccessingSecurityScopedResource() }
                job = nil
            }
            do {
                if let source, importAction == .verify {
                    verified = try await sites.verifyBackup(source, password: password)
                    password = ""
                    return
                }
                if let scheduled {
                    schedule = try await sites.schedule("scheduleCopy:\(scheduled)", destination: url)
                } else if let error = try await sites.backup(url, restore: source != nil, password: password, previous: previous) {
                    message = error
                    return
                }
                password = ""
                if source != nil {
                    alerts.refresh()
                    openServer = false
                    message = "backupRestored"
                } else {
                    archive = BackupFile(url: url)
                    exporting = true
                }
            } catch {
                message = (error as? ConnectionFailure)?.key ?? "storageUnavailable"
            }
        }
    }
}
