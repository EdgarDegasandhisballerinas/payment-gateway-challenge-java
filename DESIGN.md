# Design Notes and Assumptions

## 1. Scope and Tech Stack

- Spring Boot 3.1.5 / Java 17 / Gradle 8.2.1; application port `8090` (matching the Swagger URL in the README).
- Layers: `PaymentGatewayController` → `PaymentGatewayService` → `BankClient` (acquiring bank simulator) + `PaymentsRepository` (in-memory repository).
- Implements the two features required by the README: processing a payment and looking up a payment by id, plus optional idempotency-key support. No database, async processing, or bank retries were added beyond the requirements.
- Swagger UI: <http://localhost:8090/swagger-ui/index.html>
- **Packaging / hosting**: ships as an executable Spring Boot jar (`./gradlew bootJar`) and a two-stage Dockerfile; `docker-compose.yml` runs the app alongside the bank simulator with `BANK_API_URL` as the only externalised value.

### Component view

```mermaid
flowchart LR
    C["Merchant / Shopper"] --> F["TraceIdFilter<br/>(highest priority)"]
    F --> Ctrl["PaymentGatewayController"]
    Ctrl --> Svc["PaymentGatewayService"]
    Svc --> Idem["IdempotencyService<br/>(in-memory)"]
    Svc --> Bank["BankClient"]
    Svc --> Repo["PaymentsRepository<br/>(in-memory test double)"]
    Svc --> Met["PaymentMetrics"]
    Bank -->|"HTTP POST /payments"| Sim["Bank Simulator<br/>(Mountebank :8080)"]
    Ctrl -.->|"exceptions"| H["CommonExceptionHandler"]
    H -.->|"unified ErrorResponse"| C
    Met -->|"/actuator/prometheus"| Prom["Prometheus scrape"]
```

All collaborators are constructor-injected; the service is the only component that orchestrates bank, storage and metrics.

## 2. API Contract

### 2.1 Process a payment

`POST /payment`, with a JSON request body:

```json
{
  "card_number": "2222405343248877",
  "expiry_month": 12,
  "expiry_year": 2030,
  "currency": "GBP",
  "amount": 100,
  "cvv": "123"
}
```

Success (`200 OK`) response:

```json
{
  "id": "3f9141fd-72b6-46f0-a8a2-61a7c60dbac5",
  "status": "Authorized",
  "cardNumberLastFour": "8877",
  "expiryMonth": 12,
  "expiryYear": 2030,
  "currency": "GBP",
  "amount": 100
}
```

The HTTP status codes, `code` values, and response text for all scenarios are defined in the **authoritative table in Section 4**

Request flow (the happy path and the two early exits):

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant Ctrl as Controller
    participant Svc as Service
    participant Idem as Idempotency
    participant Bank as BankClient
    participant Repo as Repository

    C->>Ctrl: POST /payment (+ Idempotency-Key)
    Ctrl->>Ctrl: @Valid + strict JSON binding
    alt invalid request
        Ctrl-->>C: 400 PAYMENT_REJECTED (bank not called)
    else valid
        Ctrl->>Svc: processPayment
        Svc->>Idem: startOrReplay(key, fingerprint)
        alt replay hit (same body)
            Idem-->>Svc: cached response
            Svc-->>C: 200 same id (bank not called)
        else conflict / in progress
            Idem-->>Svc: throw
            Svc-->>C: 409 IDEMPOTENCY_*
        else new request
            Svc->>Bank: authorize
            alt bank success
                Bank-->>Svc: authorized true/false
                Svc->>Repo: add(payment)
                Svc->>Idem: complete(key)
                Svc-->>C: 200 Authorized / Declined
            else bank failure
                Bank-->>Svc: Bank*Exception
                Svc->>Idem: fail(key)
                Svc-->>C: 503 / 502 / 500 per Section 4
            end
        end
    end
