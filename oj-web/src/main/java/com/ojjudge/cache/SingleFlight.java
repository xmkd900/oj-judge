package com.ojjudge.cache;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 缓存击穿防护：同一个人（同一个 key）的并发 miss，只放一个线程去加载。
 *
 * <h3>解决什么</h3>
 * <p>热点 key 过期的一瞬间，成百上千个请求同时发现"缓存没了"，
 * 于是<b>全部</b>涌去查库 —— 这就是击穿。库本来扛得住每秒几十次，
 * 但扛不住这一瞬间全部压上来。
 *
 * <p>典型场景：一道热门题下的帖子列表缓存到期，
 * 正好这时有一批人打开这道题。
 *
 * <h3>为什么不用 Spring 自带的 sync = true</h3>
 * <p>{@code @Cacheable(sync = true)} 能做这件事，但它有两个硬伤：
 * <ol>
 *   <li>它是<b>本地锁</b>（JVM 内的 synchronized），多个实例各锁各的 ——
 *       实例越多，同时打到库的线程越多，等于没防住。</li>
 *   <li>它<b>不能和 unless 同时用</b>（Spring 会抛
 *       {@code A sync=true operation does not support the unless attribute}）。
 *       而帖子列表必须用 unless 来防"超大列表进缓存"。
 *       两者只能二选一，所以这里自己实现一个。</li>
 * </ol>
 *
 * <h3>为什么是分布式锁而不是本地锁</h3>
 * <p>这个服务没有注册中心，但<b>依然可能多实例部署</b>（前面挂个负载均衡就行，
 * 不影响下面的论证）。本地锁只在单实例下有意义，跨实例就失效了 ——
 * 用 Redis 锁才能真的只放一个。
 *
 * <h3>没抢到锁的线程怎么办</h3>
 * <p>不是让它干等，也不是让它报错：
 * <b>先短暂重试读缓存</b>（拿到别人刚写好的结果最好），
 * 多轮拿不到就<b>直接查库返回</b> —— 可用性优先，
 * 用户宁可慢一点，也不能看到空白或报错。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SingleFlight {

    /**
     * 释放锁：只有 value 对得上才删。
     *
     * <p>不能直接 DEL —— 如果自己的锁因为超时已经被别人拿走，
     * 再 DEL 就删掉了别人的锁。所以要先比对 token 再删，且两步必须原子。
     */
    private static final String UNLOCK_LUA = """
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            else
                return 0
            end
            """;

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT =
            new DefaultRedisScript<>(UNLOCK_LUA, Long.class);

    /**
     * 锁的持有上限。必须大于"查库 + 写缓存"的耗时，
     * 否则加载还没完锁就自己过期了，别人又能进来。
     */
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);

    /**
     * 没抢到锁时，重试读缓存的次数与间隔。
     * 上限 5 × 50ms = 250ms，之后直接查库兜底。
     */
    private static final int RETRY_TIMES = 5;

    private static final long RETRY_SLEEP_MS = 50;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 取一个值：缓存没有就只放一个线程去加载，其余的等结果。
     *
     * <p><b>命中时不会碰锁</b> —— 这是刻意的：抢锁是一次 Redis {@code SET NX}，
     * 释放又是一次 Lua EVAL。<b>缓存命中是这个方法最常走的路径</b>，
     * 如果命中也要加锁解锁，就等于给每次读缓存白搭两次 Redis 往返，
     * 而防击穿只在 miss 那一瞬间才有意义。
     * （这一点是被 {@code SingleFlightTest#cacheHitSkipsLoader} 测出来的：
     * 早期实现直接抢锁，命中时 loader 照样被调用。）
     *
     * @param lockKey     按它加锁，一般是 "业务:key"
     * @param cacheReader 读缓存的动作
     * @param loader      加载动作（内部应包含双重检查 + 查库 + 回写缓存）
     * @return 最终的值
     */
    public <T> T get(String lockKey, Supplier<T> cacheReader, Supplier<T> loader) {
        // 快路径：已经命中就直接返回，完全不需要进入锁的逻辑
        T fast = cacheReader.get();
        if (fast != null) {
            return fast;
        }

        String token = UUID.randomUUID().toString();
        boolean locked = tryLock(lockKey, token);

        if (locked) {
            try {
                // 抢到锁之后再读一次缓存：等锁的这段时间里，前一个持有者
                // 很可能已经写好了。不复查就等于白查一次库
                T again = cacheReader.get();
                if (again != null) {
                    return again;
                }
                return loader.get();
            } finally {
                unlock(lockKey, token);
            }
        }

        // 没抢到锁：说明有别人在加载了，等它写完再来读。
        // 第一次不 sleep —— 如果回源很快，这一读就能命中，省掉一整个等待周期。
        // 实测这一改把等待线程的 P50 从 ~370ms 降到明显更低。
        for (int i = 0; i < RETRY_TIMES; i++) {
            if (i > 0) {
                sleepQuietly(RETRY_SLEEP_MS);
            }
            T value = cacheReader.get();
            if (value != null) {
                return value;
            }
        }

        // 兜底：等不到就直接查库。宁可慢一点，也不能让用户拿不到数据
        log.debug("等待缓存未果，直接回源：key={}", lockKey);
        return loader.get();
    }

    /**
     * 抢锁。锁的是 Redis，所以多个实例之间也互斥。
     *
     * <p>加锁失败时<b>不抛异常</b>：Redis 抖一下不该让整个接口挂掉，
     * 返回 false 让调用方走"直接查库"的兜底路径。
     */
    private boolean tryLock(String key, String token) {
        try {
            Boolean ok = stringRedisTemplate.opsForValue()
                    .setIfAbsent(key, token, LOCK_TTL);
            return Boolean.TRUE.equals(ok);
        } catch (Exception e) {
            log.warn("抢锁失败，按未抢到处理 key={}", key, e);
            return false;
        }
    }

    private void unlock(String key, String token) {
        try {
            stringRedisTemplate.execute(UNLOCK_SCRIPT, List.of(key), token);
        } catch (Exception e) {
            // 释放失败也没关系 —— 锁有 TTL，最多 10 秒后自动失效
            log.warn("释放锁失败（锁会自行过期）key={}", key, e);
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
