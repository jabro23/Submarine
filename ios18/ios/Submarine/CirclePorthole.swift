import AVFoundation
import SwiftUI

enum PortholeStyle: String, CaseIterable, Identifiable {
    case thin, double, matte
    var id: String { rawValue }

    var label: String {
        switch self {
        case .thin: "Тонкое"
        case .double: "Двойное"
        case .matte: "Матовое"
        }
    }

    var proportions: (bolts: Int, rim: Double, bolt: Double) {
        switch self {
        case .thin: (8, 0.11, 0.032)
        case .double: (12, 0.16, 0.027)
        case .matte: (6, 0.20, 0.052)
        }
    }
}

struct CirclePorthole: View {
    private var colors = OceanColors()
    let style: PortholeStyle
    let messageTint: Color?

    init(style: PortholeStyle, messageTint: Color? = nil) {
        self.style = style
        self.messageTint = messageTint
    }

    var body: some View {
        Canvas { canvas, size in
            let radius = min(size.width, size.height) / 2
            let center = CGPoint(x: size.width / 2, y: size.height / 2)
            let shape = style.proportions
            let rim = radius * shape.rim
            let outer = tint(0xD0DBE0, 0.38)
            let groove = tint(0x18262D, 0.27)
            func ring(_ color: Color, _ distance: Double, _ width: Double) {
                canvas.stroke(disk(center, distance), with: .color(color), lineWidth: width)
            }

            ring(tint(style == .matte ? 0x26343B : 0x37464D, 0.58), radius - rim / 2, rim)
            ring(outer, radius * 0.988, radius * 0.014)
            ring(tint(0x83979E, 0.46), radius - rim, radius * 0.013)
            if style == .double {
                ring(outer, radius - rim * 0.28, radius * 0.012)
                ring(groove, radius - rim * 0.67, radius * 0.016)
            }
            let bolt = radius * shape.bolt
            let orbit = radius - rim * 0.5
            for index in 0..<shape.bolts {
                let angle = Double(index) * 2 * .pi / Double(shape.bolts) - .pi / 2
                let point = CGPoint(x: center.x + cos(angle) * orbit, y: center.y + sin(angle) * orbit)
                let shadow = CGPoint(x: point.x, y: point.y + bolt * 0.2)
                canvas.fill(disk(shadow, bolt * 1.24), with: .color(groove))
                canvas.fill(disk(point, bolt), with: .color(tint(0xAEBDC3, 0.43)))
                canvas.stroke(disk(point, bolt * 0.85), with: .color(tint(0xEDF2F4, 0.25)), lineWidth: bolt * 0.23)
                if style != .double {
                    let slot = Path { path in
                        path.move(to: CGPoint(x: point.x - bolt * 0.55, y: point.y + bolt * 0.18))
                        path.addLine(to: CGPoint(x: point.x + bolt * 0.55, y: point.y - bolt * 0.18))
                    }
                    canvas.stroke(slot, with: .color(groove), style: StrokeStyle(lineWidth: bolt * 0.23, lineCap: .round))
                }
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func tint(_ rgb: UInt32, _ amount: Double) -> Color {
        Color(red: Double(rgb >> 16) / 255, green: Double((rgb >> 8) & 255) / 255, blue: Double(rgb & 255) / 255)
            .mix(with: messageTint ?? colors.accent, by: amount, in: .device)
    }
}

enum CircleBubblesMode: String, CaseIterable, Identifiable {
    case off, subtle, audio
    var id: String { rawValue }

    var label: String {
        switch self {
        case .off: "Выключены"
        case .subtle: "Декоративные"
        case .audio: "По громкости звука"
        }
    }
}

struct CircleSoundEnvelope: Sendable {
    private static let interval = 0.05
    let levels: [Double]
    static let silent = Self(levels: [])

    func strength(at seconds: Double) -> Double {
        guard seconds.isFinite, seconds >= 0, seconds < Double(levels.count) * Self.interval else { return 0 }
        let rms = levels[min(levels.count - 1, Int(seconds / Self.interval))]
        return pow(min(1, max(0, (rms - 0.010) / 0.075)), 0.78)
    }

    static func read(_ url: URL, duration: Double = 60) async throws -> Self {
        let asset = AVURLAsset(url: url)
        guard let track = try await asset.loadTracks(withMediaType: .audio).first else { return .silent }
        let reader = try AVAssetReader(asset: asset)
        reader.timeRange = CMTimeRange(start: .zero, duration: CMTime(seconds: duration, preferredTimescale: 600))
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            AVFormatIDKey: kAudioFormatLinearPCM,
            AVLinearPCMBitDepthKey: 32,
            AVLinearPCMIsFloatKey: true,
            AVLinearPCMIsNonInterleaved: false
        ])
        guard reader.canAdd(output) else { return .silent }
        reader.add(output)
        guard reader.startReading() else { return .silent }
        defer { if reader.status == .reading { reader.cancelReading() } }
        var totals = Array(repeating: 0.0, count: Int((duration / interval).rounded(.up)))
        var counts = Array(repeating: 0, count: totals.count)
        while let sample = output.copyNextSampleBuffer() {
            try Task.checkCancellation()
            guard let format = CMSampleBufferGetFormatDescription(sample),
                  let stream = CMAudioFormatDescriptionGetStreamBasicDescription(format),
                  let buffer = CMSampleBufferGetDataBuffer(sample) else { continue }
            let channels = Int(stream.pointee.mChannelsPerFrame)
            let rate = stream.pointee.mSampleRate
            let start = CMSampleBufferGetPresentationTimeStamp(sample).seconds
            guard channels > 0, rate > 0, start.isFinite else { continue }
            let bytes = CMBlockBufferGetDataLength(buffer)
            var samples = [Float](repeating: 0, count: bytes / MemoryLayout<Float>.size)
            guard samples.count * MemoryLayout<Float>.size == bytes, bytes > 0 else { continue }
            let status = samples.withUnsafeMutableBytes { destination in
                CMBlockBufferCopyDataBytes(buffer, atOffset: 0, dataLength: bytes, destination: destination.baseAddress!)
            }
            guard status == kCMBlockBufferNoErr else { continue }
            for frame in 0..<(samples.count / channels) {
                let block = Int((start + Double(frame) / rate) / interval)
                guard totals.indices.contains(block) else { continue }
                for channel in 0..<channels {
                    let value = Double(samples[frame * channels + channel])
                    if value.isFinite {
                        totals[block] += value * value
                        counts[block] += 1
                    }
                }
            }
        }
        return Self(levels: zip(totals, counts).map { sum, count in sqrt(sum / Double(max(1, count))) })
    }
}

struct CirclePlaybackBubbles: View {
    private var colors = OceanColors()
    let mode: CircleBubblesMode
    let time: Double
    let sound: CircleSoundEnvelope

