import SwiftUI
import CoreImage

struct PetSettings: View {
    @EnvironmentObject private var pets: ConversationPets
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Section("Персонажи") {
            ForEach(ConversationPet.allCases) { pet in
                Toggle(pet.title, isOn: Binding(get: { pets.preferences.enabled.contains(pet) },
                                                set: { pets.enable(pet, $0) }))
            }
            if pets.preferences.enabled.contains(.dancer) {
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 3), spacing: 8) {
                    ForEach(ConversationPets.names.indices, id: \.self) { index in
                        let selected = pets.preferences.character == index
                        Button { pets.choose(index) } label: {
                            VStack(spacing: 4) {
                                DancerSprite(index: index, sheet: .idle, frame: 0).frame(height: 76)
                                Text(ConversationPets.names[index]).font(.caption.weight(.medium))
                            }
                            .frame(maxWidth: .infinity).padding(.vertical, 6)
                            .background(Color.accentColor.opacity(selected ? 0.18 : 0.05), in: RoundedRectangle(cornerRadius: 14))
                            .overlay { RoundedRectangle(cornerRadius: 14).strokeBorder(selected ? Color.accentColor : .clear, lineWidth: 2) }
                        }
                        .buttonStyle(.plain)
                        .accessibilityAddTraits(selected ? .isSelected : [])
                    }
                }
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: pets.preferences.enabled)
    }
}

struct PetPicker: View {
    @EnvironmentObject private var pets: ConversationPets
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        if !pets.preferences.enabled.isEmpty {
            Section("Персонажи") {
                ForEach(ConversationPet.allCases.filter { pets.preferences.enabled.contains($0) }) { pet in
                    let visible = pets.preferences.visible.contains(pet)
                    Button {
                        pets.toggle(pet)
                        dismiss()
                    } label: {
                        HStack(spacing: 12) {
                            if pet == .dancer {
                                DancerSprite(index: pets.preferences.character, sheet: .idle, frame: 0).frame(width: 42, height: 42)
                            } else {
                                PixelAnimal(pet: pet, frame: 0, sleeping: false).frame(width: 42, height: 42)
                            }
                            Text((visible ? "Скрыть" : "Показать") + " · " + (pet == .dancer ? ConversationPets.names[pets.preferences.character] : pet.title))
                            Spacer()
                            if visible { Image(systemName: "checkmark") }
                        }
                    }
                }
            }
        }
    }
}

private struct DancerSprite: View {
    enum Sheet: String { case idle = "", gestures = "gestures_", gait = "gait_", steps = "steps_", seated = "seated_" }
    let index: Int
    let sheet: Sheet
    let frame: Int
    private static let frames = NSCache<NSString, UIImage>()
    private static let context = CIContext()

    var body: some View {
        if let sprite = sprite() {
            Image(uiImage: sprite).resizable().scaledToFit()
        }
    }

    private func sprite() -> UIImage? {
        let name = "dance_" + sheet.rawValue + (index < 3 ? "friends" : "school")
        let key = "\(name)/\(index)/\(frame)" as NSString
        if let cached = Self.frames.object(forKey: key) { return cached }
        guard let atlas = UIImage(named: name)?.cgImage else { return nil }
        let motion = sheet == .steps || sheet == .gait
        let cell = motion ? 256 : 362
        let x = motion ? frame % 4 : index % 3
        let y = motion ? index % 3 * 2 + frame / 4 : frame % 4
        guard let crop = atlas.cropping(to: CGRect(x: x * cell, y: y * cell, width: cell, height: cell)) else { return nil }
        let bitmap: CGImage
        if sheet == .steps {
            let input = CIImage(cgImage: crop)
            let clean = input.applyingFilter("CIColorMatrix", parameters: [
                "inputAVector": CIVector(x: 0, y: 0, z: 0, w: 5),
                "inputBiasVector": CIVector(x: 0, y: 0, z: 0, w: -990 / 255)
            ])
            bitmap = Self.context.createCGImage(clean, from: input.extent) ?? crop
        } else { bitmap = crop }
        let image = UIImage(cgImage: bitmap)
        Self.frames.countLimit = 72
        Self.frames.setObject(image, forKey: key)
        return image
    }
}

