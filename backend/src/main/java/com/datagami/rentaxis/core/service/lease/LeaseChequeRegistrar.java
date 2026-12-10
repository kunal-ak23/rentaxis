package com.datagami.rentaxis.core.service.lease;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions;
import com.datagami.rentaxis.core.service.ledger.PostingRequest.Line;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.JournalEntry;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Turning one cheque row into a registered instrument: the {@code PDR} that says
 * the landlord now holds paper against the renter's debt (spec §7.2, first row).
 *
 * <p>It is a collaborator rather than a private method because the grid is not
 * the only door. A lease posts its whole grid at once ({@code LeasePostingService});
 * a replacement for a bounced cheque, a penalty collection row and a late cash
 * receipt each arrive one at a time on a lease that is already on the books
 * ({@code ChequeService.addRowToPostedLease}). Both have to raise the identical
 * entry — same doc type, same pair, same dimensions, same date rule — or the
 * register and the ledger disagree about instruments that differ only in when
 * they were handed over.</p>
 *
 * <p><b>The credit side follows the lease, not the property.</b> A lease may name
 * its own receivable account ({@code lease.receivableAccountId}, spec §6.3); when
 * it does, the PDR has to credit the very account the {@code TCO} debited, or the
 * two halves of the same contract sit in different ledgers and neither nets to
 * zero.</p>
 *
 * <p><b>The date is the row's own posting date</b>, not today: a grid posted with
 * the contract files every PDR in the contract's period, and a row added later
 * files in the period it was actually taken.</p>
 */
@Component
public class LeaseChequeRegistrar {

    private final PostingService postingService;
    private final ChequeRepository chequeRepository;

    private final com.datagami.rentaxis.core.service.cheque.ChequeNumberClash numberClash;

    public LeaseChequeRegistrar(PostingService postingService, ChequeRepository chequeRepository,
                                com.datagami.rentaxis.core.service.cheque.ChequeNumberClash numberClash) {
        this.numberClash = numberClash;
        this.postingService = postingService;
        this.chequeRepository = chequeRepository;
    }

    /**
     * Post the row's PDR and flip it to {@code REGISTERED}.
     *
     * <p>Runs in the caller's transaction on purpose: registering a replacement is
     * one half of "replace this bounced cheque", and a PDR that survived a rolled
     * back replacement would be a receivable against an instrument nobody holds.</p>
     *
     * @return the entry, already recorded on the cheque as {@code pdrJournalId}.
     */
    public JournalEntry register(Lease lease, Cheque cheque) {
        return register(lease, cheque, null);
    }

    /**
     * The same registration, with the cut-over import batch this PDR belongs to
     * (accounting v2 plan 4, controller ruling R4).
     *
     * <p><b>This overload exists because the PDRs are written here, not by
     * {@code LeasePostingService}.</b> A batch's journals are found again by
     * {@code import_batch_id} and are exempt from the period lock because they
     * carry it ({@code PostingService} ~:54) — a cut-over is dated into months that
     * are closed by definition. A PDR written with a null id would therefore be
     * refused outright at post time, and, had it got through, would be invisible to
     * "Reverse batch" afterwards: the instrument would stay on the books with the
     * contract that raised it taken off.</p>
     *
     * <p>An explicit parameter and never a thread-local: the id has to travel with
     * the one posting it belongs to, and an ambient value would attach itself to
     * whatever else the same thread happened to post next.</p>
     *
     * @param importBatchId non-null only for a cut-over bulk post; every
     *                      user-facing path passes null.
     */
    public JournalEntry register(Lease lease, Cheque cheque, UUID importBatchId) {
        return register(lease, cheque, importBatchId, null);
    }

    /**
     * S16-14: the same, dated no earlier than {@code notBefore} — an acquisition
     * cut-over registers a handed-over cheque on the acquisition date at the earliest.
     */
    public JournalEntry register(Lease lease, Cheque cheque, UUID importBatchId, java.time.LocalDate notBefore) {
        String missing = missingNumber(cheque);
        if (missing != null) {
            throw new BusinessRuleViolationException(missing);
        }
        // F14-19: every user-facing door that registers paper (post, a row added to a
        // posted lease, a replacement) refuses a cheque already registered elsewhere.
        if (importBatchId == null) {
            numberClash.requireUnique(lease, cheque);
        }
        return post(lease, cheque, importBatchId, notBefore);
    }

    /**
     * The one exception to "a PDC is registered with its number" (#80): a row the
     * <b>portfolio import generated</b> — the deposit and fee rows beside a contract's
     * Cheques-sheet rows. (A contract with no Cheques-sheet rows is no longer posted by
     * the import at all since changeset 210: it lands as a draft.) No number exists for it to carry;
     * refusing would keep a running tenancy off the books, and the import result
     * tells the landlord how many to fill in (Cheque details, bulk attach).
     * {@code LeasePostingService.postForPortfolioImport} is the only caller, and
     * only for the rows the import itself named.
     */
    public JournalEntry registerGeneratedByImport(Lease lease, Cheque cheque) {
        return post(lease, cheque, null, null);
    }

    /**
     * #80, as a rule about the instrument rather than about the door it came
     * through: a post-dated cheque with no number cannot be matched at the bank,
     * bounced by number or found again. Every door that registers a row — first
     * post, addendum, extension, replacement, a row added to a posted lease —
     * reaches it through {@link #register}. Cash, transfer and online rows have no
     * cheque number by nature.
     *
     * @return the refusal, or null when the row may be registered.
     */
    public static String missingNumber(Cheque c) {
        if (c.getMode() != null && c.getMode() != ChequeMode.PDC) return null;
        if (c.getChequeNumber() != null && !c.getChequeNumber().isBlank()) return null;
        return "Cheque #" + c.getSeqNo() + " has no number; a post-dated cheque needs its number"
                + " before it is registered.";
    }

