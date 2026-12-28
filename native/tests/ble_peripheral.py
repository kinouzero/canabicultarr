"""Optional BLE fixture. Uses only Android Emulator's local netsim radio."""
import argparse
import asyncio
import struct

from bumble import core, device, gatt, hci
from bumble.transport import open_transport


def reading(identifier, payload):
    return gatt.Characteristic(
        core.UUID.from_16_bits(identifier),
        gatt.Characteristic.Properties.READ,
        gatt.Characteristic.Permissions.READABLE,
        payload,
    )


async def advertise(port, invalid):
    endpoint = "android-netsim" + (f":127.0.0.1:{port}" if port else "")
    async with await open_transport(endpoint) as link:
        probe = device.Device.with_hci("Lab 216", hci.Address("F0:F1:F2:F3:F4:F5"), link.source, link.sink)
        probe.add_service(gatt.Service(core.UUID.from_16_bits(0x181A), [
            reading(0x2A6E, struct.pack("<h", -123)),
            reading(0x2A6F, struct.pack("<H", 65535 if invalid else 4732)),
        ]))
        probe.add_service(gatt.Service(core.UUID.from_16_bits(0x180F), [reading(0x2A19, bytes([87]))]))
        await probe.power_on()
        data = core.AdvertisingData([
            (core.AdvertisingData.FLAGS, bytes([6])),
            (core.AdvertisingData.COMPLETE_LIST_OF_16_BIT_SERVICE_CLASS_UUIDS, struct.pack("<HH", 0x181A, 0x180F)),
            (core.AdvertisingData.COMPLETE_LOCAL_NAME, b"Lab 216"),
        ])
        await probe.start_advertising(advertising_data=bytes(data), auto_restart=True)
        print("Virtual sensor ready", flush=True)
        await asyncio.Event().wait()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, help="Local netsim gRPC port")
    parser.add_argument("--invalid", action="store_true", help="Send an invalid humidity sample")
    args = parser.parse_args()
    try:
        asyncio.run(advertise(args.port, args.invalid))
    except KeyboardInterrupt:
        pass
