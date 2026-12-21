# CLAUDE.md — Spring Courier

## Project Overview

Spring Courier is a **Java library** (not an application) that provides a **CQRS + Mediator pattern** infrastructure for Spring Boot applications. It is distributed via **Maven Central**, built against the Spring Boot 4.x BOM (compatible with 3.x and 4.x apps), and requires Java 21+.

It is a **multi-module Maven reactor**: a `spring-courier-parent` aggregator
POM plus one module per concern. The core module keeps the historical
`spring-courier` artifactId for backward compatibility, so existing consumers
are unaffected by the split.

- **GroupId:** `io.github.valossa515`
- **Parent (aggregator) artifactId:** `spring-courier-parent` (packaging `pom`, not consumed directly)
- **Core artifactId:** `spring-courier` (in module dir `spring-courier-core/`)
- **Current Version:** 15.2.0
- **License:** MIT

---

## Repository Structure

```
spring-courier/                  # reactor root (spring-courier-parent, packaging=pom)
├── .github/workflows/          # CI/CD pipelines (PR checks, Maven Central publishing)
├── .mvn/wrapper/               # Maven wrapper for consistent builds
├── config/checkstyle/          # Checkstyle rules (shared by all modules)
├── docs/diagrams/              # PlantUML architecture diagrams
├── pom.xml                     # parent/aggregator: <modules>, dependencyManagement, shared plugins
├── spring-courier-outbox/      # transactional outbox module (artifactId "spring-courier-outbox")
│   ├── pom.xml
│   ├── README.md
│   └── src/                    # OutboxPublisher/Poller/Store + JDBC impl + autoconfig
├── spring-courier-cache-redis/ # distributed cache/idempotency backend
│   ├── pom.xml
│   ├── README.md
│   └── src/                    # RedisCacheStore/RedisIdempotencyStore + autoconfig
├── spring-courier-resilience/ # circuit breaker / rate limiter / bulkhead
│   ├── pom.xml
│   ├── README.md
│   └── src/                    # Resilience4j-backed behaviors + autoconfig
├── spring-courier-messaging/   # outbox → Kafka delivery
│   ├── pom.xml
│   ├── README.md
│   └── src/                    # KafkaOutboxDispatcher/TopicResolver + autoconfig
├── spring-courier-core/        # core module — artifactId "spring-courier"
│   ├── pom.xml
│   └── src/
│       ├── main/java/io/github/valossa515/spring_courier/
│       │   ├── annotations/    # @EnableSpringCourier, @ExposeHandler, @Idempotent, @Timeout
│       │   ├── config/         # CourierAutoConfiguration, CourierProperties + actuator/metrics/
│       │   │                   #   slack/tracing/transaction/validation autoconfigurations
│       │   └── core/
│       │       ├── Courier.java    # Main dispatcher (entry point for users)
│       │       ├── exceptions/     # CourierException, HandlerNotFoundException, ValidationException
│       │       ├── interfaces/     # IRequest, ICommand, IQuery, INotification + handler interfaces
│       │       ├── metrics/        # CourierMetrics, MeteredCourier (Micrometer integration)
│       │       ├── pipelines/      # PipelineBehavior/Executor/Registry + built-in behaviors
│       │       │                   #   (Logging, Validation, Caching, Retry, Idempotency,
│       │       │                   #    Transaction, Tracing) + Pre/PostProcessor support
│       │       ├── slack/          # SlackNotifier, SlackAlertManager (metric-based alerting)
│       │       ├── store/          # CacheStore/IdempotencyStore SPI + in-memory defaults
│       │       ├── support/        # HandlerRegistry, NotificationRegistry, Response,
│       │       │                   #   CourierContext(Holder), Discovery PostProcessors
│       │       ├── testing/        # CourierTestSupport (user-facing test helper)
│       │       └── validation/     # ValidationBehavior, JakartaValidationBehavior, Validator
│       ├── main/resources/
│       │   └── META-INF/           # spring/ autoconfiguration imports + config metadata
│       │                           #   (no application.properties: consumers would load it)
│       └── test/java/...           # 70+ test files mirroring main structure
├── sonar-project.properties
├── README.md                   # User-facing docs (in Portuguese)
└── CONTRIBUTING.md             # Contributor and release process guide
```

