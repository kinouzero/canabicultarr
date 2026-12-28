import SwiftUI

struct AgendaCalendar: View {
    @Binding var query: ScheduleQuery
    let counts: [Date: Int]
    var stageDeadlinesOnly = false
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var choosing = false
    @State private var jumpDate = Date.now
    private let calendar = Calendar.current

    var body: some View {
        let days = Array(query.dayStarts(calendar: calendar).dropLast())
        VStack(alignment: .leading, spacing: 10) {
            if !stageDeadlinesOnly {
                Picker(label("agenda"), selection: $query.history) {
                    Text(label("agendaPlanned")).tag(false)
                    Text(label("agendaHistory")).tag(true)
                }
                .pickerStyle(.segmented)
            }
            HStack {
                Picker(label("calendarView"), selection: $query.monthly) {
                    Text(label("week")).tag(false)
                    Text(label("month")).tag(true)
                }
                .pickerStyle(.segmented)
                .onChange(of: query.monthly) {
                    if let day = query.selectedDay { query.anchor = day }
                    query.page = 1
                }
                Button(label("today")) {
                    query.anchor = .now
                    query.filterByDay = false
                }
                .buttonStyle(.bordered)
            }
            HStack {
                step(-1)
                Spacer(minLength: 0)
                Button {
                    jumpDate = query.selectedDay ?? query.anchor
                    choosing = true
                } label: {
                    Label(periodTitle(days), webIcon: "calendar")
                        .font(.headline).multilineTextAlignment(.center)
                }
                .help(label("chooseDay"))
                .accessibilityHint(label("chooseDay"))
                .popover(isPresented: $choosing) {
                    VStack(spacing: 12) {
                        DatePicker(label("dueDate"), selection: $jumpDate, displayedComponents: .date)
                            .datePickerStyle(.graphical)
                            .labelsHidden()
                        Button(label("chooseDay")) {
                            query.anchor = jumpDate
                            query.day = jumpDate
                            query.filterByDay = true
                            choosing = false
                        }
                        .buttonStyle(.borderedProminent)
                    }
                    .padding(16)
                    #if os(macOS)
                    .frame(minWidth: 260)
                    #else
                    .presentationDetents([.medium, .large])
                    #endif
                }
                Spacer(minLength: 0)
                step(1)
            }
            if typeSize.isAccessibilitySize {
                ForEach(days, id: \.self) { date in cell(date, expanded: true) }
            } else {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(minimum: 0), spacing: 4), count: 7), spacing: 4) {
                    ForEach(days.indices.prefix(7), id: \.self) { index in
                        Text(days[index], format: .dateTime.weekday(.short))
                            .font(.caption.bold()).lineLimit(1).minimumScaleFactor(0.7)
                            .foregroundStyle(.secondary).accessibilityHidden(true)
                    }
                    ForEach(days, id: \.self) { date in cell(date) }
                }
            }
        }
        .buttonStyle(.plain)
    }

    private func periodTitle(_ days: [Date]) -> String {
        guard !query.monthly, let first = days.first, let last = days.last else {
            return query.anchor.formatted(.dateTime.month(.wide).year().locale(appLocale))
        }
        return (first..<last).formatted(.interval.day().month(.abbreviated).year().locale(appLocale))
    }

    private func step(_ offset: Int) -> some View {
        let title = label(offset < 0 ? "previousPeriod" : "nextPeriod")
        return Button { query.shift(offset, calendar: calendar) } label: {
            Label(title, webIcon: offset < 0 ? "chevronLeft" : "chevronRight")
        }
        .labelStyle(.iconOnly).buttonStyle(.bordered).controlSize(.large).help(title)
    }

    private func cell(_ date: Date, expanded: Bool = false) -> some View {
        let selected = query.selectedDay.map { calendar.isDate($0, inSameDayAs: date) } ?? false
        let today = calendar.isDateInToday(date)
        let outside = query.monthly && !calendar.isDate(date, equalTo: query.anchor, toGranularity: .month)
        let count = counts[date]
        let fullDate = date.appFormatted(date: .complete, time: .omitted)
        let description = label(stageDeadlinesOnly ? "connectedDayCount" : query.countLabel) + " · " + (count?.formatted(.number.locale(appLocale)) ?? "—")
        return Button {
            query.select(date, calendar: calendar)
        } label: {
            let layout = expanded ? AnyLayout(HStackLayout(spacing: 8)) : AnyLayout(VStackLayout(spacing: 3))
            layout {
                Text(expanded ? fullDate : date.formatted(.dateTime.day().locale(appLocale)))
                    .font(.callout.weight(today || selected ? .bold : .regular))
                    .foregroundStyle(outside && !selected ? Color.secondary : .primary)
                if expanded { Spacer(minLength: 0) }
                Text(count?.formatted(.number.locale(appLocale)) ?? "—")
                    .font(.caption.bold()).monospacedDigit()
                    .lineLimit(1).minimumScaleFactor(0.6)
                    .foregroundStyle((count ?? 0) > 0 ? AnyShapeStyle(CultivationTint()) : AnyShapeStyle(.secondary))
                    .padding(.horizontal, 4)
                    .background(CultivationTint().opacity((count ?? 0) > 0 ? 0.15 : 0), in: Capsule())
            }
            .padding(.vertical, 5)
            .frame(maxWidth: .infinity, minHeight: 46)
            .background(CultivationTint().opacity(selected ? 0.22 : 0.06), in: .rect(cornerRadius: 9))
            .overlay {
                RoundedRectangle(cornerRadius: 9)
                    .strokeBorder(CultivationTint(), style: StrokeStyle(lineWidth: selected ? 2 : 1,
                                                                          dash: selected ? [] : [3, 2]))
                    .opacity(selected || today ? 1 : 0)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .help(fullDate + " · " + description)
        .accessibilityLabel((today ? label("today") + " · " : "") + fullDate)
        .accessibilityValue(description)
        .accessibilityHint(label(selected ? "clearFilters" : "chooseDay"))
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}
