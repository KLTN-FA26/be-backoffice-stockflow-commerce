package com.stockflow.support;

import com.stockflow.common.storage.DownloadDisposition;
import com.stockflow.common.storage.FileCategory;
import com.stockflow.common.storage.FileStorage;
import com.stockflow.common.storage.ObjectLockProperties;
import com.stockflow.common.storage.ObjectStat;
import com.stockflow.common.storage.PresignedUpload;
import com.stockflow.common.storage.StoredFile;
import com.stockflow.common.storage.StoredObject;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The application's store, except that a download URL is signed the way S3 would sign it: the test profile's local
 * store signs none. A plain decorator, not a Mockito spy: a listener still running from an earlier test may call the
 * store while a spy is being stubbed, which Mockito does not allow.
 */
public final class PresigningStorage implements FileStorage {

    private static final String PRESIGNED = "https://s3.test.example/";

    /** Puts the decorator around the application's store, before anything is injected with it. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {

        @Bean
        static BeanPostProcessor presigningStorage() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof FileStorage local && !(bean instanceof PresigningStorage)
                            ? new PresigningStorage(local) : bean;
                }
            };
        }
    }

    private final FileStorage local;

    PresigningStorage(FileStorage local) {
        this.local = local;
    }

    @Override
    public String presignedDownloadUrl(String key, Duration validFor, DownloadDisposition disposition) {
        return PRESIGNED + key + "?X-Amz-Signature=test";
    }

    @Override
    public StoredFile store(FileCategory category, String originalName, String contentType, long sizeBytes,
                            InputStream content, String sha256) {
        return local.store(category, originalName, contentType, sizeBytes, content, sha256);
    }

    @Override
    public ObjectStat stat(String key) {
        return local.stat(key);
    }

    @Override
    public void retain(String key, Instant until) {
        local.retain(key, until);
    }

    @Override
    public void retain(String key, Instant until, ObjectLockProperties.Mode mode) {
        local.retain(key, until, mode);
    }

    @Override
    public void storeDerived(String key, String contentType, byte[] bytes) {
        local.storeDerived(key, contentType, bytes);
    }

    @Override
    public List<StoredObject> list(String prefix, String startAfter, int max) {
        return local.list(prefix, startAfter, max);
    }

    @Override
    public PresignedUpload presignedUploadUrl(String incomingKey, String contentType, long sizeBytes, String sha256,
                                              Duration validFor) {
        return local.presignedUploadUrl(incomingKey, contentType, sizeBytes, sha256, validFor);
    }

    @Override
    public InputStream download(String key) {
        return local.download(key);
    }

    @Override
    public void delete(String key) {
        local.delete(key);
    }

    @Override
    public boolean exists(String key) {
        return local.exists(key);
    }

    @Override
    public void copy(String sourceKey, String targetKey) {
        local.copy(sourceKey, targetKey);
    }
}
