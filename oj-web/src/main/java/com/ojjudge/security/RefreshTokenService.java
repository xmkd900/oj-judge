package com.ojjudge.security;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Refresh Token 的 Redis 存储。
 *
 * <p>键设计：
 * <pre>
 *   auth:refresh:{userId}:{jti}   -> "1"，TTL = refresh token 有效期，代表一个"已签发的刷新令牌"
 *   auth:at:blacklist:{jti}       -> "1"，TTL = 该 access token 剩余寿命，登出后立刻失效
 * </pre>
 *
 * <p>由此获得三个能力：
 * <ul>
 *   <li>轮换（rotation）：每次刷新都换 jti，旧 refresh token 立即作废</li>
 *   <li>吊销：登出删除对应键，该设备的刷新令牌即刻失效</li>
 *   <li>重放检测：签名合法但 Redis 中已无记录 == 令牌被用过或已被偷用，判定为泄露并踢掉该用户全部设备</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RefreshTokenService {

    /**
     * SCAN 每批向服务端建议的条数（只是提示，实际返回多少由 Redis 决定）。
     */
    private static final long SCAN_COUNT = 100;

    private static final String REFRESH_KEY_PREFIX = "auth:refresh:";
    private static final String ACCESS_BLACKLIST_PREFIX = "auth:at:blacklist:";

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 登记一个新签发的 refresh token
     */
    public void store(Long userId, String jti, long ttlSeconds) {
        stringRedisTemplate.opsForValue().set(refreshKey(userId, jti), "1", Duration.ofSeconds(ttlSeconds));
    }

    /**
     * 轮换：删除旧的、登记新的。
     *
     * @return 旧令牌是否仍然有效；返回 false 说明发生了重放（令牌已用过 / 已被吊销）
     */
    public boolean rotate(Long userId, String oldJti, String newJti, long ttlSeconds) {
        String oldKey = refreshKey(userId, oldJti);
        Boolean deleted = stringRedisTemplate.delete(oldKey);
        boolean existed = Boolean.TRUE.equals(deleted);
        store(userId, newJti, ttlSeconds);
        return existed;
    }

    /**
     * 吊销单个 refresh token（单设备登出）
     */
    public void revoke(Long userId, String jti) {
        stringRedisTemplate.delete(refreshKey(userId, jti));
    }

    /**
     * 吊销该用户的全部 refresh token（疑似泄露 / 改密 / 封禁时调用）
     */
    public void revokeAll(Long userId) {
        Set<String> keys = scanKeys(REFRESH_KEY_PREFIX + userId + ":*");
        if (!keys.isEmpty()) {
            stringRedisTemplate.delete(keys);
        }
    }

    /**
     * 按模式找 key —— 用 SCAN，不用 KEYS。
     *
     * <p>KEYS 是"一口气遍历整个 keyspace 再一次性返回"，Redis 单线程，
     * 期间所有其它命令都得排队等它。<b>哪怕匹配到的只有几条也没用</b>：
     * 代价花在遍历上，不是花在返回上。所以这里必须换成分批迭代的 SCAN。
     *
     * <p>SCAN 可能返回重复 key（游标迭代期间数据有变动），
     * 但这里只是拿去 DEL，重复删除没有副作用。
     */
    private Set<String> scanKeys(String pattern) {
        Set<String> keys = new HashSet<>();
        ScanOptions options = ScanOptions.scanOptions()
                .match(pattern)
                .count(SCAN_COUNT)
                .build();
        try (Cursor<byte[]> cursor =
                     Objects.requireNonNull(stringRedisTemplate.getConnectionFactory())
                             .getConnection()
                             .scan(options)) {
            while (cursor.hasNext()) {
                keys.add(new String(cursor.next(), StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            // 扫描失败不能让"吊销全部设备"变成抛异常 ——
            // 那等于把安全动作变成不可用。记日志，按没找到处理。
            log.warn("扫描 refresh token 失败：pattern={}", pattern, e);
        }
        return keys;
    }

    /**
     * 把 access token 加入黑名单，使其立即失效（弥补 JWT 无状态的短板）
     */
    public void blacklistAccessToken(String jti, long remainingSeconds) {
        if (remainingSeconds <= 0) {
            return;
        }
        stringRedisTemplate.opsForValue()
                .set(blacklistKey(jti), "1", Duration.ofSeconds(remainingSeconds));
    }

    public boolean isAccessTokenBlacklisted(String jti) {
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(blacklistKey(jti)));
    }

    private String refreshKey(Long userId, String jti) {
        return REFRESH_KEY_PREFIX + userId + ":" + jti;
    }

    private String blacklistKey(String jti) {
        return ACCESS_BLACKLIST_PREFIX + jti;
    }
}