private struct PixelAnimal: View {
    let pet: ConversationPet
    let frame: Int
    let sleeping: Bool

    private static let catHead = [
        "oo.......oo.", "odo.....odo.", "ohdoo.oohho.", "oahhdoahhho.", "ohaaahhahhao",
        "ohdohaaohhao", "oaagahagahao", "ohhaacaahhho", ".occpopccco.", "..occcccco..", "...oooooo..."
    ].map { String($0.reversed()) }
    private static let catBody = [
        "....oooooooo...", "..oodaaahhhdo..", ".oddaahaahhado.", "odaaahaaahhhaao",
        "oddaaaaahhadaco", ".oddaaaaacccco.", "..ooddddcccoo..", "....ooooooo...."
    ]
    private static let octopusHead = [
        ".....oooooo.....", "...oodhhhhaoo...", "..odahhhhhhaao..", ".odahhhahhhaaao.",
        ".odaaahaaaaado.", "odaaahaaaaaaado", "odaeaaaaaaeado", "odagaaaaaagado",
        "odpaaccaaapado", ".odaaaaaaaaado.", "..oodaaaaadoo..", "....oooooooo...."
    ]

    var body: some View {
        Canvas { canvas, size in
            let unit = min(size.width, size.height) / 32
            let cat = pet == .cat
            let palette: [Character: UInt32] = cat
                ? ["o":0x402b30, "d":0xaa5433, "a":0xdb7d3c, "h":0xffb552, "c":0xffddb1, "p":0xe57a88, "e":0x344d48, "g":0xb3db77]
                : ["o":0x3d285b, "d":0x824fb2, "a":0xaf75da, "h":0xdc9deb, "c":0xfbcafa, "p":0xff9dad, "e":0x30243f, "g":0xf2dfff]
            func rect(_ x: Int, _ y: Int, _ w: Int, _ h: Int, _ ink: Character) {
                guard let rgb = palette[ink] else { return }
                let box = CGRect(x: CGFloat(x) * unit, y: CGFloat(y) * unit, width: CGFloat(w) * unit, height: CGFloat(h) * unit)
                canvas.fill(Path(box), with: .color(Color(rgb: rgb)))
            }
            func pixels(_ rows: [String], _ x: Int, _ y: Int) {
                for (j, row) in rows.enumerated() {
                    for (i, ink) in row.enumerated() {
                        rect(x + i, y + j, 1, 1, sleeping && ink == "g" ? "o" : ink)
                    }
                }
            }
            let bob = sleeping ? 3 : frame % 2
            if cat {
                rect(3, 10 + bob, 3, 8, "o"); rect(4, 10 + bob, 1, 7, "a")
                rect(4, 16, 8, 3, "o"); rect(5, 17, 7, 1, "a")
                pixels(Self.catBody, 7, 14 + bob)
                for i in 0..<4 {
                    let x = 9 + i * 4
                    let y = 21 + bob + (sleeping ? 0 : (frame + i) % 2)
                    rect(x, y, 3, 4, "o"); rect(x + 1, y, 1, 3, "c")
                }
                pixels(Self.catHead, 18, 8 + bob)
            } else {
                for i in 0..<8 {
                    let x = 9 + i * 2
                    let tip = [3,5,9,13,18,22,26,28][i]
                    let y = [17,23,26,27,27,26,23,17][i] + (sleeping ? -2 : (frame + i) % 3)
                    for n in 0...8 {
                        let shift = (tip - x) * n / 8
                        rect(x + shift, 16 + bob + (y - 16 - bob) * n / 8, 3, 3, "o")
                        rect(x + 1 + shift, 17 + bob + (y - 16 - bob) * n / 8, 1, 2, n % 3 == 0 ? "p" : "a")
                    }
                }
                pixels(Self.octopusHead, 8, 5 + bob)
            }
        }
    }
}