```

### 2.2 Query a payment

`GET /payment/{id}`, where the path parameter is a UUID. This is a read-only operation: it neither calls the bank nor writes to storage.

When the `id` exists, success (`200 OK`) response:

```json
{
  "id": "3f9141fd-72b6-46f0-a8a2-61a7c60dbac5",
  "status": "Authorized",
  "cardNumberLastFour": "8877",
  "expiryMonth": 12,
  "expiryYear": 2030,
  "currency": "GBP",
  "amount": 100
}
```

When the `id` does not exist (`404 Not Found`):

```json
{"message":"Payment not found","code":"PAYMENT_NOT_FOUND"}
```

When the `id` is not a valid UUID (`400 Bad Request`):

```json
{"message":"Invalid payment id","code":"INVALID_PAYMENT_ID"}
```

A 400 on GET is a path-parameter format error, not a payment rejection, so it carries no `status` field. See the **authoritative table in Section 4** for the unified description of status codes and `code` values; the blocks above only show the three response shapes.

The `status` field is typed as the `PaymentStatus` enum and serialized via `@JsonValue`. Its three values mean:

| Value | Meaning | Set when |
| --- | --- | --- |
| `Authorized` | Bank approved the payment | Bank returns 200 with `authorized=true` |
| `Declined` | Bank declined the payment | Bank returns 200 with `authorized=false` |
| `Rejected` | Gateway rejected the request locally | Validation, type check, or JSON parsing fails before the service is entered (HTTP 400) |

For the full HTTP status / `code` / `message` mapping see Section 4; for the bank-to-status mapping see Section 5.

### 2.3 Idempotency key (optional enhancement)

`POST /payment` may carry an `Idempotency-Key` request header:

- **No header**: behavior is unchanged; every request creates a new payment.
- **Same key + same body**: the first response is returned verbatim (same `id` and `status`); the bank is not called again and nothing is persisted twice.
- **Same key + different body**: a conflict error is returned (`IDEMPOTENCY_CONFLICT`, see Section 4).
- **Same key still in progress** (concurrent duplicate): also returns 409, but with `code` = `IDEMPOTENCY_IN_PROGRESS` (distinct from `IDEMPOTENCY_CONFLICT` used for other conflicts). Wait for processing to finish and **replay with the original key**; do not use a new key, because a new key creates another payment and causes a double charge.
- **Bank call failure**: the key is not deleted; it is marked `FAILED` with the failure reason retained. A later request with the same key also returns a conflict error and does not call the bank again. This avoids duplicate authorization when the bank actually accepted the payment but the response was lost and the merchant retries with the same key; the merchant must explicitly retry with a new key. Validation failures happen before the service and do not register a key, so they are not subject to this rule. In production, bank-side idempotency keys and a reconciliation job should also be introduced to converge pending records with lost responses to a definite state and to permit safe replay with the original key.

The request-body fingerprint is SHA-256 over a normalized concatenation of five business fields (card number, expiry month, expiry year, currency, amount). Only the hash is stored, never the raw card number or CVV. **CVV is excluded from the fingerprint**: it is PCI DSS sensitive authentication data.

Idempotency state machine:

```mermaid
stateDiagram-v2
    [*] --> InProgress: putIfAbsent(key)
    InProgress --> Completed: complete(key, response)
    InProgress --> Failed: fail(key, reason)
    Completed --> [*]: same body replays 200
    Failed --> [*]: same key returns 409 (use a new key)
    note right of InProgress
        a concurrent duplicate
        returns 409 IN_PROGRESS
    end note
```

## 3. Validation Rules

| Field | Rule |
| --- | --- |
| `card_number` | Required, 14–19 digits, numeric only |
| `expiry_month` | Required, 1–12 |
| `expiry_year` | Required, 1–9999; combined with the month must not be earlier than the current month |
| `currency` | Required, length 3, only `GBP` / `USD` / `EUR` |
| `amount` | Required, integer (minor currency unit), negative values not allowed |
| `cvv` | Required, 3–4 digits |

Validation runs through `@Valid` before entering the service, so invalid requests never reach the bank. An error response looks like:

```json
{"message": "Invalid payment request: cardNumber: Card number must be 14-19 digits",
 "status": "Rejected", "code": "PAYMENT_REJECTED"}
