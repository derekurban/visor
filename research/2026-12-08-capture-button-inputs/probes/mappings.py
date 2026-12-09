import asyncio, json, sys, re
from visor_kit import connect_adb
PAT = re.compile(r"CAPTOUCH2D|action_button|tap_and_hold|capture_button|gesture_x|head_nod|mmai_double|captouch_enabled|sg_captouch_interaction|assignable_action_led|capture_mode")
async def main():
    async with await connect_adb(sys.argv[1]) as v:
        for r in await v.call("settings.list", {}):
            if PAT.search(r["key"]):
                d = {x: r.get(x) for x in ("key","value","writable","pending")}
                opts = r.get("options") or []
                d["options"] = [f'{o.get("value")}={o.get("label")}' for o in opts]
                extra = {k: r[k] for k in r if k not in ("key","value","writable","pending","options")}
                if extra: d["meta"] = extra
                print(json.dumps(d)[:900])
asyncio.run(main())
