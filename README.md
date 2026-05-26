# Payment Service

Production-grade payment microservice built with Java 21 + Spring Boot 3.5.

## Architecture

```
┌──────────────────────────────────────────────────────────────────────┐
│                          Payment Service                             │
│                                                                      │
│  ┌────────────┐   ┌──────────────┐   ┌──────────────────────────┐   │
│  │ Controller │──▶│   Service    │──▶│  PaymentRepository       │   │
│  │            │   │              │   │  (PostgreSQL / JPA)       │   │
│  │ /payments  │   │  State       │   └──────────────────────────┘   │
│  │ /payments  │   │  Machine     │                                   │
│  │  /{id}     │   │              │   ┌──────────────────────────┐   │
│  │ /{id}      │   │  Retry +     │──▶│  IdempotencyService      │   │
│  │ /refund    │   │  Backoff     │   │  Redis (L1 cache)         │   │
│  └────────────┘   │              │   │  PostgreSQL (L2)          │   │
│        │          │  Idempotency │   │  PK-claim serialisation  │   │
│   MdcFilter       │  (claim+     │   └──────────┬───────────────┘   │
│  (tracing, logs)  │   complete)  │              │                    │
│                   │              │   ┌──────────▼───────────────┐   │
│                   └──────────────┘──▶│  payment_outbox table    │   │
│                                      │  (same DB transaction)    │   │
│                                      └──────────┬───────────────┘   │
│                                                 │                    │
│                                      ┌──────────▼───────────────┐   │
│                                      │  OutboxRelay (scheduled) │   │
│                                      │  polls → KafkaTemplate   │   │
│                                      │  payment.created          │   │
│                                      │  payment.authorized       │   │
│                                      │  payment.captured         │   │
│                                      │  payment.failed           │   │
│                                      │  payment.refunded         │   │
│                                      └──────────────────────────┘   │
└──────────────────────────────────────────────────────────────────────┘
```

The application uses the **outbox pattern** for reliable Kafka event delivery.
Payment lifecycle events are written to `payment_outbox` within the same DB
transaction as the payment itself, eliminating the dual-write problem.
A scheduled `OutboxRelay` polls unpublished records and forwards them to Kafka.

---

## Key Design Decisions

### Idempotency — Two-Layer Cache with PK Serialisation

- **L1 (Redis)**: Sub-millisecond lookups with TTL-based expiry. Fast path for ~99% of duplicate requests.
- **L2 (PostgreSQL)**: Source of truth. Survives Redis restart/eviction. Repopulates Redis on miss.
- **Conflict detection**: SHA-256 hash of the raw request body. Same key + different body → HTTP 409.
- **TTL**: 24 hours (configurable). Matches typical payment processor retry windows.
- **TOCTOU protection**: Concurrent requests with the same idempotency key are serialised via the
  PostgreSQL primary key constraint. The `claimOrGet` method uses `@Transactional(REQUIRES_NEW)`
  to atomically insert a claim record. Only one request wins; duplicates fetch the cached result.

### State Machine

Enforced at the domain object level (not just DB constraints). Invalid transitions throw
`InvalidStateTransitionException` (HTTP 422) — never silently ignored.

```
CREATED ──► AUTHORIZED ──► CAPTURED ──► REFUNDED
   │              │
   └──────────────┴──────────────────► FAILED
```

### Gateway Failure Handling

If the payment gateway call fails (all retries exhausted), the payment transitions to
`FAILED` with the error reason persisted, a `payment.failed` event is enqueued, and
the idempotency record is completed with the failed response. The HTTP response
returns the payment in `FAILED` state — nothing is silently rolled back.

### Retry — Full Jitter Exponential Backoff

