package com.ojjudge.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 「某个用户已经通过某道题」的事实记录。
 *
 * <h3>为什么需要这张表</h3>
 * <p>{@code question.accepted_num} 的口径是<b>通过人数</b>（同一人对同一题反复 AC 只算一次）。
 * 原来的做法是"先查这个用户在这道题上还有没有别的 AC 记录，没有就 +1" ——
 * 这是典型的 <b>check-then-act</b>：
 *
 * <pre>
 *   判题线程 A：查 → 没有别的 AC 记录
 *   判题线程 B：查 → 也没有（A 还没写）
 *   判题线程 A：accepted_num + 1
 *   判题线程 B：accepted_num + 1     ← 同一用户被算了两次
 * </pre>
 *
 * <p>判题结果由 MQ 多条消费者并发回写，这个窗口是真实存在的。
 * {@code WHERE NOT EXISTS} 子查询也救不了：两个事务在各自的快照里都看不到对方未提交的行。
 *
 * <h3>为什么用唯一索引 + INSERT IGNORE</h3>
 * <p>唯一索引是数据库层面唯一的"原子判断"。{@code INSERT IGNORE} 让它不抛异常，
 * 只通过影响行数告诉调用方结果：1 = 我抢到了（这是首次通过），0 = 之前就通过了。
 * 这样"是不是第一次"由数据库一言而决，不存在窗口。
 *
 * <p>这与 {@code post_thumb} 解决点赞重复计数用的是同一套模式，保持一致。
 */
@Data
@TableName("question_accepted")
public class QuestionAccepted implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(type = IdType.AUTO)
    @TableField("id")
    private Long id;

    @TableField("question_id")
    private Long questionId;

    @TableField("user_id")
    private Long userId;

    @TableField("create_time")
    private LocalDateTime createTime;
}
