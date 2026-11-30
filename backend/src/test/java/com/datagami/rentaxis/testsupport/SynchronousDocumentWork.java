package com.datagami.rentaxis.testsupport;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.Executor;

/**
 * Integration tests wait for the {@code documentExecutor}'s work to finish.
 *
 * <p>Posting a lease hands the executed-copy issue to an async after-commit listener
 * ({@code ExecutedContractCopyService.onPosted}), which takes the lease row
 * {@code FOR UPDATE} while it runs. The services a test calls next lock the lease
 * NOWAIT, so on a busy machine they met that lock and failed with
 * {@code RowLockedException} ("This lease is being posted by another request")
 * at random. Here each task still runs off the caller's thread, on a
 * {@code document-} thread (so the production shape holds: after commit, in a
 * transaction of its own, with a clean tenant context), but the caller waits for
 * it, so it is finished before {@code post} returns.</p>
 */
@TestConfiguration(proxyBeanMethods = false)
public class SynchronousDocumentWork {

    @Bean
    static BeanPostProcessor synchronousDocumentExecutor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if ("documentExecutor".equals(beanName) && bean instanceof Executor) {
                    Executor waited = SynchronousDocumentWork::runAndWait;
                    return waited;
                }
                return bean;
            }
        };
    }

    private static final java.util.concurrent.atomic.AtomicInteger SEQ = new java.util.concurrent.atomic.AtomicInteger();

    /** Runs the task on its own {@code document-} thread with an empty tenant context, and waits for it. */
    static void runAndWait(Runnable task) {
        Thread worker = new Thread(() -> {
            com.datagami.rentaxis.core.tenant.TenantContextHolder.clear();
            try {
                task.run();
            } finally {
                com.datagami.rentaxis.core.tenant.TenantContextHolder.clear();
            }
        }, "document-sync-" + SEQ.incrementAndGet());
        worker.start();
        try {
            worker.join(60_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
