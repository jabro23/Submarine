import SwiftUI

struct EmojiPanel: View {
    private struct Category: Identifiable {
        let id: String
        let title: String
        let icon: String
    }

    private static let categories = [
        Category(id: "recent", title: "Недавние", icon: "clock"),
        Category(id: "Smileys & Emotion", title: "Смайлики и эмоции", icon: "face.smiling"),
        Category(id: "People & Body", title: "Люди", icon: "person"),
        Category(id: "Animals & Nature", title: "Животные и природа", icon: "pawprint"),
        Category(id: "Food & Drink", title: "Еда и напитки", icon: "fork.knife"),
        Category(id: "Travel & Places", title: "Путешествия", icon: "airplane"),
        Category(id: "Activities", title: "Занятия", icon: "sportscourt"),
        Category(id: "Objects", title: "Предметы", icon: "lightbulb"),
        Category(id: "Symbols", title: "Символы", icon: "heart"),
        Category(id: "Flags", title: "Флаги", icon: "flag")
    ]

    private static let catalog: [String: [String]] = {
        guard let url = Bundle.main.url(forResource: "emoji-catalog", withExtension: "json"),
              let data = try? Data(contentsOf: url) else { return [:] }
        return (try? JSONDecoder().decode([String: [String]].self, from: data)) ?? [:]
    }()

    @AppStorage("recentEmoji") private var stored = Data()
    @State private var category = "recent"
    @State private var gifs = false
    @State private var gifRevision = UUID()
    private var colors = OceanColors()
    let choose: (String) -> Void
    let chooseGIF: (Data) -> Void
    let close: () -> Void

    init(choose: @escaping (String) -> Void, chooseGIF: @escaping (Data) -> Void, close: @escaping () -> Void) {
        self.choose = choose
        self.chooseGIF = chooseGIF
        self.close = close
    }

    private var recent: [String] { (try? JSONDecoder().decode([String].self, from: stored)) ?? [] }
    private var emojis: [String] { category == "recent" ? recent : Self.catalog[category] ?? [] }

    var body: some View {
        VStack(spacing: 5) {
            HStack(spacing: 6) {
                tab("Эмодзи", icon: "face.smiling", selected: !gifs) { gifs = false }
                tab("GIF", icon: "photo.on.rectangle", selected: gifs) { gifs = true }
                Button(action: close) {
                    Image(systemName: "chevron.down").frame(width: 44, height: 44).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Закрыть")
            }
            .font(.subheadline.weight(.semibold))
            .padding(.horizontal, 12).padding(.top, 5)
            if gifs {
                GIFLibraryAdditionButton { gifRevision = UUID() }
                    .padding(.horizontal, 12)
                GIFGrid(pick: chooseGIF)
                    .id(gifRevision)
                    .mask(edgeFade(horizontal: false))
            } else {
                ScrollView(.horizontal) {
                    HStack(spacing: 8) {
                        ForEach(Self.categories) { group in
                            Button { category = group.id } label: {
                                Image(systemName: group.icon).frame(width: 32, height: 34)
                                    .background(colors.accent.opacity(category == group.id ? 0.22 : 0), in: Capsule())
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(group.title)
                            .accessibilityAddTraits(category == group.id ? .isSelected : [])
                        }
                    }
                    .padding(.horizontal, 9)
                }
                .scrollIndicators(.hidden)
                .mask(edgeFade(horizontal: true))
                ScrollView {
                    if emojis.isEmpty {
                        Text(category == "recent" ? "Недавние эмодзи появятся здесь." : "Категория недоступна.")
                            .font(.footnote).foregroundStyle(colors.secondary).padding(10)
                    } else {
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 32))], spacing: 3) {
                            ForEach(emojis, id: \.self) { emoji in
                                Button { select(emoji) } label: {
                                    Text(emoji).font(.system(size: 24)).frame(width: 34, height: 36)
                                        .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 6)
                    }
                }
                .id(category)
                .mask(edgeFade(horizontal: false))
            }
        }
        .background { Rectangle().fill(.clear).contentShape(Rectangle()).onTapGesture {} }
        .oceanGlass(in: RoundedRectangle(cornerRadius: 16),
                    tint: colors.surface.mix(with: colors.accent, by: 0.14), role: .panel, minimumTintOpacity: 0.86)
        .onAppear { if recent.isEmpty { category = "Smileys & Emotion" } }
    }

    private func edgeFade(horizontal: Bool) -> some View {
        LinearGradient(stops: [
            .init(color: .clear, location: 0),
            .init(color: .white, location: horizontal ? 0.045 : 0.12),
            .init(color: .white, location: horizontal ? 0.955 : 0.88),
            .init(color: .clear, location: 1)
        ], startPoint: horizontal ? .leading : .top, endPoint: horizontal ? .trailing : .bottom)
    }

    private func tab(_ title: String, icon: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: icon)
                .frame(maxWidth: .infinity, minHeight: 44)
                .foregroundStyle(selected ? colors.background : colors.foreground)
                .background(selected ? colors.accent : colors.raised, in: RoundedRectangle(cornerRadius: 11))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func select(_ emoji: String) {
        let updated = [emoji] + recent.filter { $0 != emoji }
        if let encoded = try? JSONEncoder().encode(Array(updated.prefix(36))) { stored = encoded }
        choose(emoji)
    }
}