> Additional modules are added as sibling directories with their own `pom.xml`
> and a `<module>` entry in the parent.

### Modules

| Module                   | ArtifactId               | Purpose                                                                 |
|--------------------------|--------------------------|-------------------------------------------------------------------------|
| `spring-courier-core`    | `spring-courier`         | CQRS + Mediator dispatcher, pipeline, registries, built-in behaviors    |
| `spring-courier-outbox`  | `spring-courier-outbox`  | Transactional Outbox: persists notifications in the command's tx (JDBC) and delivers them at-least-once via a background poller. Opt-in via `OutboxPublisher.publish(...)`; enabled by `spring.courier.outbox.enabled=true`. See the module README. |
| `spring-courier-cache-redis` | `spring-courier-cache-redis` | Redis-backed `CacheStore`/`IdempotencyStore`, replacing the per-instance in-memory defaults so cache and idempotency are shared across instances. Enabled by `spring.courier.redis.enabled=true`; requires Spring Data Redis. See the module README. |
| `spring-courier-resilience` | `spring-courier-resilience` | Circuit breaker, rate limiter and bulkhead as pipeline behaviors (Resilience4j), plus an `IRequestExceptionHandler` mapping rejections to 503/429. Enabled by `spring.courier.resilience.enabled=true`. See the module README. |
| `spring-courier-messaging` | `spring-courier-messaging` | Delivers drained outbox messages to **Kafka** instead of republishing them in-process, so events leave the application. Supplies an `OutboxDispatcher` that replaces the outbox module's in-process default. Enabled by `spring.courier.messaging.enabled=true`; requires spring-kafka. See the module README. |

### Store SPI

`CachingBehavior` and `IdempotencyBehavior` do not hold state themselves — they
delegate to `CacheStore` / `IdempotencyStore` (package `core/store`). The core
auto-configuration uses the in-memory implementations unless the context
supplies a bean of those types, which is how the Redis module takes over
without any change to the behaviors.

Values handed to a distributed store must be serializable by that store's
serializer. `Response` carries a `@JsonCreator` so it survives a JSON round
trip; handler return types must be Jackson-friendly too.

`IdempotencyStore` also **claims** keys (`tryClaim`/`releaseClaim`) for
executions still running. The recorded result alone cannot stop a concurrent
duplicate on another instance — it is only written when the handler returns —
and the behavior's in-flight map is per JVM. So `IdempotencyBehavior` claims the
key before running the handler and answers a duplicate that finds it taken with
`409` (via `Response.error`, the `ValidationBehavior` precedent: a new
`CourierException` subclass would break users' exhaustive switches over the
sealed hierarchy). Two details are load-bearing and pinned by
`IdempotencyCrossInstanceTest`: the holder records its result **before**
releasing, and the new holder **re-reads** the store after claiming, which
closes the window where the first finished between the second's miss and claim;
a failure to release is logged, never allowed to replace the handler's result.
The claim TTL (`claim-ttl-seconds`, default 60) must outlast the slowest
idempotent handler. `tryClaim` defaults to `true`, so stores written before it
existed keep their old behavior; Redis implements it with `SET NX PX`.

### Outbox dispatcher SPI

`OutboxPoller` does not decide where a drained message goes — it delegates to
`OutboxDispatcher` (package `outbox`), whose default `CourierOutboxDispatcher`
deserializes the payload and calls `Courier.publish(...)` in process. The
messaging module replaces that bean to send to Kafka instead; same
`@ConditionalOnMissingBean` pattern as the store SPI.

