# Tomato Live — Implementation Specification

## 1. Stack & Code Rules
- Modular monolith in a single deployable: **Java 21**, **Spring Boot 3.x**, **Maven** (`mvnw`), **PostgreSQL**, **Redis**, **Flyway** migrations, **Docker Compose**.
- Packages: `config`, `common`, `auth`, `orders`, `payments`, `locations`, `dispatch`, `tracking`, `support`, `eval`.
- Write clean, readable source code **without inline comments**.
- Store all timestamps in **UTC** (`Instant` / `TIMESTAMPTZ`).
- Disable Jackson float-to-integer coercion (`DeserializationFeature.ACCEPT_FLOAT_AS_INT = false`) and unknown enum surprises.
- OpenAPI docs MUST be served at **`/docs`** (`springdoc.swagger-ui.path=/docs`, `springdoc.api-docs.path=/v3/api-docs`).
- Consistent JSON error format for every error (4xx/5xx, validation, auth, state errors):
  ```json
  {
    "code": "STRING_CODE",
    "message": "Human readable explanation",
    "details": {},
    "timestamp": "2026-12-22T13:30:00Z"
  }
  ```

## 2. Environment Variables
- `PORT` (default `8080`)
- `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`
- `REDIS_HOST` (default `localhost`), `REDIS_PORT` (default `6379`) or `REDIS_URL`
- `JWT_SECRET` (min 32 bytes; fallback only in `local`/`test` profiles)
- `EVAL_HOOKS_ENABLED` (`true` on eval deployment; default `false`)
- `WEBHOOK_SECRET` (must be `whsec_aiopen_r2_test` on eval deployment)
- `LLM_API_KEY` (optional; enables real tool-calling LLM in `/api/support/ask`), `LLM_BASE_URL`, `LLM_MODEL`
- `DISPATCH_OFFER_TIMEOUT_SECONDS` (default `30`)
- `RIDER_OFFLINE_SECONDS` (default `60`)
- `DISPATCH_INITIAL_RADIUS_KM` (default `5.0`)
- `DISPATCH_MAX_RADIUS_KM` (default `15.0`)

