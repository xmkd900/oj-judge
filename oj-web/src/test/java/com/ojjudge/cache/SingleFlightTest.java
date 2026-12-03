package com.ojjudge.cache;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 缓存击穿防护（{@link SingleFlight}）的测试，连真实 Redis。
 *
 * <h3>要证明的两件事</h3>
 * <ol>
 *   <li><b>100 个并发只回源 1 次</b> —— 这就是击穿防护本身。
 *       不防的话热点 key 失效瞬间会有 100 个请求同时打到数据库。</li>
 *   <li><b>锁是按 key 的</b> —— 100 个不同 key 应该各自回源，
 *       不能被串行成一根管子（那样吞吐会崩，比不防还糟）。</li>
 * </ol>
 * 第 2 点同样重要：很多手写的"分布式锁"实现正确性没问题，
 * 但把粒度搞成了全局，性能反而更差。
 */
class SingleFlightTest {

    private static final String KEY_PREFIX = "test:singleflight:";

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private void setUp() {
        try {
            RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("127.0.0.1", 6379);
            config.setDatabase(1);
            factory = new LettuceConnectionFactory(config);
            factory.afterPropertiesSet();
            StringRedisTemplate template = new StringRedisTemplate(factory);
            template.afterPropertiesSet();
            template.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping());
            redis = template;
        } catch (Exception e) {
            if (factory != null) {
                factory.destroy();
                factory = null;
            }
        }
        assumeTrue(redis != null, "本机没有可用的 Redis，跳过击穿防护集成测试");
    }

    @AfterEach
    void tearDown() {
        if (redis != null) {
            var keys = redis.keys(KEY_PREFIX + "*");
            if (keys != null && !keys.isEmpty()) {
                redis.delete(keys);
            }
        }
        if (factory != null) {
            factory.destroy();
            factory = null;
        }
    }

    @Test
    @DisplayName("100 个并发请求同一个 key，只回源 1 次")
    void concurrentMissLoadsOnce() throws InterruptedException {
        setUp();
        SingleFlight flight = new SingleFlight(redis);
        String cacheKey = KEY_PREFIX + "hot";
        String lockKey = cacheKey + ":lock";

        AtomicInteger loadCount = new AtomicInteger();
        int threads = 100;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        List<Object> results = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    Object value = flight.get(lockKey,
                            // 读缓存
                            () -> redis.opsForValue().get(cacheKey),
                            // 回源：模拟一次慢查询 + 写缓存
                            () -> {
                                int n = loadCount.incrementAndGet();
                                try {
                                    Thread.sleep(200);      // 模拟查库
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                String loaded = "loaded-" + n;
                                redis.opsForValue().set(cacheKey, loaded);
                                return loaded;
                            });
                    synchronized (results) {
                        results.add(value);
                    }
                } catch (Throwable t) {
                    synchronized (errors) {
                        errors.add(t);
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        assertThat(errors).isEmpty();
        assertThat(loadCount.get())
                .as("同一个 key 的并发 miss 只该有一个线程回源")
                .isEqualTo(1);
        assertThat(results).allSatisfy(v -> assertThat(v).isEqualTo("loaded-1"));
    }

    @Test
    @DisplayName("100 个不同 key 各自回源，不被串行化")
    void differentKeysLoadIndependently() throws InterruptedException {
        setUp();
        SingleFlight flight = new SingleFlight(redis);

        AtomicInteger loadCount = new AtomicInteger();
        int keys = 100;

        ExecutorService pool = Executors.newFixedThreadPool(keys);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(keys);

        for (int i = 0; i < keys; i++) {
            final String key = KEY_PREFIX + "k" + i;
            pool.submit(() -> {
                try {
                    start.await();
                    flight.get(key + ":lock",
                            () -> redis.opsForValue().get(key),
                            () -> {
                                loadCount.incrementAndGet();
                                String loaded = "v-" + key;
                                redis.opsForValue().set(key, loaded);
                                return loaded;
                            });
                } catch (Exception ignored) {
                    // 这里只关心计数
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        assertThat(loadCount.get())
                .as("不同 key 必须各自回源，锁是按 key 的而不是全局的")
                .isEqualTo(keys);
    }

    @Test
    @DisplayName("拿到锁的线程异常时锁会被释放，不会把 key 永久锁死")
    void lockReleasedOnLoaderException() {
        setUp();
        SingleFlight flight = new SingleFlight(redis);
        String key = KEY_PREFIX + "boom";
        String lockKey = key + ":lock";

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                flight.get(lockKey,
                        () -> null,
                        () -> {
                            throw new IllegalStateException("回源炸了");
                        }));

        // 锁必须已经释放，否则后续请求会一直等（虽然最终有 TTL 兜底，但要 10 秒）
        assertThat(redis.opsForValue().get(lockKey))
                .as("finally 里必须释放锁").isNull();
    }

    @Test
    @DisplayName("缓存命中时完全不回源")
    void cacheHitSkipsLoader() {
        setUp();
        SingleFlight flight = new SingleFlight(redis);
        String key = KEY_PREFIX + "hit";
        redis.opsForValue().set(key, "cached");

        AtomicInteger loadCount = new AtomicInteger();
        String value = flight.get(key + ":lock",
                () -> redis.opsForValue().get(key),
                () -> {
                    loadCount.incrementAndGet();
                    return "should-not-happen";
                });

        assertThat(value).isEqualTo("cached");
        assertThat(loadCount.get()).as("命中缓存不该触发回源").isZero();
    }
}