The dispatcher receives the raw `OutboxMessage`, not a deserialized event, so a
broker-bound dispatcher can forward the stored JSON without a
deserialize/re-serialize round trip. Because enabling it *redirects* delivery
rather than adding to it, the messaging module is off by default.

`dispatch` is expected to block until delivery is durable: the poller marks the
message `PROCESSED` only after it returns, so returning early would let a crash
lose the event. Failures must throw — that is what leaves the message pending
for a retry.

`OutboxPublisher.publish` rejects notification types that declare type
parameters. Only the raw class name is stored, so `Changed<Product>` comes back
as a raw `Changed` with its component as a `LinkedHashMap`. Failing at publish
keeps that in the caller's transaction instead of surfacing as a
`ClassCastException` inside the poller. Broker-bound dispatchers forward the
JSON untouched and are unaffected, but the check still applies because the
publisher cannot see which dispatcher is wired.

### Generics and discovery

Both discovery post-processors key the registries on an exact `Class`, so a
handler is registered only when its request/notification type argument resolves
to one. Three shapes are therefore detected but never registered, and each logs
a warning naming the cause and the consequence:

- the type argument is still a type variable (`CommandHandler<C, R>`),
- the request type is itself generic (`CommandHandler<Create<T>, T>`) — type
  erasure, so this is a hard limit rather than a gap to fill,
- there is no type argument at all (a duck-typed catch-all handler).

Reuse across request types belongs in a generic **base class** with concrete
requests (`CreateProductHandler extends BaseCrudHandler<CreateProduct, Product>`),
which discovery resolves normally. Handler interfaces do not have to come from
the core: `checkIfHandlerInterface` duck-types any interface with a
`handle`/`execute` method taking an `IRequest` and returning non-void.

Notification dispatch is likewise an exact-class lookup, so a handler keyed on an
interface or abstract type (`NotificationHandler<Audited>`) is rejected at
discovery rather than silently never matching.

---

## Build System

**Maven** (with wrapper). Always use `./mvnw` to ensure consistent Maven version.

### Common Commands

```bash
# Build and run all tests
./mvnw verify

# Run tests only
./mvnw test

# Build without tests
./mvnw package -DskipTests

# Run checkstyle
./mvnw checkstyle:check

# Generate JaCoCo coverage report (target/site/jacoco/)
./mvnw verify

# Build release artifacts (sources, javadoc, GPG-signed)
./mvnw verify -P release
```

### Key Maven Configuration

- **Java:** 21 (required minimum; compile target is `--release 21`)
- **Spring Boot:** 4.0.6 (provided scope — not bundled in library JAR)
- **Checkstyle:** Enforced; build **fails on violations** (`failOnViolation=true`)
- **JaCoCo:** Generates XML + HTML coverage reports
- **SonarCloud:** Integrated via `sonar-project.properties`

---

## Core Architecture

### Pattern: CQRS + Mediator

The library implements CQRS (Command Query Responsibility Segregation) with a Mediator pattern. The central dispatcher is `Courier`.

### Request Hierarchy

```
IRequest<R>
├── ICommand<R>    — Write operations (side effects)
└── IQuery<R>      — Read operations (no side effects)

INotification      — Fire-and-forget events (no response)
```

### Handler Interfaces

```java
// For commands
CommandHandler<C extends IRequest<R>, R>  → handle(C command): R

// For queries
QueryHandler<Q extends IRequest<R>, R>    → handle(Q query): R

// For notifications (multiple handlers per event)
NotificationHandler<N extends INotification> → handle(N notification): void
```

Handlers are auto-discovered from the Spring context via `BeanPostProcessor` implementations. Any `@Service`, `@Component`, or `@ExposeHandler`-annotated class implementing a handler interface is registered automatically.

### Main Dispatcher: `Courier`

