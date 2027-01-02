import Foundation
import SwiftUI
import WidgetKit
import UniformTypeIdentifiers
import CoreFoundation

struct ComposerMacro: Codable, Identifiable {
    struct Source: Codable {
        let file: String
        let field: String
        var refreshSeconds: Int?
    }

    let name: String
    var description: String?
    var command: String?
    var direct: Bool?
    var groups: Bool?
    var showCommandInComposer: Bool?
    var reply: String?
    var variable: String?
    var source: Source?
    var emoji: String?
    var unit: String?
    var id: String { variable ?? command ?? name }

    static func decodeList(_ data: Data) -> [Self] {
        (try? JSONDecoder().decode([Self].self, from: data)) ?? []
    }

    static func read(_ url: URL) throws -> Self {
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        let length = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard (1...8192).contains(length) else { throw MacroError.definition }
        let input = try JSONDecoder().decode(Self.self, from: Data(contentsOf: url))
        guard (1...48).contains(input.name.utf16.count), (input.description?.utf16.count ?? 0) <= 2500,
              (input.emoji?.utf16.count ?? 0) <= 24, (input.unit?.utf16.count ?? 0) <= 32,
              input.command != nil || input.variable != nil,
              input.command.map({ $0.range(of: #"^/[a-z][a-z0-9_-]{0,23}$"#, options: .regularExpression) != nil }) ?? true,
              input.variable.map({ $0.range(of: "^[a-z][a-z0-9_]{0,23}$", options: .regularExpression) != nil }) ?? true,
              input.command == nil || (1...500).contains(input.reply?.utf16.count ?? 0),
              input.variable == nil || input.source != nil else { throw MacroError.definition }
        if let source = input.source {
            let period = source.refreshSeconds ?? 0
            guard source.file.range(of: #"^[A-Za-z0-9][A-Za-z0-9_-]{0,47}\.json$"#, options: .regularExpression) != nil,
                  source.field.range(of: "^[A-Za-z][A-Za-z0-9_]{0,47}$", options: .regularExpression) != nil,
                  period == 0 || (300...86400).contains(period) else { throw MacroError.definition }
        }
        return input
    }
}

enum MacroError: LocalizedError {
    case definition, missingValue, disk, key, station, response(Int), empty, connection
    var errorDescription: String? {
        switch self {
        case .definition: "Файл не соответствует формату макросов Submarine или превышает 8 КиБ."
        case .missingValue: "В источнике нет текстового, числового или логического значения для этого макроса."
        case .disk: "Подключите Яндекс Диск, чтобы получить данные макроса."
        case .key: "Добавьте API-ключ Яндекс Расписаний в настройках макросов."
        case .station: "Выберите станцию из результатов поиска или укажите код станции."
        case .response(401), .response(403): "Сервис отклонил API-ключ или запрос."
        case .response(429): "Сервис ограничил частоту запросов. Повторите позже."
        case .response(let status): "Сервис вернул ошибку HTTP \(status)."
        case .empty: "По этому запросу ничего не найдено."
        case .connection: "Нет ответа от сервиса. Проверьте подключение к интернету."
        }
    }
}

struct ComposerToolButtons<Attachment: View>: View {
    static var width: CGFloat { 38 }
    static var rowHeight: CGFloat { 44 }
    static var stackedHeight: CGFloat { 60 }

    let emoji: Bool
    let macros: Bool
    let tall: Bool
    let beside: Bool
    let toggleEmoji: () -> Void
    let openMacros: () -> Void
    @ViewBuilder let attachment: () -> Attachment

    var body: some View {
        let count = (emoji ? 1 : 0) + (macros ? 1 : 0) + (beside ? 1 : 0)
        let stacked = count > 1 && tall
        let layout = stacked ? AnyLayout(VStackLayout(spacing: 0)) : AnyLayout(HStackLayout(spacing: 0))
        layout {
            if emoji { tool("Эмодзи и GIF", icon: "face.smiling", stacked: stacked, action: toggleEmoji) }
            if macros { tool("Макросы", icon: "curlybraces", stacked: stacked, action: openMacros) }
            if beside {
                attachment().frame(width: 42, height: stacked ? 30 : Self.rowHeight)
            }
        }
        .padding(.trailing, count > 0 ? 4 : 0)
    }

    private func tool(_ title: String, icon: String, stacked: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon).font(.system(size: 18))
                .frame(width: Self.width, height: stacked ? Self.stackedHeight / 2 : Self.rowHeight)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title)
    }
}

struct ComposerInputSize: Equatable {
    var height = ComposerToolButtons<EmptyView>.rowHeight
    var stacked = false
}

struct ComposerInputMeasure: View {
    private enum Sample: Hashable { case singleLine, horizontal, vertical }
    private struct Heights: PreferenceKey {
        static let defaultValue: [Sample: CGFloat] = [:]
        static func reduce(value: inout [Sample: CGFloat], nextValue: () -> [Sample: CGFloat]) {
            value.merge(nextValue(), uniquingKeysWith: { _, latest in latest })
        }
    }

    let text: String
    let font: Font
    let showEmoji: Bool
    let showMacros: Bool
    let attachmentInside: Bool
    let attachmentBeside: Bool
    let verticalPadding: CGFloat
    let update: (ComposerInputSize) -> Void

    var body: some View {
        GeometryReader { bounds in
            let icons = (showEmoji ? 1 : 0) + (showMacros ? 1 : 0)
            let toolCount = icons + (attachmentBeside ? 1 : 0)
            let attachmentWidth: CGFloat = attachmentInside || attachmentBeside ? 42 : 0
            let textInsets: CGFloat = attachmentInside ? 12 : 25
            let toolGap: CGFloat = toolCount > 0 ? 4 : 0
            let horizontalWidth = bounds.size.width - textInsets - attachmentWidth
                - CGFloat(icons) * ComposerToolButtons<EmptyView>.width - toolGap
            ZStack {
                measure("М", width: bounds.size.width, sample: .singleLine)
                measure(text + "\u{200B}", width: horizontalWidth, sample: .horizontal)
                if toolCount > 1 {
                    let reclaimed = CGFloat(toolCount - 1) * ComposerToolButtons<EmptyView>.width
                    measure(text + "\u{200B}", width: horizontalWidth + reclaimed, sample: .vertical)
                }
            }
        }
        .hidden()
        .accessibilityHidden(true)
        .allowsHitTesting(false)
        .onPreferenceChange(Heights.self) { heights in
            guard let oneLine = heights[.singleLine], let horizontal = heights[.horizontal] else { return }
            let vertical = heights[.vertical]
            let count = (showEmoji ? 1 : 0) + (showMacros ? 1 : 0) + (attachmentBeside ? 1 : 0)
            let stacked = vertical != nil && horizontal > oneLine * CGFloat(count - 1) + 1
            let textHeight = stacked ? vertical ?? horizontal : horizontal
            let minimum = stacked ? CGFloat(count) * 30 : ComposerToolButtons<EmptyView>.rowHeight
            update(ComposerInputSize(height: max(minimum, ceil(textHeight) + verticalPadding * 2 + 2), stacked: stacked))
        }
    }

    private func measure(_ value: String, width: CGFloat, sample: Sample) -> some View {
        Text(value)
            .font(font)
            .lineLimit(3)
            .frame(width: max(1, width))
            .fixedSize(horizontal: false, vertical: true)
            .overlay {
                GeometryReader { line in
                    Color.clear.preference(key: Heights.self, value: [sample: line.size.height])
                }
            }
    }
}

struct ComposerMacroSettings: View {
    @AppStorage("showComposerMacros") private var show = false
    @AppStorage("weatherMacroEnabled") private var weather = true
    @AppStorage("trainMacroEnabled") private var trains = false
    @AppStorage("showComposerServiceCommands") private var serviceCommands = false
    @AppStorage("showRadioMacro") private var radio = false
    @AppStorage("composerMacroDefinitions") private var stored = Data()
    @AppStorage("verifiedTrainMacroKeyDigest") private var verifiedKeyDigest = ""
    @State private var key = ""
    @State private var savedKey = false
    @State private var acceptedKey = false
    @State private var replacingKey = false
    @State private var checkingKey = false
    @State private var keyStatus = ""
    @State private var issue = ""
    @State private var importing = false
    private var definitions: [ComposerMacro] { ComposerMacro.decodeList(stored) }
    private var keyLocked: Bool { acceptedKey && !replacingKey }

    var body: some View {
        OceanSettingsForm {
            Section("Кнопка в переписке") {
                Toggle("Показывать кнопку макросов рядом с эмодзи", isOn: $show)
                Toggle("Сервисные команды", isOn: $serviceCommands)
                Text("Показывать команды и переменные из импортированных макросов, например /status и {{weather}}.")
                    .font(.footnote).foregroundStyle(.secondary)
                Toggle("Радиограмма", isOn: $radio)
                Toggle("Погода", isOn: $weather)
                Toggle("Электрички", isOn: $trains)
            }
            PetSettings()
            Section("Виджеты") {
                NavigationLink {
                    WeatherMacroView(insert: nil).modifier(SettingsBackButton())
                } label: { Label("Погода", systemImage: "cloud.sun") }
                NavigationLink {
                    TrainMacroView(insert: nil).modifier(SettingsBackButton())
                } label: { Label("Электрички", systemImage: "tram") }
            }
            Section("Яндекс Расписания") {
                LabeledContent("Ключ", value: acceptedKey ? "Принят" : savedKey ? "Сохранён" : "Не задан")
                SecureField(keyLocked ? "Ключ подтверждён" : "API-ключ", text: $key)
                    .keyboardType(.asciiCapable)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().onSubmit(saveKey)
                    .disabled(keyLocked || checkingKey)
                if keyLocked {
                    Button("Заменить ключ", systemImage: "pencil") { replacingKey = true; keyStatus = "" }.disabled(checkingKey)
                } else {
                    Button("Вставить ключ", systemImage: "doc.on.clipboard") {
                        if let text = UIPasteboard.general.string { key = text }
                        else { keyStatus = "В буфере обмена нет текста." }
                    }.disabled(checkingKey)
                    Button("Сохранить и проверить ключ", action: saveKey).disabled(key.isEmpty || checkingKey)
                }
                if savedKey {
                    Button("Проверить сохранённый ключ", systemImage: "checkmark.shield", action: testKey).disabled(checkingKey)
                    Button("Удалить сохранённый ключ", role: .destructive) {
                        do {
                            try ProfileKey.remove(MacroData.trainKey)
                            try? MacroWidgetFeed.updateTrainKey(nil)
                            savedKey = false
                            acceptedKey = false
                            replacingKey = false
                            verifiedKeyDigest = ""
                            key = ""
                            keyStatus = ""
                        } catch { keyStatus = error.localizedDescription }
                    }.disabled(checkingKey)
                }
                if checkingKey { ProgressView("Проверяем доступ к Яндекс Расписаниям") }
                if !keyStatus.isEmpty { Text(keyStatus).font(.footnote).foregroundStyle(.secondary) }
                Link("Получить API-ключ Яндекс Расписаний", destination: URL(string: "https://yandex.ru/dev/rasp/")!)
            }
            Section("Собственные макросы") {
                Button("Импортировать JSON", systemImage: "square.and.arrow.down") { importing = true }
                    .disabled(definitions.count >= 20)
                ForEach(definitions) { macro in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(macro.name)
                        if let description = macro.description, !description.isEmpty {
                            Text(description).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .swipeActions {
                        Button("Удалить", role: .destructive) {
                            if let next = try? JSONEncoder().encode(definitions.filter { $0.id != macro.id }) { stored = next }
                        }
                    }
                }
                Text("Импортируйте определения Android в формате JSON. Файлы данных разместите в папке приложения на Яндекс Диске.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if !issue.isEmpty { Text(issue).font(.footnote).foregroundStyle(.secondary) }
        }
        .onAppear {
            let data = try? ProfileKey.read(MacroData.trainKey)
            savedKey = data?.isEmpty == false
            acceptedKey = data.map { Invitation.digest($0) == verifiedKeyDigest } ?? false
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.json]) { result in
            do {
                let item = try ComposerMacro.read(result.get())
                let retained = definitions.filter { previous in
                    previous.id != item.id && (item.command == nil || previous.command != item.command)
                }
                stored = try JSONEncoder().encode(retained + [item])
                issue = ""
            } catch { issue = error.localizedDescription }
        }
    }

    private func saveKey() {
        guard !checkingKey, !keyLocked else { return }
        guard let value = MacroData.normalizedKey(key) else {
            keyStatus = "Вставьте ключ из кабинета Яндекс Расписаний. Можно вставить значение apikey или ссылку с ключом."
            return
        }
        check(replacement: value)
    }

    private func testKey() { check(replacement: nil) }

    private func check(replacement: String?) {
        guard !checkingKey else { return }
        checkingKey = true
        keyStatus = ""
        Task {
            defer { checkingKey = false }
            do {
                let value = try replacement ?? MacroData.trainCredential()
                try await MacroData.verifyTrainKey(value)
                let data = Data(value.utf8)
                if replacement != nil {
                    try ProfileKey.replace(data, account: MacroData.trainKey)
                    if !MacroWidgetFeed.routes.isEmpty { try? MacroWidgetFeed.updateTrainKey(value) }
                }
                verifiedKeyDigest = Invitation.digest(data)
                savedKey = true
                acceptedKey = true
                replacingKey = false
                key = ""
                keyStatus = "Ключ принят. Расписание доступно."
            } catch MacroError.response(let code) where [400, 401, 403].contains(code) {
                if replacement == nil {
                    acceptedKey = false
                    verifiedKeyDigest = ""
                }
                keyStatus = "Яндекс не принял ключ (HTTP \(code)). Проверьте, что он активирован для API Яндекс Расписаний."
            } catch {
                keyStatus = "Проверка ключа не завершилась. \(error.localizedDescription)"
            }
        }
    }
}

struct ComposerMacrosPicker: View {
    enum Conversation { case personal, group, saved }
    let account: DiskAccount?
    let conversation: Conversation
    let insert: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @AppStorage("weatherMacroEnabled") private var weather = true
    @AppStorage("trainMacroEnabled") private var trains = false
    @AppStorage("showComposerServiceCommands") private var serviceCommands = false
    @AppStorage("showRadioMacro") private var radio = false
    @AppStorage("composerMode") private var composerMode = ComposerMode.voice.rawValue
    @AppStorage("composerMacroDefinitions") private var stored = Data()
    @State private var issue = ""
    @State private var loading = false

    var body: some View {
        NavigationStack {
            OceanSettingsForm {
                PetPicker()
                if radio {
                    Button("Радиограмма", systemImage: "antenna.radiowaves.left.and.right") {
                        composerMode = ComposerMode.radio.rawValue
                        dismiss()
                    }
                }
                if weather || trains {
                    Section("Прогноз и расписание") {
                        if weather {
                            NavigationLink {
                                WeatherMacroView(insert: finish)
                            } label: { Label("Погода", systemImage: "cloud.sun") }
                        }
                        if trains {
                            NavigationLink {
                                TrainMacroView(insert: finish)
                            } label: { Label("Электрички", systemImage: "tram") }
                        }
                    }
                }
                let definitions = ComposerMacro.decodeList(stored)
                if serviceCommands {
                    Section("Сервисные команды") {
                        let commands = definitions.filter { macro in
                            guard macro.command != nil, macro.showCommandInComposer != false else { return false }
                            switch conversation {
                            case .personal: return macro.direct != false
                            case .group: return macro.groups != false
                            case .saved: return false
                            }
                        }.sorted { ($0.command ?? "") < ($1.command ?? "") }
                        let variables = definitions.filter { $0.variable != nil }
                            .sorted { ($0.variable ?? "") < ($1.variable ?? "") }
                        ForEach(commands) { macro in
                            if let command = macro.command {
                                Button("\(command) · \(macro.name)") { finish(command) }
                            }
                        }
                        ForEach(variables) { macro in
                            if let name = macro.variable {
                                let token = "{{" + name + "}}"
                                Button("\(token) · \(macro.name)") { finish(token) }
                            }
                        }
                        if commands.isEmpty && variables.isEmpty {
                            Text("Импортируйте JSON с командами или переменными в настройках макросов.")
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                Section("Собственные макросы") {
                    ForEach(definitions) { macro in
                        Button {
                            loading = true
                            issue = ""
                            Task {
                                defer { loading = false }
                                do { finish(try await MacroData.render(macro, definitions: definitions, account: account)) }
                                catch { issue = error.localizedDescription }
                            }
                        } label: { Label(macro.name, systemImage: "curlybraces") }
                            .disabled(loading)
                    }
                    if definitions.isEmpty { Text("Импортируйте JSON в настройках макросов.").foregroundStyle(.secondary) }
                    if loading { ProgressView("Получаем данные") }
                    if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
                }
                NavigationLink("Настройки макросов") {
                    ComposerMacroSettings().navigationTitle("Макросы")
                }
            }
            .navigationTitle("Макросы").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
    }

    private func finish(_ value: String) {
        insert(value)
        dismiss()
    }
}

struct MacroWidgetSettingsPage: View {
    let kind: MacroWidgetKind
    var trainRouteID: String? = nil
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Group {
                switch kind {
                case .weather: WeatherMacroView(insert: nil)
                case .trains: TrainMacroView(insert: nil, initialRouteID: trainRouteID)
                }
            }
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Назад") { dismiss() } } }
        }
    }
}

private struct WeatherMacroView: View {
    let insert: ((String) -> Void)?
    @AppStorage(MacroWidgetFeed.weatherModeKey, store: MacroWidgetFeed.defaults)
    private var widgetMode = WidgetWeatherMode.current.rawValue
    @FocusState private var searching: Bool
    @AppStorage("weatherMacroQuery") private var query = ""
    @AppStorage("weatherMacroSelectedCity") private var savedCity = Data()
    private var colors = OceanColors()
    @State private var cities: [MacroData.City] = []
    @State private var selectedCity: MacroData.City?
    @State private var result: MacroData.Forecast?
    @State private var issue = ""
    @State private var busy = false

    init(insert: ((String) -> Void)?) { self.insert = insert }

    var body: some View {
        OceanSettingsForm {
            Section("Город") {
                TextField("Название города", text: $query)
                    .focused($searching).submitLabel(.search).onSubmit(search)
                Button("Найти город", systemImage: "magnifyingglass", action: search)
                    .buttonStyle(.bordered)
                    .disabled(busy || query.trimmingCharacters(in: .whitespacesAndNewlines).count < 2)
                if let city = selectedCity {
                    Label(city.label, systemImage: "checkmark.circle.fill")
                    if busy {
                        ProgressView("Получаем прогноз")
                    } else if result == nil {
                        Button("Повторить запрос прогноза") { choose(city) }
                    }
                } else if busy {
                    ProgressView("Ищем города")
                }
                if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
            }
            if !cities.isEmpty {
                Section("Результаты поиска") {
                    ForEach(cities) { city in
                        Button { choose(city) } label: {
                            Label(city.label, systemImage: "mappin")
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.borderless)
                        .disabled(busy)
                    }
                }
            }
            if let city = selectedCity {
                Section("Виджет «Погода»") {
                    Button("Сохранить город для виджета", systemImage: "pin") {
                        MacroWidgetFeed.select(city: .init(name: city.name, lat: city.latitude, lon: city.longitude))
                        issue = MacroWidgetFeed.defaults == nil ? "В подписи сборки не включена общая группа для виджетов." : "Город сохранён."
                    }
                    .buttonStyle(.bordered)
                    Picker("Прогноз в виджете", selection: $widgetMode) {
                        ForEach(WidgetWeatherMode.allCases, id: \.rawValue) { Text($0.label).tag($0.rawValue) }
                    }
                    .onChange(of: widgetMode) { WidgetCenter.shared.reloadTimelines(ofKind: MacroWidgetKind.weather.identifier) }
                }
            }
            if let result, let city = selectedCity {
                forecastSections(result, city: city)
            }
        }
        .navigationTitle("Погода")
        .task {
            guard selectedCity == nil, !busy else { return }
            let previous = try? JSONDecoder().decode(MacroData.City.self, from: savedCity)
            let widgetCity = MacroWidgetFeed.city.map {
                MacroData.City(id: 0, name: $0.name, admin1: nil, country: nil, latitude: $0.lat, longitude: $0.lon)
            }
            guard let city = previous ?? widgetCity else { return }
            if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { query = city.name }
            selectedCity = city
            await loadForecast(city)
        }
    }

    @ViewBuilder private func forecastSections(_ forecast: MacroData.Forecast, city: MacroData.City) -> some View {
        if let current = forecast.current, let temperature = current.temperature_2m {
            Section("Сейчас") {
                let condition = MacroData.condition(current.weather_code)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 16) {
                        currentConditions(city: city, condition: condition, feels: current.apparent_temperature)
                        Spacer(minLength: 0)
                        currentTemperature(temperature)
                    }
                    VStack(alignment: .leading, spacing: 10) {
                        currentConditions(city: city, condition: condition, feels: current.apparent_temperature)
                        currentTemperature(temperature)
                    }
                }
                .padding(.vertical, 12)
                .listRowBackground(
                    LinearGradient(colors: [colors.raised.mix(with: colors.accent, by: 0.26), colors.surface],
                                   startPoint: .topLeading, endPoint: .bottomTrailing)
                )
            }
        }
        if let current = forecast.current {
            Section("Условия") {
                if let humidity = current.relative_humidity_2m { LabeledContent("Влажность", value: "\(humidity)%") }
                if let wind = current.wind_speed_10m { LabeledContent("Ветер", value: "\(wind.formatted(.number.precision(.fractionLength(0...1)))) км/ч") }
                if let rain = current.precipitation { LabeledContent("Осадки", value: "\(rain.formatted(.number.precision(.fractionLength(0...1)))) мм") }
            }
        }
        if !forecast.hours.isEmpty {
            Section("По часам") {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        ForEach(forecast.hours) { hour in
                            VStack(spacing: 8) {
                                Text(String(hour.id.suffix(5))).font(.caption.weight(.medium))
                                Image(systemName: MacroData.condition(hour.code).symbol)
                                    .symbolRenderingMode(.multicolor).font(.title3)
                                Text(MacroData.degrees(hour.temperature)).font(.headline)
                                if let chance = hour.precipitation {
                                    Text("\(chance)%").font(.caption).foregroundStyle(colors.secondary)
                                }
                            }.frame(width: 62).padding(.vertical, 8)
                            .background(colors.raised, in: RoundedRectangle(cornerRadius: 14))
                        }
                    }.padding(.horizontal, 4)
                }
            }
        }
        let days = forecast.days
        if !days.isEmpty {
            Section("Прогноз на неделю") {
                ForEach(days) { day in
                    let condition = MacroData.condition(day.code)
                    LabeledContent {
                        HStack(spacing: 9) {
                            Text(MacroData.degrees(day.low)).foregroundStyle(colors.secondary)
                                .accessibilityLabel("Минимум")
                                .accessibilityValue(MacroData.degrees(day.low))
                            Text(MacroData.degrees(day.high)).fontWeight(.semibold)
                                .accessibilityLabel("Максимум")
                                .accessibilityValue(MacroData.degrees(day.high))
                        }
                        .monospacedDigit()
                    } label: {
                        Label(day.label, systemImage: condition.symbol)
                            .symbolRenderingMode(.multicolor)
                            .accessibilityHint(condition.title)
                    }
                }
            }
        }
        if let insert {
            Section {
                Button("Вставить в сообщение", systemImage: "text.insert") {
                    insert(forecast.message(for: city.name))
                }
                .buttonStyle(OceanProminentActionStyle())
            }
        }
    }

    private func currentConditions(city: MacroData.City, condition: (title: String, symbol: String),
                                   feels: Double?) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(city.name).font(.headline)
            Label(condition.title, systemImage: condition.symbol).symbolRenderingMode(.multicolor)
            if let feels {
                Text("Ощущается как " + MacroData.degrees(feels)).font(.footnote).foregroundStyle(colors.secondary)
            }
        }
    }

