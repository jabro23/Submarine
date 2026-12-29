import Foundation
import Combine

enum ConversationPet: String, CaseIterable, Identifiable, Codable {
    case cat, octopus, dancer
    var id: String { rawValue }
    var title: String {
        switch self {
        case .cat: "Котик"
        case .octopus: "Осьминог"
        case .dancer: "Девочка"
        }
    }
}

struct PetPreferences: Codable {
    var enabled = Set<ConversationPet>()
    var visible = Set<ConversationPet>()
    var character = 0

    mutating func enable(_ pet: ConversationPet, _ enabled: Bool) {
        if enabled { self.enabled.insert(pet) }
        else { self.enabled.remove(pet); visible.remove(pet) }
    }

    mutating func toggle(_ pet: ConversationPet) {
        guard enabled.contains(pet) else { return }
        if visible.contains(pet) { visible.remove(pet) }
        else { visible.insert(pet) }
    }
}

@MainActor
final class ConversationPets: ObservableObject {
    static let names = ["Мио", "Рин", "Юки", "Аой", "Хана", "Сора"]
    nonisolated static let space = "conversation-pet-space"
    @Published private(set) var preferences = PetPreferences()
    @Published private(set) var seat: CGRect?
    @Published private(set) var dust: PetWipe?
    @Published private(set) var profile = ""
    private(set) var rows: [String: CGRect] = [:]
    private var seatedID: String?
    private var dustyID: String?

    func activate(_ id: String?) {
        guard profile != (id ?? "") else { return }
        profile = id ?? ""
        resetRows()
        preferences = PetPreferences()
        guard !profile.isEmpty else { return }
        if let data = UserDefaults.standard.data(forKey: key),
           var stored = try? JSONDecoder().decode(PetPreferences.self, from: data) {
            stored.character = min(5, max(0, stored.character))
            stored.visible.formIntersection(stored.enabled)
            preferences = stored
        } else if UserDefaults.standard.bool(forKey: "petMacrosEnabled") {
            preferences.enabled = Set(ConversationPet.allCases)
            persist()
        }
    }

    private var key: String { "conversationPets.v1." + profile }

    func enable(_ pet: ConversationPet, _ value: Bool) {
        preferences.enable(pet, value)
        if pet == .dancer && !value { resetRows() }
        persist()
    }

    func toggle(_ pet: ConversationPet) {
        preferences.toggle(pet)
        if pet == .dancer && !preferences.visible.contains(.dancer) { resetRows() }
        persist()
    }

    func choose(_ index: Int) {
        guard Self.names.indices.contains(index) else { return }
        preferences.character = index
        persist()
    }

    private func persist() {
        guard !profile.isEmpty, let data = try? JSONEncoder().encode(preferences) else { return }
        UserDefaults.standard.set(data, forKey: key)
    }

    func update(_ id: String, _ rect: CGRect?) {
        rows[id] = rect
        if id == seatedID {
            seat = rect
            if rect == nil { seatedID = nil }
        }
        if id == dustyID && rect != dust?.row { clearDust() }
    }

    func sit(_ id: String) {
        guard let rect = rows[id] else { return }
        seatedID = id
        seat = rect
    }

    func stand() { seatedID = nil; seat = nil }
    func clearDust() { dustyID = nil; dust = nil }

    func inspect(_ id: String, start: Date = .now) {
        guard let row = rows[id] else { return }
        dustyID = id
        dust = PetWipe(row: row, start: start)
    }

    func resetRows() {
        rows.removeAll()
        stand()
        clearDust()
    }
}

struct PetWipe: Equatable {
    let row: CGRect
    let start: Date
    static let duration = 1.6

    func progress(at date: Date) -> CGFloat {
        min(1, max(0, date.timeIntervalSince(start) / Self.duration))
    }

    func hand(at date: Date) -> CGPoint {
        let fraction = progress(at: date)
        let stroke = sin(fraction * 8 * .pi)
        return CGPoint(x: row.minX + row.width * fraction,
                       y: row.midY + stroke * min(18, row.height * 0.3))
    }
}

