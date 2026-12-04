package com.ojjudge.vo;

import com.ojjudge.dto.JudgeInfo;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 提交记录视图。
 *
 * <h3>为什么带 questionTitle / userName</h3>
 * <p>只给 {@code questionId} 的话，用户看到的是一串数字，根本认不出是哪道题 ——
 * 必须先点进题目、再回头看 id 才能对上，体验很差。列表页尤其如此。
 *
 * <p>这两个字段是**冗余展示字段**，来源是提交时关联查出来的，
 * 不是从 question / user 表反查（见 {@code QuestionServiceImpl#toSubmitVO}）。
 * 题目改名后历史记录会显示旧标题 —— 这是可接受的取舍：
 * 提交记录本质是"当时发生了什么"的快照，改一个名字不该让历史记录集体变化。
 *
 * <h3>code 的权限语义</h3>
 * <p>字段保留在契约里，但只有<b>提交者本人或管理员</b>能拿到值，
 * 其余情况一律置为 null —— 这是接口层的权限，不是"前端用不用"的问题。
 */
@Data
public class QuestionSubmitVO implements Serializable {

    private static final long serialVersionUID = 1L;

    private Long id;

    private Long questionId;

    /**
     * 题目标题。列表页据此让用户认出"这是哪道题"，并可点击跳转。
     * 题目被删除时可能为 null。
     */
    private String questionTitle;

    private Long userId;

    /**
     * 提交者账号（脱敏展示用）。
     *
     * <p>对普通用户恒等于自己，只在管理员视角下才有区分意义。
     */
    private String userAccount;

    private String language;

    /**
     * 0 等待中 / 1 判题中 / 2 成功 / 3 失败
     */
    private Integer status;

    /**
     * 判题详情，对象（库里存的是 JSON 字符串）
     */
    private JudgeInfo judgeInfo;

    /**
     * 提交的源代码。
     *
     * <p>列表接口<b>不返回</b>代码（省带宽：一页 10 条代码可能几十 KB），
     * 只有详情接口 {@code GET /api/question/question_submit/get} 才带上。
     * 这样「点进去看源码」才有意义，也让列表接口保持轻量。
     */
    private String code;

    private LocalDateTime createTime;
}
