import asyncio, sys
from visor_kit import connect_adb
async def main(dev, key, value):
    async with await connect_adb(dev) as v:
        await v.call("settings.set", {"key": key, "value": value})
        for _ in range(30):
            r = await v.call("settings.get", {"key": key})
            if r.get("value") == value and not r.get("pending"): print("OK", key, value); return
            await asyncio.sleep(0.2)
        print("UNCONFIRMED", r)
asyncio.run(main(*sys.argv[1:4]))