enum DancerScene: CaseIterable {
    case wave, kiss, peek, hop, spin, stretch, dream, bow, shy
    case firefly, juggle, stars, hide, flower, ribbon, bubbles, cheer
    case yoYo, catchToy, clap, starCatch, skip, goodbye, stumble, balance, lookAround, tiptoe
    case sit, clean, walk, run, cough, curtsy

    static let signatures: [Self] = [.firefly, .juggle, .stars, .hide, .flower, .ribbon]
    static let reactions: [[Self]] = [
        [.wave, .kiss, .peek, .hop], [.hop, .spin, .kiss, .stretch],
        [.spin, .dream, .bow, .kiss], [.shy, .kiss, .peek, .bow],
        [.hop, .wave, .shy, .kiss], [.dream, .spin, .kiss, .shy]
    ]
    static let dances = [
        [0,1,2,7,0,5,6,7], [3,4,0,2,3,4,5,1],
        [0,6,1,2,6,5,0,7], [7,0,3,2,1,5,6,0]
    ]

    static func tap(character: Int, index: Int) -> Self {
        let sequence = reactions[character] + [signatures[character], .yoYo, .bubbles, .cheer, .sit]
        return sequence[index % sequence.count]
    }

    var steps: [(scene: Self, duration: Double)] {
        switch self {
        case .yoYo: [(.lookAround, 0.4), (.yoYo, 4.1), (.catchToy, 0.42), (.curtsy, 0.82)]
        case .clap: [(.clap, 1.3), (.cheer, 0.95)]
        case .starCatch: [(.stars, 1.8), (.starCatch, 1.35), (.shy, 0.9)]
        case .skip: [(.hop, 0.4), (.skip, 0.9), (.balance, 0.75)]
        case .goodbye: [(.wave, 0.84), (.goodbye, 1.2), (.bow, 0.65)]
        case .stumble: [(.stumble, 0.67), (.balance, 1.35), (.shy, 0.8)]
        case .lookAround: [(.lookAround, 2), (.peek, 0.55), (.bow, 0.6)]
        case .juggle: [(.juggle, 2.8), (.bow, 0.7)]
        case .hide: [(.hide, 2.3), (.peek, 0.8), (.wave, 0.6)]
        case .tiptoe: [(.tiptoe, 0.9), (.lookAround, 1.7), (.tiptoe, 0.9)]
        case .ribbon: [(.ribbon, 2.1), (.spin, 0.78), (.bow, 0.74)]
        case .flower: [(.flower, 2.9), (.kiss, 1.2)]
        case .cheer: [(.hop, 0.44), (.cheer, 1.35), (.wave, 0.8)]
        case .firefly, .stars, .bubbles: [(self, 2.4)]
        case .dream, .shy, .kiss: [(self, 1.5)]
        case .spin: [(self, 0.74)]
        case .catchToy: [(self, 0.42)]
        default: [(self, 0.62)]
        }
    }

    func motionFrame(_ fraction: Double) -> Int? {
        switch self {
        case .clap: Int(fraction * 8) % 2 == 0 ? 0 : 7
        case .starCatch: fraction < 0.4 ? 2 : fraction < 0.72 ? 4 : 7
        case .skip: fraction < 0.5 ? 2 : 5
        case .curtsy: fraction < 0.25 || fraction > 0.8 ? 7 : 3
        case .stumble: fraction < 0.33 ? 0 : fraction < 0.65 ? 5 : 3
        case .balance: fraction < 0.3 || fraction > 0.8 ? 0 : 5
        case .tiptoe: fraction < 0.45 ? 7 : 2
        case .ribbon: [0,6,2,1][min(3, Int(fraction * 4))]
        case .cheer: fraction < 0.25 ? 3 : fraction < 0.6 ? 4 : 1
        default: nil
        }
    }
}

struct PetGait {
    static func frame(distance: Double, running: Bool) -> Int {
        let step = running ? 12.0 : 8.0
        let phase = Int(max(0, distance) / step) % 4
        return phase + (running ? 4 : 0)
    }
}

