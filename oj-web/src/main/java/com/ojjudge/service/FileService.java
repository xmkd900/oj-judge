package com.ojjudge.service;

import org.springframework.web.multipart.MultipartFile;

/**
 * 头像的对象存储（MinIO），两阶段生命周期：
 *
 * <ol>
 *   <li><b>临时</b>：{@link #storeTempAvatar} 把文件存到 {@code tmp/} 前缀下，
 *       此时的头像只是"预览稿"，用户还没点保存 —— 它随时可能被用户放弃</li>
 *   <li><b>正式</b>：用户点保存后 {@link #bindAvatar} 把临时对象搬到 {@code avatar/} 前缀下，
 *       这才是数据库里记录的、真正生效的头像</li>
 * </ol>
 *
 * <p>这套两段式就是"可以反悔"和"不产生垃圾"能同时成立的关键：
 * 点保存之前存储里只有临时对象（由定时任务清理过期没被保存的），
 * 点保存的瞬间才转正；被替换掉的正式头像同步删除。
 * 存储里永远只有"正在用"和"刚传还没保存且没过期"两种文件。
 */
public interface FileService {

    /** 临时对象前缀：上传了但还没保存 */
    String TEMP_PREFIX = "tmp/";

    /** 正式对象前缀：保存后生效的头像 */
    String FINAL_PREFIX = "avatar/";

    /**
     * 把上传的文件存为<b>临时</b>头像（{@code tmp/<uuid32hex>.<ext>}），返回临时 URL。
     *
     * <p>临时对象不进数据库，用户点了保存才会经 {@link #bindAvatar} 转正；
     * 一直没保存的会被定时任务按 TTL 清掉（见 {@code AvatarTempCleanTask}）。
     *
     * @throws com.ojjudge.exception.BusinessException 文件为空 / 超限 / 格式不支持 / 存储服务不可用
     */
    String storeTempAvatar(MultipartFile file);

    /**
     * 把临时头像转正：搬到 {@code avatar/<uuid32hex>.<ext>} 并删掉临时对象，
     * 返回正式 URL。存储失败时抛异常，且不留半成品（新对象删干净）。
     *
     * @param tempUrl {@link #storeTempAvatar} 返回的临时 URL
     * @return 正式 URL，可直接写入 {@code user.user_avatar}
     */
    String bindAvatar(String tempUrl);

    /**
     * 删除一个<b>正式</b>头像（按 URL）。URL 不是本桶的正式头像（外链、临时对象、
     * 旧后端地址）时什么都不做 —— 清理只动我们自己存的文件。
     */
    void deleteAvatarByUrl(String url);
}
