package pers.clare.polarbearcache.aop;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.cache.interceptor.CacheResolver;
import org.springframework.cache.interceptor.KeyGenerator;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.SavepointManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import pers.clare.polarbearcache.EnablePolarBearCache;
import pers.clare.polarbearcache.PolarBearCache;
import pers.clare.polarbearcache.PolarBearCacheDependencies;
import pers.clare.polarbearcache.PolarBearCacheEventService;
import pers.clare.polarbearcache.PolarBearCacheManager;
import pers.clare.polarbearcache.PolarBearCacheProperties;
import pers.clare.polarbearcache.impl.BasicCacheManager;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * {@code @CachePut} evicts its key and notifies other instances instead of storing the returned value.
 */
class CachePutTest {
    private static final List<String> SENT = new ArrayList<>();
    private static final PolarBearCache CUSTOM = mock(PolarBearCache.class);
    private static Runnable onSend;
    private ConfigurableApplicationContext context;
    private Service service;
    private BasicCacheManager manager;
    private PolarBearCacheDependencies dependencies;
    private final TransactionTemplate transaction = new TransactionTemplate(new TransactionManager());

    @BeforeEach
    void setUp() {
        context = new SpringApplicationBuilder(Application.class).web(WebApplicationType.NONE).run();
        service = context.getBean(Service.class);
        manager = (BasicCacheManager) context.getBean("cacheManager");
        dependencies = context.getBean(PolarBearCacheDependencies.class);
        SENT.clear();
        onSend = null;
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    private static List<String> sent() {
        List<String> result = List.copyOf(SENT);
        SENT.clear();
        return result;
    }

    @Test
    void evictsAndNotifiesOnce() {
        Cache cache = manager.getCache("cache");
        cache.put("key", "old");
        assertEquals("new", service.save("key", () -> "new"));
        assertNull(cache.get("key"));
        assertEquals(List.of("main:cache/key"), sent());
        assertEquals("loaded", service.find("key", () -> "loaded"));
        assertEquals("loaded", service.find("key", () -> "unused"));
    }

    @Test
    void annotationSettingsDecideWhatIsNotified() {
        service.excludedByCondition("key");
        service.excludedByUnless("key");
        assertThrows(IllegalStateException.class, () -> service.save("key", () -> {
            throw new IllegalStateException("save failed");
        }));
        assertEquals(List.of(), sent());
        service.keyFromResult("key");
        assertEquals(List.of("main:cache/result-key"), sent());
        service.generatedKey("key");
        assertEquals(List.of("main:cache/generated-key"), sent());
        service.resolvedCache("key");
        assertEquals(List.of("main:resolved/key"), sent());
        service.otherManager("key");
        assertEquals(List.of("other:cache/key"), sent());
    }

    /**
     * Custom caches keep Spring's meaning and are told to notify.
     */
    @Test
    void customCacheStoresAndNotifies() {
        reset(CUSTOM);
        service.customCache("key");
        verify(CUSTOM).put("key", "key");
        verify(CUSTOM).putNotify("key");
    }

    @Test
    void sourceAndDependentWrittenTogetherAreBothLoadedAgain() {
        dependencies.depend("second", "first");
        dependencies.depend("first", "second");
        manager.getCache("first").put("key", "old");
        manager.getCache("second").put("key", "old");
        CompletableFuture<String> source = new CompletableFuture<>();
        CompletableFuture<String> result = service.saveBoth("key", source);
        assertNotNull(manager.getCache("first").get("key"));
        source.complete("new");
        assertEquals("new", result.join());
        assertNull(manager.getCache("first").get("key"));
        assertNull(manager.getCache("second").get("key"));
    }

    @Test
    void cancelledCallerDoesNotStoreLateResult() {
        CompletableFuture<String> source = new CompletableFuture<>();
        service.saveBoth("key", source).cancel(true);
        source.complete("old");
        assertNull(manager.getCache("first").get("key"));
        assertNull(manager.getCache("second").get("key"));
    }

    @Test
    void dependentRebuiltDuringTheWriteDoesNotKeepTheOldSource() {
        dependencies.depend("derived", "cache");
        assertEquals("v1", service.derived("key", () -> "v1"));
        onSend = () -> service.derived("key", () -> "v2");
        service.save("key", () -> "v2");
        assertEquals("v2", manager.getCacheOrNull("derived").getValue("key"));
    }

    @Test
    void waitsForTheCommit() {
        Cache cache = manager.getCache("cache");
        cache.put("key", "old");
        transaction.executeWithoutResult(status -> {
            service.save("key", () -> "rolled back");
            status.setRollbackOnly();
        });
        assertNotNull(cache.get("key"));
        assertEquals(List.of(), sent());

        transaction.executeWithoutResult(status -> {
            service.save("key", () -> "new");
            assertNotNull(cache.get("key"));
            assertEquals(List.of(), sent());
        });
        assertNull(cache.get("key"));
        assertEquals(List.of("main:cache/key"), sent());
    }

    @Test
    void handlerWritingInAnotherTransactionIsNotOverwritten() {
        TransactionTemplate independent = new TransactionTemplate(transaction.getTransactionManager());
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        manager.onClear("trigger", () -> independent.executeWithoutResult(status -> service.save("key", () -> "v2")));
        transaction.executeWithoutResult(status -> {
            manager.clear("trigger");
            service.save("key", () -> "v1");
        });
        assertNull(manager.getCache("cache").get("key"));
    }

    @Test
    void valuesFromARolledBackSavepointAreNotStored() {
        TransactionTemplate nested = new TransactionTemplate(transaction.getTransactionManager());
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        Cache cache = manager.getCache("cache");
        cache.put("evicted", "v1");
        cache.put("put", "v1");
        transaction.executeWithoutResult(status -> {
            nested.executeWithoutResult(inner -> {
                service.save("evicted", () -> "rolled back");
                cache.put("put", "rolled back");
                service.find("loaded", () -> "rolled back");
                inner.setRollbackOnly();
            });
            service.find("after", () -> "v1");
        });
        for (String key : List.of("evicted", "put", "loaded")) assertNull(cache.get(key), key);
        assertNotNull(cache.get("after"));
    }

    @Test
    void combinedWithCacheableOrEvictStoresNothing() {
        Cache cache = manager.getCache("cache");
        cache.put("other", "v1");
        assertEquals("v1", service.replaceAll("key", "v1"));
        assertNull(cache.get("key"));
        assertNull(cache.get("other"));
        assertEquals("v1", service.findAndSave("key", "v1"));
        assertNull(cache.get("key"));
        assertEquals("v2", service.findAndSave("key", "v2"));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EnablePolarBearCache
    static class Application {
        @Bean
        @Primary
        PolarBearCacheManager cacheManager(
                CacheAnnotationFactory factory, PolarBearCacheProperties properties, PolarBearCacheDependencies dependencies
        ) {
            return new BasicCacheManager(factory, properties, dependencies, new Events("main"));
        }

        @Bean
        PolarBearCacheManager otherManager(
                CacheAnnotationFactory factory, PolarBearCacheProperties properties, PolarBearCacheDependencies dependencies
        ) {
            return new BasicCacheManager(factory, properties, dependencies, new Events("other"));
        }

        @Bean
        KeyGenerator generator() {
            return (target, method, params) -> "generated-" + params[0];
        }

        @Bean
        CacheResolver resolver(@Qualifier("cacheManager") CacheManager manager) {
            return operation -> List.of(manager.getCache("resolved"));
        }

        @Bean
        CacheResolver customResolver() {
            return operation -> List.of(CUSTOM);
        }

        @Bean
        Service service(ObjectProvider<Service> self) {
            return new Service(self);
        }
    }

    private record Events(String name) implements PolarBearCacheEventService {
        @Override
        public void send(String body) {
            // Skip the prefix and the sender.
            String[] lines = body.split("\n", 3);
            SENT.add(name + ":" + lines[2].replace('\n', '/'));
            if (onSend != null) onSend.run();
        }

        @Override
        public void addListener(Consumer<String> listener) {
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public long getInvalidationVersion() {
            return 0;
        }
    }

    static class Service {
        private final ObjectProvider<Service> self;

        Service(ObjectProvider<Service> self) {
            this.self = self;
        }

        @Cacheable(cacheNames = "cache", key = "#p0")
        public String find(String key, Supplier<String> source) {
            return source.get();
        }

        @Cacheable(cacheNames = "derived", key = "#p0")
        public String derived(String key, Supplier<String> source) {
            return self.getObject().find(key, source);
        }

        @CachePut(cacheNames = "cache", key = "#p0")
        public String save(String key, Supplier<String> source) {
            return source.get();
        }

        @CachePut(cacheNames = "cache", key = "#p0", condition = "false")
        public String excludedByCondition(String key) {
            return key;
        }

        @CachePut(cacheNames = "cache", key = "#p0", unless = "true")
        public String excludedByUnless(String key) {
            return key;
        }

        @CachePut(cacheNames = "cache", key = "#result")
        public String keyFromResult(String key) {
            return "result-" + key;
        }

        @CachePut(cacheNames = "cache", keyGenerator = "generator")
        public String generatedKey(String key) {
            return key;
        }

        @CachePut(key = "#p0", cacheResolver = "resolver")
        public String resolvedCache(String key) {
            return key;
        }

        @CachePut(key = "#p0", cacheResolver = "customResolver")
        public String customCache(String key) {
            return key;
        }

        @CachePut(cacheNames = "cache", key = "#p0", cacheManager = "otherManager")
        public String otherManager(String key) {
            return key;
        }

        @Caching(put = {
                @CachePut(cacheNames = "first", key = "#p0"),
                @CachePut(cacheNames = "second", key = "#p0")})
        public CompletableFuture<String> saveBoth(String key, CompletableFuture<String> source) {
            return source;
        }

        @Caching(
                evict = @CacheEvict(cacheNames = "cache", allEntries = true, beforeInvocation = true),
                put = @CachePut(cacheNames = "cache", key = "#p0"))
        public String replaceAll(String key, String value) {
            return value;
        }

        @Caching(
                cacheable = @Cacheable(cacheNames = "cache", key = "#p0"),
                put = @CachePut(cacheNames = "cache", key = "#p0"))
        public String findAndSave(String key, String value) {
            return value;
        }
    }

    private static class Savepoints implements SavepointManager {
        @Override
        public Object createSavepoint() {
            return new Object();
        }

        @Override
        public void rollbackToSavepoint(Object savepoint) {
        }

        @Override
        public void releaseSavepoint(Object savepoint) {
        }
    }

    private static class TransactionManager extends AbstractPlatformTransactionManager {
        private final ThreadLocal<Object> current = new ThreadLocal<>();

        private TransactionManager() {
            setNestedTransactionAllowed(true);
        }

        @Override
        protected Object doGetTransaction() {
            Object existing = current.get();
            return existing == null ? new Savepoints() : existing;
        }

        @Override
        protected boolean isExistingTransaction(Object transaction) {
            return current.get() != null;
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
            current.set(transaction);
        }

        @Override
        protected Object doSuspend(Object transaction) {
            Object suspended = current.get();
            current.remove();
            return suspended;
        }

        @Override
        protected void doResume(Object transaction, Object suspended) {
            current.set(suspended);
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }

        @Override
        protected void doCleanupAfterCompletion(Object transaction) {
            current.remove();
        }
    }
}
