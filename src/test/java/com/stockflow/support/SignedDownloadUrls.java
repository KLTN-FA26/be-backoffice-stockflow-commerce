package com.stockflow.support;

import com.stockflow.common.storage.FileStorage;
import org.mockito.Mockito;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.lang.reflect.InvocationTargetException;

/**
 * The test profile's local store signs no browser URL; with this imported, the application's {@link FileStorage} answers
 * an https one for {@code presignedDownloadUrl}, as MinIO would, and does everything else as the real store.
 *
 * <p>The bean is a Mockito mock that delegates to the real store, its answer fixed when the context is built: nothing
 * is stubbed while the context runs. Stubbing a shared spy in a {@code @BeforeEach} raced the listeners of earlier tests
 * still at work on another thread - a stubbing in progress belongs to the mock, not to the thread, so their call on the
 * spy consumed it and the test failed with {@code UnfinishedStubbingException}. The calls are recorded as on any mock
 * ({@code Mockito.mockingDetails(storage).getInvocations()}).</p>
 */
@TestConfiguration(proxyBeanMethods = false)
public class SignedDownloadUrls {

    /** What a signed link to {@code key} looks like here. */
    public static String urlOf(String key) {
        return "https://minio.test/" + key + "?X-Amz-Signature=test";
    }

    @Bean
    static BeanPostProcessor signedDownloadUrlStorage() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!(bean instanceof FileStorage real) || Mockito.mockingDetails(bean).isMock()) {
                    return bean;
                }
                return Mockito.mock(FileStorage.class, Mockito.withSettings().defaultAnswer(call -> {
                    if (call.getMethod().getName().equals("presignedDownloadUrl")) {
                        return urlOf(call.getArgument(0));
                    }
                    try {
                        return call.getMethod().invoke(real, call.getArguments());
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                }));
            }
        };
    }
}
