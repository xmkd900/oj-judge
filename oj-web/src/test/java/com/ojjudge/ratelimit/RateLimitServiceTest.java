package com.ojjudge.ratelimit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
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
 * 滑动窗口限流的测试，<b>连真实 Redis</b>。
 *
 * <h3>为什么不用 mock</h3>
 * <p>这段逻辑的全部难点都在 <b>Lua 脚本的原子性</b>上：
 * "先数、没超就加一条"是两个动作，靠 Java 侧的 synchronized 是防不住的
 * （多实例场景下根本不同 JVM）。这些性质只有真的丢给 Redis 执行才能验证 ——
 * 用 mock 替掉 execute()，等于把要测的东西测掉了。
 *
 * <h3>连不上 Redis 就跳过</h3>
 * <p>用 {@code assumeTrue} 而不是硬失败：这个项目的单测应该能在没有中间件的
 * 机器上跑（比如简历筛选者只想看看能不能编译和过测试）。
 * 但只要 Redis 在，这些用例就会真实执行。
 */
class RateLimitServiceTest {

    private static final String KEY_PREFIX = "test:ratelimit:";

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RateLimitService service;

    /**
     * 尝试连上本机 Redis；连不上返回 null。
     */
    private StringRedisTemplate connect() {
        try {
            RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("127.0.0.1", 6379);
            config.setDatabase(1);              // 用 db1，不污染业务的 db0
            factory = new LettuceConnectionFactory(config);
            factory.afterPropertiesSet();
            StringRedisTemplate template = new StringRedisTemplate(factory);
            template.afterPropertiesSet();
            template.execute((org.springframework.data.redis.core.RedisCallback<String>) connection
                    -> connection.ping());
            return template;
        } catch (Exception e) {
            if (factory != null) {
                factory.destroy();
                factory = null;
            }
            return null;
        }
    }

    private void setUp() {
        redis = connect();
        assumeTrue(redis != null, "本机没有可用的 Redis，跳过限流集成测试");
        service = new RateLimitService(redis);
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

    // ------------------------------------------------------------------ 阈值

    @Test
    @DisplayName("阈值精确：允许正好 limit 次，第 limit+1 次被拒")
    void allowsExactlyLimitTimes() {
        setUp();
        String key = KEY_PREFIX + "exact";
        int limit = 10;

        int passed = 0;
        for (int i = 0; i < limit; i++) {
            if (service.tryAcquire(key, limit, Duration.ofMinutes(1))) {
                passed++;
            }
        }
        assertThat(passed).as("前 %d 次应全部放行", limit).isEqualTo(limit);

        // 第 11 次
        assertThat(service.tryAcquire(key, limit, Duration.ofMinutes(1)))
                .as("超过阈值必须被拒").isFalse();
    }

    @Test
    @DisplayName("limit <= 0 表示不限流，任何请求都放行")
    void nonPositiveLimitMeansUnlimited() {
        setUp();
        String key = KEY_PREFIX + "unlimited";

        for (int i = 0; i < 50; i++) {
            assertThat(service.tryAcquire(key, 0, Duration.ofMinutes(1))).isTrue();
        }
        assertThat(service.tryAcquire(key, -1, Duration.ofMinutes(1))).isTrue();
    }

    @Test
    @DisplayName("不同用户之间不会互相连坐")
    void differentKeysAreIsolated() {
        setUp();
        int limit = 3;

        for (int i = 0; i < limit; i++) {
            service.tryAcquire(KEY_PREFIX + "alice", limit, Duration.ofMinutes(1));
        }
        assertThat(service.tryAcquire(KEY_PREFIX + "alice", limit, Duration.ofMinutes(1)))
                .as("alice 自己已经打满").isFalse();

        assertThat(service.tryAcquire(KEY_PREFIX + "bob", limit, Duration.ofMinutes(1)))
                .as("bob 不该受 alice 影响").isTrue();
    }

    // ------------------------------------------------------------------ 窗口滑动

    @Test
    @DisplayName("窗口滑过去之后，名额会还回来")
    void windowSlidesAndReleasesQuota() throws InterruptedException {
        setUp();
        String key = KEY_PREFIX + "slide";
        int limit = 2;
        Duration window = Duration.ofMillis(800);

        assertThat(service.tryAcquire(key, limit, window)).isTrue();
        assertThat(service.tryAcquire(key, limit, window)).isTrue();
        assertThat(service.tryAcquire(key, limit, window)).as("已打满").isFalse();

        // 等窗口过去
        Thread.sleep(window.toMillis() + 400);

        assertThat(service.tryAcquire(key, limit, window))
                .as("窗口滑过后名额应恢复").isTrue();
    }

    @Test
    @DisplayName("固定窗口的临界突刺被挡住 —— 这正是选滑动窗口的理由")
    void noBurstAtWindowBoundary() throws InterruptedException {
        setUp();
        String key = KEY_PREFIX + "burst";
        int limit = 5;
        Duration window = Duration.ofMillis(600);

        // 在窗口末尾打满
        for (int i = 0; i < limit; i++) {
            service.tryAcquire(key, limit, window);
        }

        // 如果实现用的是固定窗口（INCR + EXPIRE），这里会是一个新窗口，
        // 于是 0.6 秒内实际放过了 2 倍配额。滑动窗口不应该出现这种情况。
        Thread.sleep(200);
        int passedInNextMoment = 0;
        for (int i = 0; i < limit; i++) {
            if (service.tryAcquire(key, limit, window)) {
                passedInNextMoment++;
            }
        }

        assertThat(passedInNextMoment)
                .as("窗口未过，不该再次放行满额")
                .isZero();
    }

    // ------------------------------------------------------------------ 并发

    @Test
    @DisplayName("并发下不会超发：100 个线程抢 10 个名额，正好只有 10 个通过")
    void concurrentAcquireDoesNotOverIssue() throws InterruptedException {
        setUp();
        String key = KEY_PREFIX + "concurrent";
        int limit = 10;
        int threads = 100;

        // 这是整个 Lua 脚本存在的意义。
        // 拆成"先 ZCARD 再 ZADD"两步的话，并发时会全部读到 9 然后一起写入，
        // 实际放行数会远大于 10。
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger passed = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    if (service.tryAcquire(key, limit, Duration.ofMinutes(1))) {
                        passed.incrementAndGet();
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
        assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        assertThat(errors).isEmpty();
        assertThat(passed.get())
                .as("并发下放行数必须精确等于阈值，不能超发")
                .isEqualTo(limit);
    }

    // ------------------------------------------------------------------ fail-open

    @Test
    @DisplayName("Redis 不可用时放行（fail-open），不把限流变成故障源")
    void redisDownMeansAllow() {
        // 指向一个没人监听的端口
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("127.0.0.1", 1);
        LettuceConnectionFactory dead = new LettuceConnectionFactory(config);
        dead.afterPropertiesSet();
        try {
            RateLimitService broken = new RateLimitService(new StringRedisTemplate(dead));
            assertThat(broken.tryAcquire(KEY_PREFIX + "dead", 1, Duration.ofMinutes(1)))
                    .as("限流是保护机制，不是门禁；基础设施抖动时应放行")
                    .isTrue();
        } finally {
            dead.destroy();
        }
    }
}
