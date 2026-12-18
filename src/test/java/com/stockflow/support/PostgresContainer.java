package com.stockflow.support;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * A real Postgres for integration tests: a database of the context's own on the build's one shared
 * Postgres server ({@link SharedPostgres}).
 *
 * <p><b>Why not H2.</b> Every interesting thing in the schema is Postgres-specific: partial
 * indexes, {@code ON CONFLICT DO NOTHING}, {@code UPDATE ... RETURNING}, {@code TIMESTAMPTZ},
 * {@code SELECT ... FOR UPDATE} semantics. An H2 test would pass while the production migration
 * fails, which is worse than having no test.</p>
 *
 * <p>The {@link JdbcConnectionDetails} bean takes the place {@code @ServiceConnection} had: Boot's
 * datasource, and Flyway through it, connect wherever it points. Spring's test context cache keeps
 * one per distinct context configuration, so every context gets its own freshly migrated database
 * while all of them share one server — the class keeps its name so the seventy-odd
 * {@code @Import(PostgresContainer.class)} lines did not have to change.</p>
 *
 * <p><b>No {@code withReuse(true)}.</b> Reuse would keep the database between builds, and since
 * Flyway records its migrations, the demo seed would not be reapplied — so stock consumed by one
 * run would still be missing on the next, and tests would start failing after a few builds for
 * reasons that look nothing like their cause. The shared server is still started fresh per build;
 * only contexts within one build share it.</p>
 *
 * <p><b>The statements a call runs are observable here</b> ({@link SqlCapture}, read through {@link SqlLog}): every
 * integration test imports this class for its database, so wrapping the data source here reaches all of them without
 * a property per class and without one more context configuration for the cache to keep.</p>
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresContainer {

    @Bean
    JdbcConnectionDetails postgresDatabase(Environment environment) {
        return SharedPostgres.freshDatabase(environment);
    }

    /** Static: a post-processor must exist before the beans it processes, this configuration's included. */
    @Bean
    static BeanPostProcessor sqlCapture() {
        return new SqlCapture.DataSources();
    }
}
