import Foundation
#if SUBMARINE_KMP
import SubmarineShared
#endif

// Keep the native build interoperable with Android and the KMP build.
enum CallICEPolicy {
#if SUBMARINE_KMP
    private static let shared = AppleCallPolicy()
#else
    private static let publicServers = [
        "stun:stun.cloudflare.com:3478",
        "stun:stun.getbaton.io:3478",
        "stun:global.stun.twilio.com:3478",
        "stun:stun.l.google.com:19302"
    ]
    private static let attribute = "a=x-submarine-stun:"
#endif

    static func stunServers(remoteSDP: String?) -> [String] {
#if SUBMARINE_KMP
        shared.stunServers(remoteSdp: remoteSDP ?? "")
#else
        guard let line = remoteSDP?.components(separatedBy: .newlines).first(where: {
            $0.hasPrefix(attribute) && $0.utf16.count <= 512
        }) else { return publicServers }
        let offered = Set(line.dropFirst(attribute.count).split(separator: ",").map(String.init))
        return publicServers.filter { offered.contains($0) } + publicServers.filter { !offered.contains($0) }
#endif
    }

    static func advertiseStun(in sdp: String) -> String {
#if SUBMARINE_KMP
        shared.advertiseStun(sdp: sdp)
#else
        guard let media = sdp.range(of: "\nm=", options: .literal) else { return sdp }
        var result = sdp
        result.insert(contentsOf: attribute + publicServers.joined(separator: ",") + "\r\n",
                      at: sdp.index(media.upperBound, offsetBy: -2))
        return result
#endif
    }

    static func usesRelayOnly(incoming: Bool, hasTurn: Bool) -> Bool {
#if SUBMARINE_KMP
        shared.useRelayOnly(incoming: incoming, hasTurn: hasTurn)
#else
        incoming && hasTurn
#endif
    }
}
