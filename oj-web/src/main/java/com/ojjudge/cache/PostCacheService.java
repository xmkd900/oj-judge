package com.ojjudge.cache;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.ojjudge.entity.Post;
import com.ojjudge.entity.User;
import com.ojjudge.mapper.PostMapper;
import com.ojjudge.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 帖子列表的查询 + 缓存。
 *
 * <p>单独成一个 Bean，是因为 Spring 的缓存注解靠 AOP 代理生效，
 * <b>同一个类里的方法互相调用不走代理</b>。
 * 缓存方法必须放在别的 Bean 里，PostServiceImpl 才能"跨 Bean"调到它。
 * （同一个坑见 {@code QuestionCacheService}。）
 *
 * <h3>缓存的是什么</h3>
 * <p>某道题下的<b>全部</b>帖子，按时间倒序，含作者昵称头像。
 * 不含「我赞过没」「是不是我发的」—— 那些因人而异，每次请求单独查。
 *
 * <p>缓存整份而不是某一页，好处是翻到第几页都命中，
 * 且一个题目只有一个 key，失效时删这一个就够。
 * 分页在 {@code PostServiceImpl} 里做内存切片。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PostCacheService {

    /**
     * 帖子太多就不缓存了。
     *
     * <p>缓存的是整份列表，一个题目的评论要是攒到几千条，
     * 每次请求都把一个几百 KB 的值从 Redis 拖回来再切片，反而比直接查库更亏。
     * 超过这个数量就老老实实查库 —— 反正那时候分页 SQL 本身也不慢。
     */
    private static final int MAX_CACHED_POSTS = 500;

    private final PostMapper postMapper;

    private final UserMapper userMapper;

    private final CacheManager cacheManager;

    private final SingleFlight singleFlight;

    /**
     * 取某道题下的全部帖子（按时间倒序）。
     *
     * @param questionId 题目 id；为 null 表示"不分题目"，这种情况不缓存
     */
    /**
     * ⚠️ 这里<b>刻意不用 {@code @Cacheable}</b>，改成手写缓存读写，原因有两个：
     *
     * <ol>
     *   <li><b>要防击穿，但 sync 用不了。</b>
     *       {@code @Cacheable(sync = true)} 能防击穿，但它<b>不能和 unless 同时出现</b>
     *       （Spring 会抛 {@code A sync=true operation does not support the unless attribute}）。
     *       而下面"帖子太多就不缓存"这条必须保留，所以只能用 {@link SingleFlight} 自己实现。</li>
     *   <li><b>sync 是本地锁，多实例下等于没锁。</b>
     *       这个服务可能多实例部署（不需要注册中心，前面挂负载均衡即可）；
     *       本地锁各锁各的，实例越多同时打库的线程越多。
     *       {@link SingleFlight} 用 Redis 锁，跨实例也只放一个线程进去。</li>
     * </ol>
     *
     * <p>手写之后仍然和原来完全兼容：缓存名、key、失效方式都没变，
     * 所以 {@code PostServiceImpl#evictPostList} 那边不用动。
     */
    public List<PostListItem> loadPostList(Long questionId) {
        // 不分题目时没有稳定的 key，不缓存，直接查
        if (questionId == null) {
            return queryFromDb(null);
        }

        Cache cache = cacheManager.getCache(CacheNames.POST_LIST);
        if (cache == null) {
            return queryFromDb(questionId);   // 拿不到缓存就老实查库
        }

        List<PostListItem> cached = readCache(cache, questionId);
        if (cached != null) {
            return cached;
        }

        // 缓存没了 —— 同一道题只放一个线程去回源，其余的等它写完
        return singleFlight.get(
                "singleflight:post-list:" + questionId,
                () -> readCache(cache, questionId),
                () -> {
                    // 双重检查：排队等锁的这段时间里，可能已经被前一个线程写好了
                    List<PostListItem> again = readCache(cache, questionId);
                    if (again != null) {
                        return again;
                    }
                    List<PostListItem> items = queryFromDb(questionId);
                    // 保留原来 unless 的语义：太大就不往缓存里塞
                    if (items != null && items.size() <= MAX_CACHED_POSTS) {
                        cache.put(questionId, items);
                    }
                    return items;
                });
    }

    @SuppressWarnings("unchecked")
    private List<PostListItem> readCache(Cache cache, Long questionId) {
        try {
            return cache.get(questionId, List.class);
        } catch (Exception e) {
            // 缓存读不了（Redis 抖了 / 反序列化失败）不该让整个接口挂掉，
            // 返回 null 走查库路径即可
            log.warn("读取帖子列表缓存失败：questionId={}", questionId, e);
            return null;
        }
    }

    private List<PostListItem> queryFromDb(Long questionId) {
        // 注意 eq 的第一个参数是"是否加这个条件"：
        // questionId 为 null 时不能写成 eq("question_id", null)，
        // 那会变成 question_id IS NULL，一条都查不到。
        List<Post> posts = postMapper.selectList(new QueryWrapper<Post>()
                .eq(questionId != null, "question_id", questionId)
                .orderByDesc("create_time"));
        return toItems(posts);
    }

    private List<PostListItem> toItems(List<Post> posts) {
        if (posts == null || posts.isEmpty()) {
            return Collections.emptyList();
        }

        // 作者批量查一次，不要每条帖子查一次（N+1）
        List<Long> authorIds = posts.stream().map(Post::getUserId).distinct().toList();
        Map<Long, User> authors = new HashMap<>();
        for (User u : userMapper.selectBatchIds(authorIds)) {
            authors.put(u.getId(), u);
        }

        return posts.stream().map(post -> {
            PostListItem item = new PostListItem();
            item.setId(post.getId());
            item.setQuestionId(post.getQuestionId());
            item.setTitle(post.getTitle());
            item.setContent(post.getContent());
            // 注意这里不 setThumbNum：点赞数不走列表缓存，见 PostListItem 的说明
            item.setUserId(post.getUserId());
            item.setCreateTime(post.getCreateTime());
            User author = authors.get(post.getUserId());
            if (author != null) {
                item.setUserName(author.getUserName());
                item.setUserAvatar(author.getUserAvatar());
            }
            return item;
        }).toList();
    }
}