```java
@Autowired Courier courier;

// Send a command or query (synchronous)
Response<MyResponse> result = courier.send(new MyCommand(...));

// Publish a notification (synchronous, all handlers)
courier.publish(new MyEvent(...));

// Publish a notification (async, returns CompletableFuture)
CompletableFuture<Void> future = courier.publishAsync(new MyEvent(...));
```

### Pipeline Behaviors

Cross-cutting concerns are implemented as `PipelineBehavior<R, S>`:

```java
@Component
@Order(1)  // Controls execution order
public class LoggingBehavior implements PipelineBehavior<IRequest<Response<?>>, Response<?>> {
    public Response<?> handle(IRequest<Response<?>> request, Next<Response<?>> next) {
        // Pre-processing
        Response<?> result = next.execute();
        // Post-processing
        return result;
    }
}
```

Pipeline depth is capped at **64 levels** to prevent `StackOverflowError`.

Built-in behaviors and their orders (lower = outermost):

| Behavior                   | Order                        | Enabled by                                    |
|----------------------------|------------------------------|-----------------------------------------------|
| `LoggingBehavior`          | `HIGHEST_PRECEDENCE`         | default on (`spring.courier.logging.enabled`) |
| `IdempotencyBehavior`      | `HIGHEST_PRECEDENCE + 5`     | `spring.courier.idempotency.enabled`          |
| `TracingBehavior`          | `HIGHEST_PRECEDENCE + 10`    | OpenTelemetry on classpath                    |
| `CachingBehavior`          | `HIGHEST_PRECEDENCE + 50`    | `spring.courier.cache.enabled`                |
| `JakartaValidationBehavior`| `HIGHEST_PRECEDENCE + 100`   | jakarta.validation on classpath               |
| `RateLimiterBehavior` ᴹ    | `HIGHEST_PRECEDENCE + 130`   | `spring.courier.resilience.rate-limiter-enabled` |
| `CircuitBreakerBehavior` ᴹ | `HIGHEST_PRECEDENCE + 140`   | `spring.courier.resilience.enabled`           |
| `RetryBehavior`            | `HIGHEST_PRECEDENCE + 150`   | `spring.courier.retry.enabled`                |
| `BulkheadBehavior` ᴹ       | `HIGHEST_PRECEDENCE + 160`   | `spring.courier.resilience.bulkhead-enabled`  |
| `TransactionBehavior`      | `HIGHEST_PRECEDENCE + 200`   | spring-tx on classpath                        |

ᴹ = provided by the `spring-courier-resilience` module, listed here because the
ordering only makes sense against the core behaviors.

Retry runs **outside** the transaction so each attempt gets a fresh
transaction. Caching/idempotency only store **successful** results and require
the request type to override `toString()` (records qualify).

The circuit breaker sits **outside** retry so an open circuit is rejected once
instead of retried N times (retrying into a failing dependency amplifies the
outage), while the bulkhead sits **inside** retry so a permit is not held across
backoff sleeps. Both choices are pinned by tests in that module.

### Handler Execution Model

- Handlers run **inline on the calling thread** — Spring transactions,
  security context, and MDC apply to the handler.
- Handler exceptions propagate through the behavior chain (rollback, retry,
  and `IRequestExceptionHandler`s see them) and are converted to an error
  `Response` at the dispatcher boundary; `send()` never rethrows them.
- `@Timeout`-annotated requests are offloaded to a virtual thread with a
  watchdog (returns 504 on expiry). Thread-bound state does **not** propagate
  in this mode, so `@Timeout` should not be combined with `TransactionBehavior`.
- `spring.courier.async-timeout-ms` applies to handlers returning
  `CompletableFuture`.

### Response Wrapper

All operations return `Response<T>`:

```java
// Static factory methods
Response.success(data)
Response.success(data, statusCode)
Response.error("message")
Response.error("message", statusCode)

// Conversion to Spring ResponseEntity
ResponseEntity<?> entity = response.toEntity();

// Checks
response.isSuccess()
response.hasData()
response.hasError()
response.getDataOrThrow()  // throws on error
```

