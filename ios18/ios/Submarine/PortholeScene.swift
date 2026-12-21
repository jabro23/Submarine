import SwiftUI

// SwiftUI rendering of the GPL-3.0 Android scene in DetailedSubmarine.kt.
struct PortholeScene: View, Animatable {
    let travel: Double
    var depth: Double
    var light: Double
    let compact: Bool
    let pixel: Bool

    var animatableData: AnimatablePair<Double, Double> {
        get { .init(depth, light) }
        set { (depth, light) = (newValue.first, newValue.second) }
    }

    var body: some View {
        Canvas { canvas, size in
            let unit = min(size.width, size.height) / 120
            var scene = canvas
            scene.translateBy(x: (size.width - 120 * unit) / 2, y: (size.height - 120 * unit) / 2)
            scene.scaleBy(x: unit, y: unit)
            draw(scene)
        }
    }

    private func draw(_ canvas: GraphicsContext) {
        let motion = compact ? (travel * 5).truncatingRemainder(dividingBy: 1) : travel
        let angle = motion * 2 * Double.pi
        let waterline = 55 - 70 * depth
        let waveAt: (Double) -> Double = { x in
            waterline + 1.65 * sin(x * 0.13 - angle) + 0.55 * sin(x * 0.28 + 2 * angle)
        }

        let square = Path(CGRect(x: 0, y: 0, width: 120, height: 120))
        let sky: GraphicsContext.Shading = pixel ? .color(rgb(0x86CDF1))
            : .linearGradient(Gradient(colors: [rgb(0x66B8E8), rgb(0xD4F5F6)]),
                              startPoint: .zero, endPoint: CGPoint(x: 0, y: 65))
        canvas.fill(square, with: sky)
        let surface = Path { path in
            path.move(to: CGPoint(x: -3, y: waveAt(-3)))
            for x in stride(from: 0, through: 123, by: 3) {
                path.addLine(to: CGPoint(x: Double(x), y: waveAt(Double(x))))
            }
        }
        let water = Path { path in
            path.addPath(surface)
            path.addLine(to: CGPoint(x: 123, y: 120))
            path.addLine(to: CGPoint(x: -3, y: 120))
            path.closeSubpath()
        }
        let waterColors = [mixed(0x307E92, 0x16414E, depth), mixed(0x235E72, 0x091E29, depth)]
        let drawSurface = !pixel && waterline >= -3
        let flatWater = Path(CGRect(x: 0, y: max(0, waterline), width: 120, height: 120 - max(0, waterline)))
        canvas.fill(drawSurface ? water : flatWater,
                    with: .linearGradient(Gradient(colors: waterColors), startPoint: CGPoint(x: 0, y: max(0, waterline)),
                                          endPoint: CGPoint(x: 0, y: 120)))

        if waterline > 16 {
            for index in 0...3 {
                let x = Double(index) * 42 - motion * 42 - 4
                let white = rgb(0xEBFCFF).opacity(157.0 / 255)
                canvas.fill(rounded(x, waterline - 20, 18, 4, radius: 2), with: .color(white))
                canvas.fill(ellipse(x + 5, waterline - 23, 10, 6), with: .color(white))
            }
        }

        seabed(canvas, image: "SubmarineKelpFar", y: (49 + (1 - depth) * 80).rounded(),
               driftRate: 2, swayRate: 3)
        seabed(canvas, image: "SubmarineKelpNear", y: (66 + (1 - depth) * 85).rounded(),
               driftRate: 3, swayRate: 4)

        let offsetX = 3 * sin(angle)
        let offsetY = 4 * depth + 1.5 * sin(2 * angle)
        let x = 25 + (pixel && !compact ? offsetX.rounded() : offsetX)
        let y = 28 + (pixel && !compact ? offsetY.rounded() : offsetY)
        let tilt = 2.2 * sin(2 * angle) + 5 * depth * (1 - depth)
        var hull = canvas
        if pixel {
            hull.translateBy(x: x, y: y)
            pixelSubmarine(hull, angle: angle)
        } else {
            hull.translateBy(x: x + 37, y: y + 25)
            hull.rotate(by: .degrees(tilt))
            hull.translateBy(x: -37, y: -25)
            submarine(hull, angle: angle)
        }

        for index in 0..<12 {
            let i = Double(index)
            let t = (2 * motion + i * 0.217).truncatingRemainder(dividingBy: 1)
            let wake = index < 6
            let bx = wake ? x + 3 - 28 * t
                : (i * 27 - 60 * motion + 60 + sin(t * 6.283) * 2).truncatingRemainder(dividingBy: 60)
                    + Double(index % 2) * 60
            let by = wake ? max(waterline + 4, y + 27) - 11 * t * t + sin(2 * angle + i) : 114 - 75 * t
            guard by > waterline + 1 else { continue }
            let opacity = min(1, t * 8, (1 - t) * 8, (by - waterline - 1) / 4) * 0.72
            let radius = index.isMultiple(of: 3) ? 1.8 : 0.9
            let centerX = pixel && !compact ? bx.rounded() : bx
            let centerY = pixel && !compact ? by.rounded() : by
            canvas.stroke(ellipse(centerX - radius, centerY - radius, radius * 2, radius * 2),
                          with: .color(rgb(0xB5E8E8).opacity(opacity)), lineWidth: 0.8)
        }

        if drawSurface {
            let opacity = min(1, (waterline + 3) / 6)
            let lower = surface.applying(CGAffineTransform(translationX: 0, y: 1.35))
            canvas.stroke(lower, with: .color(rgb(0x72C2CF).opacity(0.42 * opacity)), lineWidth: 1.7)
            canvas.stroke(surface, with: .color(rgb(0xDBF5F2).opacity(0.76 * opacity)), lineWidth: 1.05)
            let wakeAlpha = max(0, 1 - depth * 4)
            if wakeAlpha > 0 {
                let stern = x + 12
                let foam = Path { path in
                    let end = CGPoint(x: stern - 27, y: waveAt(stern - 27) + 3.9)
                    path.move(to: end)
                    path.addQuadCurve(to: CGPoint(x: stern, y: waveAt(stern) + 0.7),
                                      control: CGPoint(x: stern - 11, y: waveAt(stern - 11) + 5.7))
                    path.addQuadCurve(to: end, control: CGPoint(x: stern - 9, y: waveAt(stern - 9) + 7.3))
                    path.closeSubpath()
                }
                canvas.fill(foam, with: .color(rgb(0xDAFCF4).opacity(0.52 * wakeAlpha)))
            }
        } else if pixel, waterline >= 0 {
            for index in -1...9 {
                let x = Double(index) * 15 - (motion * 4).truncatingRemainder(dividingBy: 1) * 15
                let y = waterline + sin(Double(index) * .pi / 2 + angle * 3)
                canvas.fill(Path(CGRect(x: x, y: y, width: 8, height: 1)), with: .color(rgb(0xB4E5ED)))
            }
        }
    }

