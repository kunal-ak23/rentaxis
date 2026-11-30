package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.lease.LeaseChequeRegistrar;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Plan A6: which instruments make up the set a tenant handed over when the contract
 * went on the books, and the table one receipt lists them in.
 *
 * <p><b>The set is the grid the contract was posted with.</b> Posting registers every
 * row then on the grid in one go and stamps {@code lease.postedAt} after it; anything
 * added later (a replacement for a bounced cheque, a charge's collection row, a cash
 * receipt taken at the counter months on, an extension's rows) is created after that
 * stamp and is not part of what was handed over at signing. A renewal is its own
 * contract with its own grid and its own post, so the renewal's set is the same rule
 * on the renewal.</p>
 *
 * <p><b>What a row needs to be listed.</b> A post-dated cheque counts once it was
 * registered — the paper was handed over, whatever has happened to it since, so a
 * reprint after a bounce still shows what was received. A cancelled registration
 * (a correction) and an unposted draft do not. Cash, transfer and online rows count
 * only when the money has landed (CLEARED): a promised transfer is not received.
 * A row the previous owner of an acquired building banked is not ours to receipt.</p>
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

    /** Whether {@code c} belongs to the set the contract posted at {@code postedAt} was handed over with. */
    public static boolean inSet(Cheque c, Instant postedAt) {
        if (postedAt == null || c.getCreatedAt() == null || c.getCreatedAt().isAfter(postedAt)) return false;
        if (c.getReplaces() != null || c.getPenaltyAssessmentId() != null) return false;
        if (c.isSettledBeforeAcquisition()) return false;
        ChequeStatus s = c.getStatus();
        if (s == null || s == ChequeStatus.DRAFT || s == ChequeStatus.CANCELLED) return false;
        return c.getMode() == ChequeMode.PDC || s == ChequeStatus.CLEARED;
    }

    /** The table for the rows of one contract (any order; rows outside the set are left out). */
    public static Table build(List<Cheque> cheques, Instant postedAt) {
        List<Cheque> set = new ArrayList<>(cheques.stream().filter(c -> inSet(c, postedAt)).toList());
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