---

## Key Conventions

### Naming

| Component        | Convention                           | Example                       |
|-----------------|--------------------------------------|-------------------------------|
| Command class   | `{Domain}{Action}Command`            | `CreateProductCommand`        |
| Query class     | `{Domain}{Criteria}Query`            | `GetProductByIdQuery`         |
| Notification    | `{Domain}{Event}Notification`        | `ProductCreatedNotification`  |
| Handler class   | `{Domain}{Action}Handler`            | `CreateProductHandler`        |
| Handler method  | `handle(...)` or `execute(...)`      | Both are supported            |

### Interfaces Use `I` Prefix

Core contracts follow `I{Name}` convention: `IRequest`, `ICommand`, `IQuery`, `INotification`.

### Error Handling

- `CourierException` (and subclasses) propagate their messages to `Response.error()`.
- All **other** exceptions produce a generic `"An internal error occurred"` message in the response to prevent information leakage.
- Use `HandlerNotFoundException` when a handler is missing.
- Use `ValidationException` for validation failures.

### Thread Safety

- Registries use `ConcurrentHashMap` (handlers) and `CopyOnWriteArrayList` (notification handlers).
- Registries are **frozen** after Spring context initialization (`SmartInitializingSingleton`) — no runtime modifications allowed.
- Method reflection results are cached in an LRU cache (max 1024 entries) using `Collections.synchronizedMap`.
- `volatile boolean frozen` fields ensure cross-thread visibility.

### Handlers Return Types

Handlers may return:
- A raw value (auto-wrapped in `Response.success(value)`)
- A `Response<T>` directly (used as-is)
- `null` (wrapped as `Response.success(null)`)
- `CompletableFuture<T>` (awaited with configurable timeout; default 30 000 ms)

---

## Configuration

### Application Properties

```properties
# Async handler timeout (ms); default 30000; min 100; max 600000
# Applies to CompletableFuture-returning handlers; @Timeout-annotated
# requests use their annotation value instead
spring.courier.async-timeout-ms=30000

# Notification publishing: SEQUENTIAL | PARALLEL_WHEN_ALL | STOP_ON_FIRST_ERROR
spring.courier.notification-strategy=SEQUENTIAL

# Built-in behaviors (see groups: logging, cache, retry, idempotency,
# tracing, metrics, slack in CourierProperties)
spring.courier.logging.enabled=true
spring.courier.cache.enabled=false          # + ttl-seconds, max-size
spring.courier.retry.enabled=false          # + max-attempts, delay-ms, multiplier
spring.courier.idempotency.enabled=false    # + max-size, claim-ttl-seconds
spring.courier.slack.webhook-url=           # enables Slack alerting when set
```

### Auto-Configuration

Spring Courier auto-configures via Spring Boot's `AutoConfiguration.imports`. No `@EnableSpringCourier` is needed unless you want explicit control. The following beans are registered (all `@ConditionalOnMissingBean` — user can override):

- `HandlerRegistry`
- `NotificationRegistry`
- `PipelineRegistry`
- `ProcessorRegistry`
- `PipelineExecutor`
- `Courier`
- `ResponseEntityConverter`
- `HandlerDiscoveryPostProcessor`
- `NotificationDiscoveryPostProcessor`
- `BehaviorDiscoveryPostProcessor`
- `ProcessorDiscoveryPostProcessor`
- Built-in behaviors (Logging, Caching, Retry, Idempotency) per their
  `spring.courier.*` toggles

Additional autoconfigurations activate conditionally: actuator endpoint,
Micrometer metrics (`MeteredCourier`), OpenTelemetry tracing, Slack alerting,
Jakarta validation, and `TransactionBehavior` (when spring-tx is present).

---

## Testing

### Structure

Tests mirror the main package under `src/test/java/`. Test categories:

