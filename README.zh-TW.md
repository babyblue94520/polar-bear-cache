# Polar Bear Cache

[English](README.md) | 繁體中文

以本地快取處理讀取，透過事件廣播讓多個服務實例清除失效資料，減少遠端快取查詢、網路 I/O 與物件重建成本。整合 Spring Cache 的 `@Cacheable`、`@CachePut` 與 `@CacheEvict`。

適合讀取頻繁、異動較少，且可以接受事件傳遞延遲的資料。各實例保有自己的快取；事件傳遞的是失效通知，不是快取值。

## 版本對照

請依應用程式的 Spring Boot 基準與 Java 版本選擇 Polar Bear Cache 版本。表中的 Spring 版本為各版本的建置基準。

| Polar Bear Cache | 最低 Java 版本 | Spring Boot | Spring Framework |
| --- | --- | --- | --- |
| `4.0.0-RELEASE` – `4.1.0-RELEASE` | 17 | 4.2.0 | 7.1.0 |
| `3.0.0-RELEASE` – `3.1.0-RELEASE` | 17 | 3.5.16 | 6.2.19 |
| `2.0.0-RELEASE` – `2.3.0-RELEASE` | 11 | 2.7.18 | 5.3.39 |
| `1.3.0-RELEASE` | 11 | 2.7.18 | 5.3.39 |
| `1.0.0-RELEASE` – `1.2.3-RELEASE` | 11 | 2.5.6 | 5.3.12 |

