import asyncio, sys
from visor_kit import connect_adb


async def main(dev):
    for _ in range(20):
        try:
            async with await connect_adb(dev) as v:
                s = await v.call("glasses.status")
                m = await v.call("settings.get", {"key": "assignable_action_button_short_press_mapping"})
                print("link:", s.get("link"), "| action button mapping:", m.get("value"))
                if s.get("link") == "connected":
                    return
        except Exception as err:
            print("waiting:", str(err)[:80])
        await asyncio.sleep(3)


asyncio.run(main(sys.argv[1]))
