import Foundation
import CoreBluetooth

let SERVICE_UUID = CBUUID(string: "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c")
let RX_UUID      = CBUUID(string: "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01")
let TX_UUID      = CBUUID(string: "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c")

func toHex(_ data: Data) -> String {
    data.map { String(format: "%02x", $0) }.joined()
}

func fromHex(_ hex: String) -> Data {
    var data = Data()
    var idx = hex.startIndex
    while idx < hex.endIndex {
        let next = hex.index(idx, offsetBy: 2, limitedBy: hex.endIndex) ?? hex.endIndex
        if let b = UInt8(hex[idx..<next], radix: 16) {
            data.append(b)
        }
        idx = next
    }
    return data
}

func emit(_ line: String) {
    FileHandle.standardOutput.write((line + "\n").data(using: .utf8)!)
}

final class MusePeripheral: NSObject, CBPeripheralManagerDelegate {
    let bleName: String
    var pm: CBPeripheralManager!
    var rxChar: CBMutableCharacteristic!
    var txChar: CBMutableCharacteristic!
    var txQueue: [Data] = []
    var subscribed = false
    let q = DispatchQueue(label: "muse.ble")

    init(bleName: String) {
        self.bleName = bleName
        super.init()
        self.pm = CBPeripheralManager(delegate: self, queue: q)
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        switch peripheral.state {
        case .poweredOn:
            rxChar = CBMutableCharacteristic(
                type: RX_UUID,
                properties: [.write, .writeWithoutResponse],
                value: nil,
                permissions: [.writeable]
            )
            txChar = CBMutableCharacteristic(
                type: TX_UUID,
                properties: [.notify],
                value: nil,
                permissions: [.readable]
            )
            let svc = CBMutableService(type: SERVICE_UUID, primary: true)
            svc.characteristics = [rxChar, txChar]
            peripheral.add(svc)
        case .unauthorized:
            emit("ERR bluetooth_unauthorized")
            exit(2)
        case .poweredOff:
            emit("ERR bluetooth_powered_off")
        default:
            break
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let err = error {
            emit("ERR add_service \(err.localizedDescription)")
            exit(3)
        }
        peripheral.startAdvertising([
            CBAdvertisementDataLocalNameKey: bleName,
            CBAdvertisementDataServiceUUIDsKey: [SERVICE_UUID]
        ])
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        if let err = error {
            emit("ERR advertise \(err.localizedDescription)")
            exit(4)
        }
        emit("READY \(bleName)")
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        subscribed = true
        let mtu = central.maximumUpdateValueLength + 3
        emit("MTU \(mtu)")
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        subscribed = false
        txQueue.removeAll()
        emit("DISCONNECT")
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        for req in requests {
            if let val = req.value {
                emit("RX \(toHex(val))")
            }
            peripheral.respond(to: req, withResult: .success)
        }
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        flushTx()
    }

    func enqueueTx(_ data: Data) {
        q.async {
            self.txQueue.append(data)
            self.flushTx()
        }
    }

    func stopAll() {
        q.async {
            self.pm.stopAdvertising()
            exit(0)
        }
    }

    private func flushTx() {
        guard subscribed else { return }
        while !txQueue.isEmpty {
            let next = txQueue[0]
            if pm.updateValue(next, for: txChar, onSubscribedCentrals: nil) {
                txQueue.removeFirst()
            } else {
                break
            }
        }
    }
}

guard CommandLine.arguments.count >= 2 else {
    fputs("Usage: ble_peripheral <MuseGadgetXXXXXX>\n", stderr)
    exit(1)
}

setbuf(stdout, nil)
let ble = MusePeripheral(bleName: CommandLine.arguments[1])

DispatchQueue.global(qos: .userInitiated).async {
    while let line = readLine(strippingNewline: true) {
        if line.hasPrefix("TX ") {
            let hex = String(line.dropFirst(3))
            ble.enqueueTx(fromHex(hex))
        } else if line == "STOP" {
            ble.stopAll()
        }
    }
    ble.stopAll()
}

RunLoop.main.run()