```

JSON field types are strictly matched: `amount` / `expiry_month` / `expiry_year` must be JSON numbers (neither `"100"` nor `100.5` is accepted), and `card_number` / `cvv` / `currency` must be JSON strings. This is implemented by disabling Jackson scalar coercion and `ACCEPT_FLOAT_AS_INT` and forbidding number-to-string coercion. Type mismatches are handled as validation rejection (`PAYMENT_REJECTED`, see Section 4) and never enter the service.

## 4. Status Codes (Single Source of Truth)

This section is the **only authoritative table** for all HTTP status codes, `code` values, and response text. Other sections only reference it.

| Scenario | HTTP | `code` | `message` | Bank call / persistence | Caller guidance |
| --- | --- | --- | --- | --- | --- |
| Bank authorization approved / declined | 200 | — | No `message`; returns `PostPaymentResponse` with `status` = `Authorized` / `Declined` | Bank called, persisted | Decide by `status` |
| Replay with same key and same payload | 200 | — | First response returned verbatim (same `id` and `status`) | No bank call, no duplicate persistence | None |
| Field validation failure / type mismatch | 400 | `PAYMENT_REJECTED` | `Invalid payment request: <DTO property>: ...`, with `status=Rejected` | No bank call, no persistence | Fix the request and retry |
| Malformed JSON / missing required fields | 400 | `PAYMENT_REJECTED` | `Invalid payment request: malformed JSON or missing required fields`, with `status=Rejected` | No bank call, no persistence | Fix the request and retry |
| Non-UUID id in the GET path | 400 | `INVALID_PAYMENT_ID` | `Invalid payment id` | None (path parsing only) | Fix the id; do not retry the original request |
| No payment found for the id | 404 | `PAYMENT_NOT_FOUND` | `Payment not found` | None (in-memory lookup) | Confirm the id; do not retry |
| Same key with a different payload / previously failed | 409 | `IDEMPOTENCY_CONFLICT` | `Idempotency key already used with a different request` / `A request with the same Idempotency-Key previously failed; use a new key to retry` | No bank call, no persistence | Use a new key |
| Same key still in progress (concurrent duplicate) | 409 | `IDEMPOTENCY_IN_PROGRESS` | `A request with the same Idempotency-Key is already in progress` | No bank call, no persistence | Wait for completion and **replay with the original key**; do not use a new key (would double-charge) |
| Bank unreachable / no response (connection failure or read timeout) | 503 | `BANK_UNAVAILABLE` | `Bank service unavailable` | Bank called, not persisted | **Do not retry blindly**: a connection failure means the request never reached the bank (safe to retry), but a read timeout means the bank may already have authorized (reconcile first). The gateway does not distinguish the two; both map to 503. In this exercise the key is already `FAILED`, so retrying needs a new key — which is itself unsafe |
| Bank 5xx / empty body / 200 missing `authorized` / malformed JSON body | 502 | `BANK_RESPONSE_INVALID` | `Bank returned an invalid response` / `Bank returned a server error` / `Bank returned an unexpected error response` | Bank called, not persisted | Do not retry blindly; reconcile to confirm |
| Bank 4xx (gateway request rejected) | 500 | `BANK_REQUEST_INVALID` | `Bank rejected the gateway request` | Bank called, not persisted | **Do not retry**: gateway-side defect; the machine-readable code prevents callers from treating all 500s as retryable |
| Unexpected internal service exception | 500 | `INTERNAL_ERROR` | `Internal server error` | Depends on where the exception occurred | Do not retry blindly; notify the gateway owner |

How a bank call is classified (the decision tree behind the 503 / 502 / 500 split):

```mermaid
flowchart TD
    A["BankClient.authorize()"] --> B{"Response received?"}
    B -->|"No: connection failure / read timeout"| U["503 BANK_UNAVAILABLE<br/>(code does not distinguish the two)"]
    B -->|"Yes"| C{"HTTP status"}
    C -->|"4xx"| R["500 BANK_REQUEST_INVALID<br/>(our defect, not retryable)"]
    C -->|"5xx"| S["502 BANK_RESPONSE_INVALID"]
    C -->|"2xx"| D{"body.authorized present?"}
    D -->|"null / empty body / bad JSON"| S
    D -->|"true"| OK["Authorized"]
    D -->|"false"| DEC["Declined"]
