package com.iotmining.services.notification.push.infrastructure;

import com.iotmining.services.notification.push.PushProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * The connection pool and the tables of the push module. The pool is deliberately not a {@code DataSource} bean: the
 * rest of the service must not start to depend on it.
 */
public class PushDatabase implements AutoCloseable {

    private static final int POOL_SIZE = 5;
    private static final int QUERY_TIMEOUT_SECONDS = 5;

    private final PushProperties.Datasource settings;

    private volatile Connections connections;

    private record Connections(HikariDataSource pool, JdbcClient jdbc, TransactionTemplate transactions) {
    }

    public PushDatabase(PushProperties.Datasource settings) {
        this.settings = settings;
    }

    /** Opens the pool if necessary and brings the tables up to date. Fails if the database cannot be reached. */
    public synchronized void migrate() {
        if (connections == null) {
            connections = open();
        }
        Flyway.configure(getClass().getClassLoader())
                .dataSource(connections.pool())
                .locations("classpath:db/migration/push")
                .table("ntf_schema_history")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    public JdbcClient jdbc() {
        return connections().jdbc();
    }

    public <T> T inTransaction(Supplier<T> work) {
        return connections().transactions().execute(status -> work.get());
    }

    private Connections connections() {
        Connections current = connections;
        if (current == null) {
            throw new DataAccessResourceFailureException("The push database is not open");
        }
        return current;
    }

    private Connections open() {
        HikariConfig config = new HikariConfig();
        config.setPoolName("push");
        config.setJdbcUrl(settings.url());
        config.setUsername(settings.username());
        config.setPassword(settings.password());
        config.setMaximumPoolSize(POOL_SIZE);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(2_000);
        config.setValidationTimeout(1_000);
        config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("connectTimeout", "2");
        config.addDataSourceProperty("socketTimeout", "10");
        // Error details of the server quote whole rows.
        config.addDataSourceProperty("logServerErrorDetail", "false");
        HikariDataSource pool = new HikariDataSource(config);
        JdbcTemplate template = new JdbcTemplate(pool);
        template.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        return new Connections(pool, JdbcClient.create(template),
                new TransactionTemplate(new JdbcTransactionManager(pool)));
    }

    @Override
    public synchronized void close() {
        if (connections != null) {
            connections.pool().close();
            connections = null;
        }
    }
}