    private func seabed(_ canvas: GraphicsContext, image: String, y: Double, driftRate: Double, swayRate: Double) {
        guard y < 120 else { return }
        let sheet = canvas.resolve(Image(image).interpolation(compact ? .low : .none))
        let width = sheet.size.width
        let frameHeight = 64.0
        let count = Int(sheet.size.height / frameHeight)
        guard width > 0, count > 0 else { return }
        let position = travel * (compact ? swayRate : 1) * Double(count)
        let current = Int(position) % count
        let blend = compact ? position - floor(position) : 0
        let drift = compact ? (travel * driftRate).truncatingRemainder(dividingBy: 1) * width
            : (travel * width).rounded()
        func drawFrame(_ frame: Int, opacity: Double, x: Double) {
            var tile = canvas
            tile.opacity = opacity
            tile.clip(to: Path(CGRect(x: x, y: y, width: width, height: frameHeight)))
            tile.draw(sheet, in: CGRect(x: x, y: y - Double(frame) * frameHeight,
                                        width: width, height: frameHeight * Double(count)))
        }
        for x in stride(from: -drift, to: 120, by: width) {
            drawFrame(current, opacity: 1 - blend, x: x)
            if blend > 0 { drawFrame((current + 1) % count, opacity: blend, x: x) }
        }
        if y + frameHeight < 120 {
            let floor = CGRect(x: 0, y: y + frameHeight, width: 120, height: 120 - y - frameHeight)
            canvas.fill(Path(floor), with: .color(rgb(0x12373F)))
        }
    }

