import argparse
import collections
import concurrent.futures
import hmac
import json
import random
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


class Api:
    def __init__(self, base):
        url = urllib.parse.urlsplit(base)
        if url.scheme == "http" and url.hostname == "localhost":
            url = url._replace(netloc="127.0.0.1" + (f":{url.port}" if url.port else ""))
        self.base = url.geturl().rstrip("/") + "/api"
        self.throttles = 0
        self.lock = threading.Lock()
        self.next_request = 0.0

    def pace(self):
        with self.lock:
            slot = max(time.monotonic(), self.next_request)
            self.next_request = slot + 1 / 80
        time.sleep(max(0, slot - time.monotonic()))

    def call(self, path, actor=None, body=None, headers=None, stream=False):
        payload = json.dumps(body, separators=(",", ":")).encode() if body is not None else None
        fields = {"Content-Type": "application/json", **(headers or {})}
        if actor:
            fields["Authorization"] = "Bearer " + actor["token"]
        if stream:
            fields["Accept"] = "text/event-stream"
        webhook = path == "/payments/webhook"
        if webhook:
            stamp = str(int(time.time()))
            digest = hmac.digest(b"whsec_aiopen_r2_test", stamp.encode() + b"." + payload, "sha256")
            fields["X-Signature"] = f"t={stamp},v1={digest.hex()}"
        request = urllib.request.Request(self.base + path, payload, fields)
        for attempt in range(6):
            if not webhook and not path.endswith("/location"):
                self.pace()
            try:
                response = urllib.request.urlopen(request, timeout=30)
                if stream:
                    return response
                with response:
                    return json.load(response)
            except urllib.error.HTTPError as error:
                with error:
                    if error.code == 429:
                        with self.lock:
                            self.throttles += 1
                    if error.code == 429 and attempt < 5 and not path.endswith("/location"):
                        time.sleep(float(error.headers.get("Retry-After", "1")))
                        continue
                    detail = error.read(512).decode(errors="replace")
                    if error.code == 409 and path.endswith("/accept"):
                        code = json.loads(detail).get("code")
                        if code in {"CAPACITY_EXCEEDED", "OFFER_EXPIRED", "OFFER_NOT_PENDING"}:
                            return None
                    raise RuntimeError(f"{path}: HTTP {error.code} {detail}") from None

    @staticmethod
    def events(stream):
        event = None
        data = []
        for raw in stream:
            line = raw.decode().rstrip("\r\n")
            if line.startswith("event:"):
                event = line[6:].strip()
            elif line.startswith("data:"):
                data.append(line[5:].strip())
            elif not line and data:
                yield event, json.loads("\n".join(data))
                event = None
                data = []


class Fleet:
    def __init__(self, api, riders, origin):
        self.api = api
        self.riders = riders
        self.positions = {r["id"]: origin for r in riders}
        self.routes = {}
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.rounds = 0

    def ping(self, rider):
        rid = rider["id"]
        with self.lock:
            route = self.routes.get(rid)
            point = route[0] if route else self.positions[rid]
        self.api.call(f"/riders/{rid}/location", rider, dict(lat=point[0], lng=point[1]))
        with self.lock:
            self.positions[rid] = point
            if route and route is self.routes.get(rid):
                route.pop(0)

    def run(self):
        with concurrent.futures.ThreadPoolExecutor(16) as pool:
            while not self.stop.is_set():
                start = time.monotonic()
                list(pool.map(self.ping, self.riders))
                self.rounds += 1
                self.stop.wait(max(0, 5 - (time.monotonic() - start)))

    def move(self, targets, interpolate=False):
        with self.lock:
            for rid, target in targets.items():
                start = self.positions[rid]
                if start == target:
                    continue
                middle = tuple((a + b) / 2 for a, b in zip(start, target))
                self.routes[rid] = [middle, target] if interpolate else [target]
        while True:
            if self.task.done():
                self.task.result()
                raise RuntimeError("Location worker stopped")
            with self.lock:
                if not any(self.routes.values()):
                    return
            time.sleep(0.1)


