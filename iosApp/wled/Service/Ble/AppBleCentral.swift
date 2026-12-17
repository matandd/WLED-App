import CoreBluetooth
import Foundation
import OSLog
import Shared

/// CoreBluetooth central for the ble_json service. Kotlin drives connects and writes through
/// `BleCentralClient`; discovery also reports sightings to Swift so the list can be filled
/// before a link is opened. No pairing.
final class AppBleCentral: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, BleCentralClient, @unchecked Sendable {
    static let shared = AppBleCentral()

    /// Called on the BLE queue. Callers hop to the main actor if they touch UI.
    var onSighting: ((String, String?, Int) -> Void)?

    private nonisolated(unsafe) static let serviceUUID = CBUUID(string: "6f0e0001-a3c4-4b8e-9d3e-1d7a5e0c2b10")
    private nonisolated(unsafe) static let rxUUID = CBUUID(string: "6f0e0002-a3c4-4b8e-9d3e-1d7a5e0c2b10")
    private nonisolated(unsafe) static let txUUID = CBUUID(string: "6f0e0003-a3c4-4b8e-9d3e-1d7a5e0c2b10")
    private nonisolated(unsafe) static let infoUUID = CBUUID(string: "6f0e0004-a3c4-4b8e-9d3e-1d7a5e0c2b10")

    private let queue = DispatchQueue(label: "ca.cgagnier.wled.ble")
    private let logger = Logger(
        subsystem: Bundle.main.bundleIdentifier ?? "ca.cgagnier.wled-native",
        category: "AppBleCentral"
    )
    private var manager: CBCentralManager?
    private var scanListener: BleGattEvents?
    private var wantsScan = false
    private var peripherals: [String: CBPeripheral] = [:]
    private var listeners: [String: BleGattEvents] = [:]
    private var pendingInfo: Set<String> = []
    /// Connects waiting for a scan to rediscover the peripheral. After a relaunch, CoreBluetooth
    /// cannot retrieve it by identifier until it has been seen again.
    private var pendingConnects: [String: BleGattEvents] = [:]
    private var connectScanActive = false
    private let connectScanTimeout: TimeInterval = 8

    func setScanListener(listener: BleGattEvents?) {
        queue.async { [weak self] in
            self?.scanListener = listener
        }
    }

    func startScan() {
        queue.async { [weak self] in
            guard let self else { return }
            self.wantsScan = true
            let central = self.ensureManager()
            guard central.state == .poweredOn else { return }
            central.scanForPeripherals(
                withServices: [Self.serviceUUID],
                options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
            )
        }
    }

    func stopScan() {
        queue.async { [weak self] in
            guard let self else { return }
            self.wantsScan = false
            if self.pendingConnects.isEmpty { self.manager?.stopScan() }
        }
    }

    func connect(platformId: String, listener: BleGattEvents) {
        queue.async { [weak self] in
            self?.connectOnQueue(platformId: platformId, listener: listener)
        }
    }

    func disconnect(platformId: String) {
        queue.async { [weak self] in
            guard let self, let peripheral = self.peripherals[platformId] else { return }
            self.manager?.cancelPeripheralConnection(peripheral)
        }
    }

    func requestMtu(platformId: String, mtu: Int32) {
        // iOS negotiates the ATT MTU. Report the write length again in case it grew.
        queue.async { [weak self] in
            guard let self, let peripheral = self.peripherals[platformId] else { return }
            let chunk = peripheral.maximumWriteValueLength(for: .withResponse)
            self.listeners[platformId]?.onReady(platformId: platformId, chunkSize: Int32(chunk))
        }
    }

    func writeCharacteristic(platformId: String, value: KotlinByteArray, withResponse: Bool) {
        queue.async { [weak self] in
            self?.writeOnQueue(platformId: platformId, value: value, withResponse: withResponse)
        }
    }