    private func submarine(_ canvas: GraphicsContext, angle: Double) {
        if light > 0 {
            let beam = Path { path in
                path.move(to: CGPoint(x: 64, y: 24))
                path.addLine(to: CGPoint(x: 103, y: 12))
                path.addLine(to: CGPoint(x: 103, y: 42))
                path.addLine(to: CGPoint(x: 64, y: 30))
                path.closeSubpath()
            }
            canvas.fill(beam, with: .linearGradient(Gradient(colors: [rgb(0xFFE2A0).opacity(light * 0.4), .clear]),
                                                    startPoint: CGPoint(x: 63, y: 0), endPoint: CGPoint(x: 102, y: 0)))
        }
        let propeller = 4 + 13 * abs(cos(10 * angle))
        canvas.fill(ellipse(5, 27 - propeller / 2, 4.5, propeller), with: .color(rgb(0xB36B30)))
        canvas.fill(rounded(8, 25, 8, 4, radius: 2), with: .color(rgb(0x925020)))
        canvas.fill(rounded(26, 10, 21, 13, radius: 4),
                    with: .linearGradient(Gradient(colors: [rgb(0x95501F), rgb(0xFFDA76), rgb(0xBA742A)]),
                                          startPoint: CGPoint(x: 26, y: 0), endPoint: CGPoint(x: 47, y: 0)))
        stroke(canvas, from: CGPoint(x: 34, y: 11), to: CGPoint(x: 34, y: 5), rgb(0xCE8E36), width: 2.6)
        stroke(canvas, from: CGPoint(x: 34, y: 5), to: CGPoint(x: 40, y: 5), rgb(0xF9C65D), width: 2.6)

        let hull = rounded(11, 17, 55, 20, radius: 10)
        let gradient = Gradient(stops: [
            .init(color: rgb(0xFFE08D), location: 0), .init(color: rgb(0xEFB84E), location: 0.32),
            .init(color: rgb(0xBC7027), location: 0.68), .init(color: rgb(0x77411F), location: 1)
        ])
        canvas.fill(hull, with: .linearGradient(gradient, startPoint: CGPoint(x: 0, y: 17),
                                                endPoint: CGPoint(x: 0, y: 37)))
        canvas.stroke(hull, with: .color(rgb(0xFFD87D).opacity(170.0 / 255)), lineWidth: 0.65)
        stroke(canvas, from: CGPoint(x: 21, y: 19), to: CGPoint(x: 53, y: 19),
               rgb(0xFFF3B5).opacity(128.0 / 255), width: 1.2)
        let bow = Path { path in
            path.addArc(center: .zero, radius: 1, startAngle: .degrees(-72),
                        endAngle: .degrees(71), clockwise: false)
        }.applying(CGAffineTransform(a: 6.5, b: 0, c: 0, d: 8, tx: 56.5, ty: 27))
        canvas.stroke(bow, with: .color(rgb(0xFFE4A0).opacity(101.0 / 255)), lineWidth: 0.8)

        let glass = mixed(0x235362, 0xFAD179, light)
        for port in 0..<3 {
            let x = 26 + 13 * Double(port)
            canvas.fill(ellipse(x - 5.2, 20.8, 10.4, 10.4), with: .color(rgb(0x794321)))
            canvas.fill(ellipse(x - 4.6, 21.4, 9.2, 9.2), with: .color(rgb(0xF9D68B)))
            canvas.fill(ellipse(x - 3.7, 22.3, 7.4, 7.4), with: .color(glass))
            let glint = Path { path in
                path.addArc(center: CGPoint(x: x, y: 26), radius: 2.4,
                            startAngle: .degrees(198), endAngle: .degrees(290), clockwise: false)
            }
            canvas.stroke(glint, with: .color(rgb(0xDDFAFA).opacity(170.0 / 255)), lineWidth: 0.75)
        }
        canvas.fill(ellipse(62.85, 25.15, 3.3, 3.3), with: .color(mixed(0x794B32, 0xFFF0BE, light)))
    }

