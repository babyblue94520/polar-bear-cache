# Polar Bear Cache

English | [繁體中文](README.zh-TW.md)

Serve reads from local caches and broadcast invalidation events across service instances to reduce remote cache lookups, network I/O, and object reconstruction costs. Integrates with Spring Cache's `@Cacheable`, `@CachePut`, and `@CacheEvict`.

Best suited for data that is read frequently, changes less often, and can tolerate event delivery delays. Each instance maintains its own cache; events carry invalidation notifications, not cached values.

## Version compatibility

Choose the Polar Bear Cache version that matches your application's Spring Boot baseline and minimum Java version. The Spring columns show the versions used to build each release.

| Polar Bear Cache | Minimum Java | Spring Boot | Spring Framework |
| --- | --- | --- | --- |
| `4.0.0-RELEASE` – `4.1.0-RELEASE` | 17 | 4.2.0 | 7.1.0 |
| `3.0.0-RELEASE` – `3.1.0-RELEASE` | 17 | 3.5.16 | 6.2.19 |
| `2.0.0-RELEASE` – `2.3.0-RELEASE` | 11 | 2.7.18 | 5.3.39 |
| `1.3.0-RELEASE` | 11 | 2.7.18 | 5.3.39 |
| `1.0.0-RELEASE` – `1.2.3-RELEASE` | 11 | 2.5.6 | 5.3.12 |

