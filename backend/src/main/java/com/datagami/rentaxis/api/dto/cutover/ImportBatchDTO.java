package com.datagami.rentaxis.api.dto.cutover;

import com.datagami.rentaxis.domain.entity.ImportBatch;
import com.datagami.rentaxis.domain.entity.enums.ImportBatchKind;
import com.datagami.rentaxis.domain.entity.enums.ImportBatchStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * One cut-over import run as the batches screen shows it (spec §10.3, §11).
 * {@code cutoffDate} (changeset 221): set when the workbook was formatted by AI from a
 * cut-off sheet; the batch then posts only as an acquisition on or after that date.
 */
public record ImportBatchDTO(UUID id, ImportBatchKind kind, ImportBatchStatus status, String label,
                             UUID importJobId, UUID repostOf, int leasesImported, int journalsPosted,
                             Instant postedAt, Instant reversedAt, Instant discardedAt, Instant createdAt,
                             java.time.LocalDate acquisitionDate, java.time.LocalDate cutoffDate) {

    public static ImportBatchDTO of(ImportBatch b) {
        return new ImportBatchDTO(b.getId(), b.getKind(), b.getStatus(), b.getLabel(), b.getImportJobId(),
                b.getRepostOf(), b.getLeasesImported(), b.getJournalsPosted(), b.getPostedAt(), b.getReversedAt(),
                b.getDiscardedAt(), b.getCreatedAt(), b.getAcquisitionDate(),
                b.getCutoffDate());
    }
}
