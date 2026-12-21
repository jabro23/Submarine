import SwiftUI

struct ConnectionBezel: View {
    private var colors = OceanColors()
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let seconds: Int
    let fullCircle: Int
    let compact: Bool

    init(seconds: Int, fullCircle: Int, compact: Bool) {
        self.seconds = seconds
        self.fullCircle = fullCircle
        self.compact = compact
    }

    var body: some View {
        let fraction = min(1, Double(seconds) / Double(max(1, fullCircle)))
        Canvas { canvas, size in
            let edge = min(size.width, size.height) / 2
            let band = edge * 0.164
            let orbit = edge - band / 2
            let center = CGPoint(x: size.width / 2, y: size.height / 2)
            let ring = disc(center, radius: orbit)
            canvas.stroke(ring, with: .color(colors.raised), lineWidth: band)
            if fraction > 0 {
                let progress = Path { path in
                    path.addArc(center: center, radius: orbit, startAngle: .degrees(-90),
                                endAngle: .degrees(360 * fraction - 90), clockwise: false)
                }
                canvas.stroke(fraction == 1 ? ring : progress, with: .color(colors.accent.opacity(0.5)), lineWidth: band)
            }
            for index in 0..<60 {
                let angle = Double(index) * .pi / 30 - .pi / 2
                let major = index.isMultiple(of: 5)
                let paint = fraction > 0 && Double(index) / 60 <= fraction
                    ? colors.accent : colors.accent.opacity(major ? 0.6 : 0.3)
                let start = orbit - band * (major ? 0.39 : 0.16)
                let end = orbit + band * 0.33
                let line = Path { path in
                    path.move(to: CGPoint(x: center.x + cos(angle) * start, y: center.y + sin(angle) * start))
                    path.addLine(to: CGPoint(x: center.x + cos(angle) * end, y: center.y + sin(angle) * end))
                }
                canvas.stroke(line, with: .color(paint), style: StrokeStyle(lineWidth: band * (major ? 0.24 : 0.12),
                                                                           lineCap: .round))
            }
        }
        .overlay(alignment: .top) {
            if seconds >= fullCircle {
                GeometryReader { geometry in
                    let rise = geometry.size.height * 0.65
                    TimelineView(.animation(minimumInterval: 1.0 / 30, paused: reduceMotion)) { frame in
                        bubbles(phase: reduceMotion ? 0.35 : frame.date.timeIntervalSinceReferenceDate,
                                moving: !reduceMotion, rise: rise)
                    }
                    .frame(height: geometry.size.height + rise)
                    .offset(y: -rise)
                }
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    private func bubbles(phase: Double, moving: Bool, rise: Double) -> some View {
        Canvas { canvas, size in
            let edge = min(size.width, size.height - rise) / 2
            let count = compact ? 54 : 38
            let speed = compact ? 1.5 : 1.0
            for index in 0..<count {
                let lane = ((Double(index) * 0.618034).truncatingRemainder(dividingBy: 1) * 2 - 1) * 0.96
                let duration = 1.55 + Double(index % 7) * 0.16
                let age = moving
                    ? (phase * speed / duration + Double(index) * 0.381966).truncatingRemainder(dividingBy: 1)
                    : (phase + Double(index) * 0.381966).truncatingRemainder(dividingBy: 1)
                let shoulder = edge - edge * sqrt(1 - lane * lane)
                let x = size.width / 2 + lane * edge
                let y = rise + shoulder - edge * (0.8 + Double(index % 8) * 0.09) * age
                let center = CGPoint(x: x, y: y)
                let radius = (0.95 + Double(index * 7 % 19) * 0.18) * (0.76 + 0.4 * age)
                let line = max(0.58, radius * 0.24)
                let fade = min(1, age * 8, (1 - age) * 4.5)
                canvas.stroke(disc(center, radius: radius + line * 0.3), with: .color(colors.background.opacity(fade * 0.6)),
                              lineWidth: line * 1.65)
                canvas.fill(disc(center, radius: radius), with: .color(colors.accent.opacity(fade * 0.25)))
                canvas.stroke(disc(center, radius: radius), with: .color(colors.accent.opacity(fade * 0.92)), lineWidth: line)
                let glint = CGPoint(x: x - radius * 0.37, y: y - radius * 0.38)
                canvas.fill(disc(glint, radius: radius * 0.25), with: .color(colors.foreground.opacity(fade)))
            }
        }
    }

    private func disc(_ center: CGPoint, radius: Double) -> Path {
        Path(ellipseIn: CGRect(x: center.x - radius, y: center.y - radius, width: radius * 2, height: radius * 2))
    }
}
