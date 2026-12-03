-- =============================================================================
-- 已通过记录表（question.accepted_num 的幂等依据）
--
-- 用法：
--   mysql -u root -p oj < sql/oj_accepted_migration.sql
--
-- 背景：
--   accepted_num 的口径是「通过人数」——同一用户对同一题反复 AC 只算一次。
--   原实现用「先查这个用户还有没有别的 AC 记录，没有就 +1」（check-then-act），
--   而判题结果由多条 MQ 消费者并发回写，是真实存在的竞态：
--
--     线程 A：查 → 没有 → 准备 +1
--     线程 B：查 → 也没有（A 还没写）→ 准备 +1
--     结果：同一用户被算成两个人
--
--   修法是让数据库做原子判断：唯一索引 uk_question_user 挡住重复，
--   应用侧用 INSERT IGNORE，影响行数就是结论。与 post_thumb 去重同一套模式。
--
-- 这个脚本可以重复执行。
-- =============================================================================

CREATE TABLE IF NOT EXISTS `question_accepted` (
    `id`          bigint   NOT NULL AUTO_INCREMENT COMMENT 'id',
    `question_id` bigint   NOT NULL COMMENT '题目 id',
    `user_id`     bigint   NOT NULL COMMENT '通过该题的用户 id',
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次通过时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_question_user` (`question_id`, `user_id`),
    KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户通过题目的记录（accepted_num 的幂等依据）';

-- ---------------------------------------------------------------------------
-- 回填历史数据（可选，但建议做一次）
--
-- 表刚上线时是空的，而库里已经有几万条历史 AC 记录。不回填的话，
-- 一个早就 AC 过的用户重新提交并通过时，会因为"表里没有记录"而被
-- 再算一次通过人数 —— 通过率会被系统性高估。
--
-- 回填规则：对每条 status=2（成功）的提交，取该 (题, 人) 的**最早**一次，
-- 落成一行。这样"首次通过时间"也是准的。
--
-- INSERT IGNORE 保证重复执行不会报错，也不会产生重复行。
-- ---------------------------------------------------------------------------
INSERT IGNORE INTO `question_accepted` (`question_id`, `user_id`, `create_time`)
SELECT `question_id`, `user_id`, MIN(`create_time`)
FROM `question_submit`
WHERE `status` = 2 AND `is_delete` = 0
GROUP BY `question_id`, `user_id`;
