package com.ojjudge.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ojjudge.entity.QuestionAccepted;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface QuestionAcceptedMapper extends BaseMapper<QuestionAccepted> {

    /**
     * 记录"这个用户通过了这道题"，已经记录过就<b>安静地什么都不做</b>。
     *
     * <p>这是 {@code accepted_num} 幂等性的唯一可靠来源。唯一索引
     * {@code uk_question_user} 保证同一对 (question_id, user_id) 只能有一行；
     * {@code IGNORE} 让重复插入不抛异常，只把结果通过影响行数返回：
     *
     * <ul>
     *   <li>返回 1 —— 抢到了，这是该用户<b>首次</b>通过这道题，调用方应 {@code accepted_num + 1}</li>
     *   <li>返回 0 —— 之前就通过了，计数不动</li>
     * </ul>
     *
     * <p>为什么不能改成"先 SELECT 再 INSERT"：那正是要修掉的竞态。
     * 判题结果由多个 MQ 消费者并发回写，两条结果可能同时查到"没有记录"。
     *
     * @return 影响行数，见上
     */
    @Insert("INSERT IGNORE INTO question_accepted (question_id, user_id, create_time) "
            + "VALUES (#{questionId}, #{userId}, #{createTime})")
    int insertIgnore(QuestionAccepted accepted);

    /**
     * 这个人有没有通过过这道题。用于排查和补偿，不参与主流程判定。
     */
    @Select("SELECT COUNT(*) FROM question_accepted "
            + "WHERE question_id = #{questionId} AND user_id = #{userId}")
    int countByQuestionAndUser(@Param("questionId") Long questionId,
                               @Param("userId") Long userId);
}