| Suffix / Location       | Purpose                                     |
|------------------------|---------------------------------------------|
| `*Test.java`           | Standard unit tests                         |
| `*AdditionalTest.java` | Additional edge-case unit tests             |
| `*BranchTest.java`     | Branch-coverage-focused tests               |
| `*CoverageTest.java`   | Coverage gap-filling tests                  |
| `*FreezeTest.java`     | Tests for registry immutability after freeze |
| `*StressTest.java`     | Concurrency / load tests                    |
| `integration/`         | End-to-end Spring context integration tests |

### Running Tests

```bash
./mvnw test                    # All tests
./mvnw test -Dtest=CourierTest # Single class
./mvnw verify                  # Tests + coverage report
```

### Key Test Utilities

- `CourierTestFixture` — Helper for constructing `Courier` instances in tests without full Spring context.

### Coverage

JaCoCo is configured to generate reports at `target/site/jacoco/`. Coverage exclusions apply to `config/`, DTOs, models, and entities.

---

## CI/CD Pipelines

### `.github/workflows/pr-ci.yml`

- **Triggers:** Push to `main`, PRs to `main`
- Runs `mvn -B -ntp verify`
- Both jobs start a `redis:7-alpine` service and set `COURIER_REQUIRE_REDIS=true`,
  which turns the Redis integration tests' "skip when no Redis" into a failure.
  Those tests are the only check that the idempotency claim is atomic in Redis,
  so a broken service must not silently switch them off. Locally, without the
  variable, they still skip.
- Runs SonarCloud analysis on `main` branch and non-fork PRs
- Requires secret: `SONAR_TOKEN`

### `.github/workflows/publish-maven-central.yml`

- **Triggers:** GitHub Release published (from the UI), or `workflow_dispatch`
  (manual, or sent by `release-on-tag.yml`). A tag push (`v*`) goes through
  `release-on-tag.yml`, which creates the Release and then dispatches this
  workflow on the tag, because a Release created with `GITHUB_TOKEN` does not
  fire `release: published`.
- First checks that the release tag matches `project.version` (skipped only for
  a dispatch with an explicit `version` input) and fails before signing on a
  mismatch, e.g. a tag on a commit that was never bumped.