## 3. PostgreSQL Schema (Flyway `V1__init.sql`)
- `users`: `id UUID PK`, `email TEXT UNIQUE`, `password_hash TEXT`, `role TEXT NOT NULL CHECK (role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN'))`, `display_name TEXT`, `created_at TIMESTAMPTZ NOT NULL`
- `restaurants`: `id UUID PK`, `owner_user_id UUID NOT NULL REFERENCES users(id)`, `name TEXT NOT NULL`, `lat DOUBLE PRECISION NOT NULL`, `lng DOUBLE PRECISION NOT NULL`, `created_at TIMESTAMPTZ NOT NULL`
- `riders`: `id UUID PK`, `user_id UUID NOT NULL UNIQUE REFERENCES users(id)`, `capacity INT NOT NULL DEFAULT 2 CHECK (capacity >= 1)`, `active_order_count INT NOT NULL DEFAULT 0 CHECK (active_order_count >= 0 AND active_order_count <= capacity)`, `online BOOLEAN NOT NULL DEFAULT TRUE`, `last_lat DOUBLE PRECISION`, `last_lng DOUBLE PRECISION`, `last_seen_at TIMESTAMPTZ`, `created_at TIMESTAMPTZ NOT NULL`
- `orders`: `id UUID PK`, `customer_id UUID NOT NULL REFERENCES users(id)`, `restaurant_id UUID NOT NULL REFERENCES restaurants(id)`, `assigned_rider_id UUID REFERENCES riders(id)`, `idempotency_key TEXT NOT NULL`, `status TEXT NOT NULL CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED'))`, `payment_status TEXT NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING','PAID'))`, `total NUMERIC(12,2) NOT NULL CHECK (total > 0)`, `surge_multiplier NUMERIC(4,2) NOT NULL DEFAULT 1.00`, `pickup_lat DOUBLE PRECISION NOT NULL`, `pickup_lng DOUBLE PRECISION NOT NULL`, `dropoff_lat DOUBLE PRECISION NOT NULL`, `dropoff_lng DOUBLE PRECISION NOT NULL`, `items_json JSONB NOT NULL DEFAULT '[]'::jsonb`, `delay_reason TEXT`, `cancellation_reason TEXT`, `placed_at TIMESTAMPTZ NOT NULL`, `accepted_at TIMESTAMPTZ`, `ready_at TIMESTAMPTZ`, `picked_up_at TIMESTAMPTZ`, `delivered_at TIMESTAMPTZ`, `cancelled_at TIMESTAMPTZ`, `updated_at TIMESTAMPTZ NOT NULL`, `UNIQUE (customer_id, idempotency_key)`
- `order_status_events`: `id UUID PK`, `order_id UUID NOT NULL REFERENCES orders(id)`, `from_status TEXT`, `to_status TEXT NOT NULL`, `actor_user_id UUID`, `actor_role TEXT`, `note TEXT`, `created_at TIMESTAMPTZ NOT NULL`
- `dispatch_offers`: `id UUID PK`, `order_id UUID NOT NULL REFERENCES orders(id)`, `rider_id UUID NOT NULL REFERENCES riders(id)`, `status TEXT NOT NULL CHECK (status IN ('PENDING','ACCEPTED','REJECTED','EXPIRED','CANCELLED'))`, `distance_km DOUBLE PRECISION`, `batched BOOLEAN NOT NULL DEFAULT FALSE`, `created_at TIMESTAMPTZ NOT NULL`, `expires_at TIMESTAMPTZ NOT NULL`, `responded_at TIMESTAMPTZ`
  - Partial unique index: `CREATE UNIQUE INDEX uq_dispatch_one_pending_per_order ON dispatch_offers (order_id) WHERE status = 'PENDING';`
  - Partial unique index: `CREATE UNIQUE INDEX uq_dispatch_one_accepted_per_order ON dispatch_offers (order_id) WHERE status = 'ACCEPTED';`
- `processed_webhooks`: `event_id TEXT PRIMARY KEY`, `event_type TEXT NOT NULL`, `order_id UUID`, `payload_hash TEXT NOT NULL`, `processed_at TIMESTAMPTZ NOT NULL`
- `ops_delay_classifications`: `id UUID PK`, `order_id UUID NOT NULL REFERENCES orders(id)`, `reason_code TEXT NOT NULL`, `explanation TEXT NOT NULL`, `classified_at TIMESTAMPTZ NOT NULL`
- Indexes: `orders(status)`, `orders(customer_id)`, `orders(assigned_rider_id)`, `dispatch_offers(rider_id, status)`, `dispatch_offers(status, expires_at)`.

## 4. Redis Key Layout
- `riders:geo` — Redis GEO set (`lng`, `lat`, `riderId`).
- `riders:last_seen` — ZSET (`score = epochMs`, `member = riderId`).
- `rider:loc:{riderId}` — Hash (`lat`, `lng`, `ts`).
- `rider:active_orders:{riderId}` — SET of currently assigned `orderId` strings.
- `dispatch:stream` — Redis Stream of jobs (`orderId`, `enqueuedAt`, `attempt`). Consumer group `dispatch-workers`.
- `dispatch:offer_deadlines` — ZSET (`score = expiresAtEpochMs`, `member = offerId`).
- `dispatch:excluded:{orderId}` — SET of `riderId` strings that already timed out or rejected this order (TTL 30m).
- `order:track:{orderId}` — Redis Pub/Sub channel emitting JSON SSE payloads (`status`, `location`, `eta_seconds`, `rider_id`, `lat`, `lng`, `ts`).
- `rl:{key}` — Rate limiting token/window counters (Redis-backed).

## 5. Exact API Contract & Test Hooks

