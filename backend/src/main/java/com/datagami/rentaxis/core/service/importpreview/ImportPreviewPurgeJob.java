package com.datagami.rentaxis.core.service.importpreview;

import com.datagami.rentaxis.domain.repository.ImportPreviewRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;

/**
 * Review of #528 (M1): expired import previews go on a schedule, across every
 * organisation. Without it an organisation that never starts another preview would
 * keep its uploaded files (up to the 25 MB cut-over limit each) until it did. A preview
 * past its {@code expires_at} is refused on Approve anyway
 * ({@link ImportPreviewService#TTL}), so deleting it loses nothing anyone can use.
 */
@Service
public class ImportPreviewPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(ImportPreviewPurgeJob.class);

    private final ImportPreviewRepository previews;
    private final Clock clock;

    public ImportPreviewPurgeJob(ImportPreviewRepository previews, Clock clock) {
        this.previews = previews;
        this.clock = clock;
    }

    @Scheduled(cron = "${rentaxis.import-preview-purge.cron:0 15 * * * *}")
    @SchedulerLock(name = "import-preview-purge", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void purgeExpired() {
        runAt(Instant.now(clock));
    }

    /** The purge for an explicit instant, so a test need not wait a day. */
    public int runAt(Instant now) {
        int purged = previews.deleteAllExpired(now);
        if (purged > 0) log.info("Import preview purge: {} expired previews deleted", purged);
        return purged;
    }
}