```

Error mapping follows two dimensions: **responsibility and retryability**. 503 is used only for transport-level failures where **no bank response was received at all** (production overload / graceful shutdown could also use 503, but this project does not implement that). A no-response failure has two distinct cases with opposite retry semantics: a **connection failure / connect timeout** means the request never left the gateway, so a later retry is safe; a **read timeout** means the request did reach the bank, which may already have authorized while the response was lost, so a blind retry risks double-charging and the correct action is to query the bank by id or reconcile. `BankClient` currently does **not** distinguish them — both arrive as `RestClientException` and both map to `BANK_UNAVAILABLE` — so callers must treat 503 as "bank outcome unknown, do not blindly retry" rather than "safe to retry". A bank response that arrived but is untrustworthy (5xx / empty body / missing field / malformed JSON) maps to 502. A bank 4xx means we sent the wrong request and is a gateway defect, mapped to 500. An unexpected internal exception is also a code defect and uses 500 — it must not be squeezed into 503 just because "the service failed", since that would signal a false retryability to callers. Exception: the simulator's bank-side 5xx for card numbers ending in 0 maps to 502 rather than 503, because that failure is deterministically non-retryable and 502 avoids misleading merchants.

All error responses use a unified `ErrorResponse`: `message` is for humans, `code` for programs, and `status` appears only on 400 Rejected; Spring's default error body is never returned. Field names in validation messages use DTO property names (e.g. `cardNumber`) rather than the snake_case request fields.

An idempotency key is marked `FAILED` on failure rather than deleted; see Section 2.3 for the reason.

## 5. Bank Simulator Integration

- Address configured by `bank.api.url`, default `http://localhost:8080/payments`.
- The JSON sent to the bank uses `card_number`, `expiry_date` (zero-padded, e.g. `12/2030`), `currency`, `amount`, and `cvv`.
- The bank returns `authorized` and `authorization_code`; `authorized=true` maps to `Authorized`, otherwise to `Declined`. A missing `authorized` field (e.g. 200 `{}`) is treated as an invalid response and handled as `BANK_RESPONSE_INVALID` per Section 4, never misread as `Declined`.
- Bank interaction failures fall into three exception classes: `BankUnavailableException` (transport-level, no response), `BankResponseInvalidException` (5xx / empty body / missing field / malformed JSON body), and `BankRequestInvalidException` (bank 4xx), mapped to `BANK_UNAVAILABLE` / `BANK_RESPONSE_INVALID` / `BANK_REQUEST_INVALID` in Section 4 respectively. None of them persists a payment; idempotency handling is described in Section 2.3.
- A 200 response with malformed JSON arrives as a `RestClientException` wrapping `HttpMessageNotReadableException`; `BankClient` explicitly recognizes this case and handles it as `BANK_RESPONSE_INVALID`, avoiding misclassification as `BANK_UNAVAILABLE`.
- The simulator decides the outcome by the last card digit: odd → authorized, even → declined, 0 → a bank-side 5xx (simulator behavior). The gateway depends only on `authorized` and the HTTP status, with classification in Section 4, and does not reimplement that rule.
- `RestTemplate` keeps the skeleton configuration: connect and read timeouts are both 10 seconds.