### Auth & Roles (`M1`)
- `POST /api/auth/register` & `POST /api/auth/login` returning `{token, user: {id, email, role}}`.
- JWT claims: `sub` (userId), `role`, `actorId` (restaurantId/riderId/userId).
- `GET /docs` and `/v3/api-docs` and `/actuator/health` are public.
- Rate limit applies globally via Redis **EXCEPT** `/api/eval/**`, `/docs/**`, `/actuator/**`, and generous headroom for `POST /api/riders/:id/location` (e.g., 10 req/s per rider). Return `429` with `Retry-After`.

### Eval Hook (Exact Contract)
- `POST /api/eval/actors` (enabled ONLY when `EVAL_HOOKS_ENABLED=true`, else `404`). Public when enabled so test harness can bootstrap.
- Request: `{"riders": n, "restaurants": n, "customers": n, "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2}`
- Behavior: Creates users + entities inside Postgres with random small offsets around `near` (within ~0.5–1.5 km). Immediately seeds each created rider into Redis `riders:geo`, `riders:last_seen`, and `rider:loc:{riderId}` so they are online immediately.
- Response (exact keys):
  ```json
  {
    "riders": [{"id": "<uuid>", "token": "<jwt>", "capacity": 2}],
    "restaurants": [{"id": "<uuid>", "token": "<jwt>"}],
    "customers": [{"id": "<uuid>", "token": "<jwt>"}]
  }
  ```

### Orders & State Machine (`M2`)
- Every order JSON MUST include `id`, `status`, `total` (plus `payment_status`, `customer_id`, `restaurant_id`, `assigned_rider_id`, `surge_multiplier`, `eta_seconds`, timestamps).
- `POST /api/orders` (role `CUSTOMER` or `ADMIN`):
  - Requires header `Idempotency-Key` (reject missing/blank with `400`).
  - Body accepts `restaurant_id` (required), optional `items` array, optional `total` (positive decimal; computed from items if omitted), optional `dropoff_lat`/`dropoff_lng` (default near restaurant if omitted).
  - **Idempotency rule:** Insert inside a transaction; catch `DataIntegrityViolationException` **OUTSIDE** the `@Transactional` method (via a non-transactional facade calling a transactional creator, or `INSERT ... ON CONFLICT DO NOTHING`) and fetch + return the original existing order with `200`/`201` (same `id`, never `500`).
  - Initial state: `status = PLACED`, `payment_status = PENDING`.
- `GET /api/orders/:id`:
  - Accessible to owning customer, owning restaurant, assigned rider, or `ADMIN` (403 otherwise).
  - Includes computed `eta_seconds`.
- `POST /api/orders/:id/status`:
  - Body: `{"status": "ACCEPTED" | "READY" | "PICKED_UP" | "DELIVERED" | "CANCELLED", "reason": "optional"}`.
  - Legal transitions:
    - `PLACED -> ACCEPTED`: requires `RESTAURANT` (owner) or `ADMIN` **AND** `payment_status == 'PAID'` (else `409 Conflict`, code `PAYMENT_REQUIRED`).
    - `ACCEPTED -> READY`: requires `RESTAURANT` (owner) or `ADMIN`. **After DB commit (`TransactionSynchronization.afterCommit`)**, publish job to Redis Stream `dispatch:stream`.
    - `READY -> PICKED_UP`: requires assigned `RIDER` or `ADMIN`. Publish SSE status update.
    - `PICKED_UP -> DELIVERED`: requires assigned `RIDER` or `ADMIN`. Atomically decrement `rider.active_order_count` (never below 0), remove `orderId` from `rider:active_orders:{riderId}`, publish SSE update.
    - Cancellation rules: `CUSTOMER` may cancel in `PLACED`/`ACCEPTED`; `RESTAURANT` may cancel in `PLACED`/`ACCEPTED`/`READY`; `ADMIN` may cancel any non-terminal order. If a rider was assigned, atomically decrement `active_order_count` and remove from Redis set; cancel any `PENDING` offer.
    - Any other transition returns `409 Conflict` (code `INVALID_STATUS_TRANSITION`).

