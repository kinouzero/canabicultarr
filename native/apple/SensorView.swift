import CoreBluetooth
import SwiftUI

private struct Probe: Identifiable {
    let peripheral: CBPeripheral
    let name: String
    let rssi: Int
    var id: UUID { peripheral.identifier }
}

@Observable @MainActor
private final class SensorRadio: NSObject, @preconcurrency CBCentralManagerDelegate, @preconcurrency CBPeripheralDelegate {
    private var central: CBCentralManager?
    private var active: CBPeripheral?
    private var timeout: Task<Void, Never>?
    private var servicesLeft = 0
    private var queue: [(BleChannel, CBCharacteristic)] = []
    private var sample: [BleChannel: Double] = [:]
    private let services = Array(Set(BleChannel.supported.map { CBUUID(string: String($0.service, radix: 16)) }))
    private(set) var devices: [Probe] = []
    private(set) var message: String?
    private(set) var selected: UUID?
    private(set) var values: [BleChannel: Double] = [:]
    var busy: Bool { message == "bleScanning" || message == "bleReading" }

    func stop(_ status: String? = nil) {
        timeout?.cancel()
        timeout = nil
        central?.stopScan()
        if let active {
            active.delegate = nil
            central?.cancelPeripheralConnection(active)
        }
        active = nil
        queue.removeAll()
        sample.removeAll()
        message = status
    }

    private func expire(after seconds: Int) {
        timeout?.cancel()
        timeout = Task { [weak self] in
            try? await Task.sleep(for: .seconds(seconds))
            guard !Task.isCancelled, let self else { return }
            if self.active != nil { self.stop("bleLost") }
            else if self.central?.isScanning == true { self.stop(self.devices.isEmpty ? "bleEmpty" : "bleChoose") }
            else { self.stop("bleUnavailable") }
        }
    }

    func scan() {
        stop()
        devices.removeAll()
        values.removeAll()
        selected = nil
        guard !services.isEmpty else { return stop("bleUnavailable") }
        message = "bleScanning"
        // Creating a manager can prompt for access. Wait for an explicit scan.
        central = CBCentralManager(delegate: self, queue: .main, options: [CBCentralManagerOptionShowPowerAlertKey: false])
        expire(after: 20)
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central === self.central else { return }
        switch central.state {
        case .unauthorized: stop("bleDenied")
        case .unsupported: stop("bleMissing")
        case .poweredOff: stop("bleOff")
        case .poweredOn:
            if message == "bleScanning" && !central.isScanning {
                central.scanForPeripherals(withServices: services)
                expire(after: 8)
            }
        case .unknown: break
        default: stop("bleUnavailable")
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard central === self.central, message == "bleScanning",
              !devices.contains(where: { $0.id == peripheral.identifier }) else { return }
        let raw = advertisementData[CBAdvertisementDataLocalNameKey] as? String ?? peripheral.name ?? ""
        let name = String(raw.filter { !$0.isNewline && !$0.isWhitespace || $0 == " " }.prefix(120))
            .trimmingCharacters(in: .whitespaces)
        devices.append(Probe(peripheral: peripheral, name: name.isEmpty ? label("bleUnnamed") : name, rssi: RSSI.intValue))
        if devices.count == 100 { stop("bleChoose") }
    }

    func read(_ probe: Probe) {
        stop()
        selected = probe.id
        values.removeAll()
        guard let central, central.state == .poweredOn else { return stop("bleUnavailable") }
        message = "bleReading"
        active = probe.peripheral
        probe.peripheral.delegate = self
        central.connect(probe.peripheral)
        expire(after: 20)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard central === self.central, peripheral === active else { return }
        peripheral.discoverServices(services)
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if central === self.central, peripheral === active { stop("bleLost") }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if central === self.central, peripheral === active { stop("bleLost") }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard peripheral === active else { return }
        guard error == nil else { return stop("bleLost") }
        let supported = (peripheral.services ?? []).filter { services.contains($0.uuid) }
        servicesLeft = supported.count
        if supported.isEmpty { return stop("bleUnsupported") }
        for service in supported {
            let ids = BleChannel.supported.filter { $0.service == Int32(service.uuid.uuidString, radix: 16) }
            peripheral.discoverCharacteristics(ids.map { CBUUID(string: String($0.characteristic, radix: 16)) }, for: service)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard peripheral === active else { return }
        guard error == nil else { return stop("bleLost") }
        for item in service.characteristics ?? [] where item.properties.contains(.read) {
            if let channel = BleChannel.supported.first(where: {
                $0.service == Int32(service.uuid.uuidString, radix: 16) &&
                $0.characteristic == Int32(item.uuid.uuidString, radix: 16)
            }), !queue.contains(where: { $0.0 == channel }) {
                queue.append((channel, item))
            }
        }
        servicesLeft -= 1
        if servicesLeft == 0 { next(peripheral) }
    }

    private func next(_ peripheral: CBPeripheral) {
        if let item = queue.first { peripheral.readValue(for: item.1) }
        else {
            values = sample
            stop(values.isEmpty ? "bleUnsupported" : nil)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor item: CBCharacteristic, error: Error?) {
        guard peripheral === active, let (channel, current) = queue.first, current === item else { return }
        guard error == nil else { return stop("bleLost") }
        guard let data = item.value, let value = channel.decode(data) else { return stop("bleInvalid") }
        sample[channel] = value
        queue.removeFirst()
        next(peripheral)
    }
}

struct SensorView: View {
    @State private var radio = SensorRadio()
    #if os(macOS)
    @State private var refresh = false
    #endif
    @Environment(\.scenePhase) private var phase

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(label("bleTitle"), webIcon: "bluetooth").font(.title2.bold())
            Text(label("bleHint")).foregroundStyle(.secondary)
            Button {
                if radio.busy { radio.stop("cancelled") } else { radio.scan() }
            } label: {
                Label(label(radio.busy ? "cancel" : "bleScan"),
                      systemImage: radio.busy ? "stop.fill" : "antenna.radiowaves.left.and.right")
            }
            .buttonStyle(.borderedProminent)
            #if os(macOS)
            Toggle(label("bleRepeat"), isOn: $refresh)
                .task(id: refresh && radio.message == nil && !radio.values.isEmpty) {
                    guard refresh, radio.message == nil, !radio.values.isEmpty,
                          let device = radio.devices.first(where: { $0.id == radio.selected }) else { return }
                    do { try await Task.sleep(for: .seconds(60)) } catch { return }
                    guard !Task.isCancelled, phase != .background, radio.selected == device.id,
                          !radio.busy, refresh else { return }
                    radio.read(device)
                }
            #endif
            if let message = radio.message { Text(label(message)) }
            List(radio.devices) { device in
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(device.name).font(.headline).lineLimit(2)
                            Text("\(device.rssi) dBm").font(.caption).monospacedDigit().foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button(label("bleRead")) { radio.read(device) }
                            .disabled(radio.message == "bleReading")
                            .accessibilityLabel(label("bleRead") + " · " + device.name)
                    }
                    if radio.selected == device.id {
                        ForEach(BleChannel.supported, id: \.self) { channel in
                            if let value = radio.values[channel] {
                                LabeledContent(label(channel.kind), value: value.formatted(.number.locale(appLocale)) + " " + channel.unit)
                            }
                        }
                    }
                }
            }
            .listStyle(.plain)
        }
        .padding(16)
        .frame(maxWidth: 760)
        .onDisappear { radio.stop() }
        .onChange(of: phase) { if phase == .background { radio.stop("cancelled") } }
    }
}