## 6. Key Decisions and Assumptions

1. **Rejected representation**: the README does not specify an HTTP status code. We use the `PAYMENT_REJECTED` client-error response from Section 4 and also add `"status":"Rejected"` to the error body to satisfy the literal wording of the README; the status is not returned inside a success response.
2. **Currency whitelist**: the README asks for "at most 3 currencies" to be validated; we chose `GBP`, `USD`, and `EUR` (matching the simulator examples).
3. **Bank error classification**: bank failures fall into three classes, mapped in Section 4; no payment is persisted and the idempotency key is marked `FAILED`, with the reason in Section 2.3.
4. **Naming and paths**: requests use snake_case, responses camelCase; paths follow the skeleton: `/payment` and `/payment/{id}`.
5. **Expiry boundary**: by payment-industry convention the current month is still valid (`YearMonth >= current month`); only a month entirely before the current one counts as expired.
6. **amount**: must be an integer and cannot be negative (`@Min(0)`), but 0 remains a valid boundary value (the README does not require strictly positive, and tests cover 0).
7. **Payment id**: generated with `UUID.randomUUID()`, matching the README's "a GUID is fine" suggestion.
8. **Storage**: uses the skeleton's test double (`ConcurrentHashMap` in-memory repository); data is cleared on restart. This is explicitly allowed by the README.
9. **Response DTO**: GET and POST reuse the skeleton's `PostPaymentResponse` (identical fields). The skeleton's `GetPaymentResponse` was redundant and was removed.
10. **Last-four type**: changed to a 4-character `String` so leading zeros such as `0123` are preserved, matching the README's "last four digits".
11. **Idempotency-key scope**: valid only in the current process memory, with no merchant dimension. This is a demo implementation within assignment scope; production should use persistent, merchant-isolated idempotency storage.
12. **No bank retries**: the gateway never retries a bank call. The reason is not retry budget but safety — when no response is received the gateway cannot tell a connection failure (request never left, safe to retry) from a read timeout (bank may already have authorized, retry would double-charge), because `BankClient` maps both to 503 without distinguishing them (Section 4). The simulator's deterministic failure is also non-retryable: a card ending in 0 makes the bank return 5xx, which maps to 502, so retrying would produce the same result. In production, retry only when the failure is known safe (connection failure) or the bank provides an idempotency key, with backoff and a circuit breaker.
13. **Strict JSON types**: the README requires `amount` to be an integer. Jackson by default coerces `"100"` into an integer and truncates `100.5` to `100`, so scalar coercion and float-to-integer coercion are explicitly disabled and number-to-string coercion is forbidden; type-mismatched requests are handled as Rejected.
14. **No idempotency-record expiry**: in this assignment idempotency records stay in memory with no TTL and grow without bound over time; production should use persistent storage with a TTL.

## 7. Testing

Test classes: `PaymentGatewayServiceTest` (short name ServiceTest, 16 Mockito unit tests), `PaymentGatewayControllerTest` (short name ControllerTest, 44 MockMvc integration tests), `ObservabilityTest` (short name ObservabilityTest, 8 integration tests), and `PaymentsRepositoryTest` (short name RepositoryTest, 2 unit tests).

### 7.1 Happy path

1. ServiceTest: authorization / decline mapping and response field assertions.
2. ServiceTest: idempotent replay (including Declined).
3. ServiceTest: same key with a different payload conflicts.
4. ServiceTest: concurrent requests with the same key reach the bank only once.
5. ServiceTest: payment-result and idempotent-replay counters are correct.
6. ControllerTest: GET 200, POST authorization / decline, and POST→GET lookup.
7. ControllerTest: idempotent replay and a blank key.
8. ObservabilityTest: traceId is generated automatically and propagated to the response header and to the bank.
9. ObservabilityTest: custom meters are registered in the application context.
10. ObservabilityTest: bank-call latency is recorded under separate `result` tags.

