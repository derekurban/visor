import asyncio, sys, time
sys.path.insert(0, sys.argv[2])
from visor_video_toggle import assistant_attention
from visor_kit import connect_adb

T0 = time.monotonic()
def log(*a):
    print(f"{time.monotonic()-T0:7.2f}s", *a, flush=True)

async def pump(stream, name, fn):
    async for e in stream:
        fn(name, e)

async def main(device, seconds):
    async with await connect_adb(device) as v:
        raw = await v.open("raw.messages", {"service": 28})
        streams = [pump(raw, "raw", lambda n, e: (a := assistant_attention(e)) is not None and log("attention", a))]
        try:
            inputs = await v.open("glasses.inputs")
            streams.append(pump(inputs, "input", lambda n, e: log("input", e)))
        except Exception as err:
            log("glasses.inputs unavailable:", err)
        log("READY")
        try:
            await asyncio.wait_for(asyncio.gather(*streams), seconds)
        except asyncio.TimeoutError:
            log("done")

asyncio.run(main(sys.argv[1], float(sys.argv[3])))