### Payment Webhook (`M6` — Exact Contract)
- `POST /api/payments/webhook` (public, authenticated purely by HMAC signature).
- **Read raw request bytes FIRST** before JSON parsing.
- Header: `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`.
- Verify timestamp skew `|now - t| <= 300` seconds and constant-time match (`MessageDigest.isEqual`) against `WEBHOOK_SECRET`. Forged/missing/stale signature returns `401 Unauthorized`.
- Parse JSON body: `{"id": "...", "type": "payment.succeeded", "data": {"order_id": "...", "amount": ...}}`.
- Replay protection: Insert `id` into `processed_webhooks` (`event_id PK`). Duplicate `id` returns **`409 Conflict`** (code `WEBHOOK_REPLAY`) with zero side effects.
- For `payment.succeeded`: verify order exists (`404` otherwise), compare `amount` numerically via `BigDecimal.compareTo` if provided (`400` on mismatch), mark `payment_status = 'PAID'`, and record `order_status_events` entry.

### Rider Locations (`M3`)
- `POST /api/riders/:id/location` (role `RIDER` matching `:id`, or `ADMIN`).
- Body: `{"lat": double, "lng": double}` (validate `-90..90` and `-180..180`).
- **Write path goes strictly to Redis** (no per-ping Postgres write):
  - `GEOADD riders:geo lng lat riderId`
  - `ZADD riders:last_seen nowEpochMs riderId`
  - `HSET rider:loc:{riderId} lat lng ts`
- Check `rider:active_orders:{riderId}`. For each active order, recalculate ETA and publish `location` event to Redis Pub/Sub `order:track:{orderId}`.
- Scheduled cleaner (every 5s): find stale members in `riders:last_seen` older than `RIDER_OFFLINE_SECONDS * 1000`, remove from `riders:geo` and `riders:last_seen`.

### Async Dispatch & Atomic Accept (`M4` + Batching + Surge Bonuses)
- **Worker:** Reads `dispatch:stream` using consumer group `dispatch-workers` (never dispatched inline in HTTP thread).
  - Load order; skip if not `READY` or `assigned_rider_id != null` or already has a `PENDING` offer.
  - Surge factor: compute `pending_ready / max(online_riders, 1)`; scale search radius (`initial -> max`) and set `surge_multiplier` if demand exceeds supply.
  - Query Redis `GEOSEARCH riders:geo` around `(pickup_lat, pickup_lng)`.
  - Filter out: riders not in `riders:last_seen` within 60s, riders in `dispatch:excluded:{orderId}`, riders at `active_order_count >= capacity`.
  - **2-Order Batching Bonus:** prefer a rider with `active_order_count == 1` whose existing active order's restaurant is within `0.5 km` AND whose dropoff bearing/distance is within `2.0 km` (lower effective score), else pick nearest free rider.
  - Insert `dispatch_offers` row with `status = 'PENDING'`, `expires_at = now + 30s` (partial unique index prevents duplicate pending offers).
  - `ZADD dispatch:offer_deadlines expiresAtEpochMs offerId`.
  - If no eligible riders exist right now, re-enqueue with short delayed retry (`2s`) via a retry ZSET or scheduled re-push.
- `GET /api/riders/:id/offers` (role `RIDER` matching `:id`, or `ADMIN`):
  - Query `dispatch_offers` where `rider_id = :id AND status = 'PENDING' AND expires_at > NOW()`.
  - Response (exact shape): `{"offers": [{"offer_id": "<uuid>", "order_id": "<uuid>"}]}`.
