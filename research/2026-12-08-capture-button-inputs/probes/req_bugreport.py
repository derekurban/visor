import asyncio, base64, sys, time, uuid
from visor_kit import connect_adb

def varint(v):
    out = bytearray()
    while True:
        b = v & 0x7F; v >>= 7
        out.append(b | (0x80 if v else 0))
        if not v: return bytes(out)
def fb(n, data): return varint(n << 3 | 2) + varint(len(data)) + data
def text(n, s): return fb(n, s.encode())
def entry(k, v): return fb(5, text(1, k) + text(2, v))

async def main(dev):
    rid = str(uuid.uuid4())
    req = (text(1, "Meta AI") + varint(2 << 3) + varint(1) + text(3, "") + text(4, rid)
           + entry("bug_category_label", "visor") + entry("is_constellation", "false") + entry("bug_report_id", rid))
    async with await connect_adb(dev) as v:
        stream = await v.open("raw.messages", {"service": 7006})
        async def pump():
            async for e in stream:
                print("svc7006 type", e.get("type"), base64.b64decode(e.get("payload") or "").hex()[:80], flush=True)
        t = asyncio.create_task(pump())
        r = await v.call("raw.send", {"service": 7006, "type": 1, "payload": base64.b64encode(req).decode()})
        print("sent", time.strftime("%H:%M:%S"), r, flush=True)
        await asyncio.sleep(8)
        t.cancel()
asyncio.run(main(sys.argv[1]))