    private func currentTemperature(_ value: Double) -> some View {
        Text(MacroData.degrees(value))
            .font(.system(.largeTitle, design: .rounded, weight: .semibold))
            .monospacedDigit()
            .fixedSize(horizontal: true, vertical: false)
    }

    private func search() {
        guard !busy, query.trimmingCharacters(in: .whitespacesAndNewlines).count >= 2 else { return }
        searching = false
        selectedCity = nil
        cities = []
        result = nil
        let name = query
        run { cities = try await MacroData.cities(name) }
    }

    private func choose(_ city: MacroData.City) {
        guard !busy else { return }
        searching = false
        selectedCity = city
        query = city.name
        if let encoded = try? JSONEncoder().encode(city) { savedCity = encoded }
        cities = []
        result = nil
        run { result = try await MacroData.weather(city) }
    }

    private func loadForecast(_ city: MacroData.City) async {
        busy = true
        issue = ""
        defer { busy = false }
        do { result = try await MacroData.weather(city) }
        catch is CancellationError {}
        catch { issue = error.localizedDescription }
    }

    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        busy = true
        issue = ""
        Task {
            defer { withAnimation(.easeInOut(duration: 0.24)) { busy = false } }
            do { try await operation() }
            catch { issue = error.localizedDescription }
        }
    }
}

