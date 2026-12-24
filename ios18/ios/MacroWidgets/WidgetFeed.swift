import Foundation
import Security
import WidgetKit

enum MacroWidgetKind: String, Identifiable {
    case weather, trains
    var id: String { rawValue }
    var title: String { self == .weather ? "Погода" : "Электрички" }
    var symbol: String { self == .weather ? "cloud.sun" : "tram.fill" }
    var identifier: String { "Submarine." + rawValue }
    var url: URL { URL(string: "submarine://widget/" + rawValue)! }
}

enum WidgetWeatherMode: String, CaseIterable {
    case current, today, week, hourly
    var label: String {
        switch self {
        case .current: "Сейчас"
        case .today: "Сегодня"
        case .week: "На неделю"
        case .hourly: "По часам"
        }
    }
}

enum MacroWidgetFeed {
    static let group = "group.app.submarine.ios.widgets"
    static let weatherModeKey = "macro-widget-weather-mode"
    private static let service = "app.submarine.ios.widget-yandex"
    private static let keyAccount = "rasp"
    static var defaults: UserDefaults? {
        guard FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) != nil else { return nil }
        return UserDefaults(suiteName: group)
    }

    struct City: Codable, Identifiable {
        let name: String
        let lat: Double
        let lon: Double
        var id: String { "\(lat),\(lon)" }
    }

    struct Route: Codable, Identifiable {
        let from: String
        let to: String
        let title: String
        var fromTitle: String?
        var toTitle: String?

        var id: String { "\(from.utf8.count):\(from)\(to)" }

        var widgetURL: URL {
            var url = URLComponents(url: MacroWidgetKind.trains.url, resolvingAgainstBaseURL: false)!
            url.queryItems = [URLQueryItem(name: "route", value: id)]
            return url.url ?? MacroWidgetKind.trains.url
        }

        var stationTitles: (from: String, to: String?) {
            let names = title.components(separatedBy: " → ")
            let origin = fromTitle ?? (names.first.flatMap { $0.isEmpty ? nil : $0 } ?? from)
            guard !to.isEmpty else { return (origin, nil) }
            let destination = toTitle ?? (names.count > 1 ? names.dropFirst().joined(separator: " → ") : to)
            return (origin, destination)
        }
    }

    struct Row: Codable {
        let first: String
        let second: String
        var icon: String? = nil
    }

    struct Card: Codable {
        let title: String
        let rows: [Row]
        let stamp: Date?
        let symbol: String
        var mode: String? = nil
    }

    private enum FeedError: LocalizedError {
        case groupUnavailable, key, response
        var errorDescription: String? {
            switch self {
            case .groupUnavailable: "В подписи сборки не включена общая группа для виджетов."
            case .key: "Не удалось сохранить ключ для виджета электричек."
            case .response: "Сервис недоступен."
            }
        }
    }

    static var city: City? { read("weather.city") }
    static var cities: [City] {
        let saved: [City]? = read("weather.cities")
        return saved ?? city.map { [$0] } ?? []
    }
    static func city(id: String?) -> City? {
        guard let id else { return city }
        return cities.first { $0.id == id }
    }
    static var weatherMode: WidgetWeatherMode {
        WidgetWeatherMode(rawValue: defaults?.string(forKey: weatherModeKey) ?? "") ?? .current
    }
    static var routes: [Route] {
        let saved: [Route]? = read("trains.routes")
        let legacy: Route? = read("trains.route")
        return saved ?? legacy.map { [$0] } ?? []
    }

    static func route(id: String?) -> Route? {
        guard let id else { return routes.first }
        return routes.first { $0.id == id }
    }

    static func select(city: City) {
        var saved = cities
        if let index = saved.firstIndex(where: { $0.id == city.id }) { saved[index] = city }
        else { saved.append(city) }
        try? store(saved, key: "weather.cities")
        try? store(city, key: "weather.city")
        WidgetCenter.shared.reloadTimelines(ofKind: MacroWidgetKind.weather.identifier)
    }

    static func select(route: Route, key: String) throws {
        guard defaults != nil else { throw FeedError.groupUnavailable }
        try updateTrainKey(key)
        var updated = routes
        if let index = updated.firstIndex(where: { $0.id == route.id }) { updated[index] = route }
        else { updated.append(route) }
        try store(updated, key: "trains.routes")
        WidgetCenter.shared.reloadTimelines(ofKind: MacroWidgetKind.trains.identifier)
    }

    static func remove(route: Route) throws {
        try store(routes.filter { $0.id != route.id }, key: "trains.routes")
        defaults?.removeObject(forKey: cacheKey(.trains, route: route))
        WidgetCenter.shared.reloadTimelines(ofKind: MacroWidgetKind.trains.identifier)
    }

    static func updateTrainKey(_ key: String?) throws {
        let query = keychainQuery
        guard let key else {
            SecItemDelete(query as CFDictionary)
            return
        }
        let bytes = Data(key.utf8)
        let updated = SecItemUpdate(query as CFDictionary, [kSecValueData as String: bytes] as CFDictionary)
        if updated == errSecItemNotFound {
            var item = query
            item[kSecValueData as String] = bytes
            item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            guard SecItemAdd(item as CFDictionary, nil) == errSecSuccess else { throw FeedError.key }
        } else if updated != errSecSuccess {
            throw FeedError.key
        }
    }

    private static var keychainQuery: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
         kSecAttrAccount as String: keyAccount, kSecAttrAccessGroup as String: group]
    }

    private static func trainKey() -> String? {
        var query = keychainQuery
        query[kSecReturnData as String] = true
        var value: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &value) == errSecSuccess, let bytes = value as? Data else { return nil }
        return String(data: bytes, encoding: .utf8)
    }

    private static func read<T: Decodable>(_ key: String) -> T? {
        guard let bytes = defaults?.data(forKey: key) else { return nil }
        return try? JSONDecoder().decode(T.self, from: bytes)
    }

    private static func store<T: Encodable>(_ value: T, key: String) throws {
        guard let defaults else { throw FeedError.groupUnavailable }
        defaults.set(try JSONEncoder().encode(value), forKey: key)
    }

    private static func cacheKey(_ kind: MacroWidgetKind, route: Route?, city: City? = nil, mode: WidgetWeatherMode? = nil) -> String {
        if kind == .weather, let city { return "weather.last." + city.id + "." + (mode ?? weatherMode).rawValue }
        if let route, kind == .trains { return "trains.last." + route.id }
        return kind.rawValue + ".last"
    }

    static func card(_ kind: MacroWidgetKind, route: Route? = nil, city: City? = nil, mode: WidgetWeatherMode? = nil) async -> Card {
        do {
            let card: Card
            switch kind {
            case .weather: card = try await weather(city: city ?? self.city, mode: mode ?? weatherMode)
            case .trains:
                guard let route else { return lastCard(kind) }
                card = try await trains(route: route)
            }
            if card.stamp != nil, route == nil || self.route(id: route?.id) != nil {
                try? store(card, key: cacheKey(kind, route: route, city: kind == .weather ? city ?? self.city : nil, mode: mode))
            }
            return card
        } catch {
            if let cached: Card = read(cacheKey(kind, route: route, city: kind == .weather ? city ?? self.city : nil, mode: mode)) { return cached }
            return Card(title: route?.title ?? kind.title, rows: [Row(first: "Не удалось обновить", second: "")],
                        stamp: nil, symbol: kind.symbol)
        }
    }

    static func lastCard(_ kind: MacroWidgetKind, route: Route? = nil, city: City? = nil, mode: WidgetWeatherMode? = nil) -> Card {
        if kind == .weather || route != nil, let saved: Card = read(cacheKey(kind, route: route, city: kind == .weather ? city ?? self.city : nil, mode: mode)) { return saved }
        return Card(title: route?.title ?? kind.title,
                    rows: [Row(first: route == nil ? "Откройте настройки макроса" : "Ожидаем расписание", second: "")],
                    stamp: nil, symbol: kind.symbol)
    }

    private struct Forecast: Decodable {
        struct Current: Decodable {
            let temperature_2m: Double?
            let apparent_temperature: Double?
            let weather_code: Int?
            let time: String?
            let relative_humidity_2m: Int?
            let wind_speed_10m: Double?
            let precipitation: Double?
        }
        struct Hourly: Decodable {
            let time: [String]
            let temperature_2m: [Double?]
            let weather_code: [Int?]?
            let precipitation_probability: [Int?]?
        }
        struct Daily: Decodable {
            let time: [String]
            let temperature_2m_min: [Double?]
            let temperature_2m_max: [Double?]
            let weather_code: [Int?]?
        }
        let current: Current?
        let daily: Daily?
        let hourly: Hourly?
    }

    private static func weather(city: City?, mode: WidgetWeatherMode) async throws -> Card {
        guard let city else { return lastCard(.weather) }
        let data = try await fetch("api.open-meteo.com", "/v1/forecast", [
            "latitude": String(city.lat), "longitude": String(city.lon), "timezone": "auto",
            "current": "temperature_2m,apparent_temperature,weather_code,relative_humidity_2m,wind_speed_10m,precipitation",
            "hourly": "temperature_2m,weather_code,precipitation_probability",
            "daily": "temperature_2m_min,temperature_2m_max,weather_code", "forecast_days": "7"
        ])
        let forecast = try JSONDecoder().decode(Forecast.self, from: data)
        let degrees: (Double) -> String = { $0.formatted(.number.precision(.fractionLength(0))) + "°" }
        var rows: [Row] = []
        if mode == .current, let now = forecast.current, let temperature = now.temperature_2m {
            rows.append(Row(first: "Сейчас", second: degrees(temperature)))
            if let value = now.apparent_temperature { rows.append(Row(first: "Ощущается", second: degrees(value))) }
            if let value = now.relative_humidity_2m { rows.append(Row(first: "Влажность", second: "\(value)%")) }
            if let value = now.wind_speed_10m { rows.append(Row(first: "Ветер", second: "\(Int(value.rounded())) км/ч")) }
            if let value = now.precipitation { rows.append(Row(first: "Осадки", second: "\(value.formatted()) мм")) }
        }
        if (mode == .today || mode == .hourly), let hourly = forecast.hourly {
            let start = String((forecast.current?.time ?? "").prefix(13))
            let today = String(start.prefix(10))
            for (index, date) in hourly.time.enumerated() where String(date.prefix(13)) >= start {
                if mode == .today && !date.hasPrefix(today) { break }
                guard hourly.temperature_2m.indices.contains(index), let temperature = hourly.temperature_2m[index] else { continue }
                let code = hourly.weather_code.flatMap { $0.indices.contains(index) ? $0[index] : nil }
                let chance = hourly.precipitation_probability.flatMap { $0.indices.contains(index) ? $0[index] : nil }
                rows.append(Row(first: String(date.suffix(5)), second: degrees(temperature) + (chance.map { " · \($0)%" } ?? ""), icon: conditionSymbol(code)))
                if rows.count == 24 { break }
            }
        }
        if mode == .week || mode == .current, let daily = forecast.daily {
            for (index, item) in zip(daily.time, zip(daily.temperature_2m_min, daily.temperature_2m_max)).prefix(mode == .week ? 7 : 1).enumerated() {
                let (day, pair) = item
                guard let low = pair.0, let high = pair.1 else { continue }
                let label = mode == .week ? String(day.suffix(5)).split(separator: "-").reversed().joined(separator: ".") : "Сегодня"
                let code = daily.weather_code.flatMap { $0.indices.contains(index) ? $0[index] : nil }
                rows.append(Row(first: label, second: degrees(low) + "… " + degrees(high), icon: conditionSymbol(code)))
            }
        }
        guard !rows.isEmpty else { throw FeedError.response }
        return Card(title: city.name, rows: rows, stamp: .now, symbol: conditionSymbol(forecast.current?.weather_code), mode: mode.rawValue)
    }

    private static func conditionSymbol(_ code: Int?) -> String {
        switch code ?? -1 {
        case 0: "sun.max.fill"
        case 51...67, 80...82: "cloud.rain.fill"
        case 71...77, 85...86: "cloud.snow.fill"
        case 95...99: "cloud.bolt.rain.fill"
        case 45, 48: "cloud.fog.fill"
        default: "cloud.sun.fill"
        }
    }

    private struct TrainResponse: Decodable {
        struct Trip: Decodable {
            struct Thread: Decodable { let title: String }
            let departure: String?
            let arrival: String?
            let thread: Thread
        }
        let schedule: [Trip]?
        let segments: [Trip]?
    }

    private static func trains(route: Route) async throws -> Card {
        guard let key = trainKey() else { return lastCard(.trains, route: route) }
        let calendar = Calendar.current
        let now = Date()
        let dateFormat = DateFormatter()
        dateFormat.calendar = Calendar(identifier: .gregorian)
        dateFormat.locale = Locale(identifier: "en_US_POSIX")
        dateFormat.dateFormat = "yyyy-MM-dd"
        let timeFormat = DateFormatter()
        timeFormat.dateFormat = "HH:mm"
        func next(on date: Date) async throws -> [Row] {
            let fields: [String: String] = [
                "date": dateFormat.string(from: date), "transport_types": "suburban", "format": "json",
                "limit": "80", "lang": "ru_RU"
            ].merging(route.to.isEmpty ? ["station": route.from, "event": "departure"] : ["from": route.from, "to": route.to]) { _, new in new }
            let path = route.to.isEmpty ? "/v3.0/schedule/" : "/v3.0/search/"
            let reply = try await fetch("api.rasp.yandex-net.ru", path, fields, key: key)
            let schedule = try JSONDecoder().decode(TrainResponse.self, from: reply)
            let iso = ISO8601DateFormatter()
            let clock = DateFormatter()
            clock.locale = dateFormat.locale
            clock.dateFormat = "yyyy-MM-dd HH:mm:ss"
            func parse(_ value: String) -> Date? {
                iso.date(from: value) ?? clock.date(from: dateFormat.string(from: date) + " " + value)
            }
            return (schedule.schedule ?? schedule.segments ?? []).compactMap { trip -> (Date, Row)? in
                guard let departure = trip.departure.flatMap(parse), departure >= now else { return nil }
                let end = trip.arrival.flatMap(parse).map { "–" + timeFormat.string(from: $0) } ?? ""
                return (departure, Row(first: timeFormat.string(from: departure) + end, second: trip.thread.title))
            }.sorted { $0.0 < $1.0 }.prefix(5).map(\.1)
        }
        var rows = try await next(on: now)
        if rows.count < 3, let tomorrow = calendar.date(byAdding: .day, value: 1, to: now),
           let following = try? await next(on: tomorrow) { rows += following }
        if rows.isEmpty { rows = [Row(first: "Нет ближайших отправлений", second: "")] }
        return Card(title: route.title, rows: Array(rows.prefix(5)), stamp: .now, symbol: MacroWidgetKind.trains.symbol)
    }

    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static func fetch(_ host: String, _ path: String, _ fields: [String: String], key: String? = nil) async throws -> Data {
        guard key == nil || host == "api.rasp.yandex-net.ru" else { throw FeedError.key }
        var address = URLComponents()
        address.scheme = "https"
        address.host = host
        address.path = path
        address.queryItems = fields.map { .init(name: $0.key, value: $0.value) }
        guard let url = address.url else { throw FeedError.response }
        var request = URLRequest(url: url, timeoutInterval: 8)
        if let key {
            request.setValue(key, forHTTPHeaderField: "Authorization")
            request.setValue("http://app.submarine.yraspapp", forHTTPHeaderField: "Referer")
        }
        let settings = URLSessionConfiguration.ephemeral
        settings.httpShouldSetCookies = false
        let session = URLSession(configuration: settings, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (bytes, response) = try await session.data(for: request)
        guard let status = (response as? HTTPURLResponse)?.statusCode, status == 200, bytes.count <= 2_097_152 else {
            throw FeedError.response
        }
        return bytes
    }
}
