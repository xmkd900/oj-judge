-- =============================================================================
-- oj-judge 数据库建表脚本
--
-- 用法（从零搭建）：
--   mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS oj DEFAULT CHARSET utf8mb4;"
--   mysql -u root -p oj < sql/oj_schema.sql
--
-- 安全说明：
--   全部使用 CREATE TABLE IF NOT EXISTS —— 在已有数据的库上重复执行**不会丢数据**。
--   如果需要彻底重置，请先手动 DROP TABLE 再执行本脚本。
--   本脚本不含任何 DROP 语句，避免误删。
--
-- 约定：
--   * 逻辑删除统一用 is_delete 字段（MyBatis-Plus 全局配置了 logic-not-delete-field）
--   * create_time / update_time 由数据库默认值维护，应用侧也会写入
--   * 字符集统一 utf8mb4 / utf8mb4_unicode_ci
-- =============================================================================

SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- 用户表
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user` (
    `id`            bigint       NOT NULL AUTO_INCREMENT COMMENT 'id',
    `user_account`  varchar(256) NOT NULL COMMENT '账号',
    `user_password` varchar(512) NOT NULL COMMENT '密码（BCrypt 哈希，绝不明文）',
    `user_name`     varchar(256) DEFAULT NULL COMMENT '用户昵称',
    `user_avatar`   varchar(1024) DEFAULT NULL COMMENT '用户头像',
    `user_profile`  varchar(512) DEFAULT NULL COMMENT '用户简介',
    `user_role`     varchar(256) NOT NULL DEFAULT 'user' COMMENT '用户角色：user/admin/ban',
    `create_time`   datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`   datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `is_delete`     tinyint      NOT NULL DEFAULT '0' COMMENT '是否删除',
    PRIMARY KEY (`id`),
    -- 账号唯一：防止并发注册时两个人抢到同一个账号（光靠应用层 count 检查挡不住并发）。
    -- ⚠️ 它和逻辑删除有冲突：删除只是打标记、行还在，会一直占着这个名字，
    --    同名账号就再也注册不了了。解决办法在 UserServiceImpl#doLogicalDelete ——
    --    删除前先把账号改名（原名 + #deleted# + id），把名字释放出来。
    UNIQUE KEY `uk_user_account` (`user_account`),
    -- 管理端用户列表默认按创建时间倒序，没有它就要 filesort
    KEY `idx_create_time` (`create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户';

-- ---------------------------------------------------------------------------
-- 题目表
--
-- 注意：这里**没有 tags 列**。标签的唯一数据源是 question_tag 关联表。
--       早期版本有个 tags 冗余列（存 JSON 数组），但它只写不读 ——
--       筛选和展示都走关联表，于是成了没有机制能发现不一致的死数据，已删除。
--       需要连标签一起返回时，由 Service 从关联表查出来挂到 Question.tagList
--       （@TableField(exist = false) 非数据库字段）上。详见 API.md 3.10。
--
--       judge_case / judge_config / samples 三列仍是 JSON 字符串。
--
--       注意 samples（示例）和 judge_case（判题用例）是两回事：
--       示例公开给做题的人看（洛谷题面里的输入/输出样例），判题用例保密。
--       混用的话边界数据就泄露了，题目也失去区分度。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `question` (
    `id`           bigint       NOT NULL AUTO_INCREMENT COMMENT 'id',
    `title`        varchar(512) DEFAULT NULL COMMENT '标题',
    `content`      text COMMENT '内容（Markdown）',
    `samples`      text COMMENT '示例（样例），json 数组：[{input,output,explanation}]。公开给所有做题的人',
    `answer`       text COMMENT '题目答案（敏感，只对作者本人或管理员开放）',
    `submit_num`   int          NOT NULL DEFAULT '0' COMMENT '题目提交数',
    `accepted_num` int          NOT NULL DEFAULT '0' COMMENT '题目通过数',
    `judge_case`   text COMMENT '判题用例（json 数组）',
    `judge_config` text COMMENT '判题配置（json 对象）',
    `thumb_num`    int          NOT NULL DEFAULT '0' COMMENT '点赞数',
    `favour_num`   int          NOT NULL DEFAULT '0' COMMENT '收藏数',
    `user_id`      bigint       NOT NULL COMMENT '创建用户 id',
    `create_time`  datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time`  datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `is_delete`    tinyint      NOT NULL DEFAULT '0' COMMENT '是否删除',
    PRIMARY KEY (`id`),
    KEY `idx_user_id` (`user_id`),
    -- 题目列表的主查询：WHERE is_delete=0 ORDER BY create_time DESC LIMIT n
    -- 这个索引让过滤和排序都能走索引，避免先扫全表再 filesort。
    -- 把 is_delete 放前面是因为查询恒带 is_delete=0，放在后面就用不上了。
    KEY `idx_del_ctime` (`is_delete`, `create_time`),
    -- 标题前缀搜索。Codeforces 题号就在标题开头（CF1B Spreadsheets），
    -- 搜索框最高频的输入就是题号；LIKE 'CF1B%' 能走这个索引做 range 扫描
    -- （实测 rows 4266 → 1），而原来的 LIKE '%关键词%' 前置通配符用不上任何索引。
    -- 搜标题中间的词仍会退回全模糊兜底，这条索引帮不了它，属于可接受的少数路径。
    -- 没有直接上 FULLTEXT / ES：题目 99.99% 是英文、总量约 1 万行，
    -- 前缀索引已覆盖最高频场景，再引组件是过度设计。
    KEY `idx_title` (`title`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='题目';

-- ---------------------------------------------------------------------------
-- 题目标签关联表
--
-- 为什么不用 question.tags 那一列做筛选：在 MySQL 8.0.41 上实测，
-- JSON 列上的 JSON_CONTAINS 走不了索引（多值索引建得上但优化器不用），
-- 5000 行就全表扫描，且做不了 GROUP BY 统计标签热度。
-- 这里 tag 列有普通索引 idx_tag，筛选能走索引。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `question_tag` (
    `id`          bigint      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `question_id` bigint      NOT NULL COMMENT '题目 id',
    `tag`         varchar(64) NOT NULL COMMENT '标签',
    `create_time` datetime    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_question_tag` (`question_id`, `tag`),
    KEY `idx_tag` (`tag`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='题目标签关联表';

-- ---------------------------------------------------------------------------
-- 题目提交记录表
--
-- status：0 等待中 / 1 判题中 / 2 成功 / 3 失败
-- 当前判题沙箱未接入，提交后状态会停在 0。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `question_submit` (
    `id`          bigint       NOT NULL AUTO_INCREMENT COMMENT 'id',
    `language`    varchar(128) NOT NULL COMMENT '编程语言',
    `code`        text         NOT NULL COMMENT '用户代码（仅本人或管理员可见）',
    `judge_info`  text COMMENT '判题信息（json 对象）',
    `status`      int          NOT NULL DEFAULT '0' COMMENT '判题状态（0 待判题 / 1 判题中 / 2 成功 / 3 失败）',
    `question_id` bigint       NOT NULL COMMENT '题目 id',
    `user_id`     bigint       NOT NULL COMMENT '创建用户 id',
    `create_time` datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `is_delete`   tinyint      NOT NULL DEFAULT '0' COMMENT '是否删除',
    PRIMARY KEY (`id`),
    -- 这三个索引是按代码里的实际查询反推的，不是凭感觉加的：
    --
    -- 1) 判题回写时查"这个用户在这道题上之前通过过吗"：
    --      WHERE question_id=? AND user_id=? AND status=2 AND id<>?
    --    三列顺序按"等值过滤"排列，前两列的前缀还能顺带cover
    --    "查某道题的所有提交"。
    KEY `idx_qus_user_status` (`question_id`, `user_id`, `status`),
    -- 2) 提交记录列表：WHERE user_id=? ORDER BY create_time DESC
    --    复合索引把排序也cover了，不会 filesort。
    --    它同时替代了原来的 idx_user_id（前缀就是 user_id）。
    KEY `idx_user_ctime` (`user_id`, `create_time`),
    -- 3) 启动时找回"卡住"的判题记录：WHERE status IN (0,1)
    --    只在启动时跑一次，但没索引就是全表扫描。
    KEY `idx_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='题目提交';

-- ---------------------------------------------------------------------------
-- 题目下的帖子（评论 / 讨论）
--
-- 这两张表原本是从用户中心模板带进来的，一直空着也没代码用。
-- 这次做题目评论区，顺手按实际需要改造：
--   * 删掉 tags：评论区不需要标签，而 varchar(1024) 存标签本来就是坏设计
--     （和之前删掉 question.tags 那个 JSON 列是同一个道理）
--   * 删掉 favour_num：这次只做点赞，不做收藏，多余的计数列只会让人困惑
--   * 删掉整张 post_favour 表：同上
--   * 新增 question_id：帖子必须挂在某道题下面
--   * title 保留但可空：讨论帖可以没标题，题解一般有
--   * content 纯文本：不做 Markdown，省掉 XSS 过滤和渲染的复杂度
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `post` (
    `id`          bigint       NOT NULL AUTO_INCREMENT COMMENT 'id',
    `question_id` bigint       NOT NULL COMMENT '所属题目 id',
    `title`       varchar(128) DEFAULT NULL COMMENT '标题（可选）',
    `content`     text         NOT NULL COMMENT '正文（纯文本）',
    `thumb_num`   int          NOT NULL DEFAULT '0' COMMENT '点赞数（冗余计数，与 post_thumb 的行数对应）',
    `user_id`     bigint       NOT NULL COMMENT '发帖人 id',
    `create_time` datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` datetime     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `is_delete`   tinyint      NOT NULL DEFAULT '0' COMMENT '是否删除',
    PRIMARY KEY (`id`),
    -- 主查询：WHERE question_id=? ORDER BY create_time DESC LIMIT n
    KEY `idx_question_ctime` (`question_id`, `create_time`),
    KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='题目下的帖子';

-- ---------------------------------------------------------------------------
-- 帖子点赞
--
-- 这张表的真正作用不是"记录谁点了赞"，而是用唯一索引 uk_post_user
-- **防止同一个人重复点赞**。并发下两个请求同时点赞，
-- 靠应用层"先查有没有赞过"是挡不住的（都查到没赞过，然后都插入），
-- 只有数据库唯一索引能保证只成功一次。详见 PostServiceImpl#thumbPost。
--
-- 注意 post.thumb_num 是冗余计数，靠本表保证它不会被重复加。
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `post_thumb` (
    `id`          bigint   NOT NULL AUTO_INCREMENT COMMENT 'id',
    `post_id`     bigint   NOT NULL COMMENT '帖子 id',
    `user_id`     bigint   NOT NULL COMMENT '点赞用户 id',
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_post_user` (`post_id`, `user_id`),
    KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='帖子点赞';

-- ---------------------------------------------------------------------------
-- 已通过记录（用于 question.accepted_num 的幂等计数）
--
-- 与 post_thumb 完全同一个思路：真正的数据是"这个用户通过了这道题"这个事实，
-- question.accepted_num 只是它的冗余计数。
--
-- 为什么必须有这张表：
--   accepted_num 的口径是**通过人数**（同一人反复 AC 只算一次）。
--   原实现靠"先查这个用户在这道题上还有没有别的 AC 记录，没有就 +1" ——
--   这是 check-then-act，而判题结果由多条 MQ 消费者**并发**回写，
--   两个线程可能同时查到"没有"，然后各加一次，同一用户被算成两个人。
--   唯一索引是数据库层面唯一的原子判断，没有窗口。
--
-- 应用侧用 INSERT IGNORE 写入，影响行数即结论：
--   1 = 首次通过（accepted_num + 1）／ 0 = 之前已通过（计数不动）
-- ---------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `question_accepted` (
    `id`          bigint   NOT NULL AUTO_INCREMENT COMMENT 'id',
    `question_id` bigint   NOT NULL COMMENT '题目 id',
    `user_id`     bigint   NOT NULL COMMENT '通过该题的用户 id',
    `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次通过时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_question_user` (`question_id`, `user_id`),
    KEY `idx_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='用户通过题目的记录（accepted_num 的幂等依据）';

-- =============================================================================
-- 可选：把某个账号提升为管理员
--
-- 系统里没有任何管理员时，用户管理页（/admin/user）进不去。
-- 先正常注册一个账号，再执行下面这条（把 '你的账号' 换成实际账号），
-- 然后**重新登录**（令牌里的角色是签发时固定的，不重登不会变）：
--
--   UPDATE `user` SET user_role = 'admin' WHERE user_account = '你的账号';
-- =============================================================================