    /** {@link #missingNumber} over a set of rows, for a caller that reports every problem at once. */
    public static List<String> missingNumbers(Collection<Cheque> rows) {
        List<String> out = new ArrayList<>();
        for (Cheque c : rows) {
            String m = missingNumber(c);
            if (m != null) out.add(m);
        }
        return out;
    }

    /**
     * Changeset 210 (client ruling 9 Dec 2026): a new post-dated cheque carries its MICR
     * line's routing and account numbers, on every door that registers new paper on a
     * posted lease — addendum, extension, credit addendum, replacement, a settlement
     * payment, a row added to a posted lease — as the first post asks for them. The same
     * exemption as {@link #missingNumber}: cash, transfer and online rows carry none.
     * Not asked of a row registered again (lowered, a settlement balance moved): that is
     * paper already on the books, which is not retro-blocked.
     *
     * @return the refusal, or null when the row may be registered.
     */
    public static String missingMicr(Cheque c) {
        if (c.getMode() != null && c.getMode() != ChequeMode.PDC) return null;
        String which = "Cheque #" + c.getSeqNo()
                + (c.getChequeNumber() == null || c.getChequeNumber().isBlank() ? "" : " (" + c.getChequeNumber().trim() + ")");
        return micrRefusal(which, c.getRoutingNumber(), c.getDraweeAccountNo());
    }

    /** {@link #missingMicr} over a set of rows, for a caller that reports every problem at once. */
    public static List<String> missingMicrs(Collection<Cheque> rows) {
        List<String> out = new ArrayList<>();
        for (Cheque c : rows) {
            String m = missingMicr(c);
            if (m != null) out.add(m);
        }
        return out;
    }

    /**
     * The same rule on rows not yet built ({@code what}: "replacement", "payment",
     * "row"), so a request is refused before anything is written, every row named.
     */
    public static List<String> missingMicrs(List<com.datagami.rentaxis.api.dto.lease.ChequeRowInput> rows, String what) {
        List<String> out = new ArrayList<>();
        if (rows == null) return out;
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            if (row == null || (row.mode() != null && row.mode() != ChequeMode.PDC)) continue;
            String label = Character.toUpperCase(what.charAt(0)) + what.substring(1);
            String which = rows.size() == 1 ? "The " + what : label + " " + (i + 1);
            if (row.chequeNumber() != null && !row.chequeNumber().isBlank()) which += " (" + row.chequeNumber().trim() + ")";
            String m = micrRefusal(which, row.routingNumber(), row.draweeAccountNo());
            if (m != null) out.add(m);
        }
        return out;
    }

    private static String micrRefusal(String which, String routing, String account) {
        List<String> p = com.datagami.rentaxis.core.service.cheque.ChequeMicr.problems(routing, account, true);
        if (p.isEmpty()) return null;
        return which + ": " + String.join("; ", p) + ". A post-dated cheque needs the routing and account numbers"
                + " from its MICR line before it is registered.";
    }

    private JournalEntry post(Lease lease, Cheque cheque, UUID importBatchId, java.time.LocalDate notBefore) {
        String narration = narrationOf(cheque);
        java.time.LocalDate on = notBefore != null && (cheque.getPostingDate() == null || cheque.getPostingDate().isBefore(notBefore))
                ? notBefore : cheque.getPostingDate();
        JournalEntry pdr = postingService.post(PostingRequest.ofPairs(
                JournalDocType.PDR,
                on,
                narration,
                dimensions(lease, cheque.getId()),
                JournalSourceType.CHEQUE,
                cheque.getId(),
                importBatchId,
                java.util.List.of(PostingRequest.pair(
                        PostingRequest.dr(AccountRole.PDC_RECEIVABLE, cheque.getAmount()).withNarration(narration),
                        crReceivable(lease, cheque.getAmount()).withNarration(narration)))));
        cheque.setPdrJournalId(pdr.getId());
        cheque.setStatus(ChequeStatus.REGISTERED);
        cheque.setStatusChangedAt(Instant.now());
        chequeRepository.save(cheque);
        return pdr;
    }

    /** What the ledger row is called: the row's own narration, else its position. */
    public static String narrationOf(Cheque cheque) {
        return cheque.getNarration() != null && !cheque.getNarration().isBlank()
                ? cheque.getNarration() : "Instalment " + cheque.getSeqNo();
    }

    /** The receivable the contract was raised against — the lease's override, else the property's. */
    public static Line crReceivable(Lease lease, BigDecimal amount) {
        return lease.getReceivableAccountId() != null
                ? PostingRequest.cr(lease.getReceivableAccountId(), amount)
                : PostingRequest.cr(AccountRole.RENT_RECEIVABLE, amount);
    }

    /** The same receivable on the debit side — what a bounce puts the debt back onto. */
    public static Line drReceivable(Lease lease, BigDecimal amount) {
        return lease.getReceivableAccountId() != null
                ? PostingRequest.dr(lease.getReceivableAccountId(), amount)
                : PostingRequest.dr(AccountRole.RENT_RECEIVABLE, amount);
    }

    /**
     * Every dimension a cheque journal carries. Read off the lease rather than the
     * cheque so a row created before its unit or renter was denormalised onto it
     * still files under the right ones.
     */
    public static Dimensions dimensions(Lease lease, UUID chequeId) {
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        return new Dimensions(
                property != null ? property.getId() : null,
                unit != null ? unit.getId() : null,
                lease.getId(),
                lease.getRenter() != null ? lease.getRenter().getId() : null,
                chequeId);
    }
}