private struct TrainMacroView: View {
    let insert: ((String) -> Void)?
    let initialRouteID: String?
    @State private var savedRoutes = MacroWidgetFeed.routes
    private enum Field: Hashable { case from, to }

    @FocusState private var input: Field?
    @State private var from = ""
    @State private var to = ""
    @State private var originStation: MacroData.Station?
    @State private var destinationStation: MacroData.Station?
    @State private var date = Date()
    @State private var choices: [MacroData.Station] = []
    @State private var choosingDestination = false
    @State private var loadingStations = false
    @State private var result: MacroData.TrainSchedule?
    @State private var issue = ""
    @State private var busy = false
    private var colors = OceanColors()

    init(insert: ((String) -> Void)?, initialRouteID: String? = nil) {
        self.insert = insert
        self.initialRouteID = initialRouteID
    }

    private var startCode: String? { originStation?.code ?? MacroData.stationCode(from) }
    private var endCode: String? {
        to.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "" : (destinationStation?.code ?? MacroData.stationCode(to))
    }

    var body: some View {
        ScrollViewReader { reader in
            routeForm
                .onChange(of: result) { _, value in
                    guard value != nil else { return }
                    withAnimation(.easeInOut(duration: 0.24)) { reader.scrollTo("train-schedule-result", anchor: .top) }
                }
        }
        .navigationTitle("Электрички")
        .task(id: initialRouteID) {
            savedRoutes = MacroWidgetFeed.routes
            if let initialRouteID, let route = MacroWidgetFeed.route(id: initialRouteID) { openRoute(route) }
        }
    }