struct PetRowTracker: ViewModifier {
    let id: String
    @EnvironmentObject private var pets: ConversationPets
    @Environment(\.conversationMediaViewport) private var viewport

    func body(content: Content) -> some View {
        if pets.preferences.visible.contains(.dancer), let viewport {
            content.onGeometryChange(for: CGRect?.self) { proxy in
                let space = NamedCoordinateSpace.scrollView(axis: .vertical)
                guard let bounds = proxy.bounds(of: space) else { return nil }
                let row = proxy.frame(in: space)
                guard row.minY >= viewport.topInset, row.minY < bounds.height - viewport.bottomInset,
                      row.maxY > viewport.topInset else { return nil }
                return proxy.frame(in: .named(ConversationPets.space))
            } action: { pets.update(id, $0) }
            .onDisappear { pets.update(id, nil) }
        } else { content }
    }
}

struct PetsHidden: PreferenceKey {
    static var defaultValue = false
    static func reduce(value: inout Bool, nextValue: () -> Bool) { value = value || nextValue() }
}

struct ConversationPetLayer: View {
    @ObservedObject var pets: ConversationPets
    let visible: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject private var playback = VoicePlayback.shared

    var body: some View {
        GeometryReader { proxy in
            let safe = proxy.safeAreaInsets
            let area = CGRect(x: safe.leading, y: safe.top,
                              width: max(1, proxy.size.width - safe.leading - safe.trailing),
                              height: max(1, proxy.size.height - safe.top - safe.bottom))
            ZStack {
                if let dust = pets.dust, visible {
                    PetDust(wipe: dust).frame(width: dust.row.width, height: dust.row.height)
                        .position(x: dust.row.midX, y: dust.row.midY)
                        .allowsHitTesting(false)
                }
                ForEach(ConversationPet.allCases.filter { pets.preferences.visible.contains($0) }) { pet in
                    PetActor(pets: pets, pet: pet, area: area, visible: visible)
                }
            }
            .frame(width: proxy.size.width, height: proxy.size.height)
            .opacity(visible ? 1 : 0)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: visible)
            .allowsHitTesting(visible)
            .accessibilityHidden(!visible)
        }
        .ignoresSafeArea(.keyboard)
        .id(pets.profile)
        .task(id: visible && pets.preferences.visible.contains(.dancer) && playback.playing ? playback.musicTrack : nil) {
            if visible && pets.preferences.visible.contains(.dancer) && playback.playing && playback.musicTrack != nil {
                await playback.analyzeMusicTempo()
            }
        }
    }
}

private struct PetDust: View {
    let wipe: PetWipe

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 24)) { time in
            let hand = wipe.hand(at: time.date)
            Canvas { canvas, size in
                let cut = hand.x - wipe.row.minX
                let dust = Color(red: 0.78, green: 0.73, blue: 0.62)
                let remaining = CGRect(x: cut, y: 0, width: max(0, size.width - cut), height: size.height)
                guard remaining.width > 0 else { return }
                canvas.clip(to: Path(remaining))
                canvas.fill(Path(remaining), with: .linearGradient(
                    Gradient(colors: [.clear, dust.opacity(0.18), dust.opacity(0.09)]),
                    startPoint: CGPoint(x: cut, y: 0), endPoint: CGPoint(x: size.width, y: 0)))
                for i in 0..<90 {
                    let x = CGFloat((i * 131) % 101) / 101 * size.width
                    let y = CGFloat((i * 43) % 97) / 97 * size.height
                    let dot = CGRect(x: x, y: y, width: 1.2, height: 1.2)
                    canvas.fill(Path(ellipseIn: dot), with: .color(dust.opacity(0.24)))
                }
                for i in 0..<18 {
                    let y = size.height * (0.1 + 0.8 * CGFloat(i * 7 % 19) / 19)
                    let x = size.width * CGFloat(i * 11 % 23) / 23
                    var streak = Path()
                    streak.move(to: CGPoint(x: x, y: y))
                    streak.addLine(to: CGPoint(x: x + size.width * 0.18, y: y + size.height * 0.018))
                    canvas.stroke(streak, with: .color(dust.opacity(0.13)), lineWidth: 0.8)
                }
            }.clipShape(RoundedRectangle(cornerRadius: 14))
             .opacity(min(1, max(0, time.date.timeIntervalSince(wipe.start) / 0.45)))
        }
    }
}

