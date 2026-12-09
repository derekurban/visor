import argparse
import asyncio
from base64 import b64decode
from getpass import getpass

from visor_kit import VisorError, connect_adb, connect_network


RESOLUTION = "resolution_and_framerate"
STABILIZATION = "eis_mode"
PROFILES = {"0": "1080p/30 with Auto-select stabilization", "1": "3K/30"}
DEVICE_STATE = 28
ASSISTANT_ATTENTION = 2037
ASSISTANT_IDLE = 1
ASSISTANT_WAKE = {2, 3}


def read_varint(data, offset):
    value = 0
    for shift in range(0, 70, 7):
        if offset >= len(data):
            raise ValueError("Truncated Visor status field")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if byte < 0x80:
            return value, offset
    raise ValueError("Invalid Visor status field")


def protobuf_field(data, number, encoding):
    offset = 0
    while offset < len(data):
        tag, offset = read_varint(data, offset)
        field, kind = tag >> 3, tag & 7
        if kind == 0:
            value, offset = read_varint(data, offset)
        elif kind == 2:
            length, offset = read_varint(data, offset)
            end = offset + length
            if end > len(data):
                raise ValueError("Truncated Visor status field")
            value, offset = data[offset:end], end
        elif kind in (1, 5):
            offset += 8 if kind == 1 else 4
            continue
        else:
            raise ValueError("Unsupported Visor status encoding")
        if (field, kind) == (number, encoding):
            return value
    return None


def assistant_attention(message):
    if message.get("type") != ASSISTANT_ATTENTION:
        return None
    try:
        data = b64decode(message["payload"], validate=True)
        # DeviceState.assistant_attention is field 31. Its attention enum is field 1.
        attention = protobuf_field(data, 31, 2)
        return protobuf_field(attention, 1, 0) if attention else None
    except (KeyError, TypeError, ValueError):
        return None


async def video_settings(visor):
    rows = await visor.call("settings.list", {"keys": [RESOLUTION, STABILIZATION]})
    return {row["key"]: row for row in rows}


async def toggle_profile(visor):
    status = await visor.call("glasses.status")
    if status.get("link") != "connected" or status.get("recording") is not False:
        raise RuntimeError("Wait until the glasses are connected and idle.")

    settings = await video_settings(visor)
    resolution = settings.get(RESOLUTION, {})
    stabilization = settings.get(STABILIZATION, {})
    options = {option["value"] for option in resolution.get("options", [])}
    if not resolution.get("writable") or not PROFILES.keys() <= options:
        raise RuntimeError("Visor does not report both recording modes as available for this pair.")
    if stabilization.get("value") != "0" or stabilization.get("pending"):
        raise RuntimeError("Set Video stabilization to Auto-select in Visor first.")
    current = resolution.get("value")
    if current not in PROFILES or resolution.get("pending"):
        raise RuntimeError("Select 1080p/30 or 3K/30 in Visor and wait for it to apply.")

    target = "1" if current == "0" else "0"
    request = {"key": RESOLUTION, "value": target}
    await visor.call("settings.set", request)
    deadline = asyncio.get_running_loop().time() + 5
    while asyncio.get_running_loop().time() < deadline:
        actual = await visor.call("settings.get", {"key": RESOLUTION})
        if actual.get("value") == target and not actual.get("pending"):
            print(f"Ready for the next clip: {PROFILES[target]}", flush=True)
            return
        await asyncio.sleep(0.2)
    raise RuntimeError("The glasses did not confirm the new mode. Check Visor before recording.")


async def run(url, token, apply, event, *, device=None, toggle_now=False, trigger="action-button"):
    connection = connect_adb(device) if device else connect_network(url, token)
    async with await connection as visor:
        if toggle_now:
            await toggle_profile(visor)
            return

        status = await visor.call("glasses.status")
        if status.get("link") != "connected":
            raise RuntimeError("Open Visor and connect the glasses first.")
        for key, setting in (await video_settings(visor)).items():
            print(f"{key}: {setting.get('value')}, options: {setting.get('options', [])}")

        use_wake = trigger == "assistant-wake"
        if use_wake:
            stream = await visor.open("raw.messages", {"service": DEVICE_STATE})
            print("Listening for assistant wakes from the button, wake word, or other assistant shortcuts.", flush=True)
        else:
            stream = await visor.open("glasses.inputs")
            print("Press the Action Button. Ctrl+C to exit.", flush=True)

        assistant_active = False
        try:
            async for entry in stream:
                if use_wake:
                    attention = assistant_attention(entry)
                    if attention not in range(1, 7):
                        continue
                    matched = not assistant_active and attention in ASSISTANT_WAKE
                    assistant_active = attention != ASSISTANT_IDLE
                    if matched:
                        print("Assistant woke.", flush=True)
                else:
                    source, action = entry.get("source"), entry.get("action")
                    print(f"{source}: {action}", flush=True)
                    matched = source == "action_button" and action == event

                if apply and matched:
                    try:
                        await toggle_profile(visor)
                    except (RuntimeError, VisorError) as error:
                        print(str(error), flush=True)
        finally:
            await stream.aclose()


def main():
    parser = argparse.ArgumentParser(description="Probe Visor's inputs or toggle video profiles.")
    connection = parser.add_mutually_exclusive_group()
    connection.add_argument("--url", default="ws://127.0.0.1:7333/rpc")
    connection.add_argument("--adb", metavar="DEVICE", help="Use Visor Developer mode on an authorized ADB device.")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--apply", action="store_true", help="Change the profile on the selected event.")
    action.add_argument("--toggle-now", action="store_true", help="Switch the recording profile once and exit.")
    parser.add_argument("--trigger", choices=["action-button", "assistant-wake"], default="action-button")
    parser.add_argument("--event", choices=["release", "long_release", "press"], default="release")
    args = parser.parse_args()
    token = None if args.adb else getpass("Visor program token: ")
    try:
        asyncio.run(run(args.url, token, args.apply, args.event, device=args.adb,
                        toggle_now=args.toggle_now, trigger=args.trigger))
    except KeyboardInterrupt:
        pass
    except (OSError, RuntimeError, VisorError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
