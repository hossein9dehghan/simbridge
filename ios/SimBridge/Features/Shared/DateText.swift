import SwiftUI

/// When something happened, in a list row: time today, then "Yesterday", weekday, date.
struct ListDateText: View {
    let date: Date

    var body: some View {
        let calendar = Calendar.current
        if calendar.isDateInToday(date) {
            Text(date, format: .dateTime.hour().minute())
        } else if calendar.isDateInYesterday(date) {
            Text("Yesterday")
        } else if date > .now.addingTimeInterval(-6 * 86_400) {
            Text(date, format: .dateTime.weekday(.wide))
        } else {
            Text(date, format: .dateTime.day().month(.abbreviated))
        }
    }
}

/// Day and time above a group of messages.
struct DaySeparator: View {
    let date: Date

    var body: some View {
        HStack(spacing: Spacing.xs) {
            day.fontWeight(.semibold)
            Text(date, format: .dateTime.hour().minute())
        }
        .font(.caption)
        .foregroundStyle(Palette.textTertiary)
        .frame(maxWidth: .infinity)
        .padding(.vertical, Spacing.m)
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private var day: some View {
        let calendar = Calendar.current
        if calendar.isDateInToday(date) {
            Text("Today")
        } else if calendar.isDateInYesterday(date) {
            Text("Yesterday")
        } else {
            Text(date, format: .dateTime.weekday(.wide).day().month(.wide))
        }
    }
}