private struct PetActor: View {
    @ObservedObject var pets: ConversationPets
    let pet: ConversationPet
    let area: CGRect
    let visible: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject private var playback = VoicePlayback.shared
    @State private var point: CGPoint?
    @State private var sleeping = false
    @State private var dragging = false
    @State private var style = 0
    @State private var phase = MusicTempo.Phase()
    @State private var action: DancerScene?
    @State private var lastAction: DancerScene?
    @State private var interaction = 0
    @State private var seatPose = 0
    @State private var requested: DancerScene?
    @State private var remainingSteps: [(scene: DancerScene, duration: Double)] = []
    @State private var began = Date.now
    @State private var travel = 0.0
    @State private var direction = 1.0
    @State private var duration = 1.0
    @State private var toy = false
    @State private var elapsed = 0.0
    @State private var gesture = 0
    private var dancing: Bool { pet == .dancer && !sleeping && playback.playing && playback.musicTrack != nil }
    private var size: CGFloat { pet == .dancer ? 108 : 64 }
    private var seat: CGRect? { pet == .dancer ? pets.seat : nil }
    private var initial: CGPoint {
        CGPoint(x: area.minX + area.width * (pet == .cat ? 0.18 : pet == .octopus ? 0.82 : 0.5),
                y: area.minY + area.height * (pet == .dancer ? 0.5 : 0.66))
    }

    private var position: CGPoint {
        if let seat {
            let support = pets.preferences.character < 3 ? 0.70 : 0.68
            return CGPoint(x: seat.midX, y: seat.minY - size * (support - 0.5))
        }
        return clamp(point ?? initial)
    }

    private func clamp(_ point: CGPoint) -> CGPoint {
        let r = size / 2
        return CGPoint(x: max(area.minX + r, min(area.maxX - r, point.x)),
                       y: max(area.minY + r, min(area.maxY - r, point.y)))
    }

