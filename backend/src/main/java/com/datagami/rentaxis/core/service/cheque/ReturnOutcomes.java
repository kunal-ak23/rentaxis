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
 *   <li>REPLACED: the instruments that replaced it ({@code replaces_id}). A replacement that bounced in turn settles
 *       nothing and dates nothing ({@link How#REPLACEMENT_BOUNCED} when every one did). Of the rest: by cheque when any
 *       is a cheque; by receipt when every one is cash or a transfer that landed; else pending
 *       ({@link How#REPLACED_PENDING}). Dated on the first such replacement's posting date.</li>
 *   <li>CANCELLED: the write-off that took it, on its date; TRANSFERRED: the successor copy's date; RETURNED: the day
 *       the paper went back; CLEARED (an imported return later paid): its own receipt.</li>
 *   <li>Still BOUNCED with nothing carried: the RCP receipts posted against this cheque (a journal line naming it, or
 *       the entry's source being the cheque or its CBR), neither reversed nor a reversal; else the contract's
 *       finalised settlement; else the ledger ({@link How#LEDGER}). A receipt for anything else on the contract (a
 *       later instalment, the settlement's own balance) is never named: it did not pay this return.</li>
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
                // A replacement that came back in turn paid nothing: it neither names the settlement nor dates it.
                List<Replacement> good = reps.stream().filter(r -> !r.bounced()).toList();
                if (!reps.isEmpty() && good.isEmpty()) {
                    yield done(How.REPLACEMENT_BOUNCED, null, reps, List.of());
                }
                LocalDate on = good.stream().map(Replacement::date).filter(Objects::nonNull)
                        .min(Comparator.naturalOrder()).orElse(null);
                List<String> receipts = good.stream().map(Replacement::receiptNumber).filter(Objects::nonNull).toList();
                boolean anyCheque = good.stream().anyMatch(r -> r.mode() == ChequeMode.PDC);
                boolean allLanded = !good.isEmpty() && good.stream()
                        .allMatch(r -> r.status() == ChequeStatus.CLEARED && r.receiptNumber() != null);
                How how = good.isEmpty() || anyCheque ? How.REPLACED : allLanded ? How.RECEIPT : How.REPLACED_PENDING;
                yield done(how, on, reps, receipts);
            }
            case CANCELLED -> done(How.WRITTEN_OFF, f.left.writtenOffOn().get(c.getId()), List.of(), List.of());
            case TRANSFERRED -> done(How.TRANSFERRED, f.left.transferredOn().get(c.getId()), List.of(), List.of());
            case RETURNED -> done(How.RETURNED, c.getReturnedAt(), List.of(), List.of());
            case CLEARED -> done(How.RECEIPT, c.getClearedAt(), List.of(),
                    c.getReceiptNumber() == null ? List.of() : List.of(c.getReceiptNumber()));
            default -> {
                // Only receipts posted against this very cheque: a receipt for anything else on the contract never
                // explains this return, and never overrides the settlement that did.
                List<Receipt> receipts = f.receipts.getOrDefault(c.getId(), List.of());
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

    /** {@code receipts} by the cheque they were posted against. */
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
        for (Cheque r : cheques.findRegisterRowsForLeases(leaseIds)) {
            if (r.getReplaces() != null && settledIds.contains(r.getReplaces().getId())) {
                boolean bounced = r.getStatus() == ChequeStatus.BOUNCED || r.getBouncedAt() != null
                        || r.getImportedBouncedOn() != null;
                replacements.computeIfAbsent(r.getReplaces().getId(), k -> new ArrayList<>())
                        .add(new Replacement(r.getId(), r.getChequeNumber(), r.getMode(), r.getStatus(),
                                r.getPostingDate(), r.getReceiptNumber(), bounced));
            }
        }
        replacements.values().forEach(l -> l.sort(Comparator.comparing(Replacement::date,
                Comparator.nullsLast(Comparator.naturalOrder()))));
        // RCP receipts posted against one of the still-BOUNCED rows: a line naming the cheque, or the entry's source
        // being the cheque or its CBR. Both legs of a reversed receipt are left out: the original (REVERSED, or
        // pointing at its reversal) and the mirror (reversal_of_id), which keeps doc type RCP and status POSTED.
        Map<UUID, UUID> byCbr = new HashMap<>();
        List<UUID> bouncedIds = new ArrayList<>();
        for (Cheque c : settled) {
            if (c.getStatus() != ChequeStatus.BOUNCED) continue;
            bouncedIds.add(c.getId());
            if (c.getCbrJournalId() != null) byCbr.put(c.getCbrJournalId(), c.getId());
        }
        Map<UUID, List<Receipt>> receipts = new HashMap<>();
        if (!bouncedIds.isEmpty()) {
            MapSqlParameterSource rp = new MapSqlParameterSource("tenants", tenantIds)
                    .addValue("cheques", bouncedIds)
                    .addValue("cbrs", byCbr.isEmpty() ? List.of(new UUID(0L, 0L)) : byCbr.keySet());
            jdbc.query("""
                    select distinct coalesce(jl.cheque_id, case when e.source_id in (:cheques) then e.source_id end)
                               as cheque_id,
                           e.source_id, e.entry_number, e.entry_date
                    from journal_entries e
                         left join journal_lines jl on jl.journal_entry_id = e.id and jl.tenant_id = e.tenant_id
                                                   and jl.cheque_id in (:cheques)
                    where e.tenant_id in (:tenants)
                      and e.doc_type = 'RCP' and e.status = 'POSTED'
                      and e.reversal_of_id is null and e.reversed_by_id is null
                      and (jl.id is not null or e.source_id in (:cheques) or e.source_id in (:cbrs))
                    """, rp, rs -> {
                String id = rs.getString("cheque_id");
                UUID chequeId = id != null ? UUID.fromString(id) : byCbr.get(UUID.fromString(rs.getString("source_id")));
                if (chequeId == null) return;
                List<Receipt> list = receipts.computeIfAbsent(chequeId, k -> new ArrayList<>());
                Receipt r = new Receipt(rs.getString("entry_number"), rs.getDate("entry_date").toLocalDate());
                if (!list.contains(r)) list.add(r);
            });
        }
        receipts.values().forEach(l -> l.sort(Comparator.comparing(Receipt::date).thenComparing(Receipt::number)));
        MapSqlParameterSource p = new MapSqlParameterSource("tenants", tenantIds).addValue("leases", leaseIds);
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