    func readInfo(platformId: String) {
        queue.async { [weak self] in
            guard let self else { return }
            self.pendingInfo.insert(platformId)
            guard let peripheral = self.peripherals[platformId],
                  let info = self.characteristic(Self.infoUUID, on: peripheral) else {
                return
            }
            peripheral.readValue(for: info)
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central.state == .poweredOn, wantsScan || !pendingConnects.isEmpty else {
            if central.state == .unauthorized || central.state == .poweredOff {
                logger.error("Bluetooth is not available: \(central.state.rawValue)")
            }
            return
        }
        central.scanForPeripherals(
            withServices: [Self.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
        )
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let platformId = peripheral.identifier.uuidString
        peripherals[platformId] = peripheral
        peripheral.delegate = self
        if let waiting = pendingConnects.removeValue(forKey: platformId) {
            listeners[platformId] = waiting
            stopConnectScanIfIdle()
            central.connect(peripheral, options: nil)
        }
        let name = advertisementData[CBAdvertisementDataLocalNameKey] as? String ?? peripheral.name
        let rssi = RSSI.intValue
        onSighting?(platformId, name, Int(rssi))
        scanListener?.onScan(platformId: platformId, name: name, rssi: Int32(rssi))
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([Self.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        let platformId = peripheral.identifier.uuidString
        listeners[platformId]?.onFailed(
            platformId: platformId,
            message: error?.localizedDescription ?? "connect failed"
        )
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        let platformId = peripheral.identifier.uuidString
        listeners[platformId]?.onDisconnected(platformId: platformId)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        let platformId = peripheral.identifier.uuidString
        guard error == nil, let service = peripheral.services?.first(where: { $0.uuid == Self.serviceUUID }) else {
            listeners[platformId]?.onFailed(platformId: platformId, message: "service missing")
            return
        }
        peripheral.discoverCharacteristics([Self.rxUUID, Self.txUUID, Self.infoUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let platformId = peripheral.identifier.uuidString
        guard error == nil, let tx = characteristic(Self.txUUID, on: peripheral) else {
            listeners[platformId]?.onFailed(platformId: platformId, message: "characteristics missing")
            return
        }
        peripheral.setNotifyValue(true, for: tx)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        let platformId = peripheral.identifier.uuidString
        guard error == nil else {
            listeners[platformId]?.onFailed(platformId: platformId, message: "notify failed")
            return
        }
        let chunk = peripheral.maximumWriteValueLength(for: .withResponse)
        listeners[platformId]?.onReady(platformId: platformId, chunkSize: Int32(max(chunk, 20)))
        if pendingInfo.contains(platformId), let info = self.characteristic(Self.infoUUID, on: peripheral) {
            peripheral.readValue(for: info)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        let platformId = peripheral.identifier.uuidString
        guard error == nil, let data = characteristic.value else {
            listeners[platformId]?.onFailed(platformId: platformId, message: "read failed")
            return
        }
        let bytes = data.toKotlinByteArray()
        if characteristic.uuid == Self.txUUID {
            listeners[platformId]?.onNotification(platformId: platformId, value: bytes)
        } else if characteristic.uuid == Self.infoUUID {
            listeners[platformId]?.onInfo(platformId: platformId, value: bytes)
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didWriteValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        let platformId = peripheral.identifier.uuidString
        listeners[platformId]?.onWriteResult(platformId: platformId, success: error == nil)
    }

    private func ensureManager() -> CBCentralManager {
        if let manager { return manager }
        let created = CBCentralManager(delegate: self, queue: queue)
        manager = created
        return created
    }

    private func connectOnQueue(platformId: String, listener: BleGattEvents) {
        let central = ensureManager()
        listeners[platformId] = listener
        guard let peripheral = resolve(platformId: platformId, central: central) else {
            pendingConnects[platformId] = listener
            startConnectScan(central)
            queue.asyncAfter(deadline: .now() + connectScanTimeout) { [weak self] in
                guard let self, let waiting = self.pendingConnects.removeValue(forKey: platformId) else { return }
                self.stopConnectScanIfIdle()
                waiting.onFailed(platformId: platformId, message: "peripheral not found")
            }
            return
        }
        connectResolved(peripheral, platformId: platformId, central: central)
    }

    private func connectResolved(_ peripheral: CBPeripheral, platformId: String, central: CBCentralManager) {
        peripherals[platformId] = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    private func startConnectScan(_ central: CBCentralManager) {
        connectScanActive = true
        guard central.state == .poweredOn else { return }
        central.scanForPeripherals(
            withServices: [Self.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
        )
    }

    private func stopConnectScanIfIdle() {
        guard pendingConnects.isEmpty, connectScanActive else { return }
        connectScanActive = false
        if !wantsScan { manager?.stopScan() }
    }

    private func resolve(platformId: String, central: CBCentralManager) -> CBPeripheral? {
        if let known = peripherals[platformId] { return known }
        guard let uuid = UUID(uuidString: platformId) else { return nil }
        return central.retrievePeripherals(withIdentifiers: [uuid]).first
    }

    private func writeOnQueue(platformId: String, value: KotlinByteArray, withResponse: Bool) {
        guard let peripheral = peripherals[platformId],
              let rx = characteristic(Self.rxUUID, on: peripheral) else {
            listeners[platformId]?.onWriteResult(platformId: platformId, success: false)
            return
        }
        let type: CBCharacteristicWriteType = withResponse ? .withResponse : .withoutResponse
        peripheral.writeValue(value.toData(), for: rx, type: type)
        if !withResponse {
            listeners[platformId]?.onWriteResult(platformId: platformId, success: true)
        }
    }

    private func characteristic(_ uuid: CBUUID, on peripheral: CBPeripheral) -> CBCharacteristic? {
        peripheral.services?
            .first { $0.uuid == Self.serviceUUID }?
            .characteristics?
            .first { $0.uuid == uuid }
    }
}

private extension Data {
    func toKotlinByteArray() -> KotlinByteArray {
        let array = KotlinByteArray(size: Int32(count))
        for (index, byte) in enumerated() {
            array.set(index: Int32(index), value: Int8(bitPattern: byte))
        }
        return array
    }
}

private extension KotlinByteArray {
    func toData() -> Data {
        var data = Data()
        let count = Int(size)
        data.reserveCapacity(count)
        if count == 0 { return data }
        for index in 0..<count {
            data.append(UInt8(bitPattern: get(index: Int32(index))))
        }
        return data
    }
}