    var body: some View {
        TimelineView(.animation(minimumInterval: 1 / 20, paused: !visible || reduceMotion || (sleeping && !dancing))) { tick in
            let time = max(0, tick.date.timeIntervalSince(began))
            let fraction = min(1, time / duration)
            let gait = PetGait.frame(distance: travel * fraction, running: action == .run)
            let frame = reduceMotion ? 0 : Int(time * 6) % 4
            ZStack {
                if pet == .dancer {
                    let sprite = pose(fraction: fraction, gait: gait, frame: frame)
                    let beats = max(0, phase.value(at: playback.position))
                    let lift = dancing ? abs(sin(beats * .pi)) : sin(fraction * .pi)
                    let face = dancing ? (style != 3 && Int(beats) % 8 >= 4 ? -1.0 : 1.0) : direction
                    DancerSprite(index: pets.preferences.character, sheet: sprite.0, frame: sprite.1)
                        .scaleEffect(x: face, y: 1)
                        .offset(x: dancing && style == 0 ? 8 * sin(beats * .pi) : 0,
                                y: -jump * lift)
                        .rotationEffect(.degrees(turn(fraction: fraction, beats: beats)))
                        .opacity(action == .hide && !dancing ? 1 - 0.88 * lift : 1)
                    if !sleeping && !dancing && seat == nil && !reduceMotion, let action {
                        PetEffects(action: action, fraction: fraction).scaleEffect(x: direction, y: 1)
                            .allowsHitTesting(false)
                    }
                } else {
                    PixelAnimal(pet: pet, frame: frame, sleeping: sleeping)
                        .scaleEffect(x: direction, y: 1)
                    if toy && !sleeping {
                        Circle().fill(pet == .cat ? Color.orange : Color.white)
                            .frame(width: 13, height: 13)
                            .offset(x: 21 * sin(7 * time), y: 19 - 18 * abs(sin(6 * time)))
                    }
                }
                if sleeping && !dancing {
                    Image(systemName: "zzz").font(.caption.bold()).foregroundStyle(.cyan)
                        .offset(x: size * 0.30, y: -size * 0.32)
                }
            }
            .frame(width: size, height: size)
            .background(RadialGradient(colors: [.cyan.opacity(0.13), .clear], center: .center, startRadius: 0, endRadius: size / 2))
            .contentShape(Circle())
            .onTapGesture(count: 2) {
                style = (style + 1) % 4
                wake(.spin)
            }
            .onTapGesture {
                if pet == .dancer {
                    let next = action == .yoYo ? DancerScene.catchToy
                        : DancerScene.tap(character: pets.preferences.character, index: interaction)
                    interaction += 1
                    wake(next)
                    UISelectionFeedbackGenerator().selectionChanged()
                } else {
                    wake()
                    toy.toggle()
                }
            }
            .onLongPressGesture {
                leaveSeat()
                sleeping.toggle()
                toy = false
                requested = nil
                action = nil
                remainingSteps.removeAll()
            }
            .gesture(DragGesture(minimumDistance: 7, coordinateSpace: .named(ConversationPets.space))
                .onChanged { value in
                    if !dragging { wake(); dragging = true }
                    point = clamp(value.location)
                }
                .onEnded { _ in
                    dragging = false
                    if pet == .dancer { wake(.bow) }
                })
            .position(wipingPosition(at: tick.date) ?? position)
            .accessibilityLabel(pet == .dancer ? ConversationPets.names[pets.preferences.character] : pet.title)
            .accessibilityAddTraits(.isButton)
        }
        .onChange(of: dancing) { _, active in
            if active { leaveSeat(); requested = nil; action = nil; remainingSteps.removeAll() }
        }
        .onChange(of: playback.musicTempo, initial: true) { _, bpm in phase.update(at: playback.position, bpm: bpm) }
        .onChange(of: playback.musicTrack) { phase = .init(); phase.update(at: 0, bpm: playback.musicTempo) }
        .onChange(of: visible) { _, active in
            if active { began = Date.now.addingTimeInterval(-elapsed) }
            else { elapsed = Date.now.timeIntervalSince(began); pets.clearDust() }
        }
        .task(id: visible && !reduceMotion && !sleeping && !dragging && !dancing ? gesture : nil) {
            guard visible && !reduceMotion && !sleeping && !dragging && !dancing else { return }
            if let requested {
                self.requested = nil
                if pet == .dancer { await perform(requested) }
            } else if gesture > 0 && pet != .dancer {
                do { try await Task.sleep(for: .milliseconds(750)) } catch { return }
            }
            if !remainingSteps.isEmpty { await finishScene() }
            if seat != nil {
                await sitOnRow()
                guard !Task.isCancelled else { return }
                leaveSeat()
            }
            await idle()
        }
    }

    private func wipingPosition(at date: Date) -> CGPoint? {
        guard pet == .dancer, let wipe = pets.dust else { return nil }
        let hand = wipe.hand(at: date)
        return clamp(CGPoint(x: hand.x - size * 0.16, y: hand.y - size * 0.04))
    }

    private var jump: Double {
        guard !sleeping, !reduceMotion, seat == nil else { return 0 }
        if dancing { return style == 1 ? 11 : 5 }
        switch action {
        case .hop: return 11
        case .cheer, .skip, .starCatch: return 8
        case .tiptoe: return 5
        case .run, .dream: return 3
        default: return 0
        }
    }

