import AppIntents
import SwiftUI
import WidgetKit

private struct MacroEntry: TimelineEntry {
    let date: Date
    let card: MacroWidgetFeed.Card
    var url: URL? = nil
}

private struct MacroProvider: TimelineProvider {
    let kind: MacroWidgetKind

    func placeholder(in context: Context) -> MacroEntry {
        let card = MacroWidgetFeed.Card(title: kind.title,
                                        rows: [.init(first: "—", second: "")], stamp: nil, symbol: kind.symbol)
        return MacroEntry(date: .now, card: card)
    }

    func getSnapshot(in context: Context, completion: @escaping (MacroEntry) -> Void) {
        completion(MacroEntry(date: .now, card: MacroWidgetFeed.lastCard(kind)))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<MacroEntry>) -> Void) {
        Task {
            let card = await MacroWidgetFeed.card(kind)
            let now = Date()
            let next = now.addingTimeInterval(kind == .weather ? 30 * 60 : 15 * 60)
            completion(Timeline(entries: [MacroEntry(date: now, card: card)], policy: .after(next)))
        }
    }
}

private struct MacroWidgetView: View {
    @Environment(\.widgetFamily) private var family
    let entry: MacroEntry
    let kind: MacroWidgetKind

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Label(entry.card.title, systemImage: entry.card.symbol)
                .font(.headline.weight(.semibold))
                .lineLimit(1)
            ForEach(Array(entry.card.rows.prefix(family == .systemSmall ? 3 : 4).enumerated()), id: \.offset) { _, row in
                HStack(spacing: 5) {
                    Text(row.first).fontWeight(.medium)
                    if !row.second.isEmpty {
                        Spacer(minLength: 3)
                        Text(row.second).foregroundStyle(.secondary)
                    }
                }
                .font(.caption)
                .lineLimit(1)
            }
            Spacer(minLength: 1)
            if let date = entry.card.stamp {
                HStack {
                    if kind == .trains { Text("Яндекс Расписания").lineLimit(1) }
                    Spacer(minLength: 0)
                    Text(date, style: .time)
                }
                .font(.caption2).foregroundStyle(.secondary)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .containerBackground(for: .widget) {
            LinearGradient(colors: [Color(red: 0.10, green: 0.23, blue: 0.29), Color(red: 0.04, green: 0.10, blue: 0.15)],
                           startPoint: .topLeading, endPoint: .bottomTrailing)
        }
        .foregroundStyle(.white)
        .widgetURL(entry.url ?? kind.url)
    }
}

private func macroConfiguration(_ kind: MacroWidgetKind) -> some WidgetConfiguration {
    StaticConfiguration(kind: kind.identifier, provider: MacroProvider(kind: kind)) {
        MacroWidgetView(entry: $0, kind: kind)
    }
    .configurationDisplayName(kind.title)
    .description(kind == .weather ? "Прогноз для выбранного в Submarine города." : "Ближайшие отправления по выбранному маршруту.")
    .supportedFamilies([.systemSmall, .systemMedium])
}

private struct SubmarineWeatherWidget: Widget {
    var body: some WidgetConfiguration { macroConfiguration(.weather) }
}

struct TrainWidgetRoute: AppEntity {
    static let typeDisplayRepresentation: TypeDisplayRepresentation = "Маршрут"
    static let defaultQuery = TrainWidgetRouteQuery()

    let id: String
    let title: String

    init(_ route: MacroWidgetFeed.Route) {
        id = route.id
        title = route.title
    }

    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(title)") }
}

struct TrainWidgetRouteQuery: EntityQuery {
    func entities(for identifiers: [String]) async throws -> [TrainWidgetRoute] {
        let routes = MacroWidgetFeed.routes
        return identifiers.compactMap { id in routes.first { $0.id == id }.map(TrainWidgetRoute.init) }
    }

    func suggestedEntities() async throws -> [TrainWidgetRoute] {
        MacroWidgetFeed.routes.map(TrainWidgetRoute.init)
    }
}

struct ChooseTrainWidgetRoute: WidgetConfigurationIntent {
    static let title: LocalizedStringResource = "Маршрут электрички"
    @Parameter(title: "Маршрут") var route: TrainWidgetRoute?
}

private struct TrainWidgetProvider: AppIntentTimelineProvider {
    func placeholder(in context: Context) -> MacroEntry {
        MacroProvider(kind: .trains).placeholder(in: context)
    }

    func snapshot(for configuration: ChooseTrainWidgetRoute, in context: Context) async -> MacroEntry {
        let route = MacroWidgetFeed.route(id: configuration.route?.id)
        return MacroEntry(date: .now, card: MacroWidgetFeed.lastCard(.trains, route: route), url: route?.widgetURL)
    }

    func timeline(for configuration: ChooseTrainWidgetRoute, in context: Context) async -> Timeline<MacroEntry> {
        let route = MacroWidgetFeed.route(id: configuration.route?.id)
        let card = await MacroWidgetFeed.card(.trains, route: route)
        let now = Date()
        return Timeline(entries: [MacroEntry(date: now, card: card, url: route?.widgetURL)],
                        policy: .after(now.addingTimeInterval(15 * 60)))
    }
}

private struct SubmarineTrainWidget: Widget {
    var body: some WidgetConfiguration {
        AppIntentConfiguration(kind: MacroWidgetKind.trains.identifier, intent: ChooseTrainWidgetRoute.self,
                               provider: TrainWidgetProvider()) { entry in
            MacroWidgetView(entry: entry, kind: .trains)
        }
        .configurationDisplayName(MacroWidgetKind.trains.title)
        .description("Ближайшие отправления по выбранному маршруту.")
        .supportedFamilies([.systemSmall, .systemMedium])
    }
}

@main
struct SubmarineMacroWidgets: WidgetBundle {
    var body: some Widget {
        SubmarineWeatherWidget()
        SubmarineTrainWidget()
    }
}
