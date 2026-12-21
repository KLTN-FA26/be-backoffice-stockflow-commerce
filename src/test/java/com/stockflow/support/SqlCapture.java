package com.stockflow.support;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.PriorityOrdered;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The SQL text a thread hands to JDBC, taken where every statement passes - the connections of the context's
 * {@link DataSource} - for {@link SqlLog}.
 *
 * <p><b>Why at the JDBC boundary and not in the logs.</b> {@link SqlLog} used to raise the {@code org.hibernate.SQL} and
 * {@code JdbcTemplate} loggers to DEBUG and attach an appender for the duration of a call. Logback's configuration is
 * one mutable object for the whole JVM, and Spring Boot rebuilds it - {@code LoggerContext.reset()}, which detaches
 * every appender and clears every level - whenever an application starts after another one closed (the test context
 * cache closes the least recently used of its eight contexts; {@code LogbackLoggingSystem.cleanUp} marks logging
 * uninitialised and the next start initialises it again). A capture that overlapped any such change recorded nothing
 * at all while the SQL ran (CI on develop, 2026-12-17 and 2026-12-18), and a test asserting "this call wrote nothing"
 * would have passed on it. Here nothing is shared: the recorder is a thread local that only {@link #record} opens, so
 * no other thread, test or logging change can switch it off or feed it.</p>
 *
 * <p><b>What is recorded.</b> The text given to {@code prepareStatement} / {@code prepareCall} (Hibernate prepares every
 * statement it runs, {@code JdbcTemplate} every statement with arguments - the same text both used to log) and to the
 * {@code execute*} / {@code addBatch} of a plain {@code Statement} ({@code JdbcTemplate} without arguments, hand-written
 * JDBC), once per call, before the database answers. The pool's own connection setup ({@code connection-init-sql}) does
 * not go through these connections and is not recorded.</p>
 *
 * <p><b>How it is installed.</b> {@link DataSources} wraps every {@link DataSource} bean of a context that imports
 * {@link PostgresContainer} - the class every integration test already imports for its database, so no test class
 * changes and the context cache keys stay as they were. The wrapper is a {@link DelegatingDataSource}: {@code unwrap} /
 * {@code isWrapperFor} reach the pool (Boot's {@code DataSourceUnwrapper} finds Hikari through it for metrics), the
 * connections are the pool's own with only the statement-creating calls observed (auto-commit, transactions, Flyway,
 * ShedLock and Modulith work as before), and closing the context closes the pool through it.</p>
 */
final class SqlCapture {

    /** The open recordings of this thread, innermost last; a statement goes to every one of them. */
    private static final ThreadLocal<Deque<List<String>>> OPEN = ThreadLocal.withInitial(ArrayDeque::new);

    /** How many data sources were wrapped in this JVM: zero means a capture cannot see anything. */
    private static final AtomicInteger WRAPPED = new AtomicInteger();

    private static final Set<String> STATEMENT_EXECUTIONS =
            Set.of("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "addBatch");

    private SqlCapture() {
    }

    /** Runs {@code call} and returns the SQL the calling thread gave JDBC meanwhile, raw, in order. */
    static List<String> record(Runnable call) {
        List<String> statements = new ArrayList<>();
        Deque<List<String>> open = OPEN.get();
        open.addLast(statements);
        try {
            call.run();
        } finally {
            open.removeLastOccurrence(statements);
            if (open.isEmpty()) {
                OPEN.remove();
            }
        }
        return statements;
    }

    /** Whether any data source of this JVM is wrapped, i.e. whether a capture can record anything at all. */
    static int wrappedDataSources() {
        return WRAPPED.get();
    }

    private static void seen(String sql) {
        Deque<List<String>> open = OPEN.get();
        if (open.isEmpty()) {
            OPEN.remove(); // nothing listens on this thread: leave no empty deque on pool or scheduler threads
            return;
        }
        // Every open recording, so an enclosing capture keeps what a nested one also saw (as the log appenders did).
        for (List<String> recording : open) {
            recording.add(sql);
        }
    }

    /**
     * Wraps the context's {@link DataSource} beans. {@link PriorityOrdered} so it is in place before any ordinary
     * post-processor could ask for the data source.
     */
    static final class DataSources implements BeanPostProcessor, PriorityOrdered {

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof DataSource dataSource && !(bean instanceof CapturingDataSource)) {
                WRAPPED.incrementAndGet();
                return new CapturingDataSource(dataSource);
            }
            return bean;
        }

        @Override
        public int getOrder() {
            return LOWEST_PRECEDENCE;
        }
    }

    /**
     * The pool behind it, with connections that report their statements. {@link AutoCloseable} because the context
     * destroys the bean it holds - this wrapper - by its {@code close()}: without it the pool would never be shut.
     */
    static final class CapturingDataSource extends DelegatingDataSource implements AutoCloseable {

        CapturingDataSource(DataSource target) {
            super(target);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return connection(obtainTargetDataSource().getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return connection(obtainTargetDataSource().getConnection(username, password));
        }

        @Override
        public void close() throws Exception {
            if (obtainTargetDataSource() instanceof AutoCloseable pool) {
                pool.close();
            }
        }
    }

    private static Connection connection(Connection target) {
        return proxy(Connection.class, target, (proxy, method, args) -> {
            String name = method.getName();
            if (name.startsWith("prepare") && args != null && args.length > 0 && args[0] instanceof String sql) {
                seen(sql); // prepareStatement, prepareCall
            }
            Object result = invoke(target, method, args);
            if (name.equals("createStatement") && result instanceof Statement statement) {
                return statement((Connection) proxy, statement);
            }
            return result;
        });
    }

    private static Statement statement(Connection connection, Statement target) {
        return proxy(Statement.class, target, (proxy, method, args) -> {
            String name = method.getName();
            if (STATEMENT_EXECUTIONS.contains(name) && args != null && args.length > 0 && args[0] instanceof String sql) {
                seen(sql);
            }
            if (name.equals("getConnection")) {
                return connection;
            }
            return invoke(target, method, args);
        });
    }

    /**
     * A proxy of {@code type} over {@code target}; identity, {@code unwrap} and {@code isWrapperFor} answered for the
     * proxy first, then by the target (the driver's own types - {@code PGConnection} - are reached through it).
     */
    private static <T> T proxy(Class<T> type, T target, InvocationHandler calls) {
        return type.cast(Proxy.newProxyInstance(SqlCapture.class.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "SqlCapture[" + target + "]";
                    case "unwrap" -> ((Class<?>) args[0]).isInstance(proxy) ? proxy : invoke(target, method, args);
                    case "isWrapperFor" -> ((Class<?>) args[0]).isInstance(proxy) || (boolean) invoke(target, method, args);
                    default -> calls.invoke(proxy, method, args);
                }));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failed) {
            throw failed.getCause(); // the driver's SQLException as it was, never wrapped
        }
    }
}