    private func turn(fraction: Double, beats: Double) -> Double {
        guard !reduceMotion, !sleeping, seat == nil else { return 0 }
        if dancing { return sin(beats * .pi) * (style == 2 ? 24 : 6) }
        let lift = sin(fraction * .pi)
        switch action {
        case .spin: return 360 * fraction
        case .bow, .stretch: return 12 * lift
        case .curtsy, .stars: return -7 * lift
        case .stumble: return 22 * lift
        case .balance, .ribbon: return 14 * sin(fraction * 4 * .pi)
        case .lookAround, .wave, .goodbye: return 12 * sin(fraction * 2 * .pi)
        case .yoYo, .juggle: return 5 * sin(fraction * 6 * .pi)
        default: return 0
        }
    }

    private func pose(fraction: Double, gait: Int, frame: Int) -> (DancerSprite.Sheet, Int) {
        if dancing {
            let beat = Int(max(0, phase.value(at: playback.position)) * 2) % 8
            return (.steps, DancerScene.dances[style][beat])
        }
        if sleeping { return (.idle, 3) }
        if seat != nil { return (.seated, seatPose) }
        if pets.dust != nil { return (.gestures, 2) }
        if let motion = action?.motionFrame(fraction) { return (.steps, motion) }
        switch action {
        case .walk, .run: return (.gait, gait)
        case .shy, .cough: return (.gestures, 0)
        case .kiss: return (.gestures, 1)
        case .yoYo, .catchToy, .clean: return (.gestures, 2)
        case .peek, .hide, .wave, .goodbye: return (.gestures, frame % 2 == 0 ? 2 : 3)
        case .dream, .bow: return (.idle, fraction < 0.18 || fraction > 0.87 ? 0 : 3)
        case .stars: return (.idle, fraction < 0.35 ? 3 : 0)
        case .juggle: return (.idle, fraction < 0.25 ? 0 : fraction < 0.75 ? 1 : 2)
        case .firefly, .flower, .bubbles, .lookAround: return (.idle, fraction < 0.25 ? 0 : 2)
        case .hop, .stretch, .spin: return (.idle, fraction < 0.12 || fraction > 0.9 ? 0 : 1)
        default: return (.idle, 0)
        }
    }

    private func leaveSeat() {
        if pet == .dancer { point = position; pets.stand(); pets.clearDust() }
    }

    private func wake(_ next: DancerScene? = nil) {
        leaveSeat()
        sleeping = false
        action = nil
        remainingSteps.removeAll()
        requested = next
        began = .now
        gesture += 1
    }

    private func idle() async {
        let pauses = [0.35...1.1, 1.5...4.4, 5.5...12.0, 15.0...32.0]
        while !Task.isCancelled {
            if pet == .dancer {
                let choices = DancerScene.allCases.filter { $0 != lastAction && $0 != .catchToy && $0 != .cough && $0 != .curtsy }
                let favored = DancerScene.signatures[pets.preferences.character]
                let next: DancerScene = favored != lastAction && Int.random(in: 0...5) == 0 ? favored : choices.randomElement() ?? .wave
                lastAction = next
                await perform(next)
            } else {
                if Int.random(in: 0...6) == 0 {
                    sleeping = true
                    toy = false
                    return
                }
                let choices: [DancerScene] = [.walk, .run, .peek, .juggle, .bubbles]
                let animal: DancerScene = choices.filter { $0 != lastAction }.randomElement() ?? .walk
                lastAction = animal
                toy = animal == .juggle || animal == .bubbles
                await perform(animal)
            }
            guard !Task.isCancelled else { return }
            action = nil
            toy = false
            do { try await Task.sleep(for: .seconds(Double.random(in: pauses.randomElement()!))) } catch { return }
        }
    }

