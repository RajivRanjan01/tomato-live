# Tomato Live · Phase 4

Start the local stack with `docker compose up --build`. Open [Swagger UI](http://localhost:8080/docs) or [health](http://localhost:8080/actuator/health). Set `EVAL_HOOKS_ENABLED=true` before starting Compose to expose public actor creation in a trusted test environment.

Run `./mvnw test` with JDK 21 and Docker running. Testcontainers starts isolated PostgreSQL and Redis instances. On Windows use `.\mvnw.cmd test`.

For a host JVM, run `docker compose up -d postgres redis` and `./mvnw spring-boot:run -Dspring-boot.run.profiles=local`. The local and test profiles generate a temporary signing key when `JWT_SECRET` is absent. Other profiles require a secret of at least 32 bytes. Tokens expire after 24 hours.

```sh
curl http://localhost:8080/api/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"chef@example.org","password":"example-password","role":"RESTAURANT","display_name":"Kitchen","lat":12.9716,"lng":77.5946}'

curl http://localhost:8080/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"chef@example.org","password":"example-password"}'

curl http://localhost:8080/api/eval/actors -H 'Content-Type: application/json' \
  -d '{"riders":3,"restaurants":1,"customers":2,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}'
```

Registration defaults to CUSTOMER. RESTAURANT and RIDER registrations create linked actors. Omitted restaurant coordinates default to zero. ADMIN accounts must be provisioned separately with a Spring Security encoded password. Eval accounts only support token authentication.

Redis limits requests to 100 per second per client IP, with a separate 10 per second per rider location budget. Eval, docs and actuator routes are exempt.

## Orders and payments

Set `WEBHOOK_SECRET` before starting the app. With eval hooks enabled, an empty secret defaults to the published eval key `whsec_aiopen_r2_test`. With eval hooks disabled, an empty secret disables signature acceptance.

Use the customer token and restaurant ID returned by the eval hook.

```sh
curl http://localhost:8080/api/orders \
  -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  -H 'Idempotency-Key: checkout-001' -H 'Content-Type: application/json' \
  -d "{\"restaurant_id\":\"$RESTAURANT_ID\",\"items\":[{\"price\":6.25,\"quantity\":2}]}"

curl "http://localhost:8080/api/orders/$ORDER_ID" -H "Authorization: Bearer $CUSTOMER_TOKEN"
```

Each customer can reuse a checkout key to retrieve the original order. Supply a positive total or use item prices (`price` or `unit_price`) and positive integer quantities (`quantity` or `qty`, default 1). Omitted dropoff coordinates default to a point about 560 metres from pickup. ETA uses the pickup position when a rider location is unavailable.

Send a signed `payment.succeeded` event to `POST /api/payments/webhook` before accepting the order. Sign the Unix timestamp in seconds, a period and the unchanged request bytes using HMAC-SHA256. Send the signature as `X-Signature: t=<timestamp>,v1=<hex>`. Each successful event consumes its ID once.

```sh
curl "http://localhost:8080/api/orders/$ORDER_ID/status" \
  -H "Authorization: Bearer $RESTAURANT_TOKEN" -H 'Content-Type: application/json' \
  -d '{"status":"ACCEPTED"}'
```

## Rider locations and dispatch

READY enqueues a job on `dispatch:stream` after commit. The `dispatch-workers` group searches Redis GEO within 5 km, expanding up to 15 km in proportion to unassigned READY orders per online rider. Compatible second orders take priority over a closer idle rider. Unmatched orders retry after two seconds.

Use the matching rider's ID and token for these requests.

```sh
curl "http://localhost:8080/api/riders/$RIDER_ID/location" \
  -H "Authorization: Bearer $RIDER_TOKEN" -H 'Content-Type: application/json' \
  -d '{"lat":12.9716,"lng":77.5946}'

curl "http://localhost:8080/api/riders/$RIDER_ID/offers" -H "Authorization: Bearer $RIDER_TOKEN"

curl -X POST "http://localhost:8080/api/riders/$RIDER_ID/offers/$OFFER_ID/accept" \
  -H "Authorization: Bearer $RIDER_TOKEN"
```

Acceptance locks the order, rider and offer in that order. The server checks expiry after locking, even if the one-second sweeper has not run yet. Expired offers exclude the rider for 30 minutes and requeue the order after commit. PostgreSQL enforces one accepted offer per order and bounds active assignments by rider capacity.

Location updates use only Redis. Active route coordinates are cached at assignment for ETA updates. The GEO index clamps latitude to the Redis limit of ±85.05112878°, while the location hash retains the submitted coordinates. Every five seconds a cleaner removes stale GEO and last-seen entries.

Configure `RIDER_OFFLINE_SECONDS` (60), `DISPATCH_OFFER_TIMEOUT_SECONDS` (30), `DISPATCH_INITIAL_RADIUS_KM` (5) and `DISPATCH_MAX_RADIUS_KM` (15) through the environment.

## Tracking and support

```sh
curl -N "http://localhost:8080/api/orders/$ORDER_ID/track" \
  -H "Authorization: Bearer $CUSTOMER_TOKEN" -H 'Accept: text/event-stream'

curl http://localhost:8080/api/support/ask \
  -H "Authorization: Bearer $CUSTOMER_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"order_id\":\"$ORDER_ID\",\"question\":\"When will my order arrive?\"}"

curl http://localhost:8080/api/ops/delays -H "Authorization: Bearer $ADMIN_TOKEN"
```

The customer, restaurant owner, assigned rider or an admin can track an order. The stream sends a snapshot, then status and location updates with ETA. It sends a comment every 15 seconds and ends on delivery or cancellation. Clients without header support can use the tracking route's `token` query parameter. Keep query strings out of proxy logs.

Customers can ask about their own orders. Admins can ask about any order and view the latest 100 classifications. If the request omits `order_id`, include the order UUID in the question.

Support reads the order, dispatch attempts and live ETA, then records one classification per request. The kitchen threshold is 15 minutes since placement or acceptance in the respective state. The in-transit threshold is 30 minutes since pickup. For unassigned READY orders, expired offers indicate a timeout. Without an active or expired offer, the service reports no nearby riders as an inference from dispatch history.

With `LLM_API_KEY` configured, the app sends the question, authorized order ID and tool results to an OpenAI-compatible Chat Completions endpoint. Set `LLM_BASE_URL` (default `https://api.openai.com/v1`) and `LLM_MODEL` (default `gpt-4o-mini`) to select the provider and model. The model calls scoped tools and prioritizes answer sections. The server renders the facts. Without a key or on provider failure, the same tools run locally in a fixed order.