### 7.2 Error scenarios

1. ServiceTest: all three bank failures (unreachable / invalid response / request rejected) persist nothing.
2. ServiceTest: after each failure the key remains `FAILED` and a same-key retry does not call the bank.
3. ControllerTest: 17 invalid requests (numeric strings, decimals, negative amounts, invalid month combinations, expired dates, etc.).
4. ControllerTest: malformed JSON and missing required fields.
5. ControllerTest: bank 200 missing `authorized`, empty body, malformed JSON, and 5xx all map to 502.
6. ControllerTest: bank 4xx maps to 500 and connection failure maps to 503.
7. ControllerTest: idempotency conflict and a retained failed key that blocks retries.
8. ControllerTest: assertions on error-response `code` values; a concurrent same-key 409 carries `IDEMPOTENCY_IN_PROGRESS` (distinct from `IDEMPOTENCY_CONFLICT` for other conflicts).
9. ObservabilityTest: validation failures do not leak card numbers.
10. ObservabilityTest: invalid payment ids are logged with traceId and counted.
11. ObservabilityTest: an unexpected internal exception returns a unified 500 and is counted.
12. PaymentsRepositoryTest: a failed `add` logs ERROR with the operation name and stack trace and increments `repository.error{operation=add}`.
13. PaymentsRepositoryTest: a failed `get` logs ERROR with the operation name and increments both `repository.error{operation=get}` and the operation counter.

### 7.3 Boundaries and corner cases

1. ServiceTest: CVV is excluded from the fingerprint (equal fingerprints + same key differing only in CVV still replay).
2. ControllerTest: leading zeros are preserved.
3. ControllerTest: `amount=0`.
4. ControllerTest: valid boundary values for amount and expiry month.
5. MockRestServiceServer: asserts the JSON fields sent to the bank and the zero-padded `expiry_date` format.
6. MockRestServiceServer: asserts propagation of the `X-Trace-Id` header.

The items above are grouped by test intent; one item may correspond to multiple parameterized cases. Actual execution: 70 tests / 0 failures / 0 errors (Controller 44 + Service 16 + Observability 8 + Repository 2). Run with `./gradlew cleanTest test --no-daemon`.

## 8. Observability (Logs, Metrics, Tracing)

All three pillars are implemented and can be verified locally.

### TraceId (linking the full flow of a single request)

- `TraceIdFilter` (`filter/TraceIdFilter.java`) is the highest-priority filter: on every HTTP request it reuses the `X-Trace-Id` header if present (so a trace can continue across systems), otherwise it generates a UUID. It writes the id to MDC, echoes `X-Trace-Id` in the response header, and lets callers quote that id when reporting an issue.
- The `traceId` in MDC is emitted by the `logback-spring.xml` pattern into **every log line**, so logs from the entry filter, service, bank client, repository, and exception handler all carry the same id.
- `BankClient` propagates `X-Trace-Id` when calling the bank, so a bank that also records the header can join the same trace. MDC is cleared in the filter's `finally` block to prevent id leakage across reused threads.

### Log instrumentation

The log format includes timestamp, level, thread, traceId, and logger; logback is configured with DEBUG for the application package and INFO for root, and the DTO `toString()` methods exclude the expiry date.

| Location | Content | Level |
| --- | --- | --- |
| `TraceIdFilter` | Method, URI, response status, and duration for every request | INFO |
| `PaymentGatewayService` | Payment creation result and status, idempotency hit / conflict, lookup; logs only amount and currency and **never prints card number / CVV / expiry date** | INFO/DEBUG |
| `BankClient` | Before call: DEBUG; success: INFO; bank 4xx: ERROR (root cause, with status and body); 5xx / invalid response: ERROR; unreachable: WARN | DEBUG/INFO/WARN/ERROR |
| `PaymentsRepository` | Each read / write and hit status (maps to DB operations in production); on failure, ERROR with operation name, id, and stack trace, then rethrow for the global handler to return 500 | DEBUG/ERROR |
| `CommonExceptionHandler` | Validation rejection, invalid payment id, idempotency conflict: INFO; bank unreachable: WARN; invalid bank response: ERROR; bank 4xx: WARN (root cause already logged at ERROR by BankClient, avoiding duplicate alerts); unexpected exception: ERROR with stack trace | INFO/WARN/ERROR |

