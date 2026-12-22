CREATE TABLE users (
    id UUID PRIMARY KEY,
    email TEXT UNIQUE,
    password_hash TEXT,
    role TEXT NOT NULL CHECK (role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN')),
    display_name TEXT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE restaurants (
    id UUID PRIMARY KEY,
    owner_user_id UUID NOT NULL REFERENCES users(id),
    name TEXT NOT NULL,
    lat DOUBLE PRECISION NOT NULL,
    lng DOUBLE PRECISION NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE riders (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL UNIQUE REFERENCES users(id),
    capacity INT NOT NULL DEFAULT 2 CHECK (capacity >= 1),
    active_order_count INT NOT NULL DEFAULT 0 CHECK (active_order_count >= 0 AND active_order_count <= capacity),
    online BOOLEAN NOT NULL DEFAULT TRUE,
    last_lat DOUBLE PRECISION,
    last_lng DOUBLE PRECISION,
    last_seen_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE orders (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES users(id),
    restaurant_id UUID NOT NULL REFERENCES restaurants(id),
    assigned_rider_id UUID REFERENCES riders(id),
    idempotency_key TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
    payment_status TEXT NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING','PAID')),
    total NUMERIC(12,2) NOT NULL CHECK (total > 0),
    surge_multiplier NUMERIC(4,2) NOT NULL DEFAULT 1.00,
    pickup_lat DOUBLE PRECISION NOT NULL,
    pickup_lng DOUBLE PRECISION NOT NULL,
    dropoff_lat DOUBLE PRECISION NOT NULL,
    dropoff_lng DOUBLE PRECISION NOT NULL,
    items_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    delay_reason TEXT,
    cancellation_reason TEXT,
    placed_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    ready_at TIMESTAMPTZ,
    picked_up_at TIMESTAMPTZ,
    delivered_at TIMESTAMPTZ,
    cancelled_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (customer_id, idempotency_key)
);

CREATE TABLE order_status_events (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    from_status TEXT,
    to_status TEXT NOT NULL,
    actor_user_id UUID,
    actor_role TEXT,
    note TEXT,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE dispatch_offers (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    rider_id UUID NOT NULL REFERENCES riders(id),
    status TEXT NOT NULL CHECK (status IN ('PENDING','ACCEPTED','REJECTED','EXPIRED','CANCELLED')),
    distance_km DOUBLE PRECISION,
    batched BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    responded_at TIMESTAMPTZ
);

CREATE TABLE processed_webhooks (
    event_id TEXT PRIMARY KEY,
    event_type TEXT NOT NULL,
    order_id UUID,
    payload_hash TEXT NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE ops_delay_classifications (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id),
    reason_code TEXT NOT NULL,
    explanation TEXT NOT NULL,
    classified_at TIMESTAMPTZ NOT NULL
);

CREATE UNIQUE INDEX uq_dispatch_one_pending_per_order ON dispatch_offers (order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX uq_dispatch_one_accepted_per_order ON dispatch_offers (order_id) WHERE status = 'ACCEPTED';
CREATE INDEX idx_orders_status ON orders (status);
CREATE INDEX idx_orders_customer ON orders (customer_id);
CREATE INDEX idx_orders_rider ON orders (assigned_rider_id);
CREATE INDEX idx_offers_rider_status ON dispatch_offers (rider_id, status);
CREATE INDEX idx_offers_deadlines ON dispatch_offers (status, expires_at);
