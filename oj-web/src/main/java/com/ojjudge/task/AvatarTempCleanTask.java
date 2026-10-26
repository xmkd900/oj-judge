package com.ojjudge.task;

import com.ojjudge.service.FileService;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 临时头像的过期清理。
 *
 * <p>头像走两阶段生命周期：上传只是存到 {@code tmp/} 前缀下的"预览稿"，
 * 点了保存才会转正到 {@code avatar/}（见 {@code UserServiceImpl#updateMy}）。
 * 用户传了图但没保存（关页面、反悔、忘了）会留下临时对象 ——
 * 这个任务就是它们的回收站：超过 TTL 还躺在 tmp/ 下的，删。
 *
 * <p>TTL 给 30 分钟，比正常"上传 → 保存"的间隔宽裕得多；
 * 就算误删了（理论上不可能，转正后对象就不在 tmp/ 下了），用户重传一次即可。
 *
 * <p>⚠️ 整个方法包在 try-catch 里：后台兜底任务失败绝不能影响主流程，
 * 更不能把异常抛到调度线程外导致后续调度全停（教训见 PostThumbSyncTask）。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AvatarTempCleanTask {

    private final MinioClient minioClient;

    @Value("${minio.bucket}")
    private String bucket;

    /**
     * 临时头像的存活时间（分钟）。
     */
    @Value("${minio.tmp-ttl-minutes:30}")
    private long tmpTtlMinutes;

    /**
     * MinIO 的 listObjects 是懒加载流，攒够一批一起删。
     */
    private static final int BATCH_SIZE = 100;

    @Scheduled(fixedDelayString = "${minio.clean.delay-ms:600000}",
            initialDelayString = "${minio.clean.initial-delay-ms:60000}")
    public void clean() {
        try {
            doClean();
        } catch (Exception e) {
            log.error("临时头像清理任务执行失败，下一轮会重试", e);
        }
    }

    private void doClean() throws Exception {
        Instant expireBefore = Instant.now().minus(Duration.ofMinutes(tmpTtlMinutes));
        List<String> expired = new ArrayList<>();
        Iterable<Result<Item>> results = minioClient.listObjects(ListObjectsArgs.builder()
                .bucket(bucket)
                .prefix(FileService.TEMP_PREFIX)
                .maxKeys(BATCH_SIZE)
                .build());
        for (Result<Item> result : results) {
            Item item = result.get();
            if (item.lastModified() == null || item.objectName() == null) {
                continue;
            }
            if (item.lastModified().toInstant().isBefore(expireBefore)) {
                expired.add(item.objectName());
            }
        }
        if (expired.isEmpty()) {
            return;
        }
        for (String name : expired) {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucket).object(name).build());
        }
        log.info("已清理 {} 个过期临时头像：{}", expired.size(), expired);
    }
}
