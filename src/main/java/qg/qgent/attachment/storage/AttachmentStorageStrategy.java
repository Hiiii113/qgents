package qg.qgent.attachment.storage;

import org.springframework.http.HttpStatus;
import qg.qgent.attachment.dto.UploadCredential;
import qg.qgent.common.web.ApiException;

import java.io.InputStream;
import java.util.List;
import java.util.OptionalLong;

/**
 * 本地磁盘和 OSS 共用的附件存取接口；OSS 使用浏览器直传。
 */
public interface AttachmentStorageStrategy {
    UploadCredential createCredential(String objectKey, String mediaType);

    /**
     * 暂存并校验完整内容，调用方负责发布与关闭；OSS 使用浏览器直传。
     */
    default StagedUpload stageBytes(
        String objectKey, InputStream bytes, long expectedSize, long maxSize) {
        throw new ApiException(
            HttpStatus.CONFLICT, "ATTACHMENT_DIRECT_UPLOAD_REQUIRED", "请使用返回的上传地址上传文件");
    }

    interface StagedUpload extends AutoCloseable {
        void promote();

        @Override
        void close();
    }

    OptionalLong objectSize(String objectKey);

    AttachmentContent loadContent(String objectKey, String fileName, String contentType);

    /**
     * 打开闭区间 [start, end] 的内容流，调用方负责关闭。
     */
    InputStream loadRange(String objectKey, long start, long end);

    /** 项目删除提交后尽力回收对象；单个对象失败时继续清理。 */
    void deleteProjectObjects(Long projectId, List<String> objectKeys);
}
