import Foundation
import UserNotifications

struct ScheduleQuery: Equatable {
    var page = 1
    var history = false { didSet { page = 1 } }
    var countLabel: String { history ? "agendaActivityCount" : "pendingCount" }
    var filterByDay = false { didSet { page = 1 } }
    var day = Date.now { didSet { page = 1 } }
    var selectedDay: Date? { filterByDay ? day : nil }
    var revision = 0
    var monthly = false
    var anchor = Date.now

    func dayStarts(calendar: Calendar = .current) -> [Date] {
        let period: Calendar.Component = monthly ? .month : .weekOfYear
        guard let range = calendar.dateInterval(of: period, for: anchor),
              let first = calendar.dateInterval(of: .weekOfYear, for: range.start)?.start,
              let last = calendar.dateInterval(of: .weekOfYear, for: range.end.addingTimeInterval(-1))?.end
        else { return [] }
        // Stepping between local day boundaries keeps 23- and 25-hour days intact.
        var starts = [first]
        var cursor = first
        while cursor < last && starts.count < 43 {
            guard let next = calendar.dateInterval(of: .day, for: cursor)?.end, next > cursor else { return [] }
            starts.append(next)
            cursor = next
        }
        return cursor == last ? starts : []
    }

    mutating func shift(_ offset: Int, calendar: Calendar = .current) {
        guard let target = calendar.date(byAdding: monthly ? .month : .weekOfYear,
                                         value: offset, to: anchor) else { return }
        anchor = target
        filterByDay = false
    }

    mutating func select(_ date: Date, calendar: Calendar = .current) {
        if filterByDay && calendar.isDate(day, inSameDayAs: date) {
            filterByDay = false
        } else {
            day = date
            filterByDay = true
        }
    }

    mutating func reset() {
        page = 1
        revision += 1
    }

    mutating func revealReminders(editing: Bool) {
        guard !editing else { return }
        history = false
        filterByDay = false
        reset()
    }
}

struct ReminderNavigation {
    var isPresented = false
    private(set) var repeatTap = 0

    mutating func open(identifier: String, action: String, enabled: Bool) {
        guard enabled, action == UNNotificationDefaultActionIdentifier,
              identifier.hasPrefix(ReminderPlan.prefix) else { return }
        if isPresented {
            repeatTap += 1
        } else {
            isPresented = true
        }
    }
}

struct ReminderPlan {
    static let prefix = "schedule."

    static func presentation(for identifier: String, enabled: Bool) -> UNNotificationPresentationOptions {
        if identifier.hasPrefix(prefix) && !enabled { return [] }
        return [.banner, .list, .sound]
    }

    let requests: [UNNotificationRequest]
    let obsolete: [String]

    init(upcoming: [LocalReminder], pending: [UNNotificationRequest], title: String, body: String,
         refilling: Bool = false) {
        let wanted = Set(upcoming.map { Self.prefix + $0.id })
        let scheduled = Dictionary(uniqueKeysWithValues: pending.map { ($0.identifier, $0) })
        // During delivery, other alerts at the same instant may still be awaiting presentation.
        obsolete = refilling ? [] : scheduled.keys.filter { $0.hasPrefix(Self.prefix) && !wanted.contains($0) }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        var utc = Calendar(identifier: .gregorian)
        utc.timeZone = .gmt
        requests = upcoming.compactMap { reminder in
            // Calendar triggers have second precision. Never fire before the stored instant.
            let date = Date(timeIntervalSince1970: reminder.date.timeIntervalSince1970.rounded(.up))
            let parts = utc.dateComponents(in: .gmt, from: date)
            let when = DateComponents(calendar: utc, timeZone: .gmt, year: parts.year, month: parts.month,
                                      day: parts.day, hour: parts.hour, minute: parts.minute, second: parts.second)
            let id = Self.prefix + reminder.id
            if let existing = scheduled[id], existing.content.title == title, existing.content.body == body,
               let trigger = existing.trigger as? UNCalendarNotificationTrigger,
               !trigger.repeats, trigger.dateComponents == when { return nil }
            let trigger = UNCalendarNotificationTrigger(dateMatching: when, repeats: false)
            return UNNotificationRequest(identifier: id, content: content, trigger: trigger)
        }
    }
}
