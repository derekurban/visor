import asyncio, sys, time, json, base64
from visor_kit import connect_adb
T0 = time.time()
def log(*a): print(time.strftime("%H:%M:%S"), f"{time.time()%1:.2f}"[1:], *a, flush=True)
async def pump(stream, name):
    try:
        async for e in stream:
            if name == "raw":
                p = e.get("payload") or ""
                log("raw", f"svc={e.get('service')} type={e.get('type')} len={len(base64.b64decode(p)) if p else 0} {p[:60]}")
            else:
                log(name, json.dumps(e)[:300])
    except Exception as err:
        log(name, "ended:", err)
async def main(dev, secs):
    async with await connect_adb(dev) as v:
        tasks = []
        subs = [("raw.messages", {"service": n}) for n in range(0, 80)] + [("glasses.inputs", {}), ("glasses.status", {})]
        for topic, params in subs:
            try:
                tasks.append(asyncio.create_task(pump(await v.open(topic, params), topic.split(".")[0] if topic=="raw.messages" else topic)))
                pass
            except Exception as err:
                log("no", topic, params, str(err)[:80])
        await asyncio.sleep(secs)
        log("done")
asyncio.run(main(sys.argv[1], float(sys.argv[2])))

