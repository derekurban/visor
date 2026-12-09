"""Wait for the glasses, then print glasses.inputs capture_button events.

usage: capture_listen.py DEVICE LISTEN_SECONDS
"""
import asyncio, sys, time

from visor_kit import connect_adb


def log(*a):
    print(time.strftime("%H:%M:%S") + f"{time.time() % 1:.2f}"[1:], *a, flush=True)


async def main(dev, listen):
    for _ in range(40):
        try:
            async with await connect_adb(dev) as v:
                s = await v.call("glasses.status")
                log("link:", s.get("link"))
                if s.get("link") != "connected":
                    await asyncio.sleep(3)
                    continue
                stream = await v.open("glasses.inputs", {"sources": ["capture_button"]})
                log(f"LISTENING {listen:.0f}s - press the capture button now")

                async def pump():
                    async for e in stream:
                        log("EVENT", e)

                try:
                    await asyncio.wait_for(pump(), listen)
                except asyncio.TimeoutError:
                    pass
                log("done")
                return
        except Exception as err:
            log("waiting:", type(err).__name__, str(err)[:160])
            await asyncio.sleep(3)


asyncio.run(main(sys.argv[1], float(sys.argv[2])))
