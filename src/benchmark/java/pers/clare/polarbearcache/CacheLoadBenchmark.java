package pers.clare.polarbearcache;

import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import pers.clare.polarbearcache.impl.BasicCacheManager;
import pers.clare.polarbearcache.impl.CacheDependenciesImpl;
import pers.clare.polarbearcache.proccessor.CacheAnnotationFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Pipeline;
import redis.clients.jedis.Response;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CacheLoadBenchmark {
    private static final int KEY_COUNT = 4096;
    private static final int VALUE_BYTES = 1024;
    private static final int MAX_WORKERS = 8;
    private static final int LOCAL_WARMUP_PER_WORKER = 100_000;
    private static final int REDIS_WARMUP_PER_WORKER = 2_000;
    private static final int LOCAL_READS_PER_WORKER = 200_000;
    private static final int REDIS_READS_PER_WORKER = 10_000;
    private static final int COLD_READS_PER_WORKER = 128;
    private static final Duration TTL = Duration.ofMinutes(15);
    private final String[] keys = new String[KEY_COUNT];
    private final String[] values = new String[KEY_COUNT];

    @Test
    void compareLocalAndRedisWithMySql() throws Exception {
        String prefix = "polar-bear-benchmark:" + UUID.randomUUID() + ":";
        try (MySqlBenchmarkSource source = new MySqlBenchmarkSource()) {
            long[] ids = source.prepare(MAX_WORKERS, KEY_COUNT);
            for (int index = 0; index < KEY_COUNT; index++) {
                keys[index] = prefix + index;
                values[index] = source.select(0, ids[index]);
                assertEquals(payload(ids[index]), values[index]);
            }
            benchmark((worker, index) -> source.select(worker, ids[index]));
        }
    }

    private static String payload(long id) {
        String prefix = id + ":";
        return prefix + "x".repeat(VALUE_BYTES - prefix.length());
    }

    private void benchmark(Read source) throws Exception {
        String redisUrl = System.getenv().getOrDefault("PBC_BENCHMARK_REDIS_URL", "redis://127.0.0.1:6379");
        URI endpoint = URI.create(redisUrl);
        List<Jedis> clients = new ArrayList<>(MAX_WORKERS);
        BasicCacheManager existing = newManager();
        ExecutorService executor = Executors.newFixedThreadPool(MAX_WORKERS);
        try (Jedis setup = new Jedis(endpoint)) {
            assertEquals("PONG", setup.ping());
            for (int worker = 0; worker < MAX_WORKERS; worker++) {
                Jedis client = new Jedis(endpoint);
                clients.add(client);
                assertEquals("PONG", client.ping());
            }
            try {
                Cache local = existing.getCache("mysql-lookup");
                seed(local, setup);
                System.out.println("scenario,cache,workers,round,requests,ops_per_sec,p50_us,p95_us,p99_us,source_loads");
                benchmarkWarmReads(executor, local, clients, source);
                benchmarkNewInstance(executor, clients, source);
            } finally {
                try (Pipeline pipeline = setup.pipelined()) {
                    for (String key : keys) {
                        pipeline.del(key);
                    }
                    pipeline.sync();
                }
            }
        } finally {
            executor.shutdownNow();
            existing.destroy();
            clients.forEach(Jedis::close);
        }
    }

    private void seed(Cache local, Jedis redis) {
        try (Pipeline pipeline = redis.pipelined()) {
            List<Response<String>> responses = new ArrayList<>(KEY_COUNT);
            for (int index = 0; index < KEY_COUNT; index++) {
                local.put(keys[index], values[index]);
                responses.add(pipeline.setex(keys[index], TTL.toSeconds(), values[index]));
            }
            pipeline.sync();
            responses.forEach(response -> assertEquals("OK", response.get()));
        }
    }

    private void benchmarkWarmReads(ExecutorService executor, Cache local, List<Jedis> clients, Read source) throws Exception {
        Read localRead = (worker, index) -> local.get(keys[index], String.class);
        Read redisRead = (worker, index) -> clients.get(worker).get(keys[index]);
        for (int workers : new int[]{1, MAX_WORKERS}) {
            measure(executor, randomKeys(workers, LOCAL_WARMUP_PER_WORKER, 0), localRead);
            int[][] warmupKeys = randomKeys(workers, REDIS_WARMUP_PER_WORKER, 0);
            measure(executor, warmupKeys, redisRead);
            measure(executor, warmupKeys, source);
            for (int round = 1; round <= 3; round++) {
                int[][] localKeys = randomKeys(workers, LOCAL_READS_PER_WORKER, round);
                int[][] redisKeys = randomKeys(workers, REDIS_READS_PER_WORKER, round);
                if (round == 2) {
                    measure(executor, redisKeys, redisRead).print("warm", "redis", workers, round, 0);
                    measure(executor, localKeys, localRead).print("warm", "local", workers, round, 0);
                } else {
                    measure(executor, localKeys, localRead).print("warm", "local", workers, round, 0);
                    measure(executor, redisKeys, redisRead).print("warm", "redis", workers, round, 0);
                }
                measure(executor, redisKeys, source).print("warm", "mysql", workers, round, workers * REDIS_READS_PER_WORKER);
            }
        }
    }

    private static int[][] newInstanceKeys() {
        int[][] requestKeys = new int[MAX_WORKERS][COLD_READS_PER_WORKER];
        for (int worker = 0; worker < MAX_WORKERS; worker++) {
            for (int read = 0; read < COLD_READS_PER_WORKER; read++) {
                requestKeys[worker][read] = read * MAX_WORKERS + worker;
            }
        }
        return requestKeys;
    }

    private void benchmarkNewInstance(ExecutorService executor, List<Jedis> clients, Read source) throws Exception {
        int[][] requestKeys = newInstanceKeys();
        int requests = MAX_WORKERS * COLD_READS_PER_WORKER;
        // Each round represents a fresh instance joining an already warm fleet.
        for (int round = 1; round <= 3; round++) {
            measure(executor, requestKeys, source).print("new_instance", "mysql", MAX_WORKERS, round, requests);
            BasicCacheManager newInstance = newManager();
            AtomicInteger localLoads = new AtomicInteger();
            AtomicInteger redisLoads = new AtomicInteger();
            try {
                Cache emptyLocal = newInstance.getCache("mysql-lookup");
                Result local = measure(executor, requestKeys, (worker, index) ->
                        emptyLocal.get(keys[index], () -> {
                            localLoads.incrementAndGet();
                            return source.get(worker, index);
                        }));
                Result redis = measure(executor, requestKeys, (worker, index) -> {
                    Jedis client = clients.get(worker);
                    String value = client.get(keys[index]);
                    if (value == null) {
                        redisLoads.incrementAndGet();
                        value = source.get(worker, index);
                        client.setex(keys[index], TTL.toSeconds(), value);
                    }
                    return value;
                });
                assertEquals(requests, localLoads.get());
                assertEquals(0, redisLoads.get());
                local.print("new_instance", "local", MAX_WORKERS, round, localLoads.get());
                redis.print("new_instance", "redis", MAX_WORKERS, round, redisLoads.get());
            } finally {
                newInstance.destroy();
            }
        }
    }

    private static int[][] randomKeys(int workers, int reads, int round) {
        int[][] requestKeys = new int[workers][reads];
        for (int worker = 0; worker < workers; worker++) {
            SplittableRandom random = new SplittableRandom(31L * round + worker);
            for (int read = 0; read < reads; read++) {
                requestKeys[worker][read] = random.nextInt(KEY_COUNT);
            }
        }
        return requestKeys;
    }

    private Result measure(ExecutorService executor, int[][] requestKeys, Read operation) throws Exception {
        int readsPerWorker = requestKeys[0].length;
        long[] latencies = new long[requestKeys.length * readsPerWorker];
        CountDownLatch ready = new CountDownLatch(requestKeys.length);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> workers = new ArrayList<>(requestKeys.length);
        for (int worker = 0; worker < requestKeys.length; worker++) {
            int workerIndex = worker;
            workers.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                for (int read = 0; read < readsPerWorker; read++) {
                    int index = requestKeys[workerIndex][read];
                    long begin = System.nanoTime();
                    String value = operation.get(workerIndex, index);
                    latencies[workerIndex * readsPerWorker + read] = System.nanoTime() - begin;
                    if (value == null || !value.equals(values[index])) {
                        throw new AssertionError("Missing or incorrect value for key " + index);
                    }
                }
                return System.nanoTime();
            }));
        }
        ready.await();
        long begin = System.nanoTime();
        start.countDown();
        long end = begin;
        for (Future<Long> worker : workers) {
            end = Math.max(end, worker.get());
        }
        Arrays.sort(latencies);
        return new Result(latencies, end - begin);
    }

    private static BasicCacheManager newManager() {
        return new BasicCacheManager(new CacheAnnotationFactory(),
                new PolarBearCacheProperties().setDuration(TTL), new CacheDependenciesImpl(), null);
    }

    @FunctionalInterface
    private interface Read {
        String get(int worker, int index) throws Exception;
    }

    private record Result(long[] latencies, long elapsedNanos) {
        void print(String scenario, String cache, int workers, int round, int loads) {
            System.out.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%.2f,%.3f,%.3f,%.3f,%d%n",
                    scenario, cache, workers, round, latencies.length, latencies.length * 1e9 / elapsedNanos,
                    micros(0.50), micros(0.95), micros(0.99), loads);
        }

        private double micros(double percentile) {
            int index = (int) Math.ceil(latencies.length * percentile) - 1;
            return latencies[index] / 1000.0;
        }
    }
}
