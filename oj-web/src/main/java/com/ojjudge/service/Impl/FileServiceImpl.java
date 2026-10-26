package com.ojjudge.service.Impl;

import com.ojjudge.common.ErrorCode;
import com.ojjudge.exception.BusinessException;
import com.ojjudge.service.FileService;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 头像的 MinIO 对象存储实现。
 *
 * <h3>三道安全关卡（对临时和正式对象一视同仁）</h3>
 * <ol>
 *   <li><b>大小</b>：超过 {@code minio.avatar-max-bytes} 直接拒绝</li>
 *   <li><b>真实格式</b>：不看扩展名、不看客户端声明的 Content-Type —— 都能伪造。
 *       读文件头魔数判断真实类型，识别不出就拒绝</li>
 *   <li><b>对象名</b>：服务端生成 UUID，全程不接受用户提供的路径成分；
 *       URL 反解时用严格白名单正则校验，路径穿越无从谈起</li>
 * </ol>
 */
@Service
@Slf4j
public class FileServiceImpl implements FileService {

    @Value("${minio.bucket}")
    private String bucket;

    @Value("${minio.endpoint}")
    private String endpoint;

    @Value("${minio.avatar-max-bytes:2097152}")
    private long avatarMaxBytes;

    /**
     * 对象名（不含前缀）的唯一合法形态：uuid(32位hex) + 白名单扩展名。
     * URL 反解时多一个字符都不认 —— 路径穿越在这一行被挡死。
     */
    private static final Pattern NAME_PATTERN =
            Pattern.compile("^[0-9a-f]{32}\\.(jpg|png|webp|gif)$");

    private static final Map<String, String> MIME_BY_EXT = Map.of(
            "jpg", "image/jpeg",
            "png", "image/png",
            "webp", "image/webp",
            "gif", "image/gif"
    );

    private final MinioClient minioClient;

    public FileServiceImpl(MinioClient minioClient) {
        this.minioClient = minioClient;
    }

    @Override
    public String storeTempAvatar(MultipartFile file) {
        String ext = validate(file);
        String objectName = FileService.TEMP_PREFIX + UUID.randomUUID().toString().replace("-", "") + "." + ext;
        put(objectName, ext, fileBytes(file));
        log.info("临时头像已上传（待保存转正）：{}", objectName);
        return publicUrl(objectName);
    }

    @Override
    public String bindAvatar(String tempUrl) {
        String tempName = objectNameFromUrl(tempUrl, FileService.TEMP_PREFIX);
        if (tempName == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "头像地址无效，请重新上传");
        }
        String finalName = FileService.FINAL_PREFIX + tempName.substring(FileService.TEMP_PREFIX.length());
        try {
            minioClient.copyObject(CopyObjectArgs.builder()
                    .bucket(bucket)
                    .source(CopySource.builder().bucket(bucket).object(tempName).build())
                    .object(finalName)
                    .build());
        } catch (Exception e) {
            log.error("头像转正失败（复制阶段）：{} -> {}", tempName, finalName, e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "保存头像失败，请稍后重试");
        }
        // 复制成功才删临时对象；复制失败时临时对象还在，用户重试即可，无半成品
        removeQuietly(tempName);
        log.info("头像已转正：{} -> {}", tempName, finalName);
        return publicUrl(finalName);
    }

    @Override
    public void deleteAvatarByUrl(String url) {
        String name = objectNameFromUrl(url, FileService.FINAL_PREFIX);
        if (name != null) {
            removeQuietly(name);
        }
    }

    // ------------------------------------------------------------------ 内部

    private String validate(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "请选择要上传的文件");
        }
        if (file.getSize() > avatarMaxBytes) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "头像不能超过 2MB");
        }
        String ext = detectImageExt(fileBytes(file));
        if (ext == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "仅支持 jpg / png / webp / gif 格式的图片");
        }
        return ext;
    }

    private byte[] fileBytes(MultipartFile file) {
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "读取上传文件失败");
        }
    }

    private void put(String objectName, String ext, byte[] bytes) {
        try {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectName)
                    .contentType(MIME_BY_EXT.get(ext))
                    .stream(new ByteArrayInputStream(bytes), bytes.length, -1)
                    .build());
        } catch (Exception e) {
            log.error("头像写入 MinIO 失败：bucket={} object={}", bucket, objectName, e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "保存头像失败，请稍后重试");
        }
    }

    private void removeQuietly(String objectName) {
        try {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucket).object(objectName).build());
        } catch (Exception e) {
            // 尽力而为的清理：删不掉只是留个孤儿对象，不影响业务正确性
            log.warn("删除头像对象失败（留下孤儿对象）：{}", objectName, e);
        }
    }

    private String publicUrl(String objectName) {
        return endpoint + "/" + bucket + "/" + objectName;
    }

    /**
     * 从 URL 反解指定前缀下的对象名；前缀不符 / 名字不合法 / 不是本桶地址，一律 null。
     */
    private String objectNameFromUrl(String url, String prefix) {
        String tail = "/" + bucket + "/" + prefix;
        int idx = url == null ? -1 : url.indexOf(tail);
        if (idx < 0) {
            return null;
        }
        String name = url.substring(idx + tail.length());
        if (name.contains("/")) {
            return null;
        }
        return NAME_PATTERN.matcher(name).matches() ? prefix + name : null;
    }

    /**
     * 按魔数判断真实图片类型，不认识返回 null。
     * 有意不信任 file.getContentType() 和原始文件名 —— 那两样都是客户端说了算的。
     */
    private String detectImageExt(byte[] bytes) {
        if (bytes == null || bytes.length < 12) {
            return null;
        }
        // JPEG: FF D8 FF
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "jpg";
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
            return "png";
        }
        // GIF: "GIF8"
        if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
            return "gif";
        }
        // WEBP: "RIFF" + 4 字节长度 + "WEBP"
        if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "webp";
        }
        return null;
    }
}
