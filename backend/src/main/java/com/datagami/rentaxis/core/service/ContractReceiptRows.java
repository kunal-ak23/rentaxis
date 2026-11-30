package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Plan A6: which instruments make up the set a tenant handed over when the contract
 * went on the books, and the table one receipt lists them in.
 *
 * <p><b>The signing day.</b> The set is fixed by the day the contract was posted
 * ({@code lease.postedAt} in the application's zone, Asia/Dubai by default), so the
 * receipt reads the same whenever it is printed:</p>
 * <ul>
 *   <li>a <b>post-dated cheque</b> belongs when it was on the grid the contract was
 *       posted with (created no later than {@code postedAt}): posting registers the
 *       whole grid and stamps {@code postedAt} after it. It stays listed whatever has
 *       happened to it since (a bounce, a return): the paper was handed over;</li>
 *   <li>a <b>cash, transfer or online</b> row belongs only when the money landed on
 *       the signing day itself: CLEARED, cleared on or before that day, and created on
 *       or before its end. That takes in a deposit taken at the counter right after
 *       Post, and leaves out an instalment on the grid that is paid months later
 *       (which would otherwise join the signing receipt the day it cleared).</li>
 * </ul>
 * <p>Never in the set: a replacement for a bounced cheque, a charge's collection row,
 * a cancelled or draft row, a copy of an instrument carried in from a transfer's
 * predecessor (it was received, and receipted, on that contract), and a row the
 * previous owner of an acquired building banked. A renewal is its own contract with
 * its own post, so the renewal's set is the same rule on the renewal.</p>
 */
public final class ContractReceiptRows {

    private ContractReceiptRows() {
    }

    /** One line of the table. */
    public record Row(int no, String description, ChequeMode mode, String chequeNumber, LocalDate date,
                      String bank, BigDecimal amount) {
    }

    /** The lines, in date order, and what they add up to. */
    public record Table(List<Row> rows, BigDecimal total) {
    }

    /**
     * Whether {@code c} belongs to the set handed over with a contract posted at
     * {@code postedAt}; the signing day is that instant's date in {@code zone}.
     */
    public static boolean inSet(Cheque c, Instant postedAt, ZoneId zone) {
        if (postedAt == null || c.getCreatedAt() == null) return false;
        if (c.getReplaces() != null || c.getPenaltyAssessmentId() != null || c.getTransferredFromId() != null) return false;
        if (c.isSettledBeforeAcquisition()) return false;
        ChequeStatus s = c.getStatus();
        if (s == null || s == ChequeStatus.DRAFT || s == ChequeStatus.CANCELLED) return false;
        if (c.getMode() == ChequeMode.PDC) return !c.getCreatedAt().isAfter(postedAt);
        LocalDate signingDay = postedAt.atZone(zone).toLocalDate();
        Instant endOfSigningDay = signingDay.plusDays(1).atStartOfDay(zone).toInstant();
        return s == ChequeStatus.CLEARED
                && c.getClearedAt() != null && !c.getClearedAt().isAfter(signingDay)
                && c.getCreatedAt().isBefore(endOfSigningDay);
    }

    /** The table for the rows of one contract (any order; rows outside the set are left out). */
    public static Table build(List<Cheque> cheques, Instant postedAt, ZoneId zone) {
        List<Cheque> set = new ArrayList<>(cheques.stream().filter(c -> inSet(c, postedAt, zone)).toList());
        set.sort(Comparator.comparing(Cheque::getChequeDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(Cheque::getSeqNo));
        List<Row> rows = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (Cheque c : set) {
            BigDecimal amount = c.getAmount() == null ? BigDecimal.ZERO : c.getAmount();
            rows.add(new Row(rows.size() + 1, LeaseChequeRegistrar.narrationOf(c), c.getMode(),
                    c.getMode() == ChequeMode.PDC ? blankToNull(c.getChequeNumber()) : null,
                    c.getChequeDate(), blankToNull(c.getPayeeBank()), amount));
            total = total.add(amount);
        }
        return new Table(List.copyOf(rows), total);
    }

    /** The Mode column: what the accountant calls the instrument. */
    public static String modeLabel(ChequeMode mode) {
        if (mode == null) return "";
        return switch (mode) {
            case PDC -> "Cheque";
            case CASH -> "Cash";
            case TRANSFER -> "Transfer";
            case ONLINE -> "Online";
        };
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