    private var routeForm: some View {
        OceanSettingsForm {
            Section("Расписание") {
                stationField("Станция отправления", placeholder: "Станция или город", icon: "arrow.up.right", field: .from,
                             text: Binding(get: { from }, set: {
                    from = $0
                    originStation = nil
                    result = nil
                }))
                stationField("Станция прибытия", placeholder: "Станция или город", icon: "arrow.down.left", field: .to,
                             text: Binding(get: { to }, set: {
                    to = $0
                    destinationStation = nil
                    result = nil
                }))
                Button("Поменять станции местами", systemImage: "arrow.up.arrow.down", action: reverseRoute)
                    .buttonStyle(.bordered)
                    .disabled(busy || from.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                              to.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                DatePicker("Дата", selection: $date, displayedComponents: .date)
                    .disabled(busy)
                    .onChange(of: date) { result = nil }
                Button("Показать расписание", systemImage: "tram", action: showSchedule)
                    .buttonStyle(OceanProminentActionStyle())
                    .disabled(busy || startCode == nil || endCode == nil)
            }
            if !choices.isEmpty {
                Section(choosingDestination ? "Станция прибытия" : "Станция отправления") {
                    ForEach(choices) { station in
                        Button {
                            if choosingDestination {
                                to = station.title
                                destinationStation = station
                            } else {
                                from = station.title
                                originStation = station
                            }
                            result = nil
                            withAnimation(.easeInOut(duration: 0.24)) { choices = [] }
                        } label: {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(station.title)
                                Text(station.location).font(.caption).foregroundStyle(.secondary)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.borderless)
                        .disabled(busy)
                    }
                }
            }
            if let result {
                Section("Ближайшие отправления") {
                    TimelineView(.periodic(from: .now, by: 1)) { timeline in
                        let upcoming = result.upcoming(at: timeline.date)
                        if upcoming.isEmpty {
                            Text("На выбранную дату предстоящих рейсов нет")
                                .font(colors.font(.subheadline)).foregroundStyle(colors.secondary)
                        } else {
                            VStack(spacing: 8) {
                                ForEach(upcoming) { trip in
                                    tripCard(trip, in: result, now: timeline.date)
                                }
                            }
                        }
                    }
                    .id("train-schedule-result")
                    .listRowBackground(Color.clear)
                }
                Section("Расписание · " + result.day) {
                    ForEach(result.trips) { trip in
                        tripCard(trip, in: result)
                            .listRowBackground(Color.clear)
                            .listRowSeparator(.hidden)
                    }
                    Link("Источник: Яндекс Расписания", destination: URL(string: "https://rasp.yandex.ru/")!)
                        .font(colors.font(.caption))
                }
                if let insert, !result.trips.isEmpty {
                    Section {
                        Button("Вставить в сообщение", systemImage: "text.insert") { insert(result.message) }
                            .buttonStyle(OceanProminentActionStyle())
                    }
                }
            }
            Section("Виджет «Электрички»") {
                ForEach(savedRoutes) { route in
                    HStack(spacing: 8) {
                        Button { openRoute(route) } label: {
                            HStack(spacing: 10) {
                                Image(systemName: "tram.fill")
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(route.title).fontWeight(.semibold)
                                    Text("Открыть расписание").font(.caption)
                                }
                                Spacer(minLength: 0)
                                Image(systemName: "chevron.right").font(.caption.weight(.semibold))
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.vertical, 4)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.bordered)
                        .disabled(busy)
                        Button(role: .destructive) {
                            do {
                                try MacroWidgetFeed.remove(route: route)
                                withAnimation(.easeInOut(duration: 0.22)) { savedRoutes = MacroWidgetFeed.routes }
                            } catch { issue = error.localizedDescription }
                        } label: {
                            Image(systemName: "trash").frame(width: 36, height: 36)
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel("Удалить маршрут \(route.title)")
                    }
                }
                Button("Сохранить маршрут для виджета", systemImage: "pin") {
                    do {
                        guard let start = originStation else { throw MacroError.station }
                        let title = [start.title, destinationStation?.title].compactMap { $0 }.joined(separator: " → ")
                        try MacroWidgetFeed.select(route: .init(from: start.code, to: destinationStation?.code ?? "", title: title,
                                                               fromTitle: start.title, toTitle: destinationStation?.title),
                                                   key: MacroData.trainCredential())
                        withAnimation(.easeInOut(duration: 0.22)) { savedRoutes = MacroWidgetFeed.routes }
                        issue = "Маршрут сохранён."
                    } catch { issue = error.localizedDescription }
                }
                .buttonStyle(OceanProminentActionStyle())
                .disabled(originStation == nil || (!to.isEmpty && destinationStation == nil) || busy)
            }
            if busy { ProgressView(loadingStations ? "Ищем станции" : "Получаем расписание") }
            if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
        }
    }

    private func stationField(_ title: String, placeholder: String, icon: String, field: Field,
                              text: Binding<String>) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Label(title, systemImage: icon)
                .font(colors.font(.subheadline, weight: .semibold))
            TextField(placeholder, text: text)
                .accessibilityLabel(title)
                .autocorrectionDisabled()
                .focused($input, equals: field)
                .submitLabel(.search)
                .onSubmit { find(destination: field == .to) }
                .padding(.horizontal, 12)
                .frame(minHeight: 44)
                .background(colors.composerField, in: RoundedRectangle(cornerRadius: 12))
                .overlay {
                    RoundedRectangle(cornerRadius: 12)
                        .strokeBorder(input == field ? colors.accent : colors.border, lineWidth: 1)
                        .allowsHitTesting(false)
                }
                .disabled(busy)
            Button(field == .from ? "Найти станцию отправления" : "Найти станцию прибытия",
                   systemImage: "magnifyingglass") { find(destination: field == .to) }
                .buttonStyle(.bordered)
                .disabled(busy || text.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines).count < 2)
        }
        .padding(.vertical, 4)
    }

    private func tripCard(_ trip: MacroData.TrainTrip, in schedule: MacroData.TrainSchedule, now: Date? = nil) -> some View {
        VStack(alignment: .leading, spacing: 9) {
            Label(trip.number.map { "Электричка № " + $0 } ?? "Электричка", systemImage: "tram.fill")
                .font(colors.font(.subheadline, weight: .semibold))
                .foregroundStyle(colors.accent)
            if let now, let seconds = trip.secondsUntilDeparture(at: now) {
                countdown(seconds)
            }
            HStack(alignment: .top, spacing: 12) {
                tripTime("Отправление", time: trip.departure, station: trip.startStation ?? schedule.from)
                if let arrival = trip.arrival {
                    tripTime("Прибытие", time: arrival, station: trip.endStation ?? schedule.to)
                }
            }
            if !trip.title.isEmpty {
                Text(trip.title).font(colors.font(.subheadline, weight: .semibold))
            }
            if let platform = trip.platform {
                Label("Путь / платформа: " + platform, systemImage: "signpost.right")
                    .font(colors.font(.caption)).foregroundStyle(colors.secondary)
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(colors.surface.mix(with: colors.accent, by: now == nil ? 0.06 : 0.15),
                    in: RoundedRectangle(cornerRadius: 16))
    }

    private func tripTime(_ label: String, time: String, station: String?) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(label).font(colors.font(.caption)).foregroundStyle(colors.secondary)
            Text(time).font(colors.font(.title2, weight: .bold)).monospacedDigit()
            if let station {
                Text(station).font(colors.font(.caption)).lineLimit(2)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func countdown(_ seconds: Int) -> some View {
        let fill: UInt32 = seconds <= 300 ? 0xFFDAD8 : seconds < 1_200 ? 0xFFE5C4 : 0xD7F0DC
        let ink: UInt32 = seconds <= 300 ? 0x7F211F : seconds < 1_200 ? 0x683908 : 0x174A2A
        let duration = seconds >= 3_600
            ? String(format: "%d ч %02d мин", seconds / 3_600, seconds % 3_600 / 60)
            : String(format: "%d мин %02d с", seconds / 60, seconds % 60)
        return Label("Через " + duration, systemImage: "clock")
            .font(colors.font(.caption, weight: .semibold)).monospacedDigit()
            .foregroundStyle(Color(rgb: ink))
            .padding(.horizontal, 9).padding(.vertical, 5)
            .background(Color(rgb: fill), in: Capsule())
    }

    private func reverseRoute() {
        (from, to) = (to, from)
        (originStation, destinationStation) = (destinationStation, originStation)
        choices = []
        result = nil
        issue = ""
        input = nil
    }

    private func openRoute(_ route: MacroWidgetFeed.Route) {
        let titles = route.stationTitles
        from = titles.from
        to = titles.to ?? ""
        originStation = .init(code: route.from, title: from, city: nil, region: nil)
        destinationStation = route.to.isEmpty ? nil : .init(code: route.to, title: to, city: nil, region: nil)
        showSchedule()
    }

    private func showSchedule() {
        guard let start = startCode, let end = endCode else { return }
        let selectedDate = date
        let startTitle = originStation?.title ?? from
        let endTitle = end.isEmpty ? nil : (destinationStation?.title ?? to)
        input = nil
        choices = []
        result = nil
        run {
            result = try await MacroData.trains(from: start, to: end, date: selectedDate,
                                                fromTitle: startTitle, toTitle: endTitle)
        }
    }

    private func find(destination: Bool) {
        let query = (destination ? to : from).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !busy, query.count >= 2 else { return }
        input = nil
        choosingDestination = destination
        loadingStations = true
        choices = []
        result = nil
        run {
            defer { loadingStations = false }
            choices = try await MacroData.stations(query)
        }
    }

    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        withAnimation(.easeInOut(duration: 0.24)) { busy = true; issue = "" }
        Task {
            defer { withAnimation(.easeInOut(duration: 0.24)) { busy = false } }
            do { try await operation() }
            catch { issue = error.localizedDescription }
        }
    }
}

private enum MacroData {
    static let trainKey = "yandex-train-macro-api-key"
    private static let forecastHost = "api.open-meteo.com"
    private static let trainHost = "api.rasp.yandex-net.ru"

    struct City: Codable, Identifiable {
        let id: Int
        let name: String
        let admin1: String?
        let country: String?
        let latitude: Double
        let longitude: Double
        var label: String { [name, admin1, country].compactMap { $0 }.joined(separator: ", ") }
    }

    struct Station: Identifiable, Sendable {
        let code: String
        let title: String
        let city: String?
        let region: String?
        var id: String { code }
        var location: String { [city, region, code].compactMap { $0 }.joined(separator: " · ") }
    }

    private struct Cities: Decodable { let results: [City]? }

    private struct StationDirectory: Decodable {
        struct Country: Decodable { let regions: [Region]? }
        struct Region: Decodable { let title: String?; let settlements: [Settlement]? }
        struct Settlement: Decodable { let title: String?; let stations: [Entry]? }
        struct Entry: Decodable {
            struct Codes: Decodable { let yandex_code: String? }
            let title: String?
            let transport_type: String?
            let codes: Codes?
        }
        let countries: [Country]

        var railwayStations: [Station] {
            var result: [Station] = []
            for country in countries {
                for region in country.regions ?? [] {
                    for town in region.settlements ?? [] {
                        for entry in town.stations ?? [] {
                            guard entry.transport_type == "train" || entry.transport_type == "suburban",
                                  let title = entry.title, !title.isEmpty,
                                  let code = entry.codes?.yandex_code, code.hasPrefix("s") else { continue }
                            result.append(Station(code: code, title: title, city: town.title, region: region.title))
                        }
                    }
                }
            }
            return result
        }
    }

    private actor StationSearch {
        private var entries: [Station] = []
        private var expires = Date.distantPast
        private var refresh: Task<[Station], Error>?

        func search(_ query: String, key: String) async throws -> [Station] {
            if entries.isEmpty || expires <= Date() {
                let pending = refresh ?? Task {
                    let bytes = try await fetch(trainHost, "/v3.0/stations_list/",
                                                ["format": "json", "lang": "ru_RU"], key: key)
                    let catalog = try JSONDecoder().decode(StationDirectory.self, from: bytes).railwayStations
                    guard !catalog.isEmpty else { throw MacroError.empty }
                    return catalog
                }
                refresh = pending
                defer { refresh = nil }
                do {
                    entries = try await pending.value
                    expires = Date().addingTimeInterval(24 * 60 * 60)
                } catch {
                    if entries.isEmpty { throw error }
                }
            }

            let term = Self.normalized(query)
            guard !term.isEmpty else { throw MacroError.empty }
            var matches: [(station: Station, rank: Int)] = []
            for entry in entries {
                let title = Self.normalized(entry.title)
                let city = Self.normalized(entry.city ?? "")
                let rank: Int
                if term == entry.code || title == term { rank = 0 }
                else if title.hasPrefix(term) { rank = 1 }
                else if city == term { rank = 2 }
                else if title.contains(term) || city.hasPrefix(term) { rank = 3 }
                else { continue }
                matches.append((entry, rank))
            }
            matches.sort {
                if $0.rank != $1.rank { return $0.rank < $1.rank }
                return $0.station.title.localizedStandardCompare($1.station.title) == .orderedAscending
            }
            var seen: Set<String> = []
            var result: [Station] = []
            for match in matches where seen.insert(match.station.code).inserted {
                result.append(match.station)
                if result.count == 40 { break }
            }
            guard !result.isEmpty else { throw MacroError.empty }
            return result
        }

        private static func normalized(_ value: String) -> String {
            value.folding(options: [.diacriticInsensitive, .caseInsensitive], locale: Locale(identifier: "ru_RU"))
                .split(whereSeparator: { !$0.isLetter && !$0.isNumber }).joined(separator: " ")
        }
    }

    private static let stationSearch = StationSearch()
    struct Forecast: Decodable {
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

        struct Day: Identifiable {
            let id: String
            let low: Double
            let high: Double
            let code: Int?

            var label: String {
                guard let date = try? Date(id, strategy: .iso8601.year().month().day()) else { return id }
                return date.formatted(Date.FormatStyle(locale: Locale(identifier: "ru_RU"), timeZone: .gmt)
                    .weekday(.abbreviated).day().month(.abbreviated))
            }
        }

        let current: Current?
        let daily: Daily?
        let hourly: Hourly?

        struct Hour: Identifiable {
            let id: String
            let temperature: Double
            let code: Int?
            let precipitation: Int?
        }

        var hours: [Hour] {
            guard let hourly else { return [] }
            let start = current?.time.map { String($0.prefix(13)) } ?? ""
            return hourly.time.enumerated().compactMap { index, date in
                guard String(date.prefix(13)) >= start, hourly.temperature_2m.indices.contains(index),
                      let temperature = hourly.temperature_2m[index] else { return nil }
                let code = hourly.weather_code.flatMap { $0.indices.contains(index) ? $0[index] : nil }
                let precipitation = hourly.precipitation_probability.flatMap { $0.indices.contains(index) ? $0[index] : nil }
                return Hour(id: date, temperature: temperature, code: code, precipitation: precipitation)
            }.prefix(48).map { $0 }
        }

        var days: [Day] {
            guard let daily else { return [] }
            return zip(daily.time, zip(daily.temperature_2m_min, daily.temperature_2m_max))
                .enumerated().compactMap { index, entry in
                    let (date, (low, high)) = entry
                    guard let low, let high else { return nil }
                    let codes = daily.weather_code ?? []
                    return Day(id: date, low: low, high: high, code: codes.indices.contains(index) ? codes[index] : nil)
                }
        }

        func message(for city: String) -> String {
            var lines = ["Погода · " + city]
            if let current, let temp = current.temperature_2m {
                var line = "Сейчас " + degrees(temp)
                if let feels = current.apparent_temperature { line += ", ощущается как " + degrees(feels) }
                lines.append(line)
            }
            lines += days.map { $0.id + " · " + degrees($0.low) + "… " + degrees($0.high) }
            return lines.joined(separator: "\n")
        }
    }

    static func condition(_ code: Int?) -> (title: String, symbol: String) {
        switch code ?? -1 {
        case 0: ("Ясно", "sun.max.fill")
        case 1, 2: ("Переменная облачность", "cloud.sun.fill")
        case 3: ("Пасмурно", "cloud.fill")
        case 45, 48: ("Туман", "cloud.fog.fill")
        case 51...57: ("Морось", "cloud.drizzle.fill")
        case 61...67, 80...82: ("Дождь", "cloud.rain.fill")
        case 71...77, 85...86: ("Снег", "cloud.snow.fill")
        case 95...99: ("Гроза", "cloud.bolt.rain.fill")
        default: ("Погодные условия неизвестны", "cloud")
        }
    }

    struct TrainTrip: Identifiable, Equatable {
        let id: Int
        let number: String?
        let title: String
        let departure: String
        let arrival: String?
        let departureDate: Date?
        let startStation: String?
        let endStation: String?
        let platform: String?

        func secondsUntilDeparture(at now: Date) -> Int? {
            guard let interval = departureDate?.timeIntervalSince(now), interval >= 0 else { return nil }
            return Int(interval.rounded(.up))
        }
    }

    struct TrainSchedule: Equatable {
        let day: String
        let from: String
        let to: String?
        let trips: [TrainTrip]

        func upcoming(at now: Date) -> [TrainTrip] {
            trips.compactMap { trip -> (trip: TrainTrip, departure: Date)? in
                guard let departure = trip.departureDate, departure >= now else { return nil }
                return (trip, departure)
            }
            .sorted { $0.departure < $1.departure }
            .prefix(3).map(\.trip)
        }

        var message: String {
            let route = [from, to].compactMap { $0 }.joined(separator: " → ")
            let lines = trips.prefix(12).map { trip in
                let time = [Optional(trip.departure), trip.arrival].compactMap { $0 }.joined(separator: " → ")
                return [Optional(time), trip.number.map { "№ " + $0 }, trip.title.isEmpty ? nil : trip.title]
                    .compactMap { $0 }.joined(separator: " · ")
            }
            return (["Электрички · " + day, route] + lines + ["Источник: Яндекс Расписания"]).joined(separator: "\n")
        }
    }

    private struct Timetable: Decodable {
        struct Trip: Decodable {
            struct Thread: Decodable { let title: String?; let number: String? }
            struct Station: Decodable { let title: String? }
            let thread: Thread?
            let from: Station?
            let to: Station?
            let departure: String?
            let arrival: String?
            let platform: String?
            let departure_platform: String?
        }
        struct Pagination: Decodable { let total: Int? }
        let segments: [Trip]?
        let schedule: [Trip]?
        let pagination: Pagination?
    }

    static func cities(_ query: String) async throws -> [City] {
        let input = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (2...100).contains(input.count) else { throw MacroError.empty }
        let data = try await fetch("geocoding-api.open-meteo.com", "/v1/search", ["name": input, "language": "ru", "count": "12"])
        let result = try JSONDecoder().decode(Cities.self, from: data).results ?? []
        guard !result.isEmpty else { throw MacroError.empty }
        return result
    }

    static func weather(_ city: City) async throws -> Forecast {
        let data = try await fetch(forecastHost, "/v1/forecast", [
            "latitude": String(city.latitude), "longitude": String(city.longitude), "timezone": "auto",
            "current": "temperature_2m,apparent_temperature,weather_code,relative_humidity_2m,wind_speed_10m,precipitation",
            "hourly": "temperature_2m,weather_code,precipitation_probability",
            "daily": "temperature_2m_min,temperature_2m_max,weather_code", "forecast_days": "7"
        ])
        let result = try JSONDecoder().decode(Forecast.self, from: data)
        guard result.current?.temperature_2m != nil || !result.days.isEmpty else { throw MacroError.empty }
        return result
    }

    static func normalizedKey(_ raw: String) -> String? {
        var value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let source = URLComponents(string: value), source.scheme?.lowercased() == "https",
           ["api.rasp.yandex.net", trainHost].contains(source.host?.lowercased() ?? ""),
           let parameter = source.queryItems?.first(where: { $0.name.lowercased() == "apikey" })?.value {
            value = parameter
        } else if value.lowercased().hasPrefix("apikey=") {
            value = String(value.dropFirst(7))
        } else if value.lowercased().hasPrefix("authorization:") {
            value = String(value.dropFirst(14))
        }
        let quotes = CharacterSet(charactersIn: #""'"#)
        value = value.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(quotes))
        guard (8...160).contains(value.utf8.count),
              value.utf8.allSatisfy({ (48...57).contains($0) || (65...90).contains($0) ||
                                        (97...122).contains($0) || [45, 46, 95].contains($0) }) else { return nil }
        return value
    }

    static func verifyTrainKey(_ key: String) async throws {
        let bytes = try await fetch(trainHost, "/v3.0/copyright/", ["format": "json", "lang": "ru_RU"], key: key)
        guard let response = try JSONSerialization.jsonObject(with: bytes) as? [String: Any],
              response["copyright"] is [String: Any] else { throw MacroError.empty }
    }

    static func stations(_ query: String) async throws -> [Station] {
        try await stationSearch.search(query, key: trainCredential())
    }

    static func stationCode(_ value: String) -> String? {
        let code = value.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return code.range(of: "^s[0-9]{1,14}$", options: .regularExpression) == nil ? nil : code
    }

    static func trains(from: String, to: String, date: Date, fromTitle: String,
                       toTitle: String?) async throws -> TrainSchedule {
        let destination = to.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let start = stationCode(from),
              let end = destination.isEmpty ? "" : stationCode(destination) else { throw MacroError.station }
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.calendar = Calendar(identifier: .gregorian)
        format.dateFormat = "yyyy-MM-dd"
        let day = format.string(from: date)
        var fields = ["date": day, "transport_types": "suburban", "limit": "100", "format": "json", "lang": "ru_RU"]
        if end.isEmpty { fields["station"] = start; fields["event"] = "departure" }
        else { fields["from"] = start; fields["to"] = end }
        let path = end.isEmpty ? "/v3.0/schedule/" : "/v3.0/search/"
        let key = try trainCredential()
        var trips: [Timetable.Trip] = []
        while true {
            fields["offset"] = String(trips.count)
            let data = try await fetch(trainHost, path, fields, key: key)
            let page = try JSONDecoder().decode(Timetable.self, from: data)
            let entries = page.segments ?? page.schedule ?? []
            trips.append(contentsOf: entries)
            if entries.isEmpty || trips.count >= min(page.pagination?.total ?? trips.count, 500) { break }
        }
        return try trainSchedule(trips, day: day, from: fromTitle, to: toTitle)
    }

    private static func trainSchedule(_ trips: [Timetable.Trip], day: String, from: String,
                                      to: String?) throws -> TrainSchedule {
        let iso = ISO8601DateFormatter()
        let fractional = ISO8601DateFormatter()
        fractional.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let clock = DateFormatter()
        clock.locale = Locale(identifier: "en_US_POSIX")
        clock.calendar = Calendar(identifier: .gregorian)
        clock.dateFormat = "yyyy-MM-dd HH:mm:ss"

        func time(_ value: String) -> String? {
            let component = value.split(whereSeparator: { $0 == "T" || $0 == " " }).last ?? ""
            let label = String(component.prefix(5))
            return label.range(of: #"^\d{2}:\d{2}$"#, options: .regularExpression) == nil ? nil : label
        }

        let rows = trips.enumerated().compactMap { index, trip -> TrainTrip? in
            guard let raw = trip.departure, let departure = time(raw) else { return nil }
            let local = raw.hasPrefix(day) ? raw.replacingOccurrences(of: "T", with: " ") : day + " " + raw
            let instant = iso.date(from: raw) ?? fractional.date(from: raw)
                ?? clock.date(from: local.count == 16 ? local + ":00" : local)
            let number = trip.thread?.number.flatMap { $0.isEmpty ? nil : $0 }
            let platform = (trip.departure_platform ?? trip.platform).flatMap { $0.isEmpty ? nil : $0 }
            return TrainTrip(id: index, number: number, title: trip.thread?.title ?? "",
                             departure: departure, arrival: trip.arrival.flatMap(time), departureDate: instant,
                             startStation: trip.from?.title, endStation: trip.to?.title, platform: platform)
        }.sorted { left, right in
            if left.departure != right.departure { return left.departure < right.departure }
            return left.id < right.id
        }
        guard !rows.isEmpty else { throw MacroError.empty }
        return TrainSchedule(day: day, from: from, to: to, trips: rows)
    }

    static func render(_ macro: ComposerMacro, definitions: [ComposerMacro], account: DiskAccount?) async throws -> String {
        var text = macro.reply ?? macro.variable.map { "{{" + $0 + "}}" } ?? ""
        var documents: [String: [String: Any]] = [:]
        for definition in definitions {
            let marker = definition.variable.map { "{{" + $0 + "}}" }
            let legacy = definition.id == macro.id && text.contains("{value}")
            guard legacy || marker.map(text.contains) == true else { continue }
            guard let account else { throw MacroError.disk }
            guard let source = definition.source else { throw MacroError.definition }
            if documents[source.file] == nil {
                let bytes = try await DiskAPI(token: account.token).macroFile(source.file)
                documents[source.file] = try JSONSerialization.jsonObject(with: bytes) as? [String: Any]
            }
            let raw = documents[source.file]?[source.field]
            let value: String
            if let string = raw as? String { value = String(string.prefix(3000)) }
            else if let number = raw as? NSNumber {
                value = CFGetTypeID(number) == CFBooleanGetTypeID() ? (number.boolValue ? "да" : "нет")
                    : number.stringValue + (definition.unit.map { " " + $0 } ?? "")
            } else { throw MacroError.missingValue }
            let display = (definition.emoji.map { $0 + " " } ?? "") + value
            if let marker { text = text.replacingOccurrences(of: marker, with: display) }
            if legacy { text = text.replacingOccurrences(of: "{value}", with: display) }
        }
        guard !text.isEmpty else { throw MacroError.missingValue }
        return text
    }

    static func degrees(_ value: Double) -> String {
        value.formatted(.number.precision(.fractionLength(0))) + " °C"
    }

    static func trainCredential() throws -> String {
        guard let data = try ProfileKey.read(trainKey), let key = String(data: data, encoding: .utf8), !key.isEmpty else {
            throw MacroError.key
        }
        return key
    }

    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static func fetch(_ host: String, _ path: String, _ parameters: [String: String], key: String? = nil) async throws -> Data {
        guard key == nil || host == trainHost else { throw MacroError.key }
        do {
            return try await request(host, path, parameters, authorization: key)
        } catch MacroError.response(let code) where [400, 401, 403].contains(code) && key != nil {
            // The provider supports both documented authorization forms.
            var fallback = parameters
            fallback["apikey"] = key
            return try await request(host, path, fallback, authorization: nil)
        }
    }

    private static func request(_ host: String, _ path: String, _ parameters: [String: String],
                                authorization: String?) async throws -> Data {
        var url = URLComponents()
        url.scheme = "https"
        url.host = host
        url.path = path
        url.queryItems = parameters.sorted(by: { $0.key < $1.key }).map { .init(name: $0.key, value: $0.value) }
        guard let address = url.url else { throw MacroError.empty }
        let downloadingDirectory = host == trainHost && path == "/v3.0/stations_list/"
        var request = URLRequest(url: address, cachePolicy: .reloadIgnoringLocalCacheData,
                                 timeoutInterval: downloadingDirectory ? 60 : 15)
        if let authorization { request.setValue(authorization, forHTTPHeaderField: "Authorization") }
        if host == trainHost { request.setValue("http://app.submarine.yraspapp", forHTTPHeaderField: "Referer") }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = false
        configuration.urlCredentialStorage = nil
        let session = URLSession(configuration: configuration, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        do {
            if downloadingDirectory {
                let (file, response) = try await session.download(for: request)
                defer { try? FileManager.default.removeItem(at: file) }
                guard let status = (response as? HTTPURLResponse)?.statusCode else { throw MacroError.empty }
                guard status == 200 else { throw MacroError.response(status) }
                let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
                guard (1...80_000_000).contains(size) else { throw MacroError.empty }
                return try Data(contentsOf: file, options: .mappedIfSafe)
            }
            let (bytes, response) = try await session.bytes(for: request)
            guard let status = (response as? HTTPURLResponse)?.statusCode else { throw MacroError.empty }
            guard status == 200 else { throw MacroError.response(status) }
            let limit = 2 * 1024 * 1024
            guard response.expectedContentLength <= limit else { throw MacroError.empty }
            var result = Data()
            for try await byte in bytes {
                guard result.count < limit else { throw MacroError.empty }
                result.append(byte)
            }
            return result
        } catch let error as URLError {
            if error.code == .cancelled { throw CancellationError() }
            throw MacroError.connection
        }
    }
}
