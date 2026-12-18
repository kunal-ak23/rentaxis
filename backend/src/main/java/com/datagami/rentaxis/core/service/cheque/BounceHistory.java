package com.datagami.rentaxis.core.service.cheque;

import com.datagami.rentaxis.domain.entity.BadDebtWriteOff;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.repository.BadDebtWriteOffRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Whether a returned cheque was still a bounce on a given day, read from its dated transitions rather than today's
 * status (PR #399 R1-P1). Shared by the owner statement's Outstanding section and Home's cheque-returns figures, so the
 * two read a bounce's history the same way; {@link BouncedDebt#openAmountsAt} then prices the rows still bounced on
 * that day against the lease's receivable as it stood.
 */
@Component
public class BounceHistory {

    private final ChequeRepository cheques;
    private final BadDebtWriteOffRepository writeOffs;

    public BounceHistory(ChequeRepository cheques, BadDebtWriteOffRepository writeOffs) {
        this.cheques = cheques;
        this.writeOffs = writeOffs;
    }

    /**
     * When each candidate that has left BOUNCED left it (PR #399 R1-P1): the write-off's
     * date for a row a write-off took, the successor copy's posting date for a transferred
     * row. Replacements and returns carry their own dates on the row.
     */
    public record LeftBounced(Map<UUID, LocalDate> writtenOffOn, Map<UUID, LocalDate> transferredOn) {
        public static final LeftBounced NONE = new LeftBounced(Map.of(), Map.of());
    }

    public LeftBounced leftBouncedOn(List<Cheque> candidates) {
        List<Cheque> cancelled = candidates.stream()
                .filter(c -> c.getBouncedAt() != null && c.getStatus() == ChequeStatus.CANCELLED && c.getLease() != null)
                .toList();
        Map<UUID, LocalDate> writtenOff = new HashMap<>();
        if (!cancelled.isEmpty()) {
            Set<UUID> leaseIds = cancelled.stream().map(c -> c.getLease().getId()).collect(Collectors.toSet());
            for (var status : List.of(BadDebtWriteOff.Status.WRITTEN_OFF, BadDebtWriteOff.Status.REVERSED)) {
                for (var w : writeOffs.findByLeaseIdInAndStatus(leaseIds, status)) {
                    if (w.getItemIds() == null) continue;
                    for (String id : w.getItemIds().split(",")) {
                        if (!id.isBlank()) writtenOff.merge(UUID.fromString(id.trim()), w.getWriteOffDate(),
                                (a, b) -> a.isBefore(b) ? a : b);
                    }
                }
            }
        }
        List<UUID> transferred = candidates.stream()
                .filter(c -> c.getBouncedAt() != null && c.getStatus() == ChequeStatus.TRANSFERRED)
                .map(Cheque::getId).toList();
        Map<UUID, LocalDate> transferredOn = new HashMap<>();
        if (!transferred.isEmpty()) {
            for (Cheque copy : cheques.findByTransferredFromIdIn(transferred)) {
                if (copy.getPostingDate() != null) transferredOn.put(copy.getTransferredFromId(), copy.getPostingDate());
            }
        }
        return new LeftBounced(writtenOff, transferredOn);
    }

    /**
     * The row was a bounce on {@code at}: it had bounced by then, and whatever moved it on
     * since (replacement, return, write-off, transfer) is dated after {@code at}. A row
     * whose exit date cannot be found falls back to when its status last changed.
     */
    public static boolean stillBouncedAt(Cheque c, LocalDate at, LeftBounced left) {
        if (c.getBouncedAt() == null) return c.getStatus() == ChequeStatus.BOUNCED;
        if (c.getBouncedAt().isAfter(at)) return false;
        LocalDate leftOn = switch (c.getStatus()) {
            case BOUNCED -> null;
            case REPLACED -> c.getReplacedBy() != null && c.getReplacedBy().getPostingDate() != null
                    ? c.getReplacedBy().getPostingDate() : changedOn(c);
            case RETURNED -> c.getReturnedAt() != null ? c.getReturnedAt() : changedOn(c);
            case CANCELLED -> left.writtenOffOn().getOrDefault(c.getId(), changedOn(c));
            case TRANSFERRED -> left.transferredOn().getOrDefault(c.getId(), changedOn(c));
            case CLEARED -> c.getClearedAt();
            default -> at;   // DRAFT and anything new: not a bounce on `at`
        };
        return leftOn == null || leftOn.isAfter(at);
    }

    private static LocalDate changedOn(Cheque c) {
        return c.getStatusChangedAt() == null ? null
                : LocalDate.ofInstant(c.getStatusChangedAt(), ZoneId.of("Asia/Dubai"));
    }
}
