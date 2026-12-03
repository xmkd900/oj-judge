-- =============================================================================
-- 索引升级脚本（给已经建好的库补索引）
--
-- 用法：
--   mysql -u root -p oj < sql/oj_index.sql
--
-- 为什么单独一个文件：
--   oj_schema.sql 里是 CREATE TABLE IF NOT EXISTS —— 对已经存在的表**不会改结构**，
--   所以在旧库上重跑它，新加的索引一个都不会生效。这个脚本才是给旧库用的。
--
-- 可以重复执行：
--   MySQL 没有 CREATE INDEX IF NOT EXISTS，所以这里用 information_schema 先查，
--   索引已经存在就跳过。重复执行不会产生重复索引，也不会报错。
--
-- 索引的取舍依据见文件末尾的说明。
-- =============================================================================

SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- user：账号唯一 + 创建时间排序
-- ---------------------------------------------------------------------------
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user'
            AND INDEX_NAME = 'uk_user_account'),
  'DO 0',
  'ALTER TABLE `user` ADD UNIQUE KEY `uk_user_account` (`user_account`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'user'
            AND INDEX_NAME = 'idx_create_time'),
  'DO 0',
  'ALTER TABLE `user` ADD KEY `idx_create_time` (`create_time`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- ---------------------------------------------------------------------------
-- question：列表主查询（过滤删除 + 按创建时间倒序）
-- ---------------------------------------------------------------------------
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question'
            AND INDEX_NAME = 'idx_del_ctime'),
  'DO 0',
  'ALTER TABLE `question` ADD KEY `idx_del_ctime` (`is_delete`, `create_time`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- ---------------------------------------------------------------------------
-- question：标题前缀搜索
--
-- Codeforces 题号就在标题开头（CF1B Spreadsheets），搜索框最高频的输入就是题号。
-- 原来用 LIKE '%x%' 前置通配符，索引完全用不上，得扫完所有未删除的题目再逐行过滤。
-- 加这个索引后，前缀匹配 LIKE 'x%' 走 range 扫描，实测 rows 4266 → 1。
-- 注意：它帮不了 '%x%'（中间词），那条路径仍然走 idx_del_ctime，属于兜底，保持不变。
-- ---------------------------------------------------------------------------
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question'
            AND INDEX_NAME = 'idx_title'),
  'DO 0',
  'ALTER TABLE `question` ADD KEY `idx_title` (`title`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- ---------------------------------------------------------------------------
-- question_submit：先加复合索引，再删掉被它覆盖的旧单列索引
-- （顺序不能反：先删单列索引的话，这段时间里查询就没索引可用了）
-- ---------------------------------------------------------------------------
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_submit'
            AND INDEX_NAME = 'idx_qus_user_status'),
  'DO 0',
  'ALTER TABLE `question_submit` ADD KEY `idx_qus_user_status` (`question_id`, `user_id`, `status`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_submit'
            AND INDEX_NAME = 'idx_user_ctime'),
  'DO 0',
  'ALTER TABLE `question_submit` ADD KEY `idx_user_ctime` (`user_id`, `create_time`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_submit'
            AND INDEX_NAME = 'idx_status'),
  'DO 0',
  'ALTER TABLE `question_submit` ADD KEY `idx_status` (`status`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- 下面两个单列索引已被上面的复合索引覆盖（复合索引的前缀就是它们），
-- 留着只会拖慢写入：每插入一条提交记录都要多维护两棵 B+ 树。
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_submit'
            AND INDEX_NAME = 'idx_question_id'),
  'ALTER TABLE `question_submit` DROP INDEX `idx_question_id`',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'question_submit'
            AND INDEX_NAME = 'idx_user_id'),
  'ALTER TABLE `question_submit` DROP INDEX `idx_user_id`',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- ---------------------------------------------------------------------------
