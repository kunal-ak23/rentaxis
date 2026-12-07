package com.datagami.rentaxis.testsupport;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Base for an integration test that needs Postgres.
 *
 * <p>Extend this instead of declaring a per-class {@code @Container}. It exposes
 * the one JVM-wide container from {@link SharedPostgres} through a
 * {@code @ServiceConnection} field, so Spring Boot wires the datasource to it and
 * — because the connection details are the same for every subclass — caches a
 * single application context across the whole suite rather than rebuilding one per
 * class. See {@link SharedPostgres} for the cost this removes.</p>
 *
 * <p>A subclass keeps its own {@code @SpringBootTest} (with whatever slice or
 * properties it needs) and adds nothing else about the database. It must not
 * re-declare a container.</p>
 *
 * <p>{@link SynchronousDocumentWork} runs the after-commit document work on the
 * calling thread, so it never holds a lease lock a test is about to take.</p>
 */
@Import(SynchronousDocumentWork.class)
public abstract class AbstractPostgresIT {

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = SharedPostgres.INSTANCE;

    /** {@link ContractStep} posts through this context's datasource. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void contractStep(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        ContractStep.use(jdbc);
    }
}
