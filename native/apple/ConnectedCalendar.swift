import SwiftUI

struct ConnectedCalendar: View {
    let panel: WorkspacePanel
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.locale) private var locale

    private var monthly: Bool { panel.title == "serverPlanningMonth" }

    // Server day links are civil dates in the site's timezone. Never shift them to the phone's day.
    private var days: [WorkspaceRow] {
        panel.rows.filter { $0.screen == "serverPlanningDay" && !$0.name.isEmpty }
    }

    var body: some View {
        let days = days
        let period = Period(days: days, subject: panel.subject, monthly: monthly, locale: locale)
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                if !period.place.isEmpty {
                    Label(period.place, webIcon: "location").font(.headline)
                }
                if let offline = panel.rows.first(where: { $0.label == "offlineWorkspace" }) {
                    Label(label(offline.label), webIcon: "wifi.slash").font(.subheadline)
                }
                controls(today: panel.rows.first { $0.label == "serverToday" } ?? days.first { $0.badge == "serverToday" })
                VStack(spacing: 12) {
                    HStack {
                        arrow("serverPreviousPeriod", icon: "chevronLeft")
                        Text(period.title).font(.headline)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: .infinity)
                            .accessibilityAddTraits(.isHeader)
                        arrow("serverNextPeriod", icon: "chevronRight")
                    }
                    if typeSize.isAccessibilitySize || period.leading == nil {
                        dayList(days)
                    } else {
                        grid(days, leading: period.leading ?? 0)
                        HStack(spacing: 12) {
                            Label(label("serverDayProgress"), webIcon: "check")
                            if days.contains(where: \.warning) {
                                Label(label("serverOverdue"), webIcon: "warning")
                                    .foregroundStyle(.orange)
                            }
                        }
                        .font(.caption).foregroundStyle(.secondary)
                    }
                }
                .padding(12)
                .connectedCard()
                if let upcoming = panel.link("serverPlanningUpcoming") {
                    NavigationLink(value: upcoming.route) {
                        HStack {
                            Label(label(upcoming.label), webIcon: "calendar")
                            Spacer(minLength: 0)
                            WebIcon("chevronRight", size: 15)
                        }
                        .font(.subheadline.weight(.semibold))
                        .padding(.horizontal, 12).frame(minHeight: 44)
                        .background(CultivationTint().opacity(0.1), in: .rect(cornerRadius: 12))
                        .contentShape(.rect)
                    }
                }
                if !monthly && !typeSize.isAccessibilitySize && period.leading != nil {
                    dayList(days.filter { !$0.detail.isEmpty })
                }
            }
            .buttonStyle(.plain)
        }
    }

    private func controls(today: WorkspaceRow?) -> some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 6))
            : AnyLayout(HStackLayout(spacing: 6))
        return layout {
            ForEach(["serverPlanningWeek", "serverPlanningMonth"], id: \.self) { screen in
                let title = label(screen == "serverPlanningWeek" ? "week" : "month")
                if panel.title == screen {
                    Text(title).frame(maxWidth: .infinity, minHeight: 44)
                        .background(CultivationTint().opacity(0.18), in: .rect(cornerRadius: 11))
                        .overlay(RoundedRectangle(cornerRadius: 11).strokeBorder(CultivationTint().opacity(0.55)))
                        .accessibilityAddTraits(.isSelected)
                } else if let other = panel.link(screen) {
                    NavigationLink(value: other.route) {
                        Text(title).frame(maxWidth: .infinity, minHeight: 44)
                            .background(CultivationTint().opacity(0.07), in: .rect(cornerRadius: 11))
                            .contentShape(.rect)
                    }
                }
            }
            if let today {
                NavigationLink(value: today.route) {
                    ViewThatFits(in: .horizontal) {
                        Label(label("today"), webIcon: "calendar").fixedSize()
                        Text(label("today")).fixedSize()
                        Label(label("today"), webIcon: "calendar").labelStyle(.iconOnly)
                    }
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .background(CultivationTint().opacity(0.07), in: .rect(cornerRadius: 11))
                        .contentShape(.rect)
                }
            }
        }
        .font(.subheadline.weight(.semibold))
    }

    @ViewBuilder private func arrow(_ key: String, icon: String) -> some View {
        if let row = panel.rows.first(where: { $0.label == key }) {
            NavigationLink(value: row.route) {
                Label(label(key), webIcon: icon).labelStyle(.iconOnly)
            }
            .buttonStyle(ConnectedIconStyle()).help(label(key))
        }
    }

    private func grid(_ days: [WorkspaceRow], leading: Int) -> some View {
        let weekdays = label("calendarWeekdayNames").split(separator: " ")
        return LazyVGrid(columns: Array(repeating: GridItem(.flexible(minimum: 0), spacing: 4), count: 7), spacing: 5) {
            ForEach(weekdays.indices, id: \.self) { index in
                Text(weekdays[index]).font(.caption.bold()).lineLimit(1).minimumScaleFactor(0.65)
                    .foregroundStyle(.secondary).accessibilityHidden(true)
            }
            ForEach(0..<leading, id: \.self) { _ in Color.clear.accessibilityHidden(true) }
            ForEach(days, id: \.route) { day in
                dayLink(day, expanded: false)
            }
        }
    }

    private func dayList(_ days: [WorkspaceRow]) -> some View {
        ForEach(days, id: \.route) { day in
            dayLink(day, expanded: true)
        }
    }

    private func dayLink(_ day: WorkspaceRow, expanded: Bool) -> some View {
        let today = day.badge == "serverToday"
        let date = ActivityDay.title(day: day.name, locale: locale)
        let count = day.detail.replacingOccurrences(of: " ", with: "")
        let description = [label(day.label), day.detail, day.warning ? label("serverOverdue") : ""]
            .filter { !$0.isEmpty }.joined(separator: " · ")
        let summary = day.warning ? day.detail + " · " + label("serverOverdue") : day.detail
        let tone = day.warning ? AnyShapeStyle(.orange) : AnyShapeStyle(CultivationTint())
        return NavigationLink(value: day.route) {
            let layout = expanded && !typeSize.isAccessibilitySize
                ? AnyLayout(HStackLayout(spacing: 8)) : AnyLayout(VStackLayout(spacing: 4))
            layout {
                Text(expanded ? date : String(Int(day.name.suffix(2)) ?? 0))
                    .font(.subheadline.weight(today ? .bold : .medium))
                if expanded && !typeSize.isAccessibilitySize { Spacer(minLength: 0) }
                if !count.isEmpty {
                    Text(expanded ? summary : count)
                        .font(.caption.bold().monospacedDigit())
                        .lineLimit(expanded ? nil : 1)
                        .minimumScaleFactor(0.6)
                        .foregroundStyle(tone)
                } else if expanded {
                    Text(label(day.label)).font(.caption).foregroundStyle(.secondary)
                }
                if expanded && !typeSize.isAccessibilitySize {
                    WebIcon("chevronRight", size: 15).foregroundStyle(.secondary)
                }
            }
            .padding(.vertical, 6).padding(.horizontal, expanded ? 10 : 1)
            .frame(maxWidth: .infinity, minHeight: expanded ? 44 : 58)
            .background(tone.opacity(count.isEmpty ? 0.04 : 0.12), in: .rect(cornerRadius: 9))
            .overlay {
                if today { RoundedRectangle(cornerRadius: 9).strokeBorder(CultivationTint(), lineWidth: 2) }
            }
            .contentShape(.rect)
        }
        .accessibilityLabel((today ? label("today") + " · " : "") + date)
        .accessibilityValue(description)
        .help(date + " · " + description)
    }

    private struct Period {
        let title, place: String
        let leading: Int?

        init(days: [WorkspaceRow], subject: String, monthly: Bool, locale: Locale) {
            let iso = Date.ISO8601FormatStyle(timeZone: .gmt).year().month().day()
            guard let first = days.first?.name, let last = days.last?.name,
                  let start = try? iso.parse(first), let end = try? iso.parse(last) else {
                title = subject
                place = ""
                leading = nil
                return
            }
            let suffix = first + " – " + last
            place = subject == suffix ? "" : subject.hasSuffix(" · " + suffix)
                ? String(subject.dropLast(suffix.count + 3)) : subject
            var calendar = Calendar(identifier: .iso8601)
            calendar.timeZone = .gmt
            leading = (calendar.component(.weekday, from: start) + 5) % 7
            if monthly {
                var format = Date.FormatStyle.dateTime.month(.wide).year().locale(locale)
                format.timeZone = .gmt
                title = start.formatted(format)
            } else {
                var format = Date.IntervalFormatStyle.interval.day().month(.abbreviated).year().locale(locale)
                format.timeZone = .gmt
                title = (start..<end).formatted(format)
            }
        }
    }
}