Uses the [AWS Full Jitter](https://aws.amazon.com/blogs/architecture/exponential-backoff-and-jitter/) algorithm:
```
delay = random(0, min(cap, base × multiplier^(attempt-1)))
```
This distributes retries uniformly across the backoff window, preventing thundering-herd retry storms.

- **Max attempts**: 3
- **Base delay**: 100ms  
- **Max delay**: 2s
- **`NonRetryableException`**: business-rule errors propagate immediately without retry.

### Concurrency

- **Optimistic locking** (`@Version`) on `Payment` — detects concurrent modifications without row locks.
- **Pessimistic locking** (`SELECT ... FOR UPDATE`) during refund — prevents double-refund race conditions.
- **Idempotency PK serialisation** — prevents duplicate payment creation under concurrent requests.

### Outbox Pattern (Reliable Kafka Delivery)

Events are never sent directly to Kafka from the HTTP request path. Instead:

1. `KafkaPublisher` writes an `OutboxRecord` to the `payment_outbox` table within the
   same `@Transactional` as the payment mutation.
2. `OutboxRelay` (a `@Scheduled` component running every 2 seconds) polls unpublished
   records, deserialises the event, and sends it via `KafkaTemplate`.
3. On success, the record is marked `published_at = NOW()`. On failure, `retry_count`
   is incremented and `last_error` is recorded.

This guarantees at-least-once delivery and prevents phantom events on transaction rollback.

### Kafka

- **Partition key = paymentId** — guarantees event ordering per payment across producers.
- **Idempotent producer** — `enable.idempotence=true` prevents broker-level duplicates.
- **Topics**: `payment.created`, `payment.authorized`, `payment.captured`, `payment.failed`,
  `payment.refunded` — each with 6 partitions. A dead-letter topic `payment.events.DLT`
  is defined for events that exhaust all retries.
- **5 topics** × **6 partitions** = 30 partitions total — tune for your broker count.

### Observability

| Signal | Implementation | Endpoint |
|--------|---------------|----------|
| Structured logs | SLF4J + MDC + pattern (traceId, spanId, paymentId, idempotencyKey) | stdout |
| Distributed traces | Micrometer Tracing (Brave) + Zipkin | `localhost:9411` |
| Metrics | Micrometer + Prometheus | `/actuator/prometheus` |
| Health | Spring Actuator (db, redis, kafka, disk) | `/actuator/health` |

MDC fields on every log line: `requestId`, `paymentId`, `idempotencyKey`, `traceId`, `spanId`.

---

## Quick Start

```bash
# Start all infrastructure + the service
docker compose up -d

# Verify health
curl http://localhost:8080/actuator/health
```

### UIs

| Service | URL |
|---------|-----|
| Kafka UI | http://localhost:8090 |
| Zipkin | http://localhost:9411 |
| Prometheus | http://localhost:9090 |
| Grafana | http://localhost:3000 (admin/admin) |

---

## API Reference

### Create Payment

```http
POST /payments
Idempotency-Key: <uuid>
Content-Type: application/json

{
  "merchantId": "mer_001",
  "currency": "USD",
  "amount": 99.99,
  "customerId": "cus_abc",
  "description": "Order #1234",
  "metadata": { "orderId": "ord_5678" }
}
```

**Response 201**
```json
{
  "id": "550e8400-e29b-41d4-a716-446655440000",
  "externalId": "ext-123",
  "status": "CAPTURED",
  "amount": 99.99,
  "currency": "USD",
  "merchantId": "mer_001",
  "createdAt": "2025-05-16T10:00:00Z",
  "authorizedAt": "2025-05-16T10:00:00Z",
  "capturedAt": "2025-05-16T10:00:00Z"
}
```

### Get Payment

```http
GET /payments/{id}
```

### Refund Payment

```http
POST /payments/{id}/refund
Idempotency-Key: <uuid>
Content-Type: application/json

{
  "amount": 50.00,
  "reason": "Customer requested partial refund"
}
```

Omit `amount` for a full refund.

---

## Error Codes

| HTTP | Code | Meaning |
|------|------|---------|
| 400 | `VALIDATION_ERROR` | Request body failed validation |
| 400 | `MISSING_HEADER` | `Idempotency-Key` header absent |
| 404 | `PAYMENT_NOT_FOUND` | Payment ID does not exist |
| 409 | `IDEMPOTENCY_CONFLICT` | Same key, different request body |
| 422 | `INVALID_STATE_TRANSITION` | e.g. refunding a FAILED payment |
| 500 | `INTERNAL_ERROR` | Unexpected server error |

All error responses include `traceId` for correlation with Zipkin.

---

## Configuration Reference

```yaml
payment:
  idempotency:
    ttl-hours: 24                # How long to cache responses
  retry:
    max-attempts: 3
    initial-delay-ms: 100
    max-delay-ms: 2000
    multiplier: 2.0
  outbox:
    poll-interval-ms: 2000       # How often OutboxRelay polls for unpublished events
```

---

## Running Tests

```bash
mvn test
```

Tests use Mockito for unit tests (JUnit 5 + AssertJ). Testcontainers for PostgreSQL,
Redis, and Kafka are declared in `pom.xml` test scope for integration tests.

---

## Production Checklist

- [x] Implement outbox pattern relay worker to guarantee Kafka delivery
- [x] Lock idempotency serialisation (PK claim with REQUIRES_NEW)
- [x] Handle gateway failure without silent rollback (FAILED state + event)
- [ ] Replace gateway stub in `PaymentService#authorizePayment` with real provider SDK
- [ ] Add mutual TLS between service and PostgreSQL / Redis
- [ ] Configure Redis AUTH and TLS
- [ ] Tune Kafka `min.insync.replicas` for multi-broker clusters
- [ ] Wire Grafana dashboard to Prometheus datasource
- [ ] Set `management.tracing.sampling.probability: 0.1` for production sampling rate
- [ ] Enable Flyway baseline and locking for multi-instance deployments
- [ ] Add circuit breaker (Resilience4j) around gateway calls
- [ ] Add rate limiting on POST endpoints
- [ ] Add integration tests with Testcontainers
- [ ] Add webhook endpoint for async gateway callbacks
- [ ] Add payment listing endpoint (paginated, filterable)
- [ ] Add payment cancellation endpoint (for CREATED payments)
- [ ] Move secrets to environment variables / Vault (remove from application.yml)
