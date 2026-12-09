import asyncio, json, sys
from visor_kit import connect_adb
async def main():
    async with await connect_adb(sys.argv[1]) as v:
        rows = await v.call("settings.list", {})
        for r in rows:
            k = r.get("key","")
            if any(w in k for w in ("button","action","touch","tap","gesture","capture","assistant","wake")):
                print(json.dumps({x: r.get(x) for x in ("key","value","options","writable")})[:600])
asyncio.run(main())