    private func perform(_ scene: DancerScene) async {
        guard !Task.isCancelled else { return }
        if scene == .sit || scene == .clean {
            await visitMessage(sit: scene == .sit)
            return
        }
        let start = position
        if scene == .hide {
            let left = start.x < area.midX
            direction = left ? 1 : -1
            withAnimation(.easeInOut(duration: 0.6)) {
                point = clamp(CGPoint(x: left ? area.minX : area.maxX, y: start.y))
            }
            do { try await Task.sleep(for: .milliseconds(600)) } catch { return }
        }
        if scene == .walk || scene == .run {
            let target = clamp(CGPoint(x: start.x + CGFloat.random(in: -130...130),
                                       y: start.y + CGFloat.random(in: -65...65)))
            travel = hypot(target.x - start.x, target.y - start.y)
            direction = target.x < start.x ? -1 : 1
            let seconds = max(0.5, travel / (scene == .run ? 125 : 62))
            remainingSteps = [(scene, seconds)]
            withAnimation(.linear(duration: seconds)) { point = target }
        } else {
            remainingSteps = scene.steps
        }
        await finishScene()
        guard !Task.isCancelled else { return }
        if scene == .hide {
            withAnimation(.easeInOut(duration: 0.65)) { point = start }
        }
    }

    private func finishScene() async {
        while let step = remainingSteps.first, !Task.isCancelled {
            if action != step.scene {
                action = step.scene
                began = .now
                duration = step.duration
                if step.scene == .skip || step.scene == .tiptoe {
                    let delta = area.width * (position.x < area.midX ? 0.12 : -0.12)
                    direction = delta > 0 ? 1 : -1
                    withAnimation(.easeInOut(duration: duration)) {
                        point = clamp(CGPoint(x: position.x + delta, y: position.y))
                    }
                }
            }
            let remaining = max(0, duration - Date.now.timeIntervalSince(began))
            do { try await Task.sleep(for: .seconds(remaining)) } catch { return }
            guard !Task.isCancelled else { return }
            remainingSteps.removeFirst()
            action = nil
        }
    }

    private func visitMessage(sit: Bool) async {
        let candidates = pets.rows.filter { _, rect in
            rect.width >= size * (sit ? 0.8 : 0.6) && rect.height >= size * (sit ? 0.32 : 0.5)
            && rect.minY > area.minY + size * 0.8 && rect.maxY <= area.maxY
        }
        guard let row = candidates.randomElement() else {
            await perform(.peek)
            return
        }
        let target = sit ? CGPoint(x: row.value.midX, y: row.value.minY - size * 0.2)
            : CGPoint(x: row.value.minX - size * 0.16, y: row.value.midY - size * 0.04)
        direction = target.x < position.x ? -1 : 1
        action = .walk
        travel = hypot(target.x - position.x, target.y - position.y)
        duration = 0.7
        began = .now
        withAnimation(.linear(duration: duration)) { point = clamp(target) }
        do { try await Task.sleep(for: .milliseconds(700)) } catch { return }
        guard !Task.isCancelled, pets.rows[row.key] == row.value else { return }
        if sit {
            pets.sit(row.key)
            await sitOnRow()
            guard !Task.isCancelled, seat != nil else { return }
            leaveSeat()
            await perform(.hop)
        } else {
            action = .lookAround
            began = .now
            duration = 1.2
            do { try await Task.sleep(for: .seconds(duration)) } catch { return }
            guard !Task.isCancelled, pets.rows[row.key] == row.value else { return }
            direction = 1
            action = .clean
            pets.inspect(row.key)
            do { try await Task.sleep(for: .seconds(PetWipe.duration)) } catch { return }
            guard !Task.isCancelled, let end = wipingPosition(at: .now) else { return }
            point = end
            pets.clearDust()
            if Bool.random() { await perform(.cough) }
        }
    }

    private func sitOnRow() async {
        for _ in 0..<Int.random(in: 2...5) {
            guard seat != nil, !Task.isCancelled else { return }
            seatPose = 0
            do { try await Task.sleep(for: .seconds(Double.random(in: 1...6.5))) } catch { return }
            guard seat != nil, !Task.isCancelled else { return }
            if Bool.random() {
                seatPose = Int.random(in: 1...3)
                do { try await Task.sleep(for: .seconds(Double.random(in: 0.6...2.8))) } catch { return }
            } else {
                let interval = Double.random(in: 0.24...0.45)
                for step in 0..<Int.random(in: 2...6) {
                    guard seat != nil, !Task.isCancelled else { return }
                    seatPose = step % 2 + 1
                    do { try await Task.sleep(for: .seconds(interval)) } catch { return }
                    seatPose = 0
                    do { try await Task.sleep(for: .seconds(interval / 2)) } catch { return }
                }
            }
        }
    }
}

