package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.TenantFiscalSettings;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.TenantFiscalSettingsRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Owner, 18 Dec 2026: uploading a portfolio workbook again moves on the status of a
 * cheque not yet cleared. A contract already in the system is skipped (the same renter
 * and dates on the same unit, {@link PortfolioExisting#sameContract}); its Cheques rows
 * are not imported again, but where a row's Status differs from its cheque's, the
 * cheque is moved forward through {@code ChequeService}'s own transitions:
 * <ul>
 *   <li>REGISTERED (in hand) to DEPOSITED, CLEARED or BOUNCED (deposited first);</li>
 *   <li>DEPOSITED to CLEARED or BOUNCED.</li>
 * </ul>
 * A cheque already CLEARED, BOUNCED, REPLACED, CANCELLED or in any other state is never
 * changed (the no-bounce-after-clear ruling of 10 Nov 2026 is absolute), and a status is
 * never moved backwards: each is a row warning instead. Nothing else on the contract
 * changes.
 *
 * <p>Read-only: the dry run's plan, the validator's warnings and the import's list of
 * changes to apply all come from {@link #decide}, so what Approve applies is what the
 * preview listed. Each change is applied afterwards in a transaction of its own
 * ({@code ContractImportLeasePoster#moveImportedCheque}).</p>
 *
 * <p>Matching a Cheques row to its cheque, within its contract: the cheque number
 * (UniqueId), else the cheque's date (ChequeOrPaymentDate, else DueDate) and amount —
 * how the import wrote the row in the first place.</p>
 *
 * <p>Transactional, and every query names the tenant: it runs on the import executor's
 * thread, where an untransacted read runs with the tenant filter off.</p>
 */
@Service
public class ChequeStatusReupload {

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** What one Cheques row of a contract already in the system does. */
    public enum Outcome {
        /** The cheque moves to the row's Status. */
        CHANGE,
        /** No Status on the row, or the cheque is already in it: nothing to do. */
        SAME,
        /** The cheque is cleared, bounced, replaced, cancelled… — never changed. */
        FINAL,
        /** The row's Status is behind the cheque's (DEPOSITED back to IN_HAND). */
        BACKWARDS,
        /** No cheque of the contract answers to the row, or more than one does. */
        NOT_FOUND,
        /** The move is refused: the period lock, the deposit floor, or a cash receipt asked to be banked. */
        REFUSED
    }

    /**
     * One Cheques row's verdict. {@code depositOn} / {@code settleOn}: the days a CHANGE
     * deposits and clears (or returns) the cheque, null when that step is not taken.
     */
    public record Decision(String sheet, int row, String label, Outcome outcome, UUID chequeId, ChequeStatus from,
                           ChequeStatus to, LocalDate depositOn, LocalDate settleOn, String message) {
        public boolean change() {
            return outcome == Outcome.CHANGE;
        }

        /** A verdict the preview and the result show as a warning on the row. */
        public boolean warns() {
            return outcome == Outcome.FINAL || outcome == Outcome.BACKWARDS || outcome == Outcome.NOT_FOUND
                    || outcome == Outcome.REFUSED;
        }
    }

    /** One Cheques row, as the import reads it. */
    record SheetCheque(int row, String number, LocalDate date, BigDecimal amount, ChequeStatus status) {}

    private final PropertyRepository properties;
    private final UnitRepository units;
    private final BuildingRepository buildings;
    private final LeaseRepository leases;
    private final ChequeRepository cheques;
    private final TenantFiscalSettingsRepository fiscal;
    private final Clock clock;

    public ChequeStatusReupload(PropertyRepository properties, UnitRepository units, BuildingRepository buildings,
                                LeaseRepository leases, ChequeRepository cheques, TenantFiscalSettingsRepository fiscal,
                                Clock clock) {
        this.properties = properties;
        this.units = units;
        this.buildings = buildings;
        this.leases = leases;
        this.cheques = cheques;
        this.fiscal = fiscal;
        this.clock = clock;
    }

    /**
     * The verdict on every Cheques row whose contract is already in the system, keyed
     * by the row's number on the Cheques sheet. Rows of new contracts are not in it.
     */
    @Transactional(readOnly = true)
    public Map<Integer, Decision> decide(Workbook wb, UUID tenantId) {
        if (tenantId == null) {
            throw new IllegalStateException("Cheque status re-upload without a tenant; refusing to run unscoped reads");
        }
        Map<Integer, Decision> out = new java.util.LinkedHashMap<>();
        Sheet contracts = PortfolioSheets.contracts(wb);
        Sheet chequesSheet = wb.getSheet("Cheques");
        if (contracts == null || chequesSheet == null) return out;

        Map<String, Lease> same = sameContracts(wb, contracts, tenantId, null);
        if (same.isEmpty()) return out;

        Map<UUID, List<Cheque>> byLease = new HashMap<>();
        for (Cheque c : cheques.findByLease_IdInOrderBySeqNoAsc(same.values().stream().map(Lease::getId).toList())) {
            if (!tenantId.equals(c.getTenantId())) continue;
            byLease.computeIfAbsent(c.getLease().getId(), k -> new ArrayList<>()).add(c);
        }
        LocalDate today = LocalDate.now(clock);
        LocalDate locked = fiscal.findById(tenantId).map(TenantFiscalSettings::getBooksLockedThrough).orElse(null);

        SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(chequesSheet);
        Map<UUID, Integer> taken = new HashMap<>();
        for (int i = 1; i <= chequesSheet.getLastRowNum(); i++) {
            Row row = chequesSheet.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row) || PortfolioSheets.vacantCheque(row, hi)) continue;
            Lease lease = same.get(key(SheetCells.cell(row, hi, "PropertyName"), SheetCells.cell(row, hi, "UnitNumber"),
                    SheetCells.cell(row, hi, "RenterEmail")));
            if (lease == null) continue;
            ChequeStatus status;
            try {
                status = PortfolioImportPersistService.sheetStatus(SheetCells.cell(row, hi, "Status"));
            } catch (IllegalArgumentException e) {
                continue;   // the validator refuses the row
            }
            String dateCell = SheetCells.cell(row, hi, "ChequeOrPaymentDate");
            LocalDate date = SheetCells.parseDateOrNull(dateCell.isEmpty() ? SheetCells.cell(row, hi, "DueDate") : dateCell);
            BigDecimal amount;
            try {
                amount = new BigDecimal(SheetCells.cell(row, hi, "Amount"));
            } catch (NumberFormatException e) {
                amount = null;
            }
            SheetCheque sc = new SheetCheque(i + 1, SheetCells.cell(row, hi, "UniqueId").trim(), date, amount, status);
            Decision d = decide(sc, lease, byLease.getOrDefault(lease.getId(), List.of()), today, locked, taken);
            out.put(sc.row(), d);
        }
        return out;
    }

    /**
     * The contract sheet's rows (1-based) whose contract is already in the system.
     * Review r1 (#559): a Cheques row left out of a partial import does not take such a
     * contract with it; nothing of it is imported again, only its cheques' statuses move.
     */
    @Transactional(readOnly = true)
    public Set<Integer> existingContractRows(Workbook wb, UUID tenantId) {
        if (tenantId == null) {
            throw new IllegalStateException("Cheque status re-upload without a tenant; refusing to run unscoped reads");
        }
        Sheet contracts = PortfolioSheets.contracts(wb);
        Set<Integer> rows = new HashSet<>();
        if (contracts != null) sameContracts(wb, contracts, tenantId, rows);
        return rows;
    }

    /**
     * The contracts the sheet names that are already in the system, by the Cheques
     * sheet's key; their contract-sheet rows (1-based) are added to {@code rowsOut} when given.
     */
    private Map<String, Lease> sameContracts(Workbook wb, Sheet contracts, UUID tenantId, Set<Integer> rowsOut) {
        PortfolioExisting existing = PortfolioExisting.load(tenantId, properties, units,
                PortfolioSheets.referencedPropertyNames(wb)).withBuildings(buildings);
        SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(contracts);
        Set<UUID> unitIds = new HashSet<>();
        for (int i = 1; i <= contracts.getLastRowNum(); i++) {
            Row row = contracts.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row)) continue;
            Unit u = existing.unit(SheetCells.cell(row, hi, "PropertyName"), SheetCells.cell(row, hi, "BuildingName"),
                    SheetCells.cell(row, hi, "UnitNumber"));
            if (u != null && u.getId() != null) unitIds.add(u.getId());
        }
        Map<UUID, List<Lease>> open = existing.openLeases(leases, unitIds);
        Map<String, Lease> out = new HashMap<>();
        for (int i = 1; i <= contracts.getLastRowNum(); i++) {
            Row row = contracts.getRow(i);
            if (row == null || SheetCells.isRowEmpty(row) || PortfolioSheets.vacantContract(row, hi)) continue;
            String property = SheetCells.cell(row, hi, "PropertyName");
            String unitNumber = SheetCells.cell(row, hi, "UnitNumber");
            String email = SheetCells.cell(row, hi, "RenterEmail");
            LocalDate start = SheetCells.parseDateOrNull(SheetCells.cell(row, hi, "StartDate"));
            LocalDate end = SheetCells.parseDateOrNull(SheetCells.cell(row, hi, "EndDate"));
            if (start == null || end == null || !end.isAfter(start)) continue;
            Unit u = existing.unit(property, SheetCells.cell(row, hi, "BuildingName"), unitNumber);
            if (u == null) continue;
            for (Lease l : open.getOrDefault(u.getId(), List.of())) {
                if (tenantId.equals(l.getTenantId()) && PortfolioExisting.overlapping(List.of(l), start, end) != null
                        && PortfolioExisting.sameContract(l, email, start, end)) {
                    out.put(key(property, unitNumber, email), l);
                    if (rowsOut != null) rowsOut.add(i + 1);
                    break;
                }
            }
        }
        return out;
    }

    /** One row's verdict. {@code taken}: cheques already matched by an earlier row, and by which. */
    static Decision decide(SheetCheque row, Lease lease, List<Cheque> leaseCheques, LocalDate today, LocalDate locked,
                           Map<UUID, Integer> taken) {
        String label = row.number() == null || row.number().isEmpty() ? "on row " + row.row() : row.number();
        Cheque c = match(row, leaseCheques);
        if (c == null) {
            if (row.status() == null) return decision(row, label, Outcome.SAME, null, null, null, null, null, null);
            if (row.number() != null && !row.number().isEmpty()) {
                return decision(row, label, Outcome.NOT_FOUND, null, null, row.status(), null, null,
                        "Cheque " + row.number() + " is not on this contract; not changed");
            }
            return decision(row, label, Outcome.NOT_FOUND, null, null, row.status(), null, null,
                    "No cheque of this contract matches this row by date and amount, so no status is changed");
        }
        label = !numberless(c) ? c.getChequeNumber() : "on row " + row.row();
        Integer first = taken.putIfAbsent(c.getId(), row.row());
        if (first != null) {
            return decision(row, label, Outcome.NOT_FOUND, c.getId(), c.getStatus(), row.status(), null, null,
                    "Cheque " + label + " is already Cheques row " + first + "'s, so this row changes nothing");
        }
        ChequeStatus from = c.getStatus();
        ChequeStatus to = row.status();
        if (to == null || to == from) {
            return decision(row, label, Outcome.SAME, c.getId(), from, to, null, null, null);
        }
        if (from == ChequeStatus.DRAFT || (lease != null && lease.getStatus() == LeaseStatus.DRAFT)) {
            // Review r1 (#559): a draft contract's cheques wait for the contract to post.
            return decision(row, label, Outcome.FINAL, c.getId(), from, to, null, null,
                    "Cheque " + label + "'s contract is not posted yet, so its cheques cannot change (the sheet says "
                            + sheetName(to) + "); not changed");
        }
        if (from != ChequeStatus.REGISTERED && from != ChequeStatus.DEPOSITED) {
            // Cleared, bounced, replaced, cancelled, a draft…: never touched by an import.
            return decision(row, label, Outcome.FINAL, c.getId(), from, to, null, null,
                    "Cheque " + label + " is already " + from + ", not changed (the sheet says " + sheetName(to) + ")");
        }
        if (rank(to) < rank(from)) {
            return decision(row, label, Outcome.BACKWARDS, c.getId(), from, to, null, null,
                    "Cheque " + label + " is already " + from + "; the sheet's " + sheetName(to)
                            + " would move it back, so it is not changed");
        }
        boolean banked = c.getMode() == ChequeMode.PDC;
        if (!banked && (to == ChequeStatus.DEPOSITED || to == ChequeStatus.BOUNCED)) {
            return decision(row, label, Outcome.REFUSED, c.getId(), from, to, null, null,
                    "Cheque " + label + " is a " + c.getMode() + " receipt, which is never banked, so it cannot be "
                            + to + "; not changed");
        }
        LocalDate own = c.getChequeDate() != null ? c.getChequeDate() : today;
        if (own.isAfter(today)) own = today;
        LocalDate depositOn = from == ChequeStatus.REGISTERED && banked ? own : null;
        LocalDate settleOn = null;
        if (to == ChequeStatus.CLEARED || to == ChequeStatus.BOUNCED) {
            // Not before its PDR (a receipt credits the receivable the PDR debited), nor
            // before the deposit; never after today.
            LocalDate s = own;
            if (c.getPostingDate() != null && c.getPostingDate().isAfter(s)) s = c.getPostingDate();
            LocalDate dep = depositOn != null ? depositOn : c.getDepositedAt();
            if (dep != null && dep.isAfter(s)) s = dep;
            settleOn = s.isAfter(today) ? today : s;
        }
        String floor = depositOn == null ? null : ChequeService.depositBeforeContractProblem(c, lease, depositOn);
        if (floor != null) {
            return decision(row, label, Outcome.REFUSED, c.getId(), from, to, depositOn, settleOn,
                    floor + "; not changed");
        }
        // The earlier of the two steps; the later one is then outside the lock too.
        LocalDate earliest = depositOn != null ? depositOn : settleOn;
        if (locked != null && earliest != null && !earliest.isAfter(locked)) {
            return decision(row, label, Outcome.REFUSED, c.getId(), from, to, depositOn, settleOn,
                    "Cheque " + label + " cannot be moved to " + sheetName(to) + " on " + DMY.format(earliest)
                            + ": the books are locked through " + DMY.format(locked) + "; not changed");
        }
        return decision(row, label, Outcome.CHANGE, c.getId(), from, to, depositOn, settleOn,
                changeSentence(label, from, to, depositOn, settleOn));
    }

    /** "Cheque TA-1: IN_HAND → DEPOSITED on 01/03/2026". */
    static String changeSentence(String label, ChequeStatus from, ChequeStatus to, LocalDate depositOn,
                                 LocalDate settleOn) {
        LocalDate on = settleOn != null ? settleOn : depositOn;
        return "Cheque " + label + ": status " + sheetName(from) + " → " + sheetName(to)
                + (on == null ? "" : " on " + DMY.format(on));
    }

    private static Decision decision(SheetCheque row, String label, Outcome outcome, UUID chequeId, ChequeStatus from,
                                     ChequeStatus to, LocalDate depositOn, LocalDate settleOn, String message) {
        return new Decision("Cheques", row.row(), label, outcome, chequeId, from, to, depositOn, settleOn, message);
    }

    /**
     * The cheque of the contract this row is, or null when none or several. A row with a
     * number is matched by its number. When no cheque of the contract has that number, the
     * number may be a placeholder ("CASH", "TT"): cash and transfer payments are stored with
     * no number, so the row is then matched by date and amount among the cheques that have
     * no number only. A replaced cheque keeps its number, so a replacement's new number still
     * never moves the cheque it replaced (review r1, #559). A row without a number is matched
     * by date and amount.
     */
    static Cheque match(SheetCheque row, List<Cheque> leaseCheques) {
        if (row.number() != null && !row.number().isEmpty()) {
            List<Cheque> byNumber = leaseCheques.stream()
                    .filter(c -> c.getChequeNumber() != null
                            && c.getChequeNumber().trim().equalsIgnoreCase(row.number()))
                    .toList();
            if (byNumber.isEmpty()) {
                return byDateAndAmount(row, leaseCheques.stream().filter(ChequeStatusReupload::numberless).toList());
            }
            if (byNumber.size() > 1 && row.amount() != null) {
                byNumber = byNumber.stream().filter(c -> c.getAmount() != null
                        && c.getAmount().compareTo(row.amount()) == 0).toList();
            }
            return byNumber.size() == 1 ? byNumber.get(0) : null;
        }
        return byDateAndAmount(row, leaseCheques);
    }

    private static Cheque byDateAndAmount(SheetCheque row, List<Cheque> cheques) {
        if (row.date() == null || row.amount() == null) return null;
        List<Cheque> byDate = cheques.stream()
                .filter(c -> row.date().equals(c.getChequeDate()) && c.getAmount() != null
                        && c.getAmount().compareTo(row.amount()) == 0)
                .toList();
        return byDate.size() == 1 ? byDate.get(0) : null;
    }

    private static boolean numberless(Cheque c) {
        return c.getChequeNumber() == null || c.getChequeNumber().isBlank();
    }

    /** How far along a cheque is; an import only ever moves it to a higher rank. */
    private static int rank(ChequeStatus s) {
        return switch (s) {
            case REGISTERED -> 1;
            case DEPOSITED -> 2;
            case CLEARED, BOUNCED -> 3;
            default -> 0;
        };
    }

    /** The Status column's word for it: a cheque still held is IN_HAND. */
    public static String sheetName(ChequeStatus s) {
        return s == ChequeStatus.REGISTERED ? "IN_HAND" : s.name();
    }

    private static String key(String property, String unit, String email) {
        return property.trim().toLowerCase(Locale.ROOT) + "|" + unit.trim().toLowerCase(Locale.ROOT)
                + "|" + email.trim().toLowerCase(Locale.ROOT);
    }
}