- Runs `./mvnw clean deploy -Prelease`: signs artifacts with GPG and lets the
  `central-publishing-maven-plugin` aggregate the **whole reactor** (parent POM
  + every module's jar/sources/javadoc/POM, with signatures and checksums) into
  a single bundle that it uploads to the Sonatype Central Portal.
- Required secrets: `GPG_PRIVATE_KEY`, `GPG_PASSPHRASE`, `SONATYPE_USERNAME`, `SONATYPE_PASSWORD`

---

## Code Quality

### Checkstyle

- Config: `config/checkstyle/checkstyle.xml`
- **Build fails on any violation** — always run `./mvnw checkstyle:check` before committing.
- Enforced by Maven Checkstyle Plugin 3.6.0.

### SonarCloud

- Project: `Valossa515_spring-courier` on `sonarcloud.io`
- Uses JaCoCo XML coverage and Surefire test results.
- Exclusions: `target/**, build/**, generated-sources/**, out/**`

---

## Annotations

| Annotation           | Purpose                                                                 |
|---------------------|-------------------------------------------------------------------------|
| `@EnableSpringCourier` | Manually import `CourierAutoConfiguration` (not needed with autoconfigure) |
| `@ExposeHandler`     | Mark a class as handler; extends `@Component`; optional bean name param |
| `@Idempotent`        | Deduplicate requests via `IdempotencyBehavior`; `ttlSeconds` (default 3600) |
| `@Timeout`           | Off-thread execution with watchdog timeout (ms) for a request type      |

---

## Exception Hierarchy

```
RuntimeException
└── CourierException (sealed)
    ├── HandlerNotFoundException (final)  — No handler registered for request type
    └── ValidationException (final)      — Validation pipeline failure
```

---

## Architecture Diagrams

PlantUML diagrams are located in `docs/diagrams/`. View with any PlantUML-compatible tool (IntelliJ plugin, VS Code extension, or plantuml.com).

| File                             | Description                          |
|----------------------------------|--------------------------------------|
| `architecture-overview.puml`     | 12-step request flow overview        |
| `class-diagram.puml`             | Full class/interface structure       |
| `sequence-diagram-command.puml`  | Command/Query execution flow         |
| `sequence-diagram-notification.puml` | Event publishing flow            |
| `activity-diagram.puml`          | Request processing lifecycle         |
| `component-diagram.puml`         | System component relationships       |
| `deployment-diagram.puml`        | Production deployment topology       |
| `state-diagram.puml`             | Request state machine                |
| `use-case-diagram.puml`          | Developer interaction use cases      |

---

## What This Library Does NOT Include

- No REST controllers or HTTP endpoints (library pattern — users wire `Courier` into their own controllers)
- No JPA entities, repositories, or database migrations
- No Docker/containerization (distributed as JAR via Maven Central)
- No authentication or authorization (application-level concern). A
  `spring-courier-security` module (declarative `@RequiresRole` on requests) was
  considered and **rejected by the maintainer to keep this scope** — do not
  propose it again.

---

## Module Roadmap

The original plan for feature modules, kept here so it survives between
sessions. Update the status when a module ships or a decision changes.

| # | Module | Status |
|---|--------|--------|
| 1 | `spring-courier-outbox` | Shipped. Guarantee is **at-least-once**, not exactly-once — that needs an idempotent consumer (see 2). |
| 2 | `spring-courier-messaging` | **Half done.** Publishes outbox events to Kafka. Missing: RabbitMQ, and the **consumer side** (transactional inbox: record the message id under a unique constraint in the same DB transaction as the handlers). Open decision: consumed messages become notifications or commands. |
| 3 | `spring-courier-resilience` | Shipped. |
| 4 | `spring-courier-cache-redis` | Shipped. Cross-instance concurrent duplicates fixed in 15.1.0 (claims). |
| 5 | `spring-courier-security` | **Rejected** — out of the library's scope (see above). |
| 6 | `spring-courier-test` | Not started. `CourierTestSupport` ships in the core's `src/main`, so moving it needs a deprecation period; `CourierTestFixture` is test-only and unpublished. |
| 7 | `spring-courier-scheduling` | Not started. Cron-only would be thin over Spring's `@Scheduled`; durable deferred dispatch would reuse the outbox table and poller. |

New modules are a **minor** version bump: adding an artifact breaks nobody, and
the Central Portal now enforces monthly publishing limits.

---

## Release Process

See `CONTRIBUTING.md` for the full release checklist. High-level steps:

1. **Bump the version across the whole reactor.** Never hand-edit a single
   `pom.xml`: the parent version and every module's `<parent>` block must move
   together, or Maven cannot resolve the parent and the build fails.

   ```bash
   ./scripts/bump-version.sh 12.1.0
   # equivalent to:
   # ./mvnw versions:set -DnewVersion=12.1.0 -DprocessAllModules=true -DgenerateBackupPoms=false
   ```

   The **Bump Version** GitHub workflow does the same and opens a PR, and both
   also update the version references in `README.md`, `README.pt-BR.md` and
   this file.
2. Commit and push changes
3. Create a GitHub Release (triggers `publish-maven-central.yml`), or push a
   `vX.Y.Z` tag on the bumped commit (`release-on-tag.yml` creates the Release
   and dispatches the publish)
4. Artifacts are signed with GPG and the whole reactor is uploaded to the
   Sonatype Central Portal as a single bundle. Because `autoPublish=false`, the
   deployment stops at **VALIDATED** — review it and press **Publish** in the
   Portal to make the release final (publishing is irreversible).

GPG key and Sonatype credentials must be configured as GitHub repository secrets.
