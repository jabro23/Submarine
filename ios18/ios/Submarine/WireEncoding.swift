import Foundation
import zlib

extension Data {
    var base64URL: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    init?(base64URL value: String) {
        guard value.utf8.allSatisfy({
            (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0)
                || $0 == 45 || $0 == 95 || $0 == 61
        }) else { return nil }
        var encoded = value.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        if encoded.contains("=") && encoded.count % 4 != 0 { return nil }
        encoded += String(repeating: "=", count: (4 - encoded.count % 4) % 4)
        self.init(base64Encoded: encoded)
    }

    func deflated() throws -> Data {
        guard count > 0 else { throw ImportError.invalid }
        var size = compressBound(uLong(count))
        var bytes = Data(count: Int(size))
        let status = bytes.withUnsafeMutableBytes { destination in
            withUnsafeBytes { source in
                compress(destination.bindMemory(to: Bytef.self).baseAddress, &size,
                         source.bindMemory(to: Bytef.self).baseAddress, uLong(count))
            }
        }
        guard status == Z_OK else { throw ImportError.invalid }
        return bytes.prefix(Int(size))
    }

    func inflated(limit: Int) throws -> Data {
        guard !isEmpty else { throw ImportError.invalid }
        var buffer = [UInt8](repeating: 0, count: 16_384)
        var stream = z_stream()
        guard inflateInit_(&stream, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK else {
            throw ImportError.invalid
        }
        defer { inflateEnd(&stream) }
        return try withUnsafeBytes { source in
            stream.next_in = UnsafeMutablePointer(mutating: source.bindMemory(to: Bytef.self).baseAddress)
            stream.avail_in = uInt(count)
            var output = Data()
            let capacity = buffer.count
            var status: Int32
            repeat {
                status = buffer.withUnsafeMutableBufferPointer { destination in
                    stream.next_out = destination.baseAddress
                    stream.avail_out = uInt(capacity)
                    return inflate(&stream, Z_NO_FLUSH)
                }
                guard status == Z_OK || status == Z_STREAM_END else { throw ImportError.invalid }
                let length = capacity - Int(stream.avail_out)
                guard length <= limit - output.count else { throw ImportError.invalid }
                output.append(contentsOf: buffer.prefix(length))
            } while status != Z_STREAM_END
            guard stream.avail_in == 0 else { throw ImportError.invalid }
            return output
        }
    }
}
