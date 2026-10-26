package com.ojjudge.config;

import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.SetBucketPolicyArgs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

/**
 * MinIO 客户端配置。
 *
 * <p>桶在应用就绪后<b>自动确保存在</b>（不存在就建 + 设匿名可读策略），
 * 部署新环境时不用手动去控制台初始化。失败只记日志不阻断启动 ——
 * MinIO 没起时应用照常运行，只是上传头像会报错（错误信息里能看出来）。
 *
 * <p>桶是<b>匿名可读</b>的：头像不是机密文件，帖子里就要展示，
 * 浏览器拿到 URL 直接从 MinIO 取图，不经过后端（省一跳）。
 * 写入只发生在后端（带 access key），匿名只能 GET，风险可控。
 */
@Configuration
@Slf4j
public class MinioConfig {

    @Value("${minio.endpoint}")
    private String endpoint;

    @Value("${minio.access-key}")
    private String accessKey;

    @Value("${minio.secret-key}")
    private String secretKey;

    @Value("${minio.bucket}")
    private String bucket;

    @Bean
    public MinioClient minioClient() {
        return MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
    }

    /**
     * 应用就绪后确保桶存在且匿名可读。失败不抛 —— 让应用能起，
     * 否则 MinIO 一挂整个 OJ 都起不来，那是把辅助功能变成了单点故障。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void ensureBucket() {
        try {
            MinioClient client = minioClient();
            boolean exists = client.bucketExists(
                    BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("已创建 MinIO 桶：{}", bucket);
            }
            // 匿名可读策略：允许任何人 GET 桶内对象，其余（列目录/写）一律禁止
            String policy = """
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":["*"]},"Action":["s3:GetObject"],"Resource":["arn:aws:s3:::%s/*"]}]}
                    """.formatted(bucket);
            client.setBucketPolicy(SetBucketPolicyArgs.builder()
                    .bucket(bucket).config(policy).build());
            log.info("MinIO 就绪：{} / 桶 {}（匿名可读）", endpoint, bucket);
        } catch (Exception e) {
            log.error("MinIO 初始化失败（应用继续启动，上传头像功能不可用）：{} / 桶 {}",
                    endpoint, bucket, e);
        }
    }
}
