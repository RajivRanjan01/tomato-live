# Tomato Live · Phase 2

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

READY enqueues a Redis stream entry after commit. Dispatch workers and the live tracking endpoint belong to later phases.
