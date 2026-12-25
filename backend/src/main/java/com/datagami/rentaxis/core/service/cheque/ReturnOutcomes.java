package com.datagami.rentaxis.core.service.cheque;

import com.datagami.rentaxis.api.dto.cheque.ReturnOutcomeDTO;
import com.datagami.rentaxis.api.dto.cheque.ReturnOutcomeDTO.How;
import com.datagami.rentaxis.api.dto.cheque.ReturnOutcomeDTO.Replacement;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * How each returned cheque on the Returned / replace screen was settled, or what it still owes (client, 23 Dec 2026:
 * a bounce stays listed with its history once it is closed).
 *
 * <p>Open or settled is not decided here: it is the queue's own figure, {@link ChequeRepository#bouncedOpenAmountsOf}
 * over the same {@code OPEN_DUE_CTE} that builds the queue, so a row is settled exactly when the Open view leaves it
 * out. This class only <em>describes</em> a settled row from documents already on the register and the ledger:</p>
 * <ul>
 *   <li>REPLACED: the instruments that replaced it ({@code replaces_id}); by cheque when any is a cheque, by receipt
 *       when every one is cash or a transfer. Dated on the first replacement's posting date, as {@link BounceHistory}
 *       dates it.</li>
 *   <li>CANCELLED: the write-off that took it, on its date; TRANSFERRED: the successor copy's date; RETURNED: the day
 *       the paper went back; CLEARED (an imported return later paid): its own receipt.</li>
 *   <li>Still BOUNCED with nothing carried: the receipts on the contract since the bounce day (cash and transfer rows
 *       with a receipt number, and RCP receipts); else the contract's finalised settlement; else the ledger
 *       ({@link How#LEDGER}).</li>
 * </ul>
 *
 * <p>Every read is keyed by the leases and cheques of rows the caller already loaded under its tenant scope, and the
 * SQL reads repeat {@code tenant_id}. One register read, one receipt read and one settlement read per page, never per
 * row.</p>
 */
@Component
public class ReturnOutcomes {

    private final ChequeRepository cheques;
    private final BounceHistory bounceHistory;
    private final NamedParameterJdbcTemplate jdbc;

    public ReturnOutcomes(ChequeRepository cheques, BounceHistory bounceHistory, NamedParameterJdbcTemplate jdbc) {
        this.cheques = cheques;
        this.bounceHistory = bounceHistory;
        this.jdbc = jdbc;
    }

    /**
     * @param rows returned cheques loaded under the caller's scope
     * @param open what the queue still carries on each BOUNCED row ({@link ChequeRepository#bouncedOpenAmountsOf}); a
     *        row absent or at zero is settled
     */
    public Map<UUID, ReturnOutcomeDTO> of(List<Cheque> rows, Map<UUID, BigDecimal> open) {
        Map<UUID, ReturnOutcomeDTO> out = new LinkedHashMap<>();
        if (rows.isEmpty()) return out;
        List<Cheque> settled = rows.stream().filter(c -> !isOpen(c, open)).toList();
        Facts facts = facts(settled);
        for (Cheque c : rows) {
            out.put(c.getId(), isOpen(c, open)
                    ? new ReturnOutcomeDTO(false, null, null, open.get(c.getId()), List.of(), List.of())
                    : settledOutcome(c, facts));
        }
        return out;
    }

    static boolean isOpen(Cheque c, Map<UUID, BigDecimal> open) {
        BigDecimal amount = open.get(c.getId());
        return c.getStatus() == ChequeStatus.BOUNCED && amount != null && amount.signum() > 0;
    }

    private ReturnOutcomeDTO settledOutcome(Cheque c, Facts f) {
        return switch (c.getStatus()) {
            case REPLACED -> {
                List<Replacement> reps = f.replacements.getOrDefault(c.getId(), List.of());
                boolean allReceipts = !reps.isEmpty() && reps.stream()
                        .allMatch(r -> r.mode() != ChequeMode.PDC && r.receiptNumber() != null);
                LocalDate on = reps.stream().map(Replacement::date).filter(Objects::nonNull)
                        .min(Comparator.naturalOrder()).orElse(null);
                List<String> receipts = reps.stream().map(Replacement::receiptNumber).filter(Objects::nonNull).toList();
                yield done(allReceipts ? How.RECEIPT : How.REPLACED, on, reps, receipts);
            }
            case CANCELLED -> done(How.WRITTEN_OFF, f.left.writtenOffOn().get(c.getId()), List.of(), List.of());
            case TRANSFERRED -> done(How.TRANSFERRED, f.left.transferredOn().get(c.getId()), List.of(), List.of());
            case RETURNED -> done(How.RETURNED, c.getReturnedAt(), List.of(), List.of());
            case CLEARED -> done(How.RECEIPT, c.getClearedAt(), List.of(),
                    c.getReceiptNumber() == null ? List.of() : List.of(c.getReceiptNumber()));
            default -> {
                LocalDate bounced = bounceDay(c);
                List<Receipt> receipts = c.getLease() == null ? List.of()
                        : f.receipts.getOrDefault(c.getLease().getId(), List.of()).stream()
                        .filter(r -> bounced == null || !r.date().isBefore(bounced)).toList();
                if (!receipts.isEmpty()) {
                    yield done(How.RECEIPT, receipts.get(receipts.size() - 1).date(), List.of(),
                            receipts.stream().map(Receipt::number).toList());
                }
                LocalDate settlement = c.getLease() == null ? null : f.settlements.get(c.getLease().getId());
                if (settlement != null) {
                    yield done(How.SETTLEMENT, settlement, List.of(), List.of());
                }
                yield done(How.LEDGER, null, List.of(), List.of());
            }
        };
    }

    private static ReturnOutcomeDTO done(How how, LocalDate on, List<Replacement> reps, List<String> receipts) {
        return new ReturnOutcomeDTO(true, how, on, BigDecimal.ZERO, reps, receipts);
    }

    static LocalDate bounceDay(Cheque c) {
        return c.getBouncedAt() != null ? c.getBouncedAt() : c.getImportedBouncedOn();
    }

    // ------------------------------------------------------------------

    private record Receipt(String number, LocalDate date) {
    }

    private record Facts(Map<UUID, List<Replacement>> replacements, Map<UUID, List<Receipt>> receipts,
                         Map<UUID, LocalDate> settlements, BounceHistory.LeftBounced left) {
        static final Facts NONE = new Facts(Map.of(), Map.of(), Map.of(), BounceHistory.LeftBounced.NONE);
    }

    private Facts facts(List<Cheque> settled) {
        if (settled.isEmpty()) return Facts.NONE;
        Set<UUID> leaseIds = settled.stream().filter(c -> c.getLease() != null).map(c -> c.getLease().getId())
                .collect(Collectors.toSet());
        Set<UUID> tenantIds = settled.stream().map(Cheque::getTenantId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (leaseIds.isEmpty() || tenantIds.isEmpty()) {
            return new Facts(Map.of(), Map.of(), Map.of(), bounceHistory.leftBouncedOn(settled));
        }
        Set<UUID> settledIds = settled.stream().map(Cheque::getId).collect(Collectors.toSet());
        Map<UUID, List<Replacement>> replacements = new HashMap<>();
        Map<UUID, List<Receipt>> receipts = new HashMap<>();
        Set<UUID> replacementIds = new HashSet<>();
        List<Cheque> register = cheques.findRegisterRowsForLeases(leaseIds);
        for (Cheque r : register) {
            if (r.getReplaces() != null && settledIds.contains(r.getReplaces().getId())) {
                replacements.computeIfAbsent(r.getReplaces().getId(), k -> new ArrayList<>())
                        .add(new Replacement(r.getId(), r.getChequeNumber(), r.getMode(), r.getStatus(),
                                r.getPostingDate(), r.getReceiptNumber()));
                replacementIds.add(r.getId());
            }
        }
        for (Cheque r : register) {
            // A receipt on the contract: cash or a transfer that landed and was numbered. A cleared cheque only moves
            // money off the PDC receivable, never the debt a bounce put back, so it is not one.
            // A replacement belongs to the return it replaced, not to every other return on the contract.
            if (r.getLease() != null && r.getReplaces() == null && r.getStatus() == ChequeStatus.CLEARED
                    && r.getMode() != ChequeMode.PDC && r.getReceiptNumber() != null && r.getClearedAt() != null) {
                receipts.computeIfAbsent(r.getLease().getId(), k -> new ArrayList<>())
                        .add(new Receipt(r.getReceiptNumber(), r.getClearedAt()));
            }
        }
        MapSqlParameterSource p = new MapSqlParameterSource("tenants", tenantIds).addValue("leases", leaseIds);
        jdbc.query("""
                select e.lease_id, e.entry_number, e.entry_date from journal_entries e
                where e.tenant_id in (:tenants) and e.lease_id in (:leases)
                  and e.doc_type = 'RCP' and e.status = 'POSTED'
                """, p, rs -> {
            receipts.computeIfAbsent(UUID.fromString(rs.getString("lease_id")), k -> new ArrayList<>())
                    .add(new Receipt(rs.getString("entry_number"), rs.getDate("entry_date").toLocalDate()));
        });
        receipts.values().forEach(l -> l.sort(Comparator.comparing(Receipt::date).thenComparing(Receipt::number)));
        Map<UUID, LocalDate> settlements = new HashMap<>();
        jdbc.query("""
                select s.lease_id, s.settlement_date from lease_settlements s
                where s.tenant_id in (:tenants) and s.lease_id in (:leases) and s.status = 'FINALIZED'
                """, p, rs -> {
            java.sql.Date d = rs.getDate("settlement_date");
            settlements.put(UUID.fromString(rs.getString("lease_id")), d == null ? null : d.toLocalDate());
        });
        return new Facts(replacements, receipts, settlements, bounceHistory.leftBouncedOn(settled));
    }

    /** The open amounts {@link ChequeRepository#bouncedOpenAmountsOf} answers, by cheque id. */
    public static Map<UUID, BigDecimal> openAmounts(Collection<Object[]> rows) {
        Map<UUID, BigDecimal> out = new HashMap<>();
        for (Object[] r : rows) {
            UUID id = r[0] instanceof UUID u ? u : UUID.fromString(String.valueOf(r[0]));
            out.put(id, r[1] instanceof BigDecimal b ? b : new BigDecimal(String.valueOf(r[1])));
        }
        return out;
    }
}
