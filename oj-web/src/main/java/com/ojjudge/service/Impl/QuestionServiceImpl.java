package com.ojjudge.service.Impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.ojjudge.cache.CacheNames;
import com.ojjudge.cache.QuestionCacheService;
import com.ojjudge.cache.QuestionIdPage;
import com.ojjudge.common.CommonConstant;
import com.ojjudge.common.ErrorCode;
import com.ojjudge.common.JsonUtils;
import com.ojjudge.common.SortUtils;
import com.ojjudge.dto.JudgeInfo;
import com.ojjudge.dto.QuestionAddDTO;
import com.ojjudge.dto.QuestionAdminQueryDTO;
import com.ojjudge.dto.QuestionEditDTO;
import com.ojjudge.dto.QuestionQueryDTO;
import com.ojjudge.dto.QuestionSubmitAddDTO;
import com.ojjudge.dto.QuestionSubmitQueryDTO;
import com.ojjudge.dto.QuestionUpdateDTO;
import com.ojjudge.entity.Question;
import com.ojjudge.entity.User;
import com.ojjudge.judge.event.SubmitCreatedEvent;
import com.ojjudge.entity.QuestionSubmit;
import com.ojjudge.exception.BusinessException;
import com.ojjudge.mapper.QuesionMapper;
import com.ojjudge.mapper.QuestionSubmitMapper;
import com.ojjudge.mapper.UserMapper;
import com.ojjudge.security.LoginUserDetails;
import com.ojjudge.security.SecurityUtils;
import com.ojjudge.service.QuestionService;
import com.ojjudge.service.QuestionTagService;
import com.ojjudge.vo.QuestionSubmitVO;
import com.ojjudge.vo.QuestionVO;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import com.ojjudge.ratelimit.RateLimitService;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class QuestionServiceImpl extends ServiceImpl<QuesionMapper, Question> implements QuestionService {

    /**
     * 题目默认排序：创建时间倒序，新发的题排最前面
     */
    private static final String DEFAULT_QUESTION_SORT = "createTime";

    private static final String DEFAULT_SUBMIT_SORT = "createTime";

    private final QuestionSubmitMapper questionSubmitMapper;

    private final UserMapper userMapper;

    private final QuestionTagService questionTagService;

    private final RateLimitService rateLimitService;

    private final JsonUtils jsonUtils;

    private final QuestionCacheService questionCacheService;

    private final org.springframework.context.ApplicationEventPublisher eventPublisher;

    /**
     * 每个用户每分钟最多提交几次。
     * 0 或负数 = 不限流。
     */
    @Value("${rate-limit.submit.limit-per-minute:10}")
    private int submitLimitPerMinute;

    // ------------------------------------------------------------ 查询（脱敏）

    /**
     * 题目列表（公开接口，游客也能看）。
     *
     * <p>拆成两步走缓存，原因见 {@link com.ojjudge.cache.CacheNames#QUESTION_IDS}：
     * 先取"这一页有哪些 id、共几条"（只在题目增删改时失效），
     * 再按 id 取每题详情（判题回写时按 id 精确失效）。
     * 全命中时一次 SQL 都不用打。
     */
    @Override
    public Page<QuestionVO> listQuestionVoByPage(QuestionQueryDTO queryDTO) {
        QuestionIdPage idPage = questionCacheService.listQuestionIdPage(queryDTO);
        List<QuestionVO> records = questionCacheService.getQuestionVoBatch(idPage.getIds());

        Page<QuestionVO> voPage = new Page<>(queryDTO.getCurrent(), queryDTO.getPageSize(),
                idPage.getTotal());
        voPage.setRecords(records);
        return voPage;
    }

    /**
     * 单道题的脱敏详情。
     *
     * <p>缓存实现在 {@link QuestionCacheService#getQuestionVo(Long)} ——
     * 必须跨 Bean 调用，同类内部调用走不到代理、缓存会静默失效。
     */
    @Override
    public QuestionVO getQuestionVoById(Long id) {
        return questionCacheService.getQuestionVo(id);
    }

    // ---------------------------------------------------------- 查询（完整实体）

    @Override
    public Page<Question> listQuestionByPage(QuestionAdminQueryDTO queryDTO) {
        requireAdmin();

        Page<Question> page = new Page<>(queryDTO.getCurrent(), queryDTO.getPageSize());
        SortUtils.apply(page, queryDTO.getSortField(), queryDTO.getSortOrder(),
                CommonConstant.QUESTION_SORT_FIELDS, DEFAULT_QUESTION_SORT);

        QueryWrapper<Question> wrapper = new QueryWrapper<>();
        wrapper.eq(queryDTO.getId() != null, "id", queryDTO.getId())
                .like(StringUtils.hasText(queryDTO.getTitle()), "title", queryDTO.getTitle())
                .eq(queryDTO.getUserId() != null, "user_id", queryDTO.getUserId());
        applyTagFilter(wrapper, queryDTO.getTags(), queryDTO.getTagMatchMode());

        Page<Question> result = this.page(page, wrapper);
        fillTagList(result.getRecords());
        return result;
    }

    @Override
    public Question getQuestionById(Long id) {
        Question question = this.getById(id);
        if (question == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "题目不存在");
        }
        requireOwnerOrAdmin(question.getUserId());
        fillTagList(List.of(question));
        return question;
    }

    // ------------------------------------------------------------------ 写操作

    /*
     * 下面是五个"必须清缓存"的写操作。三条规则：
     *
     *   动到标签关联表（question_tag）        → 清 TAGS 整份
     *   动到"有哪些题、共几条"                → 清 QUESTION_IDS 整份（新增/编辑/删除）
     *   动到某道题的内容或统计字段            → 清 QUESTION 那道题
     *
     * ⚠️ 最关键的一条：<b>判题回写不该碰 QUESTION_IDS</b>。
     * 判题只改 submit_num / accepted_num，那是 QuestionVO 里的内容，
     * 不影响"有哪些题、共几条"。把两个缓存分开就是为了这个 ——
     * 判一次题只失效一个 key，而不是把整片列表缓存冲掉。
     *
     * 两个容易漏的点：
     *   1. 新增题目也要清 TAGS —— 新题可能带来从没出现过的标签
     *   2. doQuestionSubmit 会 submit_num + 1，而这个字段就在 QuestionVO 里，
     *      不清的话"通过率"的分母会一直显示旧值
     *
     * 注解默认在方法正常返回后才清（抛异常不清，正好符合预期）。
     * 少数情况下清除发生在事务提交之前，理论上存在"并发读把旧数据又写回缓存"的窗口，
     * 这个窗口由 TTL 兜底 —— 最多脏 question-minutes 分钟，不是永久。
     */

    @Override
    @Caching(evict = {
            @CacheEvict(cacheNames = CacheNames.TAGS, allEntries = true),
            @CacheEvict(cacheNames = CacheNames.QUESTION_IDS, allEntries = true)
    })
    public Long addQuestion(QuestionAddDTO addDTO) {
        LoginUserDetails current = SecurityUtils.currentUser();

        Question question = new Question();
        question.setTitle(addDTO.getTitle());
        question.setContent(addDTO.getContent());
        question.setAnswer(addDTO.getAnswer());
        question.setSamples(jsonUtils.toJson(addDTO.getSamples()));
        question.setJudgeCase(jsonUtils.toJson(addDTO.getJudgeCase()));
        question.setJudgeConfig(jsonUtils.toJson(addDTO.getJudgeConfig()));
        // 这些字段由服务端设置 —— DTO 里根本没有，从源头杜绝客户端伪造
        question.setUserId(current.getUserId());
        question.setSubmitNum(0);
        question.setAcceptedNum(0);
        question.setThumbNum(0);
        question.setFavourNum(0);
        question.setCreateTime(LocalDateTime.now());
        question.setUpdateTime(LocalDateTime.now());

        this.save(question);
        // 标签权威数据写关联表；question.tags 只是冗余副本
        questionTagService.replaceTags(question.getId(), addDTO.getTags());
        return question.getId();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @Caching(evict = {
            @CacheEvict(cacheNames = CacheNames.TAGS, allEntries = true),
            @CacheEvict(cacheNames = CacheNames.QUESTION_IDS, allEntries = true),
            @CacheEvict(cacheNames = CacheNames.QUESTION, key = "#editDTO.id")
    })
    public boolean editQuestion(QuestionEditDTO editDTO) {
        Question old = this.getById(editDTO.getId());
        if (old == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "题目不存在");
        }
        requireOwnerOrAdmin(old.getUserId());
        return applyUpdate(old, editDTO);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    @Caching(evict = {
            @CacheEvict(cacheNames = CacheNames.TAGS, allEntries = true),
            @CacheEvict(cacheNames = CacheNames.QUESTION_IDS, allEntries = true),
            @CacheEvict(cacheNames = CacheNames.QUESTION, key = "#updateDTO.id")
    })
    public boolean updateQuestion(QuestionUpdateDTO updateDTO) {
        requireAdmin();
        Question old = this.getById(updateDTO.getId());
        if (old == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "题目不存在");
        }
        return applyUpdate(old, updateDTO);
    }

    @Override
    @Caching(evict = {
            @CacheEvict(cacheNames = CacheNames.TAGS, allEntries = true),
            @CacheEvict(cacheNames = CacheNames.QUESTION_IDS, allEntries = true),
            @CacheEvict(cacheNames = CacheNames.QUESTION, key = "#id")
    })
    public boolean deleteQuestion(Long id) {
        Question old = this.getById(id);
        if (old == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "题目不存在");
        }
        requireOwnerOrAdmin(old.getUserId());
        this.removeById(id);
        questionTagService.removeByQuestionId(id);
        return true;
    }

    // ------------------------------------------------------------- 提交与判题

    /**
     * 提交代码。判题是异步的，这里只落库（status=等待中）并派发事件。
     *
     * <p>⚠️ 这里的 {@code @Transactional} <b>不能删</b>。
     * 判题事件用的是 AFTER_COMMIT 语义，没有事务的话监听器根本不会触发，
     * 提交记录就会永远停在"等待中"。
     * 而监听器在提交之后才跑，所以也不会读到未提交的数据 —— 两个要求同时满足。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    @CacheEvict(cacheNames = CacheNames.QUESTION, key = "#submitAddDTO.questionId")
    public Long doQuestionSubmit(QuestionSubmitAddDTO submitAddDTO) {
        LoginUserDetails current = SecurityUtils.currentUser();

        // 按用户限流：一次判题要占一个 Docker 容器，不能让一个人把资源刷爆。
        // 放在最前面 —— 超限就不该再往下查题目、插记录了。
        if (!rateLimitService.tryAcquire(
                "submit:user:" + current.getUserId(),
                submitLimitPerMinute, Duration.ofMinutes(1))) {
            throw new BusinessException(ErrorCode.RATE_LIMIT_ERROR,
                    "提交太频繁了，每分钟最多 " + submitLimitPerMinute + " 次，请稍后再试");
        }

        Question question = this.getById(submitAddDTO.getQuestionId());
        if (question == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "题目不存在");
        }

        QuestionSubmit submit = new QuestionSubmit();
        submit.setQuestionId(submitAddDTO.getQuestionId());
        submit.setUserId(current.getUserId());
        submit.setLanguage(submitAddDTO.getLanguage());
        submit.setCode(submitAddDTO.getCode());
        submit.setStatus(QuestionSubmit.STATUS_WAITING);
        submit.setCreateTime(LocalDateTime.now());
        submit.setUpdateTime(LocalDateTime.now());
        questionSubmitMapper.insert(submit);

        // 提交数 +1；通过数要等判题结束回写，这里不动
        this.lambdaUpdate()
                .eq(Question::getId, question.getId())
                .setSql("submit_num = submit_num + 1")
                .update();

        // 关键：这里不直接调用判题服务。
        // 判题要在事务提交之后跑，否则异步线程读不到刚插入的这条记录。
        eventPublisher.publishEvent(new SubmitCreatedEvent(submit.getId()));
        return submit.getId();
    }

    @Override
    public Page<QuestionSubmitVO> listQuestionSubmitByPage(QuestionSubmitQueryDTO queryDTO) {
        LoginUserDetails current = SecurityUtils.currentUser();
        boolean admin = current.isAdmin();

        Page<QuestionSubmit> page = new Page<>(queryDTO.getCurrent(), queryDTO.getPageSize());
        SortUtils.apply(page, queryDTO.getSortField(), queryDTO.getSortOrder(),
                CommonConstant.QUESTION_SUBMIT_SORT_FIELDS, DEFAULT_SUBMIT_SORT);

        QueryWrapper<QuestionSubmit> wrapper = new QueryWrapper<>();
        wrapper.eq(queryDTO.getQuestionId() != null, "question_id", queryDTO.getQuestionId())
                .eq(queryDTO.getId() != null, "id", queryDTO.getId())
                .eq(queryDTO.getStatus() != null, "status", queryDTO.getStatus())
                .eq(StringUtils.hasText(queryDTO.getLanguage()), "language", queryDTO.getLanguage());
        // 收窄可见范围：普通用户只能看自己的，且必须在这里强制 ——
        // 放在 Controller 或靠前端传 userId 都不行，改个请求体就绕过去了。
        // 注意要"覆盖"而不是"叠加"：前端传来的 userId 一律不认，否则传别人的 id 照样能翻。
        if (admin) {
            wrapper.eq(queryDTO.getUserId() != null, "user_id", queryDTO.getUserId());
        } else {
            wrapper.eq("user_id", current.getUserId());
        }

        Page<QuestionSubmit> result = questionSubmitMapper.selectPage(page, wrapper);

        // 批量填充展示字段（题目标题 / 提交者账号）。
        // 用一次 IN 查询而不是逐条查 —— 一页 10 条就是 10 次往返，纯属浪费。
        Map<Long, String> titleById = loadQuestionTitles(result.getRecords());
        Map<Long, String> accountById = loadUserAccounts(result.getRecords());

        Page<QuestionSubmitVO> voPage = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        voPage.setRecords(result.getRecords().stream()
                // 列表页不返回代码：一页 10 条代码可能几十 KB，而列表根本用不到。
                // 想看图代码点进详情页（GET /question_submit/get）。
                .map(item -> toSubmitVO(item, current.getUserId(), admin, titleById, accountById, false))
                .toList());
        return voPage;
    }

    @Override
    public QuestionSubmitVO getQuestionSubmitById(Long id) {
        if (id == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "缺少提交记录 id");
        }
        LoginUserDetails current = SecurityUtils.currentUser();
        boolean admin = current.isAdmin();

        QuestionSubmit submit = questionSubmitMapper.selectById(id);
        if (submit == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "提交记录不存在");
        }
        // 非本人且非管理员：不返回 404，而是 40101。
        // 返回"不存在"会让调用方以为 id 错了，返回"无权限"才如实反映原因。
        if (!admin && !submit.getUserId().equals(current.getUserId())) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "只能查看自己的提交记录");
        }
        // 详情页要展示源码，所以这里 includeCode = true
        return toSubmitVO(submit, current.getUserId(), admin,
                loadQuestionTitles(List.of(submit)), loadUserAccounts(List.of(submit)), true);
    }

    // ------------------------------------------------------------------ 展示字段

    /**
     * 批量查题目标题：提交记录 → 题目 id 集合 → 一次 IN 查询。
     *
     * <p>已删除的题目查不到，对应记录显示为空（前端会退化成 "题目 #id"）。
     * 这是有意为之：提交记录不该因为题目被删就显示不出来。
     */
    private Map<Long, String> loadQuestionTitles(List<QuestionSubmit> submits) {
        List<Long> ids = submits.stream()
                .map(QuestionSubmit::getQuestionId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return this.listByIds(ids).stream()
                .filter(q -> q.getTitle() != null)
                .collect(java.util.stream.Collectors.toMap(
                        Question::getId, Question::getTitle, (a, b) -> a));
    }

    /**
     * 批量查提交者账号。
     */
    private Map<Long, String> loadUserAccounts(List<QuestionSubmit> submits) {
        List<Long> ids = submits.stream()
                .map(QuestionSubmit::getUserId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return userMapper.selectByIds(ids).stream()
                .filter(u -> u.getUserAccount() != null)
                .collect(java.util.stream.Collectors.toMap(
                        User::getId, User::getUserAccount, (a, b) -> a));
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 把编辑/更新的字段套用到已有题目上。
     * 只覆盖 DTO 中声明过的字段，userId / submitNum 等一律不动。
     */
    /**
     * 部分更新：只覆盖 DTO 里<b>真的传了值</b>的字段。
     *
     * <p>约定（与 {@code UserUpdateMyDTO} 保持一致，全项目统一）：
     * <pre>
     *   字段没传（null）      = 不修改  ← 前端"不想改"就别传
     *   空字符串 / 空数组      = 显式清空
     *   有值                  = 更新
     * </pre>
     *
     * <p>⚠️ 早期版本是无脑 {@code old.setXxx(dto.getXxx())}，后果很严重：
     * 前端少传一个字段，数据库里原本有值的地方就被覆盖成 null —— 而且不报错，
     * 属于最难排查的那种"静默数据丢失"。
     *
     * @throws BusinessException 一个字段都没传时提示，避免发出一次无意义的 UPDATE
     */
    private boolean applyUpdate(Question old, QuestionAddDTO dto) {
        boolean dirty = false;

        if (dto.getTitle() != null) {
            old.setTitle(dto.getTitle());
            dirty = true;
        }
        if (dto.getContent() != null) {
            old.setContent(dto.getContent());
            dirty = true;
        }
        if (dto.getAnswer() != null) {
            old.setAnswer(dto.getAnswer());
            dirty = true;
        }
        if (dto.getSamples() != null) {
            old.setSamples(jsonUtils.toJson(dto.getSamples()));
            dirty = true;
        }
        if (dto.getJudgeCase() != null) {
            old.setJudgeCase(jsonUtils.toJson(dto.getJudgeCase()));
            dirty = true;
        }
        if (dto.getJudgeConfig() != null) {
            old.setJudgeConfig(jsonUtils.toJson(dto.getJudgeConfig()));
            dirty = true;
        }
        // 注意：tags 为 null 表示"不改标签"，传空数组 [] 才是"清空标签"
        boolean tagsChanged = dto.getTags() != null;
        if (tagsChanged) {
            dirty = true;
        }

        if (!dirty) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "没有需要更新的字段");
        }

        old.setUpdateTime(LocalDateTime.now());
        boolean updated = this.updateById(old);

        // 关键：只有真的传了 tags 才动关联表。
        // 否则一次"只改标题"的编辑就会把这道题的所有标签清空。
        if (tagsChanged) {
            questionTagService.replaceTags(old.getId(), dto.getTags());
        }
        return updated;
    }

    /**
     * 把关联表里的标签回填到实体的 tagList 上（非数据库字段）。
     *
     * <p>question 表已经没有 tags 列了，标签只在 question_tag 里。
     * 但 {@code GET /api/question/get} 返回完整实体，编辑页需要标签，
     * 所以这里查出来挂上去，让调用方拿到的是数组而不是要手动 parse 的 JSON 字符串。
     */
    private void fillTagList(List<Question> questions) {
        if (questions == null || questions.isEmpty()) {
            return;
        }
        List<Long> ids = questions.stream().map(Question::getId).toList();
        Map<Long, List<String>> tagsMap = questionTagService.listTagsByQuestionIds(ids);
        for (Question q : questions) {
            q.setTagList(tagsMap.getOrDefault(q.getId(), List.of()));
        }
    }

    /*
     * toVO / toVOList 已经搬到 QuestionCacheService 里了 ——
     * 列表和详情现在共用同一份"题目行"缓存，转换逻辑必须和缓存读写放在一起，
     * 否则两边拼出来的 VO 会不一样（比如一边带标签一边不带）。
     */

    /**
     * 标签筛选：先由 QuestionTagService 算出命中的题目 id，再拼进 IN 条件。
     * 这样 tag 列上的索引才能生效（JSON_CONTAINS 实测走不了索引）。
     */
    private void applyTagFilter(QueryWrapper<Question> wrapper, List<String> tags, String matchMode) {
        List<Long> ids = questionTagService.listQuestionIdsByTags(tags, matchMode);
        if (ids == null) {
            return;                 // 没传标签，不加条件
        }
        if (ids.isEmpty()) {
            wrapper.eq("id", -1L);  // 有标签条件但一条都没命中：直接返回空
            return;
        }
        wrapper.in("id", ids);
    }

    /**
     * 组装提交记录视图。
     *
     * @param includeCode 是否带上源码。
     *                    列表页传 false（省带宽），详情页传 true（用户就是要看代码）。
     *                    无论哪个值，都还有一层「本人或管理员」的权限判断兜底。
     */
    private QuestionSubmitVO toSubmitVO(QuestionSubmit submit, Long currentUserId, boolean admin,
                                        Map<Long, String> titleById,
                                        Map<Long, String> accountById,
                                        boolean includeCode) {
        QuestionSubmitVO vo = new QuestionSubmitVO();
        BeanUtils.copyProperties(submit, vo, "code");
        vo.setJudgeInfo(jsonUtils.toObject(submit.getJudgeInfo(), JudgeInfo.class));
        vo.setQuestionTitle(titleById.get(submit.getQuestionId()));
        vo.setUserAccount(accountById.get(submit.getUserId()));

        // 代码只对提交者本人和管理员可见
        boolean canSeeCode = admin || submit.getUserId().equals(currentUserId);
        vo.setCode(includeCode && canSeeCode ? submit.getCode() : null);
        return vo;
    }

    /**
     * 必须是作者本人或管理员，否则 40101
     */
    private void requireOwnerOrAdmin(Long ownerId) {
        LoginUserDetails current = SecurityUtils.currentUser();
        if (current.isAdmin() || (ownerId != null && ownerId.equals(current.getUserId()))) {
            return;
        }
        throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "只能操作自己创建的题目");
    }

    /**
     * 必须是管理员，否则 40101
     */
    private void requireAdmin() {
        if (!SecurityUtils.currentUser().isAdmin()) {
            throw new BusinessException(ErrorCode.NO_AUTH_ERROR, "需要管理员权限");
        }
    }

}