    // The pixel model uses the same coordinates and color blocks as Theme.kt.
    private func pixelSubmarine(_ canvas: GraphicsContext, angle: Double) {
        func rect(_ x: Double, _ y: Double, _ w: Double, _ h: Double, _ color: Color) {
            canvas.fill(Path(CGRect(x: x, y: y, width: w, height: h)), with: .color(color))
        }
        if light > 0 {
            for index in 0..<8 {
                let i = Double(index)
                rect(54 + i * 5, 24 - i, 5, 4 + 2 * i, rgb(0xFFDB83).opacity(light * (0.23 - 0.025 * i)))
            }
        }
        let blocks: [(Double, Double, Double, Double, UInt32)] = [
            (27, 7, 3, 9, 0xD19A4C), (27, 7, 10, 3, 0xF1CB7A), (24, 15, 14, 5, 0xD9A34E),
            (13, 20, 37, 14, 0xD7963D), (9, 23, 46, 8, 0xD7963D), (15, 19, 32, 3, 0xF8CF7F),
            (13, 22, 39, 3, 0xEDB45E), (15, 32, 32, 3, 0x986B38), (5, 23, 5, 9, 0xB78342),
            (22, 24, 7, 7, 0x765A38), (35, 24, 7, 7, 0x765A38), (48, 26, 6, 3, 0xEFBD68)
        ]
        for (x, y, w, h, color) in blocks { rect(x, y, w, h, rgb(color)) }
        let height = 3 + (12 * abs(cos(angle * 10))).rounded()
        rect(3, 27 - floor(height / 2), 3, height, rgb(0xE4B363))
        for x in [23.0, 36.0] {
            rect(x, 24, 5, 5, mixed(0x8BCBCE, 0xFFE49A, light))
            rect(x - 2, 22, 9, 9, rgb(0xFFD06B).opacity(light * 0.18))
            rect(x, 24, 2, 2, rgb(0xFFF5CE))
        }
    }

    private func stroke(_ canvas: GraphicsContext, from: CGPoint, to: CGPoint, _ color: Color, width: Double) {
        let line = Path { path in
            path.move(to: from)
            path.addLine(to: to)
        }
        canvas.stroke(line, with: .color(color), style: StrokeStyle(lineWidth: width, lineCap: .round))
    }

    private func rounded(_ x: Double, _ y: Double, _ w: Double, _ h: Double, radius: Double) -> Path {
        Path(roundedRect: CGRect(x: x, y: y, width: w, height: h), cornerRadius: radius)
    }

    private func ellipse(_ x: Double, _ y: Double, _ w: Double, _ h: Double) -> Path {
        Path(ellipseIn: CGRect(x: x, y: y, width: w, height: h))
    }

    private func rgb(_ value: UInt32) -> Color {
        mixed(value, value, 0)
    }

    private func mixed(_ start: UInt32, _ end: UInt32, _ fraction: Double) -> Color {
        func component(_ shift: UInt32) -> Double {
            let low = Double((start >> shift) & 255)
            let high = Double((end >> shift) & 255)
            return (low + (high - low) * fraction) / 255
        }
        return Color(red: component(16), green: component(8), blue: component(0))
    }
}
