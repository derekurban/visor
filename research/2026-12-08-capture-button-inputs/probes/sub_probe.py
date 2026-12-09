"""Probe svc28 CompanionDeviceInit subscription types, then listen for button/touch pushes.

usage: sub_probe.py DEVICE LISTEN_SECONDS [max_type]
"""
import asyncio, base64, sys, time, uuid

from visor_kit import connect_adb

INPUT_TYPES = {2010: "capture_button", 2011: "captouch", 2035: "action_button"}
INPUT_FIELDS = {4: "capture_button", 5: "captouch", 29: "action_button"}


def log(*a):
    print(time.strftime("%H:%M:%S"), f"{time.time() % 1:.2f}"[1:], *a, flush=True)


def varint(v):
    out = bytearray()
    while True:
        b = v & 0x7F
        v >>= 7
        out.append(b | (0x80 if v else 0))
        if not v:
            return bytes(out)


def field_bytes(n, data):
    return varint(n << 3 | 2) + varint(len(data)) + data


def init_payload(types):
    packed = b"".join(varint(t) for t in types)
    return field_bytes(1, packed) + field_bytes(2, str(uuid.uuid4()).encode())


def top_fields(data):
    """Top-level field numbers (and varint values) of a protobuf message, best effort."""
    out, i = [], 0
    try:
        while i < len(data):
            tag, shift = 0, 0
            while True:
                b = data[i]; i += 1
                tag |= (b & 0x7F) << shift; shift += 7
                if b < 0x80:
                    break
            num, kind = tag >> 3, tag & 7
            if kind == 0:
                v, shift = 0, 0
                while True:
                    b = data[i]; i += 1
                    v |= (b & 0x7F) << shift; shift += 7
                    if b < 0x80:
                        break
                out.append(f"{num}={v}")
            elif kind == 2:
                ln, shift = 0, 0
                while True:
                    b = data[i]; i += 1
                    ln |= (b & 0x7F) << shift; shift += 7
                    if b < 0x80:
                        break
                i += ln
                out.append(f"{num}[{ln}B]")
            elif kind == 1:
                i += 8; out.append(f"{num}:f64")
            elif kind == 5:
                i += 4; out.append(f"{num}:f32")
            else:
                out.append(f"?kind{kind}"); break
    except IndexError:
        out.append("…truncated")
    return out


async def main(dev, listen, max_type):
    async with await connect_adb(dev) as v:
        stream = await v.open("raw.messages", {"service": 28})

        async def pump():
            async for e in stream:
                t = e.get("type")
                data = base64.b64decode(e.get("payload") or "")
                fields = top_fields(data)
                flag = ""
                if t in INPUT_TYPES or any(f.split("=")[0].split("[")[0] in map(str, INPUT_FIELDS) for f in fields):
                    flag = "  <<<<< INPUT " + INPUT_TYPES.get(t, "")
                log(f"svc28 type={t} len={len(data)} fields={' '.join(fields)[:160]}{flag}")

        task = asyncio.create_task(pump())
        await asyncio.sleep(1)

        async def send(types, label):
            log(f"--> SEND CompanionDeviceInit {label} types={types}")
            try:
                r = await v.call("raw.send", {"service": 28, "type": 1000,
                                              "payload": base64.b64encode(init_payload(types)).decode()})
                log("    ok", r)
            except Exception as err:
                log("    ERROR", err)
            await asyncio.sleep(2.0)

        await send([1], "baseline")
        for n in range(2, max_type + 1):
            await send([n], "single")
        await send(list(range(1, max_type + 1)), "all")
        log(f"LISTENING {listen}s — press buttons now")
        await asyncio.sleep(listen)
        task.cancel()
        log("done")


asyncio.run(main(sys.argv[1], float(sys.argv[2]), int(sys.argv[3]) if len(sys.argv) > 3 else 16))