### Metrics (Micrometer + Prometheus)

Depends on `spring-boot-starter-actuator` and `micrometer-registry-prometheus`. Endpoints: `/actuator/prometheus` (also `/actuator/health` and `/actuator/metrics`). All metrics automatically carry the `application=payment-gateway` tag. Verify with `curl http://localhost:8090/actuator/prometheus`.

| Metric (Prometheus name) | Type | Tags / fields | Data recorded | Derivable metrics |
| --- | --- | --- | --- | --- |
| `http_server_requests_seconds_*` | Counter + Timer (with histogram) | `method`, `status`, `uri`, `outcome`, `exception` | Status and duration of every HTTP request | QPS, status-code share / error rate, P50/P95/P99 latency |
| `payment_result_total` | Counter | `status` = `Authorized` / `Declined` / `Rejected` | Final result of each payment (including POST validation rejection) | Authorization rate, decline rate, Rejected rate, payment volume |
| `request_rejected_total` | Counter | `reason` = `validation_failure` / `malformed_json` / `invalid_payment_id` | Rejections before business logic; an invalid GET id is not counted as a payment result, avoiding pollution of the success rate | Client-error composition, share of invalid calls |
| `internal_error_total` | Counter | None | Unexpected exceptions caught by the fallback handler | Internal-defect rate, aid for 500 alerts |
| `bank_call_total` | Counter | `result` = `success` / `unavailable` / `invalid_response` / `invalid_request` | Classified result of each bank call | Bank success rate, unavailability rate, failure-type distribution |
| `bank_call_duration_seconds` | Timer (P50/P95/P99) | `result` = `success` / `unavailable` / `invalid_response` / `invalid_request` | Duration of each bank call, split by result | Bank latency percentiles by result, slow-call alerts per failure type |
| `idempotency_outcome_total` | Counter | `result` = `replay` / `conflict` | Idempotent replays and conflicts | Replay rate, conflict rate (signal of abnormal retries) |
| `repository_operation_total` | Counter | `operation` = `add` / `get` | In-memory repository reads and writes (maps to DB operations in production) | Read / write QPS, read-to-write ratio |
| `repository_error_total` | Counter | `operation` = `add` / `get` | Failed repository reads / writes (DB-layer failures) | DB failure rate, failure alerts by operation |
| `jvm_memory_used_bytes` / `jvm_threads_live_threads` / `jvm_gc_pause_seconds` | Gauge / Timer (Actuator) | `area`, `pool`, `action`, `cause` | JVM memory, threads, GC pauses | Memory / thread saturation, GC pause trends |

## 9. Known Limitations

- The in-memory repository and idempotency records are neither persisted nor shared across instances; this is for assignment demonstration only.
- The idempotency key is optional and records only grow (failures are retained as `FAILED`); production needs persistence, merchant isolation, and a TTL, plus bank-side idempotency keys / reconciliation to converge pending states.
- No bank retries; the reasons and the status-code mapping are in Sections 6.12 and 4 respectively.
- Validation messages use DTO property names (camelCase, e.g. `cardNumber`) while request fields are snake_case; machines should rely on the HTTP status code and `code`.
- Observability is an assignment-level implementation (MDC traceId + in-process Micrometer + console logs); production should use OpenTelemetry + Prometheus/Grafana + centralized logging with alert rules. The machine-readable `code` is already implemented (see Section 4).
