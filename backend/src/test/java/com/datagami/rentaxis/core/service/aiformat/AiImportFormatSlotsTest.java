package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The formatter's slots (PR #525 review, round 3): a slot is taken before the upload is
 * read, and one organisation holds at most its share of them.
 */
class AiImportFormatSlotsTest {

    private final PortfolioTemplateService templates = new PortfolioTemplateService();
    private final PortfolioImportService importService = mock(PortfolioImportService.class);

    /** One thread per held call: the common pool can have fewer threads than the calls a test holds. */
    private static final ExecutorService THREADS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ai-format-slots-test");
        t.setDaemon(true);
        return t;
    });

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    /** A fake model that holds every call until released; {@link #inFlight} counts the calls holding. */
    static final class HeldClient implements ImportPlanClient {
        final Semaphore inFlight = new Semaphore(0);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String requestPlan(String systemPrompt, String userMessage, String jsonSchema) {
            inFlight.release();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ClientStyleFixture.plan();
        }
    }

    /** Starts a format for {@code tenant} on another thread, and waits until it holds its model call. */
    private static CompletableFuture<AiImportFormatService.Formatted> hold(
            AiImportFormatService service, HeldClient held, UUID tenant, byte[] file) throws Exception {
        CompletableFuture<AiImportFormatService.Formatted> f = CompletableFuture.supplyAsync(() -> {
            TenantContextHolder.setTenantId(tenant);
            try {
                return service.format(file, "roll.xlsx");
            } finally {
                TenantContextHolder.clear();
            }
        }, THREADS);
        assertThat(held.inFlight.tryAcquire(30, TimeUnit.SECONDS)).isTrue();
        return f;
    }

    private static void busy(ThrowingCall call) {
        assertThatThrownBy(call::run)
                .isInstanceOf(AiFormatException.class)
                .satisfies(e -> assertThat(((AiFormatException) e).reason()).isEqualTo(AiFormatException.Reason.BUSY));
    }

    @FunctionalInterface
    interface ThrowingCall {
        void run() throws Exception;
    }

    @Test
    void aRequestRefusedAsBusyNeverReadsItsUpload() throws Exception {
        HeldClient held = new HeldClient();
        var service = new AiImportFormatService(templates, held, importService, 1, 1);
        byte[] file = ClientStyleFixture.workbook();
        var first = hold(service, held, UUID.randomUUID(), file);
        try {
            AtomicInteger reads = new AtomicInteger();
            AiImportFormatService.Upload upload = () -> {
                reads.incrementAndGet();
                return file;
            };
            // Another organisation: the global slot is the one taken.
            TenantContextHolder.setTenantId(UUID.randomUUID());
            busy(() -> service.formatUpload(upload, "roll.xlsx"));
            assertThat(reads.get()).isZero();
        } finally {
            held.release.countDown();
        }
        assertThat(first.get(60, TimeUnit.SECONDS).rowsPerSheet()).isNotEmpty();
        assertThat(service.tenantsHoldingSlots()).isZero();
    }

    @Test
    void anOrganisationHoldingItsShareDoesNotBlockAnother() throws Exception {
        HeldClient held = new HeldClient();
        var service = new AiImportFormatService(templates, held, importService, 4, 2);
        byte[] file = ClientStyleFixture.workbook();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        List<CompletableFuture<AiImportFormatService.Formatted>> running = new ArrayList<>();
        try {
            running.add(hold(service, held, a, file));
            running.add(hold(service, held, a, file));

            // A third file from the same organisation is refused, without reading it...
            AtomicInteger reads = new AtomicInteger();
            TenantContextHolder.setTenantId(a);
            busy(() -> service.formatUpload(() -> {
                reads.incrementAndGet();
                return file;
            }, "roll.xlsx"));
            assertThat(reads.get()).isZero();
            TenantContextHolder.clear();

            // ...while another organisation still gets a slot (two of the four are free).
            running.add(hold(service, held, b, file));
            running.add(hold(service, held, b, file));
            assertThat(service.tenantsHoldingSlots()).isEqualTo(2);
        } finally {
            held.release.countDown();
        }
        for (var f : running) assertThat(f.get(60, TimeUnit.SECONDS).rowsPerSheet()).isNotEmpty();
        // Every organisation's count went back to zero, and its entry with it.
        assertThat(service.tenantsHoldingSlots()).isZero();
    }

    @Test
    void theGlobalCapStillAppliesAcrossOrganisations() throws Exception {
        HeldClient held = new HeldClient();
        var service = new AiImportFormatService(templates, held, importService, 2, 2);
        byte[] file = ClientStyleFixture.workbook();
        List<CompletableFuture<AiImportFormatService.Formatted>> running = new ArrayList<>();
        try {
            running.add(hold(service, held, UUID.randomUUID(), file));
            running.add(hold(service, held, UUID.randomUUID(), file));
            TenantContextHolder.setTenantId(UUID.randomUUID());
            busy(() -> service.format(file, "roll.xlsx"));
        } finally {
            held.release.countDown();
        }
        for (var f : running) assertThat(f.get(60, TimeUnit.SECONDS).rowsPerSheet()).isNotEmpty();
        // The refused organisation's per-organisation slot was handed back too.
        assertThat(service.tenantsHoldingSlots()).isZero();
    }
}