-- 帖子表（原本是从模板带进来的空表，这次按评论区的实际需要改造）
--
-- 因为 post 表现有结构和新设计差别较大（多两个废弃列、缺 question_id），
-- 这里直接用 ALTER 对齐。表里原来是空的，改起来没有数据风险。
-- ---------------------------------------------------------------------------
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post'
            AND COLUMN_NAME = 'question_id'),
  'DO 0',
  'ALTER TABLE `post` ADD COLUMN `question_id` bigint NOT NULL COMMENT ''所属题目 id'' AFTER `id`');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- 删掉废弃列：评论区不需要标签，这次也不做收藏
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post'
            AND COLUMN_NAME = 'tags'),
  'ALTER TABLE `post` DROP COLUMN `tags`',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post'
            AND COLUMN_NAME = 'favour_num'),
  'ALTER TABLE `post` DROP COLUMN `favour_num`',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post'
            AND INDEX_NAME = 'idx_question_ctime'),
  'DO 0',
  'ALTER TABLE `post` ADD KEY `idx_question_ctime` (`question_id`, `create_time`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- 把这两列对齐到 oj_schema.sql 的新设计（旧表是模板带过来的，宽度和空值都不一致）
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post'
            AND COLUMN_NAME = 'title' AND COLUMN_TYPE <> 'varchar(128)'),
  'ALTER TABLE `post` MODIFY COLUMN `title` varchar(128) DEFAULT NULL COMMENT ''标题（可选）''',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post'
            AND COLUMN_NAME = 'content' AND IS_NULLABLE = 'YES'),
  'ALTER TABLE `post` MODIFY COLUMN `content` text NOT NULL COMMENT ''正文（纯文本）''',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- 点赞表的唯一索引：防重复点赞的关键（见 oj_schema.sql 里的说明）
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post_thumb'
            AND INDEX_NAME = 'uk_post_user'),
  'DO 0',
  'ALTER TABLE `post_thumb` ADD UNIQUE KEY `uk_post_user` (`post_id`, `user_id`)');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- idx_post_id 已被 uk_post_user 的前缀覆盖，删掉（先加唯一再加这个顺序反过来会出错）
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.STATISTICS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post_thumb'
            AND INDEX_NAME = 'idx_post_id'),
  'ALTER TABLE `post_thumb` DROP INDEX `idx_post_id`',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- 不做收藏，整张表删掉
SET @s = IF(
  EXISTS (SELECT 1 FROM information_schema.TABLES
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'post_favour'),
  'DROP TABLE `post_favour`',
  'DO 0');
PREPARE st FROM @s; EXECUTE st; DEALLOCATE PREPARE st;

-- ---------------------------------------------------------------------------
-- 说明：为什么是这几个
--
--   user.uk_user_account
--     账号唯一。光靠注册前 count 检查挡不住并发 —— 两个请求同时查到 0，
--     然后都插入成功。唯一索引是唯一可靠的防线。
--     副作用（删除后同名注册不了）由 UserServiceImpl#doLogicalDelete 处理。
--
--   question.idx_del_ctime (is_delete, create_time)
--     题目列表的查询是 WHERE is_delete=0 ORDER BY create_time DESC LIMIT n。
--     索引前两列顺序对应"先过滤再排序"，一次扫索引就能拿够数据，不用 filesort。
--
--   question_submit.idx_qus_user_status (question_id, user_id, status)
--     判题回写要查"该用户在这道题上之前通过过吗"：
--       WHERE question_id=? AND user_id=? AND status=2 AND id<>?
--     三列都在索引里，直接定位，不用回表。
--
--   question_submit.idx_user_ctime (user_id, create_time)
--     提交记录列表：WHERE user_id=? ORDER BY create_time DESC。
--     排序字段也在索引里，避免 filesort。
--
--   question_submit.idx_status
--     启动时找回卡住的判题记录：WHERE status IN (0,1)。
--     只在启动跑一次，但没索引就是全表扫描。
--
-- 没建的索引（有意为之）：
--   question.title
--     搜索是 LIKE '%关键词%'，前置通配符走不了 B+ 树索引，建了也没用。
--     数据量上万再考虑 FULLTEXT 全文索引。
--   question.user_id
--     已有，且管理端才用，数据量小。
-- =============================================================================