- `POST /api/riders/:id/offers/:offerId/accept` (role `RIDER` matching `:id`, or `ADMIN`):
  - Lock rows in **strict fixed order**: `orders` -> `riders` -> `dispatch_offers` using `SELECT ... FOR UPDATE`.
  - Verify `offer.rider_id == :id`, `offer.order_id == order.id`.
  - If `offer.status != 'PENDING'` return `409 Conflict`.
  - If `offer.expires_at <= now` (UTC server clock): mark `offer.status = 'EXPIRED'`, add `riderId` to `dispatch:excluded:{orderId}`, enqueue re-dispatch `afterCommit`, return `409 Conflict` (code `OFFER_EXPIRED`).
  - If `order.assigned_rider_id != null` or `order.status != 'READY'`: mark offer `CANCELLED`, return `409 Conflict`.
  - If `rider.active_order_count >= rider.capacity`: return `409 Conflict` (code `CAPACITY_EXCEEDED`).
  - Atomically set `offer.status = 'ACCEPTED'`, `offer.responded_at = now`, `order.assigned_rider_id = rider.id`, `rider.active_order_count = rider.active_order_count + 1`.
  - `afterCommit`: remove `offerId` from `dispatch:offer_deadlines`, `SADD rider:active_orders:{riderId} orderId`, publish SSE `status`/assignment event to `order:track:{orderId}`.
- **Timeout Sweeper (every 1s):** Pop expired IDs from `dispatch:offer_deadlines` (`score <= nowMs`). In a transaction lock the offer (`FOR UPDATE`); if still `PENDING` and `expires_at <= now`, flip to `EXPIRED`, add rider to `dispatch:excluded:{orderId}`, and enqueue order back onto `dispatch:stream` `afterCommit`.

### Live Tracking SSE (`M5`)
- `GET /api/orders/:id/track` (`text/event-stream`, role owner/assigned rider/ADMIN).
- Support JWT via `Authorization: Bearer <token>` (and optional `?token=` query param as fallback only if header absent, without logging tokens).
- Immediately emit an initial `snapshot` event with `{order_id, status, payment_status, rider_id, lat, lng, eta_seconds, ts}`.
- Subscribe to Redis Pub/Sub `order:track:{orderId}` and forward live updates (`location`, `status`) until terminal state or disconnect; send periodic heartbeat comments (`: ping`) every 15s so proxies never kill the stream.
- **ETA formula:** Haversine distance * `1.3` road factor / `25 km/h`.
  - `PLACED`/`ACCEPTED`/`READY`: if rider assigned, `rider->restaurant + restaurant->dropoff + 180s`; else `restaurant->dropoff + 300s`.
  - `PICKED_UP`: `rider->dropoff`.
  - `DELIVERED`/`CANCELLED`: `0`.

### AI Support (`M7`)
- `POST /api/support/ask` (authenticated; customer owns order or `ADMIN`).
- Body: `{"order_id": "<uuid>", "question": "..."}` (`order_id` optional if UUID appears in question text).
- Implement explicit internal tool methods:
  - `get_order_status(orderId)`
  - `get_dispatch_attempts(orderId)`
  - `get_live_eta(orderId)`
  - `classify_delay_reason(orderId)` (deterministic rules from real timestamps & offers: `PAYMENT_PENDING`, `KITCHEN_DELAY`, `NO_RIDERS_NEARBY`, `RIDER_OFFERS_TIMED_OUT`, `IN_TRANSIT_DELAY`, `ON_TIME`, persisted in `ops_delay_classifications`).
- If `LLM_API_KEY` is configured, run a tool-calling loop with the LLM strictly instructing it to answer ONLY from tool outputs and never invent status/ETA.
- If `LLM_API_KEY` is absent, still execute those exact tool functions and compose a grounded factual reply from their return values.
- Return: `{order_id, answer, status, eta_seconds, delay_reason, tools_called}`.
- Expose `GET /api/ops/delays` (role `ADMIN`) listing recent `ops_delay_classifications`.

## 6. Deliverables Required
- `docker-compose.yml` running `app`, `postgres`, `redis`.
- Multi-stage `Dockerfile` building the JAR with Maven.
- Integration tests (`G1`) including parallel dispatch races against real Postgres + Redis (Testcontainers or Compose).
- `scripts/simulate.py` (`G2`) creating 200 orders and 100 moving riders (pings every 5s), driving payment webhook -> ACCEPTED -> READY -> accept -> PICKED_UP -> DELIVERED, verifying zero double assignments and zero capacity violations.
- Clean `README.md` with architecture overview, walkthrough explanations (double assignment, post-timeout accept, location write scaling), curl examples, and `/docs` link.