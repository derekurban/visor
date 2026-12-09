import asyncio, sys
from visor_kit import connect_adb
async def main():
    async with await connect_adb(sys.argv[1]) as v:
        rows = await v.call("settings.list", {})
        print(len(rows)); print(" ".join(sorted(r["key"] for r in rows)))
asyncio.run(main())
