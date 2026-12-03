package com.ojjudge.mapper;

import com.ojjudge.entity.QuestionAccepted;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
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
 * {@code accepted_num} 幂等性的并发测试 —— <b>这是 P2 里最需要证明的一处</b>。
 *
 * <h3>要证明什么</h3>
 * <p>{@code question.accepted_num} 的口径是"通过人数"，同一用户对同一题
 * 反复 AC 只算一次。原实现靠"先查有没有别的 AC 记录，没有就 +1"（check-then-act），
 * 而判题结果由多条 MQ 消费者<b>并发</b>回写，于是：
 *
 * <pre>
 *   线程 A：查 → 没有 → 准备 +1
 *   线程 B：查 → 也没有（A 还没写）→ 准备 +1
 *   结果：一个用户被算成两个
 * </pre>
 *
 * <p>这个测试直接复现那个场景：<b>N 个线程同时为一个 (题, 人) 组合记账</b>，
 * 断言最终 {@code accepted_num} 只增加了 1。
 *
 * <h3>为什么要连真数据库</h3>
 * <p>竞态是数据库层面的（唯一索引 + INSERT IGNORE 的原子性）。
 * 用 mock 替掉 mapper 等于把要测的东西测掉了 —— 唯一索引根本不存在。
 */
@SpringBootTest
class QuestionAcceptedConcurrencyTest {

    @Autowired
    private QuestionAcceptedMapper questionAcceptedMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 用一道真实存在的题来做，因为 accepted_num 要往 question 表上写。
     * 用完把它恢复原值，避免污染开发数据。
     */
    private Long questionId;

    private Integer originalAcceptedNum;

    private static final long TEST_USER_ID = 999_999_999L;

    @BeforeEach
    void setUp() {
        boolean dbUp;
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            dbUp = true;
        } catch (Exception e) {
            dbUp = false;
        }
        assumeTrue(dbUp, "本机没有可用的数据库，跳过并发计数测试");

        // 挑一道有数据的题
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM question WHERE is_delete = 0 ORDER BY id LIMIT 1", Long.class);
        assumeTrue(!ids.isEmpty(), "库里没有题目，跳过");
        questionId = ids.get(0);

        originalAcceptedNum = jdbcTemplate.queryForObject(
                "SELECT accepted_num FROM question WHERE id = ?", Integer.class, questionId);

        cleanup();
    }

    @AfterEach
    void tearDown() {
        if (questionId != null && originalAcceptedNum != null) {
            jdbcTemplate.update("UPDATE question SET accepted_num = ? WHERE id = ?",
                    originalAcceptedNum, questionId);
        }
        cleanup();
    }

    private void cleanup() {
        if (questionId != null) {
            jdbcTemplate.update(
                    "DELETE FROM question_accepted WHERE question_id = ? AND user_id = ?",
                    questionId, TEST_USER_ID);
        }
    }

    /**
     * 模拟判题回写时的一次记账：先插入通过记录（原子），再决定是否 +1。
     * 这就是 {@code JudgeServiceImpl#increaseAcceptedNum} 的核心路径。
     *
     * @return true 表示这次真的加了 1
     */
    private boolean recordAccepted() {
        QuestionAccepted accepted = new QuestionAccepted();
        accepted.setQuestionId(questionId);
        accepted.setUserId(TEST_USER_ID);
        accepted.setCreateTime(LocalDateTime.now());

        int inserted = questionAcceptedMapper.insertIgnore(accepted);
        if (inserted == 0) {
            return false;               // 之前已通过，不重复计数
        }
        jdbcTemplate.update("UPDATE question SET accepted_num = accepted_num + 1 WHERE id = ?",
                questionId);
        return true;
    }

    // ------------------------------------------------------------------ 核心

    @Test
    @DisplayName("同一(题,人)并发 AC 20 次，accepted_num 只该 +1")
    void concurrentDuplicateAcceptsCountOnce() throws InterruptedException {
        int threads = 20;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger acceptedIncrements = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();                  // 让所有线程尽可能同时撞进去
                    if (recordAccepted()) {
                        acceptedIncrements.incrementAndGet();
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

        assertThat(errors).as("并发插入不该抛异常（INSERT IGNORE 会静默忽略）").isEmpty();
        assertThat(acceptedIncrements.get())
                .as("20 个并发里只有 1 个能抢到「首次通过」")
                .isEqualTo(1);

        Integer after = jdbcTemplate.queryForObject(
                "SELECT accepted_num FROM question WHERE id = ?", Integer.class, questionId);
        assertThat(after)
                .as("通过人数只能涨 1 —— 超了说明幂等失效")
                .isEqualTo(originalAcceptedNum + 1);

        Integer rows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM question_accepted WHERE question_id = ? AND user_id = ?",
                Integer.class, questionId, TEST_USER_ID);
        assertThat(rows).as("唯一索引保证只有一行记录").isEqualTo(1);
    }

    @Test
    @DisplayName("顺序重复提交同样只算一次")
    void sequentialDuplicateAcceptsCountOnce() {
        assertThat(recordAccepted()).isTrue();      // 首次
        assertThat(recordAccepted()).isFalse();     // 第二次
        assertThat(recordAccepted()).isFalse();     // 第三次

        Integer after = jdbcTemplate.queryForObject(
                "SELECT accepted_num FROM question WHERE id = ?", Integer.class, questionId);
        assertThat(after).isEqualTo(originalAcceptedNum + 1);
    }

    @Test
    @DisplayName("唯一索引真的存在 —— 没有它就是旧代码，竞态会重现")
    void uniqueIndexExists() {
        List<String> indexes = jdbcTemplate.queryForList(
                "SELECT DISTINCT INDEX_NAME FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_accepted' "
                        + "AND NON_UNIQUE = 0", String.class);

        assertThat(indexes)
                .as("uk_question_user 是幂等性的唯一依据，不能被误删")
                .contains("uk_question_user");
    }
}
