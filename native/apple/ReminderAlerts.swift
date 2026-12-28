import Foundation
import Observation
import UserNotifications

@MainActor @Observable
final class ReminderAlerts: NSObject, UNUserNotificationCenterDelegate {
    private static let preference = "localReminderAlerts"
    private(set) var enabled = UserDefaults.standard.bool(forKey: preference)
    private(set) var message: String?
    private(set) var busy = false
    var navigation = ReminderNavigation()
    let sites: Sites
    private enum Refresh { case reconcile, requestPermission, delivery }
    private var reload: Refresh?

    init(sites: Sites) {
        self.sites = sites
        super.init()
        UNUserNotificationCenter.current().delegate = self
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
        willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let identifier = notification.request.identifier
        return await MainActor.run {
            let options = ReminderPlan.presentation(for: identifier, enabled: self.enabled)
            if !options.isEmpty && identifier.hasPrefix(ReminderPlan.prefix) { self.schedule(.delivery) }
            return options
        }
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse) async {
        let identifier = response.notification.request.identifier
        let action = response.actionIdentifier
        await MainActor.run {
            self.navigation.open(identifier: identifier, action: action, enabled: self.enabled)
        }
    }

    func setEnabled(_ value: Bool) {
        enabled = value
        UserDefaults.standard.set(value, forKey: Self.preference)
        schedule(value ? .requestPermission : .reconcile)
    }

    func refresh(changed: String? = nil) {
        guard UserDefaults.standard.object(forKey: Self.preference) != nil else { return }
        let center = UNUserNotificationCenter.current()
        if let changed {
            let ids = [ReminderPlan.prefix + changed]
            center.removePendingNotificationRequests(withIdentifiers: ids)
            center.removeDeliveredNotifications(withIdentifiers: ids)
        }
        schedule(.reconcile)
    }

    private func schedule(_ reason: Refresh) {
        if busy {
            // A foreground delivery must not supersede a pending edit or permission prompt.
            if reload == nil || reason == .requestPermission || reload == .delivery { reload = reason }
            return
        }
        let center = UNUserNotificationCenter.current()
        busy = true
        Task {
            defer {
                busy = false
                if let next = reload {
                    reload = nil
                    schedule(next)
                }
            }
            do {
                message = nil
                if reason == .requestPermission { _ = try await center.requestAuthorization(options: [.alert, .sound]) }
                if enabled {
                    let settings = await center.notificationSettings()
                    if settings.authorizationStatus != .authorized && settings.authorizationStatus != .provisional {
                        message = "localAlertsDenied"
                    }
                }
                let pending = await center.pendingNotificationRequests()
                guard enabled, message == nil else {
                    let ids = pending.map(\.identifier).filter { $0.hasPrefix(ReminderPlan.prefix) }
                    center.removePendingNotificationRequests(withIdentifiers: ids)
                    let sent = await center.deliveredNotifications().map { $0.request.identifier }
                    center.removeDeliveredNotifications(withIdentifiers: sent.filter { $0.hasPrefix(ReminderPlan.prefix) })
                    return
                }
                let page = try await sites.upcomingReminders(after: Date())
                guard page.error == nil else { message = "localAlertsError"; return }
                let plan = ReminderPlan(upcoming: page.data, pending: pending, title: label("agenda"),
                                        body: label("localAlertBody"), refilling: reason == .delivery)
                if !plan.obsolete.isEmpty { center.removePendingNotificationRequests(withIdentifiers: plan.obsolete) }
                for request in plan.requests {
                    if let reload, reload != .delivery { return }
                    try await center.add(request)
                }
                if page.hasNext { message = "localAlertsLimit" }
            } catch {
                message = "localAlertsError"
            }
        }
    }
}
