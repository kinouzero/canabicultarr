import CanabicultarrEngine
import Foundation

struct BleChannel: Decodable, Hashable {
    let service: Int32
    let characteristic: Int32
    let kind: String
    let unit: String

    static let supported: [Self] = {
        guard let bytes = cana_v1_ble_channels() else { return [] }
        defer { cana_v1_free(bytes) }
        return (try? JSONDecoder().decode([Self].self, from: Data(bytes: bytes, count: strlen(bytes)))) ?? []
    }()

    func decode(_ data: Data) -> Double? {
        guard (1...2).contains(data.count) else { return nil }
        let value = data.withUnsafeBytes { bytes in
            cana_v1_ble_value(characteristic, bytes.bindMemory(to: UInt8.self).baseAddress, Int32(bytes.count))
        }
        return value.isFinite ? value : nil
    }
}