[Spring Boot 4.2 system requirements](https://docs.spring.io/spring-boot/4.2/system-requirements.html) · [Spring Boot 3.5 system requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [Spring Boot 2.5 managed dependencies](https://docs.spring.io/spring-boot/docs/2.5.6/reference/html/dependency-versions.html)

## Quick start

Run `mvn install` from this checkout to install the development version into your local Maven repository, then add the dependency to your application.

```xml
<dependency>
    <groupId>io.github.babyblue94520</groupId>
    <artifactId>polar-bear-cache</artifactId>
    <version>4.1.0-RELEASE</version>
</dependency>
```

Enable it in a Spring Boot application:

```java
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import pers.clare.polarbearcache.EnablePolarBearCache;

@EnablePolarBearCache
@SpringBootApplication
public class Application {
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
```

A `BasicCacheManager` and cache dependency management components are created automatically by default. No manual manager setup is required. Without a `PolarBearCacheEventService` bean, caching is local only.

## Reading and updating caches

Place the following methods in a Spring-managed service. `User` and `repository` represent your application's data type and data source. Calls must go through a Spring proxy; direct calls within the same object do not trigger interception.

```java
@Cacheable(cacheNames = "User", key = "#id", unless = "#result == null")
public User find(Long id) {
    return repository.findById(id).orElse(null);
}

@CachePut(cacheNames = "User", key = "#result.id")
public User save(User user) {
    return repository.save(user);
}

@CacheEvict(cacheNames = "User", key = "#id")
public void delete(Long id) {
    repository.deleteById(id);
}

@CacheEvict(cacheNames = "User", allEntries = true)
public void deleteAll() {
    repository.deleteAll();
}
```

| Operation | Local behavior | With an event service configured |
| --- | --- | --- |
| `@Cacheable` | Return the cached value on a hit; load on a miss | Do not broadcast read results |
| `@CachePut` | Invalidate the key and its dependents without storing the return value | Send an invalidation notification for the key |
| `@CacheEvict` | Invalidate the key and its dependents | Send an invalidation notification for the key |
| `@CacheEvict(allEntries = true)` | Clear the specified cache and its dependents | Send a notification to clear that cache |

Receivers perform local invalidation without broadcasting another notification. If a reload handler is registered, invalidation can reload data instead; see below.

Cache operations use Spring's annotation parsing, including interfaces, composed annotations, `@AliasFor`, `@Caching`, and `@CacheConfig` defaults. `@CachePut` notifications honor the operation's `cacheManager`, `cacheResolver`, `keyGenerator`, `condition`, and `unless` settings.

Compile your application with `-parameters` to use named arguments such as `#id` in cache expressions. Positional references such as `#p0` work regardless of the compiler setting. The built-in `BasicCache` supports synchronous cache methods.

### Invalidation during loads and writes

If an invalidation event, a local eviction, a `@CachePut` or `cache.put` call, or a disconnection recovery happens while a value is being loaded, that value is returned to the caller but not cached. The next read loads it again. This applies to both `@Cacheable` and `sync = true`.

`@CachePut` does not store the return value. After the method succeeds, it invalidates the key and its dependents and notifies other instances, and the next read loads the value. Only the data source knows the order of concurrent writes, so storing the return value could replace a newer value with an older one. To store a value directly, call `cache.put` and make sure yourself that the value is current.

This cannot help with notifications that are delayed or lost, or with data read after the invalidation from a lagging replica or an old transaction snapshot, so a TTL is still recommended. Calling `cache.get(key)` and then `cache.put(key, value)` yourself counts as a direct write and is not protected; use `cache.get(key, loader)` instead.

### Time to live and expiration extension

```yaml
polar-bear-cache:
  duration: 30s
  extension: false
```

- Without a configured duration, entries do not expire by time.
- With `extension: true`, each hit on a valid entry resets its time to live.
- Expiration is checked on reads. The manager also runs background expiration cleanup every 60 seconds.

Use `@CacheAlive` on a class or method to override cache settings. Method settings take precedence:

```java
@CacheAlive(value = "30s", extension = true)
@Cacheable(cacheNames = "User", key = "#id")
public User find(Long id) {
    return repository.findById(id).orElse(null);
}
```

The fully qualified name is `pers.clare.polarbearcache.annotation.CacheAlive`. Durations such as `PT30S` are also supported. Settings are shared by cache name, so use consistent TTL and extension settings for the same cache to avoid methods overwriting each other's configuration.

If a cache is created before its settings are found, for example by an earlier bean or because of a `@Lazy` bean, the settings are applied to the existing cache. Entries stored without a TTL then expire on the next read. Caches created by a custom `createCache` are not changed.

### Transaction behavior

The manager creates `TransactionCache`, which extends `BasicCache`. When Spring transaction synchronization is active, `put`, `evict`, `clear`, and `putNotify` are deferred until `afterCommit`; otherwise they execute immediately. As with Spring, `putIfAbsent` executes immediately, including inside a transaction, and rollback does not undo it. `BasicCache` itself always executes operations immediately.

If the result of a commit is unknown, for example because the connection was lost, the data may have been written. Evictions and notifications still run, but no value is stored. The same applies when a scope without an actual transaction fails, for example with `PROPAGATION_SUPPORTS` or `PROPAGATION_NOT_SUPPORTED`, because its earlier writes are not undone.

A value loaded after its key was evicted in the same transaction is not kept after the commit. The eviction takes effect only at commit, so the load could still read old values from other caches.

These operations also take effect when called from another `afterCommit` callback or a `@TransactionalEventListener`; they run in the afterCompletion phase of the same transaction.

If the transaction returned to a savepoint, for example with `PROPAGATION_NESTED`, no value written or loaded before that rollback is cached. Evictions still run.

The `get(key, Callable)` method used by `@Cacheable(sync = true)` loads atomically and caches immediately. A rollback does not undo that cached value. Callers must avoid caching uncommitted data; this library does not provide transaction isolation.

Each key is loaded once at a time while other callers wait. They load again if that load fails or is invalidated. A loader may read or change any cache, including other keys of the same cache, but loads of different keys must not wait for each other.

## Cache metrics

Polar Bear Cache exposes per-cache statistics and manager readiness for each application instance. Inject `PolarBearCacheManager` to access `CacheMetricsProvider`.

```java
CacheMetricsProvider metrics = cacheManager.getMetricsProvider();
if (metrics != null) {
    CacheAvailability availability = metrics.getAvailability();
    CacheStats userStats = metrics.getStats("User");
    Map<String, CacheStats> allStats = metrics.getAllStats();
}
```

`CacheMetricsProvider`, `CacheAvailability`, and `CacheStats` are in `pers.clare.polarbearcache.metrics`. `getStats(name)` returns zero counts for an unknown cache or a cache without metrics. `getAllStats()` lists the caches already created that collect metrics. A custom manager without metrics can return `null` from `getMetricsProvider()`.

`getAvailability()` samples readiness without starting recovery. A manager serving cached data, including a local-only manager, reports `AVAILABLE`. An event-backed manager can also report `EVENT_SERVICE_UNAVAILABLE`, `RECOVERY_REQUIRED` when it detects a version mismatch, or `RECOVERING` while it discards stale storage. Custom providers default to `UNKNOWN`.

| `CacheStats` accessor | Meaning |
| --- | --- |
| `getHitCount()`, `getMissCount()` | Reads with or without a valid cached entry. A failed loader still counts as a miss. |
| `getBypassCount()` | Reads that bypassed the cache while it was unavailable. These reads are included in `getMissCount()`. |
| `getPutCount()` | Writes through `put` and successful insertions through `putIfAbsent`. |
| `getEvictCount()` | Entries successfully removed by evicting their key. A successful reload keeps the entry and adds zero. |
| `getKeyEvictCount()` | Same as `getEvictCount()`. |
| `getExpiredCount()` | Entries removed or replaced after the TTL from `@CacheAlive` or `polar-bear-cache.duration` expires. Counted when TTL handling processes the entry during a cache operation or a background sweep. |
| `getClearCount()` | Whole-cache clear operations. |
| `getRecoveryClearCount()` | Times this cache's storage was discarded during recovery, including retries and discards of empty storage. This has its own count alongside `getClearCount()`. |
| `getRejectedLoadCount()` | Loaded values that were not kept because the key was invalidated or written during the load, including values from an `onEvict` handler. The caller still receives the value. |
| `getLoadRetryCount()` | Repeated loads: a `sync = true` caller waited for another load whose value was not kept, or an `onEvict` handler ran again because its value was invalidated while being stored. An ordinary `@Cacheable` never loads twice in one call, so its next read counts as a miss instead. |
| `getRequestCount()`, `getHitRate()`, `getMissRate()` | Hits plus misses, and the respective fractions of that total. Both rates are `0.0` before the first read. |

`CacheMetricsProvider.getNotificationRetryCount()` returns the attempts to resend failed notifications, successful or not. It belongs to the manager because one notification can cover every cache.

### Exporting to Prometheus with Spring Boot Actuator

The application configures Micrometer and Prometheus. In a Spring Boot web application, add these dependencies using the application's Spring Boot dependency management. [Spring Boot 4.2 Actuator and Prometheus](https://docs.spring.io/spring-boot/4.2/reference/actuator/metrics.html#actuator.metrics.export.prometheus)

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
    <groupId>io.micrometer</groupId>
    <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

Add this configuration class to the application's component scan. Replace `User` with your cache name. Each `FunctionCounter` reads a fresh snapshot when sampled, so a cache created after startup begins contributing as soon as it is used. [Micrometer function counters](https://docs.micrometer.io/micrometer/reference/concepts/counters.html#_function_tracking_counters)

```java
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import pers.clare.polarbearcache.PolarBearCacheManager;
import pers.clare.polarbearcache.metrics.CacheAvailability;
import pers.clare.polarbearcache.metrics.CacheMetricsProvider;

@Configuration(proxyBeanMethods = false)
public class PolarBearMetricsConfiguration {
    @Bean
    public MeterBinder polarBearCacheMetrics(PolarBearCacheManager cacheManager) {
        return registry -> {
            CacheMetricsProvider metrics = cacheManager.getMetricsProvider();
            if (metrics == null) {
                return;
            }

            Gauge.builder("polarbear.cache.available", metrics, p -> {
                CacheAvailability availability = p.getAvailability();
                if (availability == CacheAvailability.UNKNOWN) return Double.NaN;
                return availability == CacheAvailability.AVAILABLE ? 1 : 0;
            }).register(registry);

            String cache = "User";
            FunctionCounter.builder("polarbear.cache.requests", metrics, p -> p.getStats(cache).getHitCount())
                    .tags("cache", cache, "result", "hit")
                    .register(registry);
            FunctionCounter.builder("polarbear.cache.requests", metrics, p -> p.getStats(cache).getMissCount())
                    .tags("cache", cache, "result", "miss")
                    .register(registry);
            FunctionCounter.builder("polarbear.cache.entries.removed", metrics, p -> p.getStats(cache).getKeyEvictCount())
                    .tags("cache", cache, "cause", "key")
                    .register(registry);
            FunctionCounter.builder("polarbear.cache.entries.removed", metrics, p -> p.getStats(cache).getExpiredCount())
                    .tags("cache", cache, "cause", "ttl")
                    .register(registry);
            FunctionCounter.builder("polarbear.cache.loads.rejected", metrics, p -> p.getStats(cache).getRejectedLoadCount())
                    .tags("cache", cache)
                    .register(registry);
            FunctionCounter.builder("polarbear.cache.load.retries", metrics, p -> p.getStats(cache).getLoadRetryCount())
                    .tags("cache", cache)
                    .register(registry);
            FunctionCounter.builder("polarbear.cache.notification.retries", metrics, CacheMetricsProvider::getNotificationRetryCount)
                    .register(registry);
        };
    }
}
```

For dynamically named caches, use `getAllStats().keySet()` to discover cache names and register each name once. For multiple managers, add a tag such as `cache.manager` with a distinct value per manager.

Expose the endpoint in `application.properties`:

```properties
management.endpoints.web.exposure.include=health,prometheus
```

Exercise the `User` cache and check `/actuator/prometheus` for `polarbear_cache_requests_total`, `polarbear_cache_entries_removed_total`, and the manager-level gauge `polarbear_cache_available`. Configure Prometheus to scrape `/actuator/prometheus` on the application's management host and port.

## Events across service instances

Provide a `PolarBearCacheEventService` bean to enable events for the default manager. The application implements the connection, subscription, retry, and shutdown lifecycle for Redis Pub/Sub or another messaging system. This project does not include a Redis client.

The event service must implement:

```java
public interface PolarBearCacheEventService {
    void send(String body);
    void addListener(java.util.function.Consumer<String> listener);
    boolean isAvailable();
    long getInvalidationVersion();
}
```

### Implementation contract

1. `send` broadcasts the body unchanged to every instance in the same cache group, including the sender's own listener. Each manager generates one UUID v4 at construction and includes it as the sender ID. Receivers compare this ID to skip their own events, including delayed or repeated echoes.
2. `addListener` registers a receive callback. Preserve the complete message body. Do not use competing consumers that deliver an event to only one instance in the group.
3. `isAvailable` returns true only when both sending and subscribing are operational. During an outage, BasicCache reads bypass the cache, and writes do not populate normal cache entries.
4. `getInvalidationVersion` must be thread-safe and increment whenever events may have been missed. Update the version before reporting the recovered connection as available.
5. The version must change even if no cache requests occur during the entire disconnect and reconnect interval. Changing availability alone cannot detect that case.

An adapter can use the following state management snippet, with state updated by the transport's connection and subscription callbacks:

```java
private final AtomicLong invalidationVersion = new AtomicLong();
private volatile boolean available;

// Called by the transport whenever events may have been missed.
public synchronized void onDisconnected() {
    available = false;
    invalidationVersion.incrementAndGet();
}

// Confirm that the subscription has recovered; a TCP connection alone is insufficient.
public synchronized void onSubscriptionReady() {
    available = true;
}

@Override
public boolean isAvailable() {
    return available;
}

@Override
public long getInvalidationVersion() {
    return invalidationVersion.get();
}
```

`AtomicLong` is from `java.util.concurrent.atomic`. This snippet only illustrates state management, not a complete transport adapter. Implementations must also handle retries and callbacks from obsolete connections.

On cache access after recovery, the manager checks the version and replaces BasicCache storage, discarding stale values even if they have not been read. This does not broadcast events, run reload handlers, or invoke normal `onClear` callbacks. Deferred writes and reload results that captured the old storage cannot write into the new storage.

Notifications provide asynchronous invalidation. Delivery delays, lost events, and send failures must be addressed by the transport's reliability design. This library does not guarantee strong consistency across services or include persistent event retries.

### Failed notification retries

Notifications use `~pbc1~\n<sender UUID>\n<original invalidation payload>`. Retries retain the same UUID and payload; `senderQueue` and expiring echo markers are no longer used. Receivers still accept legacy messages as remote notifications. Older receivers cannot parse the new format, so coordinate upgrades across the cache group rather than mixing versions. The UUID identifies the sender; it is not authentication.

When `send()` throws a `RuntimeException`, the manager retains the notification in memory and retries pending notifications every 5 seconds by default. Configure the interval (at least 1ms):

```yaml
polar-bear-cache:
  notification-retry-interval: 5s
```

Identical message bodies share one pending record: key eviction, named-cache clearing, and clearing all caches are matched separately. Sends execute outside map locks; only failures create or replace records. A successful retry or intervening send conditionally removes only the record observed before sending, preserving failures recorded in the meantime. Success for a different notification does not cancel it. Every failure creates a fresh record, including retry failures. Concurrent sends may cause extra retries or leave a record after success when another in-flight send subsequently fails. Each retry batch stops at the first failure. Failed and unprocessed records remain pending until the next interval; successful records are removed as usual. Adapters should support concurrent sends and configure timeouts.

The interval starts after the previous retry batch finishes. Retries share the expiration scheduler and stop when the manager shuts down. Records are not persistent, are lost on process restart, and may grow with distinct notifications during prolonged failures. A normal return from `send()` counts as success; later asynchronous failures and missed deliveries are not detected. Adapters must throw on detectable send failures. A fixed TTL remains advisable as a fallback.

### Multiple managers

Inject a separate event service into each manager, using a distinct topic or channel. Corresponding managers across service instances should subscribe to the same topic.

When configuring a manager manually, use the current constructor and explicitly supply the event service:

```java
@Bean("userCacheManager")
public PolarBearCacheManager userCacheManager(
        CacheAnnotationFactory factory,
        PolarBearCacheProperties properties,
        PolarBearCacheDependencies dependencies,
        @Qualifier("userCacheEvents") PolarBearCacheEventService events) {
    return new BasicCacheManager(factory, properties, dependencies, events);
}
```

`CacheAnnotationFactory` is in `pers.clare.polarbearcache.proccessor`, and `BasicCacheManager` is in `pers.clare.polarbearcache.impl`.

Select the manager explicitly in annotations:

```java
@CachePut(cacheNames = "User", cacheManager = "userCacheManager", key = "#result.id")
public User save(User user) {
    return repository.save(user);
}
```

With multiple managers, explicitly configure Spring's default manager and prefer specifying `cacheManager` or `cacheResolver`. When neither is specified, the notification logic searches for the cache in injection order. BasicCacheManager creates caches dynamically, so cache names alone cannot determine which manager owns a cache.

## Cache dependencies

The following configuration runs during initialization. `dependencies` is an injected `PolarBearCacheDependencies`:

```java
// When User is invalidated, invalidate the same key in SimpleUser.
dependencies.depend("SimpleUser", "User");

// When any User key is invalidated, clear the entire AllUsers cache.
dependencies.depend("AllUsers", true, "User");

// Supply a mapping function when dependent keys differ.
dependencies.depend("UserSummary", key -> "summary:" + key, "User");
```

The first argument names the dependent cache; subsequent names identify its sources. Invalidation propagates through dependencies. Receiving a remote invalidation also processes local dependencies.

A dependent cache is invalidated only after all of its sources, so a load in between cannot rebuild it from a source that has not been invalidated yet. This order cannot be guaranteed when dependencies form a cycle.

Return `null` from the mapping function to skip the dependent cache. If the function throws, the whole dependent cache is cleared. Eviction works on single keys. To evict several, evict each key, clear the whole cache, or declare the dependency with `true`.

## Reload and clear callbacks

In this snippet, `cacheManager` is an injected `PolarBearCacheManager`:

```java
cacheManager.<User>onEvict("User", (key, oldValue) ->
        repository.findById(Long.valueOf(key)).orElse(null));

cacheManager.onClear("AllUsers", () -> refreshLocalIndex());
```

- A non-null result from an `onEvict` handler attempts to update the cache; a null result removes the original value.
- Single-key invalidation can invoke the handler even without an existing value, so `oldValue` may be null. Clearing a cache processes its existing entries individually.
- If a handler throws, the error is logged and removal of the original value is attempted. Remaining invalidations and notifications continue.
- If the same key is updated while the handler runs, conditional removal or replacement preserves the new value.
- If the same key is invalidated again while the handler runs, the earlier result is not kept; the later invalidation calls the handler again.
- `onClear` runs after every dependent cache affected by the same operation has been cleared.
- Handlers should query the data source directly instead of reading the data being invalidated through the same cache.

### Programmatic invalidation

```java
cacheManager.evict("User", "42");     // Invalidate locally, process dependencies, and notify.
cacheManager.clear("User");           // Clear the cache and its dependents, and notify.
cacheManager.clear();                 // Clear all caches and notify.

cacheManager.onlyEvict("User", "42"); // Invalidate locally and process dependencies only.
cacheManager.onlyClear("User");       // Clear locally and process dependencies only.
cacheManager.onlyClear();             // Clear all local caches only.
```

The `only*` methods execute immediately without sending notifications. Named manager methods process dependencies; calling `onlyEvict` or `onlyClear` directly on a cache affects only that cache.

While all caches are being cleared, reads briefly bypass them so that old data is not copied from a cache that has not been cleared yet. Caches with an `onEvict` handler are reloaded first and do not store ordinary loads until the whole clear is done.

## Custom implementations and migration

- Since 4.1.0, `@CachePut` invalidates and notifies instead of storing the return value, which is loaded again on the next read. If a value exists only in the cache, with no data source to load it from, call `cache.put` and `putNotify` directly instead. Custom caches that do not extend `BasicCache` still receive `put` and `putNotify`.
- 4.1.0 removes `CachePutAop`, `CachePutConfig`, and `CacheAnnotationFactory.getCachePuts`; the cache interceptor now sends the notifications. Custom aspects should call `PolarBearCache.evict` instead.
- 4.1.0 removes `regex:` eviction, `CacheKeyUtil`, and `CacheStats.getRegexEvictCount()`. A key that starts with `regex:` is now an ordinary key and evicts only the identical entry, without an error, so check that you do not use it before upgrading. Remove any metric that calls `getRegexEvictCount()`.
- Reactive return types such as `Mono` and `Flux` are not supported: `@Cacheable` throws `UnsupportedOperationException`. `@CachePut` may return a `CompletableFuture`; it invalidates and notifies once the future completes.
- During a rolling upgrade, old and new versions interpret notifications whose key starts with `regex:` differently. Replace any remaining use before upgrading.
- `PolarBearCache.putNotify(String key)` is required. Custom implementations must explicitly provide notification behavior.
- Custom `PolarBearCacheEventService` implementations must implement the invalidation version contract.
- The Composite manager, EventSender, and EventReceiver have been removed. Event handling is integrated into each manager.
- Logging uses the SLF4J API. The application supplies the logging backend.
- `@Cacheable` now writes through `BasicCache.putLoaded`. Subclasses that override `put` to intercept writes must also override it. The manager clears caches through `clearStorage`, so subclasses that override `onlyClear` should override that method instead.
- `@CachePut` and the protection during loads require Spring's default proxy mode; AspectJ mode is not supported, and a custom `CacheInterceptor` must extend `CacheLoadInterceptor`. Otherwise startup fails, because `@CachePut` would update only the local instance without notifying the others.
- BasicCache converts keys to strings. Distinct keys must have distinguishable string representations.
- By default, there is no TTL or capacity limit. Use an appropriate invalidation strategy when caching many distinct keys.

## Architecture diagrams

### Distributed local cache architecture

Each service instance owns its local cache and reads from a shared data source. The messaging system broadcasts invalidation notifications, not cached values.

```mermaid
flowchart TB
    Client["Client"] --> LB["Load balancer"]

    subgraph A["Service instance A"]
        SA["Service / Spring Cache"]
        CA["Local Cache A"]
        MA["Cache Manager A<br/>Own UUID"]
        EA["Event Service Adapter A"]
        RA["Failed notifications<br/>Scheduled retries"]
        SA -->|Read| CA
        SA -->|Populate on cache miss| CA
        SA -->|Cache mutation after commit when transactional| MA
        MA -->|Invalidate cache and dependencies| CA
        MA -->|Publish notification| EA
        EA -->|Send failure| RA
        RA -->|Retry at configured interval| EA
        EA -->|Receive notification| MA
    end

    subgraph B["Service instance B"]
        SB["Service / Spring Cache"]
        CB["Local Cache B"]
        MB["Cache Manager B<br/>Own UUID"]
        EB["Event Service Adapter B"]
        RB["Failed notifications<br/>Scheduled retries"]
        SB -->|Read| CB
        SB -->|Populate on cache miss| CB
        SB -->|Cache mutation after commit when transactional| MB
        MB -->|Invalidate cache and dependencies| CB
        MB -->|Publish notification| EB
        EB -->|Send failure| RB
        RB -->|Retry at configured interval| EB
        EB -->|Receive notification| MB
    end

    LB --> SA
    LB --> SB
    DB[("Shared database")]
    MQ["Messaging broadcast channel<br/>Invalidation notifications only"]
    SA -->|Load on cache miss / Write data| DB
    SB -->|Load on cache miss / Write data| DB
    EA -->|Publish| MQ
    EB -->|Publish| MQ
    MQ -->|Broadcast| EA
    MQ -->|Broadcast| EB
```

- Reads use local cached values when available. Cache misses load from the database and populate the local cache when caching conditions permit.
- Mutations process the local cache and notify other instances to invalidate their copies. Managers ignore their own UUID and do not rebroadcast received notifications. Retry records belong to the manager; a successful send conditionally removes the prior record, and each retry batch stops at its first failure.
- When the event service is unavailable, reads bypass the cache. After recovery, a changed invalidation version causes old local storage to be discarded.
- This diagram shows the invalidation path. Reload handlers can refresh entries instead of removing them. Delivery delays allow instances to temporarily observe different values, so strong consistency is not guaranteed.

### Local reads

```mermaid
sequenceDiagram
    autonumber
    participant Client as Caller
    participant Service as Service / Spring Cache
    participant Cache as Local BasicCache
    participant Events as Event Service
    participant DB as Data Source

    Client->>Service: Call Cacheable method
    Service->>Cache: Look up key
    opt Event Service configured
        Cache->>Events: Check availability and invalidation version
        Events-->>Cache: Connection status and version
    end
    alt Cache available and valid entry found
        Cache-->>Service: Return cached value
    else Missing, expired, or event service unavailable
        Cache-->>Service: Cache miss
        Service->>DB: Load data
        DB-->>Service: Data
        opt Cache available and caching conditions satisfied
            Service->>Cache: Store value
            Note over Service,Cache: With transaction synchronization, put is deferred until afterCommit
        end
    end
    Service-->>Client: Return result
```

This diagram shows a regular `@Cacheable` call. With `sync = true`, `get(key, Callable)` loads atomically and caches immediately; rollback does not undo the cached value.

### Mutations and invalidation notifications

```mermaid
sequenceDiagram
    autonumber
    participant Client as Caller
    participant A as Service A
    participant DB as Data Source
    participant CA as A's Cache / Manager
    participant MQ as Event Service / Topic
    participant CB as B's Cache / Manager

    Client->>A: Call CacheEvict method
    A->>DB: Update data
    DB-->>A: Update complete
    A->>CA: evict(key) or clear(name)
    Note over A,CA: With transaction synchronization, the following actions wait until afterCommit
    CA->>CA: Invalidate locally and process dependencies
    Note over CA: If a reload handler exists, attempt to update or remove the old value
    CA->>CA: Attach manager UUID
    CA->>MQ: Send invalidation event
    par Echo to Service A
        MQ-->>CA: Receive event
        CA->>CA: Compare sender UUID and skip own echo
    and Broadcast to Service B
        MQ-->>CB: Receive event
        CB->>CB: onlyEvict / onlyClear and process dependencies
        Note over CB: Local processing only, no further notification
    end
    A-->>Client: Return result
```

This example uses the default invalidation after method execution. Event reception is asynchronous and may finish after the caller receives the result. The two receive branches do not imply a delivery order across instances. `@CachePut` follows the same flow.

### Disconnection and recovery

```mermaid
sequenceDiagram
    autonumber
    participant Transport as Message Connection / Subscription
    participant Events as Event Service
    participant Client as Caller
    participant Manager as BasicCacheManager
    participant Cache as Local BasicCache
    participant DB as Data Source

    Transport-->>Events: Disconnected or events may have been missed
    Events->>Events: available = false, increment invalidation version
    opt Reads during outage
        Client->>Cache: Read
        Cache->>Manager: isCacheable()
        Manager->>Events: Check availability
        Events-->>Manager: false
        Manager-->>Cache: Bypass cache
        Cache-->>Client: Cache miss
        Client->>DB: Load data
        DB-->>Client: Return result
    end
    Transport-->>Events: Subscription recovered
    Events->>Events: available = true
    Client->>Cache: Read after recovery
    Cache->>Manager: isCacheable()
    Manager->>Events: Check availability and invalidation version
    Events-->>Manager: true and new version
    Manager->>Cache: Replace managed BasicCache storage
    Note over Manager,Cache: Discard old values without reload, onClear, or broadcast
    Manager-->>Cache: New storage available
    Cache-->>Client: Cache miss, reload data
```

The invalidation version changes even when there are no requests during an outage, allowing accesses after recovery to detect and discard stale cache data.

## Local cache vs. Redis load test

The source is the `manage.login_log` table in the lab's MySQL 8.0.46 instance. The benchmark reads 4,096 distinct primary keys from MySQL and seeds both caches with the results. Each query returns a 1 KiB string constructed in SQL. Workers issue synchronous requests over pre-opened JDBC and Redis connections. The JDBC connections are read-only and use server-prepared statements (`useServerPrepStmts=true`).

Measured on December 12, 2026 from Windows 11 (Core i9-13900HX, Temurin JDK 21.0.10), connected directly over the lab network to Docker MySQL 8.0.46 and Redis 7.4.9 on a separate Linux host (Core i7-6700). Each metric is the median of three rounds. Latencies below 1 µs are close to the timer resolution.

### Warm reads

The local cache and Redis already contain the MySQL query results. The direct MySQL baseline executes one SQL lookup for each requested key. Per worker and per round, the test measures 200,000 local reads, 10,000 Redis reads, and 10,000 MySQL queries. All three paths use the same key sequence seed. Local reads use more samples to extend the measurement window.

| Workers | Read path | Ops/s | p50 (µs) | p95 (µs) | p99 (µs) | MySQL queries per round |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | Direct MySQL | 940 | 1,054.7 | 1,203.5 | 1,437.2 | 10,000 |
| 1 | Local cache | 10,435,472 | 0.1 | 0.2 | 0.3 | 0 |
| 1 | Redis | 1,296 | 761.2 | 890.8 | 1,375.3 | 0 |
| 8 | Direct MySQL | 7,120 | 1,138.1 | 1,377.8 | 1,550.4 | 80,000 |
| 8 | Local cache | 45,315,253 | 0.1 | 0.2 | 0.2 | 0 |
| 8 | Redis | 11,815 | 665.6 | 820.2 | 940.2 | 0 |

### New instance after scaling out

Each round reads 1,024 distinct primary keys across eight workers. The new instance starts with an empty local cache and queries MySQL on each miss. Shared Redis retains the query results seeded by the existing instance. The direct MySQL baseline queries the same keys one at a time.

| Read path | Ops/s | p50 (µs) | p95 (µs) | p99 (µs) | MySQL queries per round |
| --- | ---: | ---: | ---: | ---: | ---: |
| Direct MySQL | 6,487 | 1,223.2 | 1,427.6 | 1,827.3 | 1,024 |
| Empty local cache | 6,004 | 1,219.5 | 1,378.0 | 2,310.8 | 1,024 |
| Warm shared Redis | 11,553 | 681.6 | 931.3 | 1,210.0 | 0 |

A local hit serves the value inside the JVM and avoids a network round trip. The new instance saves 1,024 MySQL queries per batch when it reuses the warm shared Redis cache. Latency varies with the network, database load, and query shape.

### Reproduce the benchmark

Set `PBC_BENCHMARK_JDBC_URL`, `PBC_BENCHMARK_JDBC_USER`, `PBC_BENCHMARK_JDBC_PASSWORD`, and `PBC_BENCHMARK_JDBC_TABLE`. Use a `schema.table` with a single-column integer primary key named `id` and at least 4,096 rows. Start a test Redis instance and run Maven in a separate terminal.

```shell
docker run --rm -p 127.0.0.1:6379:6379 redis:7-alpine
mvn -Pcache-benchmark -Dtest=CacheLoadBenchmark test
```

`PBC_BENCHMARK_REDIS_URL` defaults to `redis://127.0.0.1:6379`. The benchmark prints CSV rows with operations per second, latency percentiles, and MySQL query counts. Redis keys use a unique prefix per run, expire after 15 minutes, and are deleted when the run finishes.

## Development and verification

```shell
mvn test
mvn package
```

`mvn package` includes tests. Build with JDK 17 or later and Maven 3.6.3 or later. The compilation target is Java 17.

License: Apache-2.0. See [LICENSE](LICENSE).