class Simulation:
    def __init__(self, args):
        self.api = Api(args.base_url)
        self.count = args.orders
        self.origin = (random.uniform(10, 40), random.uniform(65, 95))
        actors = self.api.call("/eval/actors", body=dict(
            riders=args.riders, restaurants=min(args.orders, args.riders), customers=1,
            near=dict(lat=self.origin[0], lng=self.origin[1]), rider_capacity=2))
        self.customer = actors["customers"][0]
        print(f"Customer {self.customer['id']}, API {self.api.base}", flush=True)
        self.shops = actors["restaurants"]
        self.riders = actors["riders"]
        self.fleet = Fleet(self.api, self.riders, self.origin)
        self.assignments = collections.Counter()
        self.active = collections.Counter()
        self.delivered = set()
        self.peak = self.duplicates = self.breaches = self.snapshots = 0

    def transition(self, order, actor, status):
        result = self.api.call(f"/orders/{order['id']}/status", actor, dict(status=status))
        require(result["status"] == status and result["id"] == order["id"], "Unexpected transition")
        if status in ("PICKED_UP", "DELIVERED"):
            require(result["assigned_rider_id"] == actor["id"], "Assignment changed during delivery")
        return result

    def prepare(self, index):
        shop = self.shops[index % len(self.shops)]
        order = self.api.call("/orders", self.customer, dict(restaurant_id=shop["id"], total=25),
                              {"Idempotency-Key": str(uuid.uuid4())})
        self.api.call("/payments/webhook", body=dict(id=str(uuid.uuid4()), type="payment.succeeded",
                      data=dict(order_id=order["id"], amount=order["total"])))
        self.transition(order, shop, "ACCEPTED")
        return order, shop

    def poll(self, rider):
        return [(rider, offer) for offer in self.api.call(f"/riders/{rider['id']}/offers", rider)["offers"]]

    def accept(self, pair):
        rider, offer = pair
        path = f"/riders/{rider['id']}/offers/{offer['offer_id']}/accept"
        order = self.api.call(path, rider, {})
        if order is not None:
            require(order["id"] == offer["order_id"] and order["assigned_rider_id"] == rider["id"],
                    "Accepted offer does not match assignment")
        return rider, order

    def deliver(self, pool, accepted):
        for phase, status in [("pickup", "PICKED_UP"), ("dropoff", "DELIVERED")]:
            routes = collections.defaultdict(list)
            for rider, order in accepted:
                routes[rider["id"]].append((rider, order))
            while any(routes.values()):
                batch = [route.pop() for route in routes.values() if route]
                targets = {r["id"]: (o[phase + "_lat"], o[phase + "_lng"]) for r, o in batch}
                self.fleet.move(targets, interpolate=phase == "dropoff")
                list(pool.map(lambda pair: self.transition(pair[1], pair[0], status), batch))
                if status == "DELIVERED":
                    for rider, order in batch:
                        self.active[rider["id"]] -= 1
                        self.delivered.add(order["id"])

    def audit(self, pair):
        rider, order = pair
        result = self.api.call("/orders/" + order["id"], self.customer)
        require(result["status"] == "DELIVERED" and result["assigned_rider_id"] == rider["id"],
                f"Final state mismatch for {order['id']}")

    def wave(self, pool, size):
        prepared = list(pool.map(self.prepare, range(size)))
        pending = {order["id"] for order, shop in prepared}
        require(len(pending) == size, "Order creation returned duplicate IDs")
        self.fleet.move({r["id"]: (order["pickup_lat"], order["pickup_lng"])
                         for r, (order, shop) in zip(self.riders, prepared)})
        list(pool.map(lambda pair: self.transition(pair[0], pair[1], "READY"), prepared))
        sample = prepared[0][0]["id"]
        with self.api.call(f"/orders/{sample}/track", self.customer, stream=True) as response:
            require(response.headers.get_content_type() == "text/event-stream", "Expected SSE")
            events = self.api.events(response)
            name, snapshot = next(events, (None, {}))
            require(name == "snapshot" and snapshot["order_id"] == sample and snapshot["status"] == "READY"
                    and "eta_seconds" in snapshot, "Incorrect snapshot")
            self.snapshots += 1
            self.dispatch(pool, pending)
            require(any(name == "status" and data.get("order_id") == sample and data.get("status") == "DELIVERED"
                        for name, data in events), "Missing terminal SSE event")

    def dispatch(self, pool, pending):
        deadline = time.monotonic() + max(180, len(pending) * 2)
        accepted = []
        deliver_at = deadline
        while pending:
            require(time.monotonic() < deadline, f"Dispatch timed out with {len(pending)} orders remaining")
            def poll_and_accept(rider):
                return [self.accept(pair) for pair in self.poll(rider)
                        if pair[1]["order_id"] in watched]

            watched = pending.union(self.assignments)
            before = len(accepted)
            for group in pool.map(poll_and_accept, self.riders):
                for rider, order in group:
                    if order is None:
                        continue
                    oid, rid = order["id"], rider["id"]
                    self.assignments[oid] += 1
                    self.active[rid] += 1
                    self.peak = max(self.peak, self.active[rid])
                    self.duplicates += int(self.assignments[oid] > 1)
                    self.breaches += int(self.active[rid] > rider["capacity"])
                    pending.discard(oid)
                    accepted.append((rider, order))
            require(not self.duplicates and not self.breaches, "Assignment invariant violated")
            if not before and accepted:
                deliver_at = time.monotonic() + 8
            print(f"Active {len(accepted)}, awaiting dispatch {len(pending)}", flush=True)
            if accepted and (not pending or time.monotonic() >= deliver_at):
                self.deliver(pool, accepted)
                list(pool.map(self.audit, accepted))
                accepted.clear()
            elif before == len(accepted):
                time.sleep(0.25)

    def run(self):
        with concurrent.futures.ThreadPoolExecutor(16) as pool, concurrent.futures.ThreadPoolExecutor(1) as worker:
            self.fleet.task = worker.submit(self.fleet.run)
            try:
                while len(self.delivered) < self.count:
                    size = min(self.count - len(self.delivered), sum(r["capacity"] for r in self.riders))
                    print(f"Delivered {len(self.delivered)}/{self.count}, preparing {size}", flush=True)
                    self.wave(pool, size)
                require(len(self.assignments) == self.count and not any(self.active.values()), "Incomplete run")
                require(all(count == 1 for count in self.assignments.values()), "Repeated assignment")
                require(self.snapshots > 0, "Missing snapshot")
            finally:
                self.fleet.stop.set()
                self.fleet.task.result()
                print(f"Delivered {len(self.delivered)}/{self.count}, unique assignments {len(self.assignments)}, "
                      f"SSE snapshots {self.snapshots}, ping rounds {self.fleet.rounds}, peak load {self.peak}, "
                      f"double assignments {self.duplicates}, capacity violations {self.breaches}, "
                      f"HTTP 429 responses {self.api.throttles}")
        print("PASS")


def main():
    parser = argparse.ArgumentParser(description="Run Tomato Live against an isolated eval deployment")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--riders", type=int, default=100)
    args = parser.parse_args()
    if min(args.orders, args.riders) < 1:
        parser.error("--orders and --riders must be positive")
    Simulation(args).run()


if __name__ == "__main__":
    main()
