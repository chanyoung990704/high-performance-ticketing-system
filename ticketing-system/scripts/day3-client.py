"""One common arrival schedule, independent of response completion."""
import asyncio
import csv
import sys
import time
import uuid

import aiohttp


async def main():
    port, version, event, count = map(int, sys.argv[1:5])
    base = f"http://127.0.0.1:{port}"
    async with aiohttp.ClientSession(connector=aiohttp.TCPConnector(limit=0),
                                     timeout=aiohttp.ClientTimeout(total=60)) as http:
        start = time.monotonic() + .1

        async def send(user):
            due = start + (user-1)/400
            await asyncio.sleep(max(0, due-time.monotonic()))
            delay = (time.monotonic()-due)*1000
            sent = time.time_ns()//1000000
            if version != 1:
                async with http.post(f"{base}/bench/admit/{event}/{user}") as response:
                    response.raise_for_status()
                    await response.read()
            ready = time.time_ns()//1000000
            path = {1:"bench/direct", 2:"bench/gated", 3:"api/v1/bookings", 4:"api/v1/commands"}[version]
            async with http.post(f"{base}/{path}?userId={user}",json={"eventId":event,"gradeId":event},
                                 headers={"Idempotency-Key":str(uuid.uuid4())}) as response:
                data = await response.json()
                valid = (response.status == 200 and data.get("status") == "CONFIRMED" or
                         response.status == 202 and data.get("status") in ("ACCEPTED","PENDING") or
                         response.status == 409 and data.get("code") == "SOLD_OUT")
                if not valid:
                    raise ValueError((response.status, data))
                return user, sent, ready, time.time_ns()//1000000, response.status, round(delay,3)

        rows = await asyncio.gather(*(send(u) for u in range(1,count+1)))
        with open(sys.argv[5], "w", newline="") as f:
            csv.writer(f).writerows(rows)


if __name__ == "__main__":
    asyncio.run(main())
