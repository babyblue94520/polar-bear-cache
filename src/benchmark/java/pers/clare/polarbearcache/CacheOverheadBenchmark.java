package pers.clare.polarbearcache;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Compares in-process cache overhead between library versions, without external services.
 * Run the same compiled class with either version first on the classpath.
 * Arguments: {@code speed [names]} (default) prints ns/op per thread, optionally for comma-separated operations; {@code race} counts stale rounds.
 */
public class CacheOverheadBenchmark {
    private static final int KEYS = 4096;
    private static final long MEASURE_MILLIS = 100;
    private static final int ROUNDS = 5;
    private static final int WARMUP_ROUNDS = 5;

    public static void main(String[] args) throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(
                Application.class, PolarBearCacheAutoConfiguration.class)) {
            Service service = context.getBean(Service.class);
            Cache cache = context.getBean(CacheManager.class).getCache("cache");
            if (args.length > 0 && args[0].equals("race")) race(service, cache);
            else speed(service, cache, args.length > 1 ? Set.of(args[1].split(",")) : Set.of());
        }
    }

    private static void speed(Service service, Cache cache, Set<String> names) throws Exception {
        selected = names;
        String[] keys = new String[KEYS];
        for (int i = 0; i < KEYS; i++) keys[i] = "key:" + i;
        // The zero pass compiles every path before anything is measured.
        for (int threads : new int[]{0, 1, 8}) {
            for (String key : keys) cache.put(key, "value");
            measure("cacheable-hit", threads, i -> service.find(keys[i]));
            measure("cacheable-sync-hit", threads, i -> service.findSync(keys[i]));
            measure("cache-get-hit", threads, i -> cache.get(keys[i]));
            measure("evict-miss-put", threads, i -> {
                cache.evict(keys[i]);
                return service.find(keys[i]);
            });
            measure("evict-sync-load", threads, i -> {
                cache.evict(keys[i]);
                return service.findSync(keys[i]);
            });
            measure("cacheput", threads, i -> service.save(keys[i]));
            measure("cache-evict", threads, i -> {
                cache.evict(keys[i]);
                return null;
            });
        }
    }

    private interface Operation {
        Object run(int key);
    }

    private static Set<String> selected;

    private static void measure(String name, int threads, Operation operation) throws Exception {
        if (!selected.isEmpty() && !selected.contains(name)) return;
        if (threads == 0) {
            for (int i = 0; i < WARMUP_ROUNDS; i++) run(1, operation);
            return;
        }
        double[] results = new double[ROUNDS];
        run(threads, operation);
        for (int i = 0; i < ROUNDS; i++) results[i] = run(threads, operation);
        java.util.Arrays.sort(results);
        System.out.printf("%s,%d,%.1f%n", name, threads, results[ROUNDS / 2]);
    }

    private static volatile Object sink;

    private static double run(int threads, Operation operation) throws Exception {
        LongAdder operations = new LongAdder();
        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CompletableFuture<?>[] tasks = new CompletableFuture[threads];
            LongAdder nanos = new LongAdder();
            for (int t = 0; t < threads; t++) {
                int offset = t * (KEYS / threads);
                tasks[t] = CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    long begin = System.nanoTime();
                    long end = begin + TimeUnit.MILLISECONDS.toNanos(MEASURE_MILLIS);
                    long count = 0;
                    Object last = null;
                    while (System.nanoTime() < end) {
                        for (int i = 0; i < 256; i++) last = operation.run((int) ((offset + count++) & (KEYS - 1)));
                    }
                    nanos.add(System.nanoTime() - begin);
                    operations.add(count);
                    sink = last;
                }, executor);
            }
            CompletableFuture.allOf(tasks).get();
            return (double) nanos.sum() / operations.sum();
        } finally {
            executor.shutdown();
        }
    }

    /**
     * Four readers load while one writer updates the source and evicts.
     */
    private static void race(Service service, Cache cache) throws Exception {
        int readers = 4;
        int rounds = 20_000;
        for (boolean clear : new boolean[]{false, true}) {
            AtomicInteger stale = new AtomicInteger();
            cache.clear();
            CyclicBarrier begin = new CyclicBarrier(readers + 1);
            CyclicBarrier end = new CyclicBarrier(readers + 1, () -> {
                Cache.ValueWrapper value = cache.get("key");
                if (value != null && !value.get().equals(Service.SOURCE.get())) stale.incrementAndGet();
            });
            ExecutorService executor = Executors.newFixedThreadPool(readers + 1);
            CompletableFuture<?>[] tasks = new CompletableFuture[readers + 1];
            for (int t = 0; t <= readers; t++) {
                boolean writer = t == 0;
                tasks[t] = CompletableFuture.runAsync(() -> {
                    try {
                        for (int i = 0; i < rounds; i++) {
                            begin.await();
                            if (writer) {
                                Service.SOURCE.incrementAndGet();
                                if (clear) cache.clear();
                                else cache.evict("key");
                            } else {
                                service.findSource("key");
                            }
                            end.await();
                        }
                    } catch (Exception e) {
                        // Release the other threads instead of leaving them waiting.
                        begin.reset();
                        end.reset();
                        throw new IllegalStateException(e);
                    }
                }, executor);
            }
            try {
                CompletableFuture.allOf(tasks).get();
            } finally {
                executor.shutdownNow();
            }
            System.out.printf("stale-rounds-%s,%d,%d%n", clear ? "clear" : "key", rounds, stale.get());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnablePolarBearCache
    static class Application {
        @Bean
        Service service() {
            return new Service();
        }
    }

    public static class Service {
        // Static because fields of a proxied bean are not initialized on the proxy.
        static final AtomicInteger SOURCE = new AtomicInteger();

        @Cacheable(cacheNames = "cache", key = "#p0")
        public String find(String key) {
            return "value";
        }

        @Cacheable(cacheNames = "cache", key = "#p0", sync = true)
        public String findSync(String key) {
            return "value";
        }

        @CachePut(cacheNames = "cache", key = "#p0")
        public String save(String key) {
            return "value";
        }

        @Cacheable(cacheNames = "cache", key = "#p0")
        public Object findSource(String key) {
            return SOURCE.get();
        }
    }
}
