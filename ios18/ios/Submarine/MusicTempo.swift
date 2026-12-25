import Foundation

struct MusicTempo {
    static func estimate(_ levels: [Double]) -> Double? {
        guard levels.count > 45 else { return nil }
        var attacks = [Double](repeating: 0, count: levels.count)
        for i in 2..<levels.count { attacks[i] = max(0, levels[i] - levels[i - 2]) }
        let power = attacks.reduce(0) { $0 + $1 * $1 }
        guard power >= 0.00001 else { return nil }
        var scores = [Double](repeating: 0, count: 47)
        for lag in 15...45 {
            var correlation = 0.0
            for i in lag..<attacks.count { correlation += attacks[i] * attacks[i - lag] }
            scores[lag] = correlation / power
        }
        let best = (15...45).max { a, b in
            func score(_ lag: Int) -> Double {
                scores[lag] * ((85...165).contains(3000 / Double(lag)) ? 1 : 0.85)
            }
            return score(a) < score(b)
        }!
        guard scores[best] >= 0.09 else { return nil }
        let left = scores[best - 1], right = scores[best + 1]
        let delta = left + right - 2 * scores[best]
        let adjustment = delta < -0.001 ? max(-0.5, min(0.5, (left - right) / (2 * delta))) : 0
        return 3000 / (Double(best) + adjustment)
    }

    struct Phase {
        private var position = 0.0
        private var beats = 0.0
        private var tempo = 120.0

        func value(at time: Double) -> Double {
            beats + (time - position) * tempo / 60
        }

        mutating func update(at time: Double, bpm: Double?) {
            guard let bpm, bpm.isFinite, (60...210).contains(bpm) else { return }
            beats = value(at: time)
            position = time
            tempo = bpm
        }
    }
}
