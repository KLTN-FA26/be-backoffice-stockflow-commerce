package com.stockflow.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.context.support.GenericApplicationContext;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

/**
 * The wrapper {@link SqlCapture} puts around a context's data source must not keep the pool open: the context destroys
 * the bean it holds - the wrapper - and a pool it never closes would keep its threads and connections for the rest of
 * the build, once per context the cache evicts.
 */
class SqlCaptureTest {

    @Test
    @DisplayName("closing the context closes the pool behind the wrapper, as Boot's own data source bean is closed")
    void closingTheContextClosesThePool() throws Exception {
        DataSource pool = mock(DataSource.class, withSettings().extraInterfaces(AutoCloseable.class));
        try (var context = new GenericApplicationContext()) {
            context.registerBean(SqlCapture.DataSources.class);
            // What a @Bean method gets by default, and Boot's DataSource bean with it.
            context.registerBean("dataSource", DataSource.class, () -> pool,
                    definition -> definition.setDestroyMethodName(AbstractBeanDefinition.INFER_METHOD));
            context.refresh();

            assertThat(context.getBean(DataSource.class)).isInstanceOf(SqlCapture.CapturingDataSource.class);
        }

        verify((AutoCloseable) pool).close();
    }
}
