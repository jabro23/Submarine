import SwiftUI

struct CallSonar: View {
    private var colors = OceanColors()
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject var calls: SubmarineCalls
    let call: SubmarineCalls.Call

    init(calls: SubmarineCalls, call: SubmarineCalls.Call) {
        self.calls = calls
        self.call = call
    }

    var body: some View {
        let waiting = call.phase == .incoming || call.phase == .dialing || call.phase == .connecting
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !waiting || reduceMotion)) { frame in
            let time = reduceMotion ? 0.3 : frame.date.timeIntervalSinceReferenceDate
            Canvas { canvas, size in
                let diameter = min(size.width, size.height)
                let unit = diameter / 140
                let center = CGPoint(x: size.width / 2, y: size.height / 2)
                let ink = colors.scheme == .light
                    ? Color(red: 0.125, green: 0.467, blue: 0.314)
                    : Color(red: 0.51, green: 0.918, blue: 0.643)
                let period = call.phase == .incoming ? 2.0 : 2.2
                let phase = time.truncatingRemainder(dividingBy: period) / period
                func ring(_ radius: Double, _ opacity: Double, _ width: Double) {
                    let r = radius * unit
                    let circle = Path(ellipseIn: CGRect(x: center.x - r, y: center.y - r, width: r * 2, height: r * 2))
                    canvas.stroke(circle, with: .color(ink.opacity(opacity)), lineWidth: width * unit)
                }
                switch call.phase {
                case .incoming:
                    let pulse = (1 - cos(phase * 2 * .pi)) / 2
                    ring(54 + 8 * pulse, 0.28 + 0.54 * pulse, 2)
                case .dialing:
                    ring(68, 0.16, 1)
                    ring(59, 0.10, 1)
                    let radius = 68 * unit
                    let cone = Path(ellipseIn: CGRect(x: center.x - radius, y: center.y - radius,
                                                      width: radius * 2, height: radius * 2))
                    let angle = phase * 360
                    let beam = Gradient(stops: [
                        .init(color: .clear, location: 0), .init(color: .clear, location: 0.78),
                        .init(color: ink.opacity(0.55), location: 0.995), .init(color: .clear, location: 1)
                    ])
                    canvas.fill(cone, with: .conicGradient(beam, center: center, angle: .degrees(angle)))
                    if let position = calls.sonarPosition, position.time >= 0.09, position.duration > 0.09 {
                        let amount = min(1, (position.time - 0.09) / (position.duration - 0.09))
                        ring(50 + 18 * amount, 0.75 * (1 - amount), 1.5)
                    }
                case .connecting:
                    for side in [0.0, 180.0] {
                        let angle = phase * 360 + side
                        let arc = Path { path in
                            path.addArc(center: center, radius: 58 * unit, startAngle: .degrees(angle),
                                        endAngle: .degrees(angle + 78), clockwise: false)
                        }
                        canvas.stroke(arc, with: .color(ink), style: StrokeStyle(lineWidth: 2 * unit, lineCap: .round))
                    }
                default: break
                }
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}