[Spring Boot 4.2 系統需求](https://docs.spring.io/spring-boot/4.2/system-requirements.html) · [Spring Boot 3.5 系統需求](https://docs.spring.io/spring-boot/3.5/system-requirements.html) · [Spring Boot 2.5 依賴版本](https://docs.spring.io/spring-boot/docs/2.5.6/reference/html/dependency-versions.html)

## 快速開始

在此專案執行 `mvn install`，將開發版安裝到本機 Maven 儲存庫，再於應用程式加入此依賴。

```xml
<dependency>
    <groupId>io.github.babyblue94520</groupId>
    <artifactId>polar-bear-cache</artifactId>
    <version>4.1.0-RELEASE</version>
</dependency>
```

在 Spring Boot 應用程式啟用：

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

預設會自動建立 `BasicCacheManager` 與快取依賴管理元件，不需要手動建立 manager。未提供 `PolarBearCacheEventService` Bean 時，只使用本地快取。

## 快取讀取與更新

以下片段放在 Spring 管理的 service 中；`User` 與 `repository` 代表應用程式自己的資料型別及資料來源。透過 Spring proxy 呼叫註解方法，同一物件內的直接呼叫不會觸發攔截。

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

| 操作 | 本地行為 | 已配置 event service 時 |
| --- | --- | --- |
| `@Cacheable` | 命中時回傳快取，未命中時載入 | 不廣播讀取結果 |
| `@CachePut` | 清除對應 key 與相關依賴，不存入回傳值 | 發出對應 key 的失效通知 |
| `@CacheEvict` | 清除對應 key 與相關依賴 | 發出對應 key 的失效通知 |
| `@CacheEvict(allEntries = true)` | 清除指定快取及相關依賴 | 發出該快取的清除通知 |

接收端只執行本地失效處理，不再次發送通知。若註冊 reload handler，失效處理可改為重新載入資料，詳見下方說明。

Cache operation 使用 Spring 的 annotation 解析，包含 interface、組合註解、`@AliasFor`、`@Caching` 及 `@CacheConfig` 預設值。`@CachePut` 通知依 operation 的 `cacheManager`、`cacheResolver`、`keyGenerator`、`condition` 與 `unless` 處理。

快取運算式若以 `#id` 等名稱引用方法參數，請在編譯應用程式時啟用 `-parameters`。`#p0` 等位置參照不受此編譯設定影響。內建的 `BasicCache` 支援同步快取方法。

### 載入與寫入期間的失效

讀取資料來源期間若收到失效通知、本機清除、`@CachePut`、`cache.put` 或斷線恢復，該次載入的值只回傳給呼叫端，不寫入快取，下次讀取會重新載入。`@Cacheable` 與 `sync = true` 都適用。

`@CachePut` 不存入回傳值，而是在方法成功後清除該 key、清除依賴並通知其他實例，下次讀取再載入。並行寫入的先後順序只有資料來源知道，存入回傳值可能讓較舊的值蓋掉較新的值。需要直接存入時請呼叫 `cache.put`，由呼叫端確保該值是最新的。

此機制無法處理尚未送達或遺失的通知，也無法辨識失效後才從落後副本或舊交易快照讀到的資料，因此仍建議設定 TTL。直接呼叫 `cache.get(key)` 再 `cache.put(key, value)` 視為直接寫入，不受保護，請改用 `cache.get(key, loader)`。

### 存活時間與延長

```yaml
polar-bear-cache:
  duration: 30s
  extension: false
```

- 未設定 duration 時，預設不因時間到期。
- `extension: true` 表示有效快取每次命中後重新計算存活時間。
- 讀取時會檢查是否過期；manager 另有每 60 秒執行的背景過期清理。

使用 `@CacheAlive` 覆寫指定快取的設定，可標在類別或方法上，方法設定優先：

```java
@CacheAlive(value = "30s", extension = true)
@Cacheable(cacheNames = "User", key = "#id")
public User find(Long id) {
    return repository.findById(id).orElse(null);
}
```

`CacheAlive` 的完整類名是 `pers.clare.polarbearcache.annotation.CacheAlive`，時間也可使用 `PT30S`。設定以 cache name 共用，同名快取應使用一致的 TTL 與 extension，避免不同方法的設定互相覆蓋。

若快取在設定被讀到之前就已建立（例如較早初始化的 bean 或 `@Lazy` bean），讀到後會套用到既有快取。先前未設 TTL 存入的項目會在下次讀取時視為過期。自訂 `createCache` 自行建立的快取不受影響。

### 交易行為

Manager 建立繼承 `BasicCache` 的 `TransactionCache`。當 Spring transaction synchronization 啟用時，`put`、`evict`、`clear` 及 `putNotify` 會延後至 afterCommit 執行；未啟用時立即執行。與 Spring 相同，`putIfAbsent` 即使在交易中也立即執行，rollback 不會撤銷寫入。`BasicCache` 本身一律立即執行操作。

commit 結果不明時（例如 commit 途中連線中斷），資料可能已寫入，因此清除與通知仍會執行，但不會存入任何值。在沒有實際交易的範圍內失敗時（例如 `PROPAGATION_SUPPORTS`、`PROPAGATION_NOT_SUPPORTED`），先前的寫入不會復原，處理方式相同。

同一交易內清除某個 key 之後才載入的值，commit 後不會留在快取。清除要到 commit 才生效，期間的載入仍可能讀到其他快取的舊值。

在其他 `afterCommit` 回呼或 `@TransactionalEventListener` 中呼叫這些操作也會生效，於同一交易的 afterCompletion 階段執行。

交易曾退回 savepoint 時（例如 `PROPAGATION_NESTED`），退回之前登記的寫入與載入結果都不會存入快取，清除仍會執行。

`@Cacheable(sync = true)` 使用的 `get(key, Callable)` 會原子載入並立即快取，rollback 不會撤銷該值。呼叫端必須自行避免快取未 commit 的資料；本元件不提供交易隔離。

同一個 key 同時只載入一次，其他呼叫端等待結果；若載入失敗或期間被失效，會重新載入。載入函式可以讀寫任何快取，包含同一個快取的其他 key，但不同 key 的載入不可互相等待。

## 快取指標

Polar Bear Cache 提供各應用程式實例的快取統計與 manager 可用狀態。注入 `PolarBearCacheManager`，即可取得 `CacheMetricsProvider`。

```java
CacheMetricsProvider metrics = cacheManager.getMetricsProvider();
if (metrics != null) {
    CacheAvailability availability = metrics.getAvailability();
    CacheStats userStats = metrics.getStats("User");
    Map<String, CacheStats> allStats = metrics.getAllStats();
}
```

`CacheMetricsProvider`、`CacheAvailability` 和 `CacheStats` 位於 `pers.clare.polarbearcache.metrics`。`getStats(name)` 對未知名稱或未收集統計的快取回傳全為零的快照。`getAllStats()` 列出已建立且有收集統計的快取。未提供指標的自訂 manager 可以從 `getMetricsProvider()` 回傳 `null`。

`getAvailability()` 可觀測狀態，不會觸發恢復。可使用快取時回傳 `AVAILABLE`，僅使用本地快取的 manager 也適用。啟用事件服務時，可能回傳 `EVENT_SERVICE_UNAVAILABLE`、版本不一致時的 `RECOVERY_REQUIRED`，或正在丟棄舊資料時的 `RECOVERING`。自訂 provider 預設回傳 `UNKNOWN`。

| `CacheStats` 方法 | 計數語意 |
| --- | --- |
| `getHitCount()`、`getMissCount()` | 讀取時有無有效快取項目。Loader 失敗仍計為一次 miss。 |
| `getBypassCount()` | 快取不可用時略過快取的讀取次數。這些讀取也包含在 `getMissCount()`。 |
| `getPutCount()` | 透過 `put` 寫入及透過 `putIfAbsent` 成功新增的次數。 |
| `getEvictCount()` | 清除 key 時成功移除的項目數。成功 reload 會保留項目，移除計數增加 0。 |
| `getKeyEvictCount()` | 與 `getEvictCount()` 相同。 |
| `getExpiredCount()` | 依 `@CacheAlive` 或 `polar-bear-cache.duration` 設定到期、且實際移除或替換的項目數。執行快取操作或背景清理時處理到期項目才計數。 |
| `getClearCount()` | 整批清除快取的次數。 |
| `getRecoveryClearCount()` | 恢復時丟棄該快取儲存的次數，包含重試或丟棄空的儲存。此值獨立於 `getClearCount()`。 |
| `getRejectedLoadCount()` | 載入期間 key 被清除或寫入，因此沒有保留在快取的載入值數量，包含 `onEvict` 處理器產生的值。呼叫端仍會取得該值。 |
| `getLoadRetryCount()` | 重新載入的次數：`sync = true` 的呼叫端等待其他載入，但該值沒有保留，或 `onEvict` 處理器的值在寫入時被清除而再次執行。一般 `@Cacheable` 在一次呼叫內不會載入兩次，下次讀取會計為 miss。 |
| `getRequestCount()`、`getHitRate()`、`getMissRate()` | Hit 與 miss 的總和，以及各自占總讀取數的比例。首次讀取前，兩個比例都是 `0.0`。 |

`CacheMetricsProvider.getNotificationRetryCount()` 回傳重送失敗通知的次數，不論成功與否。一則通知可能涵蓋所有快取，因此由 manager 計數。

### 透過 Spring Boot Actuator 匯出到 Prometheus

Micrometer 與 Prometheus 由應用程式設定。在 Spring Boot Web 應用程式加入以下依賴，版本由應用程式的 Spring Boot 依賴管理提供。 [Spring Boot 4.2 Actuator 與 Prometheus](https://docs.spring.io/spring-boot/4.2/reference/actuator/metrics.html#actuator.metrics.export.prometheus)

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

將以下組態類別放在應用程式的元件掃描範圍內，並把 `User` 換成實際的快取名稱。每個 `FunctionCounter` 在取樣時都會重新讀取快照，因此啟動後才建立的快取也會在使用後反映到計數。 [Micrometer Function Counter](https://docs.micrometer.io/micrometer/reference/concepts/counters.html#_function_tracking_counters)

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

若快取名稱是在執行期間決定，可透過 `getAllStats().keySet()` 發現已建立的快取，並為每個名稱註冊一次。有多個 manager 時，可加上 `cache.manager` 等標籤，以不同值區分各 manager。

在 `application.properties` 開放端點：

```properties
management.endpoints.web.exposure.include=health,prometheus
```

操作 `User` 快取後，到 `/actuator/prometheus` 確認 `polarbear_cache_requests_total`、`polarbear_cache_entries_removed_total` 和 manager 層級的 `polarbear_cache_available` gauge。將 Prometheus 指向應用程式的管理主機及連接埠，並設定抓取路徑為 `/actuator/prometheus`。

## 多服務事件整合

提供 `PolarBearCacheEventService` Bean，即可讓預設 manager 使用事件服務。Redis Pub/Sub 或其他訊息系統的連線、訂閱、重試與關閉生命週期由應用程式實作，本專案不內建 Redis client。

事件服務必須實作：

```java
public interface PolarBearCacheEventService {
    void send(String body);
    void addListener(java.util.function.Consumer<String> listener);
    boolean isAvailable();
    long getInvalidationVersion();
}
```

### 實作契約

1. `send` 將 body 原樣廣播給相同快取群組的所有實例，包含發送端自己的 listener。每個 manager 建立時產生一次 UUID v4，通知攜帶該來源 ID；接收時比對 ID，略過自己的回送事件（包含延遲或重複回送）。
2. `addListener` 註冊接收回呼，訊息 body 必須保持完整。不要把同一群組配置成只有其中一個實例能收到的競爭消費模式。
3. `isAvailable` 只有在事件發送與訂閱都可正常使用時才回傳 true。中斷期間，BasicCache 的讀取繞過快取，寫入也不會建立一般快取資料。
4. `getInvalidationVersion` 必須 thread-safe，並在可能漏掉事件時遞增。必須先更新版本，再讓恢復的連線對外回報 available。
5. 即使整段斷線、重連期間完全沒有快取請求，版本也必須改變；只修改 available 不足以偵測這種情況。

可在 adapter 中使用下列狀態管理片段，並由實際 transport 的連線／訂閱回呼更新狀態：

```java
private final AtomicLong invalidationVersion = new AtomicLong();
private volatile boolean available;

// 由 transport 在可能漏事件時呼叫。
public synchronized void onDisconnected() {
    available = false;
    invalidationVersion.incrementAndGet();
}

// 必須確認訂閱已恢復；只有 TCP 連上還不夠。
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

`AtomicLong` 來自 `java.util.concurrent.atomic`。此片段只展示狀態管理，不是完整 transport adapter；實作仍需處理失敗重試與過期連線回呼。

manager 在恢復後的快取存取中檢查版本，替換 BasicCache 的 storage，丟棄未被讀取的舊值。此動作不廣播、不執行 reload handler，也不觸發一般 `onClear` 回呼。先前捕捉舊 storage 的延後寫入與 reload 結果不會寫入新的 storage。

通知是非同步失效機制，傳遞延遲、遺失及發送失敗仍需由 transport 的可靠性設計處理；本元件不保證跨服務的強一致性，也不內建持久化事件重試。

### 失敗通知重送

通知格式為 `~pbc1~\n<sender UUID>\n<原始失效內容>`。重送沿用相同 UUID 與內容，不再使用 `senderQueue` 或回送標記期限。接收端仍接受舊格式，並將其視為遠端通知；舊版接收端無法解析新格式，因此同一群組需協調升級，不能直接混用新舊版本。UUID 僅用於辨識來源，不是驗證身分的機制。

`send()` 拋出 `RuntimeException` 時，manager 會在記憶體保留通知，預設每 5 秒執行一批重送。可指定間隔（至少 1ms）：

```yaml
polar-bear-cache:
  notification-retry-interval: 5s
```

相同訊息內容只保留一筆紀錄：單 key 失效、指定 cache 清除、全部清除分別比對。發送在 Map 鎖外執行，只有失敗才新增或替換紀錄。重送或中途相同通知成功時，只條件式移除發送前看到的那筆紀錄，不會刪掉期間新增的失敗；不同通知成功不會取消它。每次失敗都建立新紀錄，包含重送失敗。併發時可能額外重送，或在成功後因另一個尚未完成的發送失敗而再次留下紀錄；每批重送遇到第一筆失敗就停止，失敗與尚未處理的紀錄保留到下一個間隔再試，已成功的紀錄照常移除。adapter 應支援並行發送並設定逾時。保留的紀錄超過 10,000 筆時，改以一筆全部清除的通知取代，避免長時間斷線耗盡記憶體。

間隔從上一批重送完成後起算，與過期清理共用背景執行緒；manager 關閉時停止排程。紀錄不持久化，程序重啟會遺失，長期故障時不同通知的紀錄可能持續增加。`send()` 正常返回即視為成功，無法偵測返回後的非同步失敗或接收端漏收；adapter 必須在可偵測的發送失敗時拋出例外，仍建議以固定 TTL 保底。

### 多個 manager

每個 manager 應注入自己的 event service，使用獨立 topic／channel；不同服務實例中對應的 manager 則訂閱同一個 topic。

手動配置 manager 時，使用目前的建構子並明確指定 event service：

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

`CacheAnnotationFactory` 位於 `pers.clare.polarbearcache.proccessor`，`BasicCacheManager` 位於 `pers.clare.polarbearcache.impl`。

使用註解明確指定：

```java
@CachePut(cacheNames = "User", cacheManager = "userCacheManager", key = "#result.id")
public User save(User user) {
    return repository.save(user);
}
```

多 manager 時應明確配置 Spring 預設 manager，並優先指定 `cacheManager` 或 `cacheResolver`。目前通知邏輯在兩者皆未指定時依注入順序尋找 cache；BasicCacheManager 會動態建立 cache，因此不能靠 cache name 自動判定歸屬。

## 快取依賴

以下為初始化階段的設定片段，`dependencies` 是注入的 `PolarBearCacheDependencies`：

```java
// User 失效時，清除相同 key 的 SimpleUser。
dependencies.depend("SimpleUser", "User");

// User 任一 key 失效時，清除整份 AllUsers。
dependencies.depend("AllUsers", true, "User");

// 依賴的 key 不同時，可提供轉換函式。
dependencies.depend("UserSummary", key -> "summary:" + key, "User");
```

第一個參數是「依賴其他快取的名稱」，後面的名稱是來源。依賴清除會沿關係傳遞；接收遠端失效通知時也會處理本地依賴。

依賴快取會在它的所有來源都清除後才清除，避免期間的載入以尚未清除的來源重建。依賴關係形成循環時無法保證此順序。

轉換函式回傳 `null` 時略過該依賴快取；拋出例外時清除整份依賴快取。清除以單一 key 為單位；要清除多個 key 時，請逐一清除、清除整份快取，或以 `true` 設定依賴。

## Reload 與清除回呼

以下片段中的 `cacheManager` 是注入的 `PolarBearCacheManager`：

```java
cacheManager.<User>onEvict("User", (key, oldValue) ->
        repository.findById(Long.valueOf(key)).orElse(null));

cacheManager.onClear("AllUsers", () -> refreshLocalIndex());
```

- `onEvict` handler 回傳非 null 時嘗試更新快取；回傳 null 時移除原值。
- 單 key 失效即使沒有舊值也可呼叫 handler，`oldValue` 可能是 null。整份 clear 則逐一處理既有 entry。
- handler 發生例外時記錄錯誤並嘗試移除原值，繼續其餘清除與通知流程。
- handler 執行期間若同 key 已被更新，條件式移除／替換會保留新值。
- handler 執行期間若同 key 再次失效，先前的結果不會留下，由後一次失效重新呼叫 handler。
- `onClear` 在該次清除涉及的所有依賴快取都清完後才執行。
- handler 應直接查詢資料來源，避免再透過相同快取取得待失效資料。

### 程式化清除

```java
cacheManager.evict("User", "42");     // 本地失效、依賴清除並發送通知
cacheManager.clear("User");           // 清除指定快取、依賴並發送通知
cacheManager.clear();                 // 清除所有快取並發送通知

cacheManager.onlyEvict("User", "42"); // 僅本地失效及依賴處理
cacheManager.onlyClear("User");       // 僅本地清除及依賴處理
cacheManager.onlyClear();             // 僅本地清除所有快取
```

`only*` 方法不發送通知，且立即執行。manager 的具名方法會處理依賴；直接呼叫 cache 的 `onlyEvict`／`onlyClear` 只作用於該 cache。

清除所有快取的期間，讀取會短暫繞過快取，避免從尚未清除的快取取得舊資料。有 `onEvict` handler 的快取先重新載入，且在整個清除完成前不存入一般載入的值。

## 自訂實作與升級注意事項

- 4.1.0 的 `@CachePut` 改為清除並通知，不再存入回傳值，下次讀取時重新載入。只把值放在快取、沒有資料來源可重新載入的用法會讀不到值，請改為直接呼叫 `cache.put` 與 `putNotify`。未繼承 `BasicCache` 的自訂快取仍會收到 `put` 與 `putNotify`。
- 4.1.0 移除 `CachePutAop`、`CachePutConfig` 與 `CacheAnnotationFactory.getCachePuts`，通知改由快取攔截器發出。自訂 aspect 請改為呼叫 `PolarBearCache.evict`。
- 4.1.0 移除 `regex:` 清除、`CacheKeyUtil` 與 `CacheStats.getRegexEvictCount()`。以 `regex:` 開頭的 key 改視為一般 key，只清除完全相同的項目，不會報錯，升級前請先確認沒有使用。呼叫 `getRegexEvictCount()` 的程式需刪除該項指標。
- 不支援 `Mono`、`Flux` 等 reactive 回傳型別：`@Cacheable` 會拋出 `UnsupportedOperationException`。`@CachePut` 可回傳 `CompletableFuture`，完成後才清除並通知。
- 滾動升級期間，新舊版本對 `regex:` 開頭的通知解讀不同；若仍有使用，請先改寫再升級。
- `PolarBearCache.putNotify(String key)` 是必要方法，自訂實作必須明確提供通知行為。
- 自訂 `PolarBearCacheEventService` 必須實作失效版本契約。
- 已移除 Composite manager、EventSender 與 EventReceiver；事件收發整合在各 manager 內。
- 日誌使用 SLF4J API，實際 logging backend 由應用程式提供。
- `@Cacheable` 改由 `BasicCache.putLoaded` 寫入。子類別若覆寫 `put` 以攔截寫入，需一併覆寫此方法。manager 清除快取時呼叫 `clearStorage`，覆寫 `onlyClear` 者需改為覆寫此方法。
- `@CachePut` 與載入期間的失效保護需使用 Spring 預設的 proxy 模式，不支援 AspectJ 模式。自訂 `CacheInterceptor` 必須繼承 `CacheLoadInterceptor`。不符合時啟動會拋出例外，避免 `@CachePut` 只更新本機而未通知其他實例。
- BasicCache 將 key 轉成字串；不同 key 的字串表示必須能區分。
- 預設無 TTL 且沒有容量上限；大量不同 key 應搭配適當失效策略。

## 架構圖

### 分散式本地快取架構

各服務實例保有自己的本地快取，共用資料來源；訊息系統只廣播失效通知，不傳送快取值。

```mermaid
flowchart TB
    Client["用戶端"] --> LB["負載平衡器"]

    subgraph A["服務實例 A"]
        SA["Service / Spring Cache"]
        CA["Local Cache A"]
        MA["Cache Manager A<br/>獨立 UUID"]
        EA["Event Service Adapter A"]
        RA["失敗通知紀錄<br/>定時重送"]
        SA -->|讀取| CA
        SA -->|未命中後回填| CA
        SA -->|異動後觸發快取操作，交易中延後至 commit| MA
        MA -->|失效與依賴清除| CA
        MA -->|發送通知| EA
        EA -->|發送失敗| RA
        RA -->|依設定間隔重送| EA
        EA -->|接收通知| MA
    end

    subgraph B["服務實例 B"]
        SB["Service / Spring Cache"]
        CB["Local Cache B"]
        MB["Cache Manager B<br/>獨立 UUID"]
        EB["Event Service Adapter B"]
        RB["失敗通知紀錄<br/>定時重送"]
        SB -->|讀取| CB
        SB -->|未命中後回填| CB
        SB -->|異動後觸發快取操作，交易中延後至 commit| MB
        MB -->|失效與依賴清除| CB
        MB -->|發送通知| EB
        EB -->|發送失敗| RB
        RB -->|依設定間隔重送| EB
        EB -->|接收通知| MB
    end

    LB --> SA
    LB --> SB
    DB[("共用資料庫")]
    MQ["MQ 廣播通道<br/>只傳送失效通知"]
    SA -->|未命中時查詢 / 寫入資料| DB
    SB -->|未命中時查詢 / 寫入資料| DB
    EA -->|發布| MQ
    EB -->|發布| MQ
    MQ -->|廣播| EA
    MQ -->|廣播| EB
```

- 讀取命中本地快取就回傳；未命中則查資料庫，符合快取條件時回填本地。
- 異動先處理本地快取，再通知其他實例清除失效資料。manager 會略過自己 UUID 的通知，接收端也不會再次廣播。失敗紀錄由 manager 管理；發送成功時條件式移除先前紀錄，每批重送遇到第一筆失敗就停止。
- 事件服務不可用時繞過快取；恢復後依失效版本丟棄舊的本地 storage。
- 圖中呈現失效處理路徑；reload handler 可重新載入而非移除資料。通知傳遞有延遲，各實例可能短暫讀到不同版本，不保證強一致性。

### 本地讀取

```mermaid
sequenceDiagram
    autonumber
    participant Client as 呼叫端
    participant Service as 服務 / Spring Cache
    participant Cache as 本地 BasicCache
    participant Events as Event Service
    participant DB as 資料來源

    Client->>Service: 呼叫 Cacheable 方法
    Service->>Cache: 查詢 key
    opt 已配置 Event Service
        Cache->>Events: 檢查 available 與失效版本
        Events-->>Cache: 連線狀態與版本
    end
    alt 快取可用且命中有效值
        Cache-->>Service: 回傳快取值
    else 未命中、已過期或事件服務不可用
        Cache-->>Service: 未命中
        Service->>DB: 載入資料
        DB-->>Service: 資料
        opt 快取可用且符合快取條件
            Service->>Cache: 寫入快取
            Note over Service,Cache: 啟用交易同步時，put 延後至 afterCommit
        end
    end
    Service-->>Client: 回傳結果
```

此圖呈現一般 `@Cacheable`；`sync = true` 透過 `get(key, Callable)` 原子載入並立即快取，rollback 不撤銷快取。

### 異動與失效通知

```mermaid
sequenceDiagram
    autonumber
    participant Client as 呼叫端
    participant A as 服務 A
    participant DB as 資料來源
    participant CA as A 的 Cache / Manager
    participant MQ as Event Service / Topic
    participant CB as B 的 Cache / Manager

    Client->>A: 呼叫 CacheEvict 方法
    A->>DB: 更新資料
    DB-->>A: 更新完成
    A->>CA: evict(key) 或 clear(name)
    Note over A,CA: 啟用交易同步時，下列動作延後至 afterCommit
    CA->>CA: 本地失效並處理依賴
    Note over CA: 若有 reload handler，嘗試更新或移除舊值
    CA->>CA: 附上 manager UUID
    CA->>MQ: 發送失效事件
    par 回送至服務 A
        MQ-->>CA: 接收事件
        CA->>CA: 比對來源 UUID，略過自身回送
    and 廣播至服務 B
        MQ-->>CB: 接收事件
        CB->>CB: onlyEvict / onlyClear 並處理依賴
        Note over CB: 僅本地處理，不再次發送通知
    end
    A-->>Client: 回傳結果
```

此圖以預設方法執行後的失效為例。事件接收是非同步的，可能在呼叫端收到結果之後才完成；圖中兩個接收分支不代表跨實例的送達順序。`@CachePut` 的流程相同。

### 斷線與恢復

```mermaid
sequenceDiagram
    autonumber
    participant Transport as 訊息連線 / 訂閱
    participant Events as Event Service
    participant Client as 呼叫端
    participant Manager as BasicCacheManager
    participant Cache as 本地 BasicCache
    participant DB as 資料來源

    Transport-->>Events: 中斷或可能漏掉事件
    Events->>Events: available = false，遞增失效版本
    opt 中斷期間有讀取
        Client->>Cache: 讀取
        Cache->>Manager: isCacheable()
        Manager->>Events: 檢查 available
        Events-->>Manager: false
        Manager-->>Cache: 不使用快取
        Cache-->>Client: 未命中
        Client->>DB: 載入資料
        DB-->>Client: 回傳結果
    end
    Transport-->>Events: 訂閱恢復完成
    Events->>Events: available = true
    Client->>Cache: 恢復後讀取
    Cache->>Manager: isCacheable()
    Manager->>Events: 檢查 available 與失效版本
    Events-->>Manager: true 與新版本
    Manager->>Cache: 替換所管理的 BasicCache storage
    Note over Manager,Cache: 丟棄舊值，不觸發 reload、onClear 或廣播
    Manager-->>Cache: 可使用新 storage
    Cache-->>Client: 未命中，重新載入
```

即使斷線期間沒有請求，失效版本仍會改變，讓恢復後的存取能辨識並丟棄舊快取。

## 本地快取與 Redis 負載測試

以實驗室 MySQL 8.0.46 的 `manage.login_log` 為資料來源。測試先從 MySQL 讀取 4,096 個不同主鍵，每筆由 SQL 產生 1 KiB 字串，再用這批查詢結果填入本地快取與 Redis。讀取採同步呼叫，每個執行緒各使用預先建立的 JDBC 與 Redis 連線。JDBC 使用唯讀連線與伺服器端預備陳述式（`useServerPrepStmts=true`）。

測試於 2026-12-12 在 Windows 11（Core i9-13900HX、Temurin JDK 21.0.10）執行，透過實驗室網路直連另一台 Linux 主機（Core i7-6700）上的 Docker MySQL 8.0.46 與 Redis 7.4.9。表中的各項指標取三輪中位數。小於 1 µs 的數字接近計時器解析度。

### 暖機後讀取

本地快取與 Redis 都已預載 MySQL 查詢結果。直接查 MySQL 的路徑對同一組主鍵逐筆執行 SQL，作為基準。每輪每個執行緒量測 200,000 次本地快取讀取、10,000 次 Redis 讀取與 10,000 次 MySQL 查詢。三條路徑使用相同的隨機種子，本地讀取使用較多樣本來拉長量測時間。

| 執行緒 | 讀取方式 | 操作／秒 | p50（µs） | p95（µs） | p99（µs） | 每輪 MySQL 查詢 |
| ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | 直接查 MySQL | 940 | 1,054.7 | 1,203.5 | 1,437.2 | 10,000 |
| 1 | 本地快取 | 10,435,472 | 0.1 | 0.2 | 0.3 | 0 |
| 1 | Redis | 1,296 | 761.2 | 890.8 | 1,375.3 | 0 |
| 8 | 直接查 MySQL | 7,120 | 1,138.1 | 1,377.8 | 1,550.4 | 80,000 |
| 8 | 本地快取 | 45,315,253 | 0.1 | 0.2 | 0.2 | 0 |
| 8 | Redis | 11,815 | 665.6 | 820.2 | 940.2 | 0 |

### 擴容後的新實例

每輪以 8 個執行緒讀取 1,024 個不同主鍵。新實例的本地快取從空狀態開始，未命中時查詢 MySQL。共用 Redis 保留既有實例預載的查詢結果。直接查 MySQL 的路徑量測相同主鍵的逐筆查詢。

| 讀取方式 | 操作／秒 | p50（µs） | p95（µs） | p99（µs） | 每輪 MySQL 查詢 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 直接查 MySQL | 6,487 | 1,223.2 | 1,427.6 | 1,827.3 | 1,024 |
| 本地冷快取 | 6,004 | 1,219.5 | 1,378.0 | 2,310.8 | 1,024 |
| 已暖機的共用 Redis | 11,553 | 681.6 | 931.3 | 1,210.0 | 0 |

本地快取命中時可直接從 JVM 取值，省掉網路往返。新實例重用已暖機的 Redis 時，這批請求可省下 1,024 次 MySQL 查詢。實際延遲會隨網路、資料庫負載與 SQL 形狀而變動。

### 重跑方式

設定 `PBC_BENCHMARK_JDBC_URL`、`PBC_BENCHMARK_JDBC_USER`、`PBC_BENCHMARK_JDBC_PASSWORD` 和 `PBC_BENCHMARK_JDBC_TABLE`。指定的 `schema.table` 需有單欄整數主鍵 `id` 及至少 4,096 筆資料。啟動測試用 Redis，再另開終端機執行 Maven。

```shell
docker run --rm -p 127.0.0.1:6379:6379 redis:7-alpine
mvn -Pcache-benchmark -Dtest=CacheLoadBenchmark test
```

`PBC_BENCHMARK_REDIS_URL` 預設為 `redis://127.0.0.1:6379`。測試以 CSV 輸出每秒操作數、延遲百分位數和 MySQL 查詢次數。Redis key 使用單次執行專屬的前綴，有效期限為 15 分鐘，並在測試結束時清除。

## 開發與驗證

```shell
mvn test
mvn package
```

`mvn package` 包含測試。建置需要 JDK 17 與 Maven 3.6.3 以上版本，編譯目標為 Java 17。

授權：Apache-2.0，詳見 [LICENSE](LICENSE)。