private struct PetEffects: View {
    let action: DancerScene
    let fraction: Double

    var body: some View {
        Canvas { context, size in
            let t = CGFloat(fraction)
            let x = size.width * 0.5, y = size.height * 0.46
            let color = Color.cyan.opacity(0.7)
            if action == .yoYo || action == .catchToy {
                let hand = CGPoint(x: size.width * 0.85, y: size.height * 0.44)
                let swing = action == .catchToy ? 1 - t : abs(sin(t * 3 * .pi))
                let toy = CGPoint(x: hand.x + size.width * (-0.08 + 0.04 * sin(t * 12)) * swing,
                                  y: hand.y + size.height * 0.42 * swing)
                var line = Path(); line.move(to: hand); line.addLine(to: toy)
                context.stroke(line, with: .color(.white.opacity(0.7)), lineWidth: 1)
                context.fill(Path(ellipseIn: CGRect(x: toy.x - 6, y: toy.y - 6, width: 12, height: 12)), with: .color(.pink))
                context.stroke(Path(ellipseIn: CGRect(x: toy.x - 4, y: toy.y - 4, width: 8, height: 8)),
                               with: .color(.white), lineWidth: 0.8)
                let spin = CGFloat.pi * 8 * t
                let axle = CGPoint(x: toy.x + 5 * cos(spin), y: toy.y + 5 * sin(spin))
                var mark = Path(); mark.move(to: toy); mark.addLine(to: axle)
                context.stroke(mark, with: .color(.white), lineWidth: 1.5)
            } else if action == .ribbon {
                var ribbon = Path()
                for i in 0...24 {
                    let f = CGFloat(i) / 24
                    let p = CGPoint(x: x + 37 * cos(t * 9 - f * 3.2), y: y + 28 * sin(t * 9 - f * 4.2))
                    if i == 0 { ribbon.move(to: p) } else { ribbon.addLine(to: p) }
                }
                context.stroke(ribbon, with: .color(.pink), lineWidth: 2)
            } else {
                let symbol: String
                switch action {
                case .firefly: symbol = "sparkle"
                case .bubbles, .dream, .cough: symbol = "circle"
                case .flower: symbol = "flower"
                case .kiss: symbol = "heart.fill"
                case .stars, .starCatch: symbol = "star.fill"
                case .cheer: symbol = "sparkles"
                case .clap: symbol = "hands.clap.fill"
                case .juggle: symbol = "circle.fill"
                default: return
                }
                let count = action == .firefly || action == .kiss || action == .flower ? 1 : 3
                for i in 0..<count {
                    let phase = t + CGFloat(i) / 3
                    let p: CGPoint
                    if action == .juggle {
                        p = CGPoint(x: x + 24 * cos(phase * 4 * .pi), y: y - 10 - 30 * abs(sin(phase * 4 * .pi)))
                    } else if action == .starCatch {
                        p = CGPoint(x: x + CGFloat(i - 1) * 24 * (1 - t), y: y - 38 * (1 - t))
                    } else {
                        p = CGPoint(x: x + CGFloat(i - 1) * 17 + 10 * sin(phase * 2 * .pi),
                                    y: y - 15 - 25 * phase.truncatingRemainder(dividingBy: 1))
                    }
                    let tint: Color = action == .kiss || action == .flower ? .pink : action == .firefly || action == .stars || action == .starCatch ? .yellow : color
                    context.draw(Text(Image(systemName: symbol)).font(.caption).foregroundColor(tint), at: p)
                }
            }
        }
    }
}
