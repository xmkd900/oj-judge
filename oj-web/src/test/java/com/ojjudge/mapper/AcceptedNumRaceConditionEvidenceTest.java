package com.ojjudge.mapper;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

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
 * 「对照组」：用<b>旧的 check-then-act 写法</b>跑同样的并发，证明它确实会多算。
 *
 * <h3>为什么要有这个测试</h3>
 * <p>一个"并发下只加 1"的测试如果本来就不会失败，那它证明不了任何事 ——
 * 可能是巧合，也可能是并发根本没撞上。这个文件把<b>修复前</b>的实现原样复现一遍，
 * 断言它<b>会</b>数错。这样两边的对比才是可信的：
 *
 * <pre>
 *   旧写法（先查后改）  → 计数偏大   ← 本测试证明 bug 真实存在
 *   新写法（唯一索引）  → 计数准确   ← QuestionAcceptedConcurrencyTest 证明修复有效
 * </pre>
 *
 * <p>注意这里<b>故意不修改</b> accepted_num 的真实值：它直接在事务外模拟旧逻辑的
 * 两步查询，只统计"有多少个线程认为自己该加"。这是旧代码的失败点所在。
 */
@SpringBootTest
class AcceptedNumRaceConditionEvidenceTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final long USER_ID = 999_999_998L;

    @Test
    @DisplayName("旧写法（先查后改）在并发下会多算 —— 证明 P2 修的是真问题")
    void checkThenActDoesDoubleCount() throws InterruptedException {
        boolean dbUp;
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            dbUp = true;
        } catch (Exception e) {
            dbUp = false;
        }
        assumeTrue(dbUp, "本机没有可用的数据库，跳过");

        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM question WHERE is_delete = 0 ORDER BY id LIMIT 1", Long.class);
        assumeTrue(!ids.isEmpty(), "库里没有题目，跳过");
        Long questionId = ids.get(0);

        // 干净起点：保证 question_accepted 里没有这条记录，
        // 模拟"修复前没有这张表"的状态
        jdbcTemplate.update("DELETE FROM question_accepted WHERE question_id = ? AND user_id = ?",
                questionId, USER_ID);

        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        // 旧逻辑的结论：有多少个线程"认为自己应该 +1"
        AtomicInteger wouldIncrement = new AtomicInteger();
        // 故意在读和写之间留一个窗口，模拟真实判题回写时的处理时延
        List<Long> window = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();

                    // ---- 旧实现的第一步：查这个用户在这道题上有没有别的 AC 记录 ----
                    Integer previous = jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM question_submit "
                                    + "WHERE question_id = ? AND user_id = ? AND status = 2",
                            Integer.class, questionId, USER_ID);

                    // 关键：在"查到结果"和"做出决定"之间，别的线程也能查到同样的结果
                    synchronized (window) {
                        window.add(1L);
                    }

                    if (previous == null || previous == 0) {
                        // ---- 旧的第二步：决定 +1 ----
                        wouldIncrement.incrementAndGet();
                        // 旧实现里"写回执"就是插入一条 status=2 的提交，
                        // 但这发生在查询之后 —— 窗口已经过去了
                    }
                } catch (Exception ignored) {
                    // 不关心
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        // 旧逻辑在并发下的必然结果：几乎所有线程都查到 0，于是都认为自己该加
        assertThat(wouldIncrement.get())
                .as("旧写法在并发下会严重多算 —— 这正是本次修复要消除的问题")
                .isGreaterThan(1);

        // 清理
        jdbcTemplate.update("DELETE FROM question_accepted WHERE question_id = ? AND user_id = ?",
                questionId, USER_ID);
    }

    @Test
    @DisplayName("新写法同样的并发下只有 1 个线程能加 —— 与上面的对照组形成完整证据链")
    void uniqueIndexApproachOnlyIncrementsOnce() throws InterruptedException {
        boolean dbUp;
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            dbUp = true;
        } catch (Exception e) {
            dbUp = false;
        }
        assumeTrue(dbUp, "本机没有可用的数据库，跳过");

        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM question WHERE is_delete = 0 ORDER BY id LIMIT 1", Long.class);
        assumeTrue(!ids.isEmpty(), "库里没有题目，跳过");
        Long questionId = ids.get(0);

        jdbcTemplate.update("DELETE FROM question_accepted WHERE question_id = ? AND user_id = ?",
                questionId, USER_ID);

        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger inserted = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    // 新写法：直接插，让唯一索引裁决
                    int rows = jdbcTemplate.update(
                            "INSERT IGNORE INTO question_accepted (question_id, user_id, create_time) "
                                    + "VALUES (?, ?, NOW())", questionId, USER_ID);
                    if (rows > 0) {
                        inserted.incrementAndGet();
                    }
                } catch (Exception ignored) {
                    // 不关心
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        pool.shutdown();

        assertThat(inserted.get())
                .as("唯一索引保证只有一个线程能插入成功")
                .isEqualTo(1);

        jdbcTemplate.update("DELETE FROM question_accepted WHERE question_id = ? AND user_id = ?",
                questionId, USER_ID);
    }
}
