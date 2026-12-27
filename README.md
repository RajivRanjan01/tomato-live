<div align="center">

# 🍅 Tomato Live

**Food delivery API with real-time rider dispatch, live tracking and order support**

### [Open the live API ↗](https://tomato-live-production-571f3124.up.railway.app/)

[Swagger UI](https://tomato-live-production-571f3124.up.railway.app/docs) · [OpenAPI JSON](https://tomato-live-production-571f3124.up.railway.app/v3/api-docs) · [Service health](https://tomato-live-production-571f3124.up.railway.app/actuator/health)

**Java 21** · **Spring Boot 3** · **PostgreSQL** · **Redis** · **Docker**

</div>

## Try it live

Open [https://tomato-live-production-571f3124.up.railway.app/](https://tomato-live-production-571f3124.up.railway.app/). The homepage redirects to Swagger UI without a login. Protected operations still require a bearer token.

1. Check [service health](https://tomato-live-production-571f3124.up.railway.app/actuator/health) for `{"status":"UP"}`.
2. In Swagger, expand `POST /api/eval/actors` and select **Try it out**. Use the [walkthrough](#api-walkthrough) for a sample request.
3. Use the returned customer token to create an order. Follow its progress through [server-sent events](#sse-protocol).

> [!NOTE]
> The evaluation deployment allows public test actor creation. Use synthetic data only and keep returned tokens private.

Swagger uses the relative OpenAPI server URL `/`. Requests inherit HTTPS from Railway and HTTP from localhost. In Chrome Incognito, we verified that **Try it out** sent `POST /api/eval/actors` over HTTPS without a login.

## Verification

| Check | Result | Revision |
| --- | --- | --- |
| Maven test suite | **29 passed**, 0 failed or skipped | [`fad49a7`](https://github.com/RajivRanjan01/tomato-live/commit/fad49a7) |
| Chrome Incognito | Swagger **Try it out** returned HTTP 200 over HTTPS | [`fad49a7`](https://github.com/RajivRanjan01/tomato-live/commit/fad49a7) |
| [Railway simulation](#verified-railway-simulation) | **300/300 delivered** in 155.23 seconds with 100 riders | [`fad49a7`](https://github.com/RajivRanjan01/tomato-live/commit/fad49a7) |

## Architecture

```mermaid
flowchart TD
    Clients[Customers, restaurants, riders and admins] -->|HTTP + JWT| API[Spring Boot API]
    Payment[Payment provider] -->|Signed webhook| API
    API -->|Orders, assignments and audit history| DB[(PostgreSQL)]
    API -->|Rider locations and dispatch jobs| Cache[(Redis)]
    Cache -->|Ready orders| Worker[Dispatch worker]
    Worker -->|Rider offers| DB
    Cache -->|Tracking updates| API
    API -->|Live status and ETA over SSE| Clients
```

The API, dispatch worker and scheduled cleanup tasks run in one Spring Boot application. [Dispatch rules](#how-dispatch-stays-consistent) cover simultaneous accepts, expired offers and rider capacity.

## Quickstart

With Docker Compose v2 running, start the local stack from the repository root.

```sh
docker compose up --build --wait
docker compose ps
curl http://127.0.0.1:8080/actuator/health
```

Open [Swagger UI](http://127.0.0.1:8080/docs) or [OpenAPI JSON](http://127.0.0.1:8080/v3/api-docs). Flyway initializes PostgreSQL automatically. Compose binds all host ports to loopback. Run `./mvnw test` with JDK 21 and Docker for isolated PostgreSQL and Redis integration tests. On Windows use `.\mvnw.cmd test`.

## Verified Railway simulation

The live HTTPS run on commit `fad49a7` delivered **300 of 300 orders in 155.23 seconds** with 100 riders. The simulator checked each delivered order against the rider who accepted it.

| Metric | Observed result |
| --- | ---: |
| Unique accepted assignments | 300 |
| Double assignments | 0 |
| Capacity violations | 0 |
| Assignment mismatches | 0 |
| Peak simultaneous orders per rider | 2 |
| Rider ping rounds | 30 |
| SSE snapshots (one per wave) | 2 |
| HTTP 429 responses | 0 |
| Unexpected errors | 0 |

After the run, the health endpoint reported `UP`. A separate tracking request received its first SSE snapshot in 0.69 seconds.

## Run the simulation locally

Use an isolated local deployment. Eval mode exposes public actor creation. Set these two variables in a local `.env` file before starting or recreating the app.

```dotenv
EVAL_HOOKS_ENABLED=true
WEBHOOK_SECRET=whsec_aiopen_r2_test
```

```sh
docker compose up --build --wait
python scripts/simulate.py --base-url http://127.0.0.1:8080 --orders 300 --riders 100
```

The simulator uses only the Python 3.9+ standard library. This command matches the verified run size. The defaults are 200 orders and 100 riders. Each run seeds fresh actors, pings riders every five seconds and sends paid orders through pickup and delivery. It checks a snapshot and terminal SSE event per wave, counts assignments and simultaneous rider loads, then verifies each delivery via GET. A failed check exits nonzero. Remove the eval settings and recreate the app before sharing the deployment. Stop with `docker compose down`. The named PostgreSQL volume persists.

The simulator sends local HTTP requests to IPv4 loopback when given `localhost`, matching Compose. Each wave uses at most the fleet's combined capacity. Riders accept offers as they poll. The simulator keeps polling for up to eight seconds after the first acceptance before moving that batch.

## Cloud deployment

Build the Dockerfile and run the image directly. The app listens on all interfaces on `PORT` (8080 by default). On Railway or Render use the platform's assigned port. On Fly match `internal_port` to `PORT`. Route the health check to `/actuator/health` and allow long-lived SSE responses without proxy buffering.

Use a managed PostgreSQL database with a JDBC URL and credentials, a Redis 7 endpoint, a stable random JWT secret and a webhook secret. Keep secrets in the host's environment settings. Leave the local profile off. Enable eval and its published signing secret only on an isolated grading deployment. Run the simulator against its HTTPS base URL with no `/api` suffix.

Live external model calls require `LLM_API_KEY`. The automated provider test uses a local HTTP mock. A successful support response alone does not establish provider connectivity because the app can serve the same facts locally.

## API walkthrough

```sh
API=http://127.0.0.1:8080/api
curl "$API/auth/register" -H 'Content-Type: application/json' \
  -d '{"email":"buyer@example.org","password":"example-password","role":"CUSTOMER"}'
curl "$API/eval/actors" -H 'Content-Type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}'
```

Use a returned customer token and restaurant ID below. Set `ORDER_ID` from the creation response.

```sh
curl "$API/orders" -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -H 'Idempotency-Key: checkout-001' -H 'Content-Type: application/json' \
  -d "{\"restaurant_id\":\"$RESTAURANT_ID\",\"total\":25}"
curl -N "$API/orders/$ORDER_ID/track" -H "Authorization: Bearer $CUSTOMER_TOKEN"
curl "$API/support/ask" -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -H 'Content-Type: application/json' -d "{\"order_id\":\"$ORDER_ID\",\"question\":\"When will it arrive?\"}"
```

Customer-scoped checkout keys make order retries idempotent. Acceptance requires a paid order. Sign the exact webhook bytes as HMAC-SHA256 over `<unix_seconds>.<raw_body>` and send `X-Signature: t=<unix_seconds>,v1=<hex>`. Event IDs are single-use and clock skew is limited to 300 seconds.

### How dispatch stays consistent

- **Double assignment.** READY publishes to `dispatch:stream` after commit. Workers prefer compatible batches. Acceptance locks the order, rider and offer in that order, checks availability, and updates assignment and load atomically. Partial unique indexes allow one pending and one accepted offer per order.
- **Late accepts.** The server checks expiry under lock even before the one-second sweeper runs. It commits EXPIRED, excludes that rider for 30 minutes, requeues after commit and returns `409 OFFER_EXPIRED`.
- **Location scaling.** Pings update Redis GEO, last-seen scores and location hashes atomically. Cached routes let the app recalculate Haversine ETA without PostgreSQL access. A five-second cleaner removes stale riders.
- **Limits.** Redis counts 100 requests per second per IP. POST location requests have a separate 10 per second per rider. Eval, docs, actuator and the exact payment webhook path are exempt. A throttle returns JSON with HTTP 429 and `Retry-After: 1`.

### SSE protocol

`GET /api/orders/{id}/track` returns `text/event-stream` for the customer, owning restaurant, assigned rider or admin. Prefer Bearer authentication. Tracking alone accepts `?token=` when the header is absent. Exclude query strings from proxy logs.

| Event | JSON data |
| --- | --- |
| `snapshot` | Immediate `order_id`, `status`, `payment_status`, `rider_id`, `lat`, `lng`, `eta_seconds`, `ts`. Unknown rider and coordinates are null. |
| `location` | Rider ID, order ID, coordinates, ETA and timestamp on each active rider ping |
| `status` | Order ID, status, rider ID, ETA and timestamp on status changes and assignment |

Each event ends with a blank line. `ts` is Unix milliseconds. A `: ping` comment arrives every 15 seconds. Delivery, cancellation or disconnect ends the stream. Reconnect for a fresh snapshot.

### Support

Customers can ask about their own orders. Admins can query any order and read the latest 100 classifications at `GET /api/ops/delays`. The four tools read status, offers and ETA, then persist a delay reason. Kitchen and transit thresholds are 15 and 30 minutes. With an LLM key, the configured provider receives the question, order ID and tool results. The server renders verified facts even when the provider is unavailable.

## Environment

| Variables | Defaults and behavior |
| --- | --- |
| `PORT` | 8080. Compose maps this host port to container port 8080. |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/tomato` on the host, service host `postgres` in Compose |
| `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | Both default to `tomato` for local use. Set before initializing the volume. |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_URL` | `localhost` (`redis` in Compose), 6379. A supplied URL takes precedence. |
| `POSTGRES_HOST_PORT`, `REDIS_HOST_PORT` | Compose only, 5432 and 6379 |
| `SPRING_PROFILES_ACTIVE`, `JWT_SECRET` | Compose uses `local`. A temporary signing key is allowed only in local/test. Otherwise supply at least 32 bytes. |
| `EVAL_HOOKS_ENABLED`, `WEBHOOK_SECRET` | false, unset. Eval defaults to `whsec_aiopen_r2_test`. Outside eval an unset secret rejects webhooks. |
| `LLM_API_KEY`, `LLM_BASE_URL`, `LLM_MODEL` | No key uses local tools. Provider defaults are `https://api.openai.com/v1` and `gpt-4o-mini`. |
| `DISPATCH_OFFER_TIMEOUT_SECONDS`, `RIDER_OFFLINE_SECONDS` | 30 and 60 |
| `DISPATCH_INITIAL_RADIUS_KM`, `DISPATCH_MAX_RADIUS_KM` | 5 and 15 |
