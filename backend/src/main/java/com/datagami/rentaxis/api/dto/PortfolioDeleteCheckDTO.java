package com.datagami.rentaxis.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What deleting a property or a building would remove, and what stops it.
 *
 * <p>{@code removes} and {@code blockers} carry stable keys (the web translates
 * them) and only the kinds with a non-zero count. {@code canDelete} is
 * {@code blockers.isEmpty()}: a hard delete is allowed only with no accounting or
 * history behind the row; otherwise the answer is Archive. {@code archiveBlockers}
 * ({@code liveContracts}, {@code draftContracts}) is what stops an archive.</p>
 */
public record PortfolioDeleteCheckDTO(
        String entityType,
        UUID id,
        String nameEn,
        String nameAr,
        Instant archivedAt,
        boolean canDelete,
        List<Count> removes,
        List<Blocker> blockers,
        List<Count> archiveBlockers) {

    /** A kind of row that goes with the delete, e.g. {@code units: 12}. */
    public record Count(String key, long count) {
    }

    /** A kind of row that stops the delete, with a plain-English reason. */
    public record Blocker(String key, long count, String reason) {
    }
}