    init(mode: CircleBubblesMode, time: Double, sound: CircleSoundEnvelope) {
        self.mode = mode
        self.time = time
        self.sound = sound
    }

    static func headroom(for side: CGFloat) -> CGFloat { side * 0.22 + 12 }

    var body: some View {
        GeometryReader { geometry in
            let side = min(geometry.size.width, geometry.size.height)
            let headroom = Self.headroom(for: side)
            particles(side: side, headroom: headroom)
                .frame(width: side, height: side + headroom)
                .offset(y: -headroom)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func particles(side: CGFloat, headroom: CGFloat) -> some View {
        Canvas { canvas, _ in
            guard time.isFinite, time >= 0, mode != .off, side > 0 else { return }
            let center = CGPoint(x: side / 2, y: headroom + side / 2)
            let radius = side / 2
            let last = Int(time / 0.16)
            for index in max(0, last - 16)...last {
                let start = Double(index) * 0.16
                let strength = mode == .audio ? sound.strength(at: start) : (index.isMultiple(of: 3) ? 0.40 : 0)
                guard strength > 0.065 else { continue }
                if strength < 0.55 && !index.isMultiple(of: 2) && mode == .audio { continue }
                let spread = Double((index * 43) % 29) / 28
                let lane = (spread * 2 - 1) * 0.69
                let count = 2 + Int(strength * 3)
                for member in 0..<count {
                    let variation = Double((index * 11 + member * 7) % 19) / 18
                    let life = 1.15 + variation * 0.56 + (1 - strength) * 0.34
                    let age = (time - start - Double(member) * (0.025 + variation * 0.042)) / life
                    guard age > 0, age < 1 else { continue }

                    let size = member == 0 ? 2.8 + variation * 2.3 : 0.8 + variation * 1.95
                    let bubble = size * (0.76 + strength * 0.47) * (1 + age * 0.15)
                    let offset = (Double(member) - Double(count - 1) / 2) * (2.1 + strength)
                    let drift = (variation - 0.5) * 3.2 * age
                    let x = center.x + radius * lane + offset + drift
                    let shoulder = center.y - radius * sqrt(1 - lane * lane)
                    let launchY = shoulder + bubble * (1.3 + variation)
                    let exitY = bubble + headroom * (0.03 + variation * 0.14)
                    let y = launchY + (exitY - launchY) * age
                    let point = CGPoint(x: x, y: y)
                    let edge = min(1, age / 0.09, (1 - age) / 0.16)
                    let fade = edge * edge * (3 - 2 * edge) * (0.52 + strength * 0.38)
                    let ring = disk(point, bubble)
                    canvas.fill(ring, with: .color(colors.accent.opacity(fade * 0.18)))
                    canvas.stroke(ring, with: .color(colors.accent.opacity(fade)),
                                  lineWidth: max(0.45, min(1.1, bubble * 0.26)))
                    let glint = CGPoint(x: x - bubble * 0.33, y: y - bubble * 0.35)
                    canvas.fill(disk(glint, bubble * 0.22), with: .color(colors.foreground.opacity(fade)))
                }
            }
        }
    }
}

private func disk(_ center: CGPoint, _ radius: CGFloat) -> Path {
    Path(ellipseIn: CGRect(x: center.x - radius, y: center.y - radius, width: radius * 2, height: radius * 2))
}
