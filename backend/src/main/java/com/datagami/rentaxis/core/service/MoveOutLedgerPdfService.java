package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.lease.LeaseDepositLedger;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.service.moveout.MoveOutCaseService;
import com.datagami.rentaxis.core.service.penalty.PenaltyAssessmentService;
import com.datagami.rentaxis.core.service.recognition.ProrationEngine;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.LeaseSettlementDeduction;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChequeRowKind;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LineItemType;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.UnitType;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementDeductionRepository;
import com.datagami.rentaxis.domain.repository.LeaseSettlementRepository;
import com.datagami.rentaxis.core.service.lease.LeaseEffectiveTerms;
import com.datagami.rentaxis.core.service.ledger.AccountResolver;
import com.datagami.rentaxis.domain.entity.LeaseAddendum;
import com.datagami.rentaxis.domain.entity.LeaseSettlement;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.repository.LeaseAddendumRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.util.HashMap;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * The vacating SOP's "print tenant move-out ledger", in the layout of the client's own
 * final-settlement sheet (23 Dec 2026): one table, top to bottom — why the contract ends,
 * the dates and the days occupied, the rent for those days (rent ÷ term days × days),
 * less what was cleared and what the previous owner received, the penalty and charges,
 * the total payable, then the security deposit less its deductions; the payments cleared;
 * four signature boxes. English and Arabic side by side. A rendering of the case as it
 * stands, not a stored document: nothing is numbered or posted.
 *
 * <p>Every figure is worked out here ({@link #sheet}), never in the template, and the
 * sheet shows its arithmetic: occupied rent (+ VAT) − cleared − previous owner = balance;
 * balance + penalty + pull-out + other charges = total payable; deposit − deductions =
 * refundable.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MoveOutLedgerPdfService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ENGLISH);

    private static final Map<UnitType, String> UNIT_TYPES = Map.of(
            UnitType.STUDIO, "Studio / استوديو",
            UnitType.BHK1, "1 BHK / غرفة وصالة",
            UnitType.BHK2, "2 BHK / غرفتان وصالة",
            UnitType.BHK3, "3 BHK / ثلاث غرف وصالة",
            UnitType.PENTHOUSE, "Penthouse / بنتهاوس",
            UnitType.RETAIL, "Retail / محل تجاري",
            UnitType.OFFICE, "Office / مكتب");

    private final MoveOutCaseService cases;
    private final LeaseRepository leaseRepository;
    private final ChequeRepository chequeRepository;
    private final LandlordOrgRepository landlordOrgRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final RentReceiptService receipts;
    private final LeaseLineRepository leaseLineRepository;
    private final LeaseDepositLedger depositLedger;
    private final PenaltyAssessmentService penaltyAssessments;
    private final LeaseSettlementRepository settlementRepository;
    private final LeaseSettlementDeductionRepository settlementLineRepository;
    private final LeaseEffectiveTerms effectiveTerms;
    private final LeaseAddendumRepository addenda;
    private final AccountResolver accountResolver;
    private final NamedParameterJdbcTemplate jdbc;
    private final java.time.Clock clock;

    @Transactional(readOnly = true)
    public RentReceiptService.Receipt pdf(UUID caseId) {
        MoveOutCaseDTO c = cases.get(caseId);
        Lease lease = leaseRepository.findByIdScopedToTenant(c.leaseId())
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        leaseAccessPolicy.requireReadable(lease);
        UUID tenantId = TenantContextHolder.getTenantId();
        LandlordOrg org = tenantId != null ? landlordOrgRepository.findById(tenantId).orElse(null) : null;
        String logo = "";
        try {
            logo = receipts.logoImg(org, tenantId);
        } catch (RuntimeException e) {
            log.warn("Move-out ledger {}: logo left off ({})", caseId, e.getMessage());
        }
        List<Cheque> register = chequeRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
        List<LeaseLine> lines = leaseLineRepository.findByLease_IdOrderBySeqNoAsc(lease.getId());
        Inputs in = new Inputs(lines, rentTerms(lease, lines), register, depositLedger.depositHeld(lease),
                penaltyAssessments.outstandingForLease(lease.getId()), creditNotes(lease, tenantId), draft(lease));
        Sheet sheet = sheet(c, lease, in);
        byte[] pdf = receipts.renderPdf(html(c, lease, sheet, org, logo));
        String ref = ContractReceiptService.contractRef(lease).replaceAll("[^A-Za-z0-9-]", "-");
        return new RentReceiptService.Receipt(pdf, "move-out-ledger-" + ref + ".pdf");
    }

    /** The settlement draft: its lines and its apply-deposit and forfeit choices; {@link Draft#NONE} without one. */
    private Draft draft(Lease lease) {
        LeaseSettlement s = settlementRepository.findByLeaseId(lease.getId()).orElse(null);
        if (s == null) return Draft.NONE;
        return new Draft(true, settlementLineRepository.findBySettlementIdOrderByCreatedAtAsc(s.getId()),
                s.isApplyDeposit(), s.isForfeitDeposit(), s.getForfeitAmount());
    }

    /**
     * Review r1 #2: the rent as the credit addenda left it. A credit addendum records, per
     * line it cut, the line's new value over its whole window from its effective date
     * ({@link LeaseEffectiveTerms}); each such change is a term, from that date on.
     */
    private List<RentTerm> rentTerms(Lease lease, List<LeaseLine> lines) {
        List<RentTerm> terms = new ArrayList<>();
        Map<UUID, LeaseLine> byId = new HashMap<>();
        Map<UUID, BigDecimal> last = new HashMap<>();
        for (LeaseLine l : lines) {
            terms.add(new RentTerm(l, null, nz(l.getNetAmount())));
            if (l.getId() != null) {
                byId.put(l.getId(), l);
                last.put(l.getId(), nz(l.getNetAmount()));
            }
        }
        List<LocalDate> dates = addenda.findByLease_IdOrderByCreatedAtAsc(lease.getId()).stream()
                .map(LeaseAddendum::getEffectiveFrom).filter(Objects::nonNull).distinct().sorted().toList();
        for (LocalDate d : dates) {
            for (LeaseEffectiveTerms.EffectiveLine e : effectiveTerms.effectiveLines(lease, d)) {
                LeaseLine line = e.line() == null || e.line().getId() == null ? null : byId.get(e.line().getId());
                if (line == null || !e.credited()) continue;
                if (last.get(line.getId()).compareTo(nz(e.amount())) != 0) {
                    terms.add(new RentTerm(line, d, nz(e.amount())));
                    last.put(line.getId(), nz(e.amount()));
                }
            }
        }
        return terms;
    }

    /**
     * Review r1 #3: the tenant credit notes ({@code CRN}, and the older {@code SCN} series)
     * standing on this contract: what they credited to its receivable, gross. A reversed
     * credit note and its mirror are left out. Scoped to the caller's organisation.
     */
    private BigDecimal creditNotes(Lease lease, UUID tenantId) {
        if (tenantId == null) return BigDecimal.ZERO;
        UUID propertyId = lease.getUnit() != null && lease.getUnit().getProperty() != null
                ? lease.getUnit().getProperty().getId() : null;
        UUID receivable = lease.getReceivableAccountId();
        if (receivable == null) {
            var a = accountResolver.resolveOrNull(AccountRole.RENT_RECEIVABLE, propertyId);
            if (a == null) return BigDecimal.ZERO;
            receivable = a.getId();
        }
        BigDecimal v = jdbc.queryForObject("""
                select coalesce(sum(l.credit - l.debit), 0)
                from journal_lines l join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                where l.tenant_id = :t and l.lease_id = :lease and l.account_id = :receivable
                  and e.status = 'POSTED' and e.reversal_of_id is null
                  and e.doc_type in ('CRN', 'SCN')
                """, new MapSqlParameterSource("t", tenantId).addValue("lease", lease.getId())
                .addValue("receivable", receivable), BigDecimal.class);
        return v == null ? BigDecimal.ZERO : v;
    }

    // ------------------------------------------------------------------ the figures

    /** A rent line's value over its whole window, from {@code from} (null: as signed). */
    record RentTerm(LeaseLine line, LocalDate from, BigDecimal amount) { }

    /** The settlement draft as the sheet reads it. */
    record Draft(boolean exists, List<LeaseSettlementDeduction> lines, boolean applyDeposit, boolean forfeit,
                 BigDecimal forfeitAmount) {
        static final Draft NONE = new Draft(false, List.of(), true, false, null);
    }

    /**
     * What the sheet is worked from.
     *
     * @param rentTerms   the rent lines' terms (as signed, then each credit addendum's); null
     *                    takes the lines as signed
     * @param creditNotes the tenant credit notes standing on the contract, gross
     */
    record Inputs(List<LeaseLine> lines, List<RentTerm> rentTerms, List<Cheque> register, BigDecimal depositHeld,
                  BigDecimal otherCharges, BigDecimal creditNotes, Draft draft) { }

    /**
     * Every figure on the sheet.
     *
     * @param occupiedFrom    the contract's start, or the acquisition date of a building bought
     *                        with the tenant in it (what came before is the previous owner's)
     * @param moveOut         the termination date of a terminated contract, else the case's
     *                        requested move-out date ({@code terminated} says which)
     * @param daysOccupied    occupiedFrom to moveOut, inclusive
     * @param dayRate         rent ÷ term days, when one rent line at one rate covers the days
     *                        occupied; null when the rate changes (escalation, credit addendum)
     * @param rentBasis       that line's rent, and {@code termDays} its days
     * @param occupiedRent    Σ day rate × days, per rent line and per term, HALF_UP to fils per line
     * @param occupiedVat     the VAT on it (a VAT lease only)
     * @param clearedRows     our cleared payments: the Payment Cleared table
     * @param clearedTotal    Σ of that table
     * @param clearedNotRent  the part of it that paid the security deposit or a fee, not rent
     * @param cleared         clearedTotal − clearedNotRent: what the sheet takes off the rent
     * @param previousOwner   an acquired lease: what the previous owner banked (its rent part)
     *                        less the rent of their own days; zero otherwise
     * @param balance         occupiedRent + occupiedVat − cleared − previousOwner
     * @param otherCharges    approved penalties and debit notes still outstanding
     * @param creditNotes     tenant credit notes standing on the contract
     * @param totalPayable    balance + penalty + pull-out + otherCharges − creditNotes (−ve: owed
     *                        to the tenant)
     * @param pdcsHeldCount   post-dated cheques still uncleared, a penalty's own collection rows
     *                        left out (otherCharges counts those)
     * @param depositHeld     the security deposit held on the ledger
     * @param deductions      the settlement draft's deductions other than the case's own, with
     *                        their VAT ({@code deductionsVat}) as the settlement charges it
     * @param credits         the draft's additions (unearned-fee refunds, other credits)
     * @param depositApplied  the draft applies the deposit (or there is no draft)
     * @param forfeited       the deposit the draft forfeits (a terminated contract, deposit applied)
     * @param depositBalance  applied: depositHeld − deductions + credits − forfeited (−ve: short);
     *                        not applied: depositHeld, refunded on its own
     * @param net             applied: totalPayable − depositBalance; not applied: totalPayable +
     *                        deductions − credits, collected with the deposit refunded apart
     * @param estimate        accounts have not approved the case yet
     */
    record Sheet(LocalDate occupiedFrom, LocalDate moveOut, boolean terminated, int daysOccupied,
                 BigDecimal dayRate, BigDecimal rentBasis, Integer termDays,
                 BigDecimal occupiedRent, BigDecimal occupiedVat,
                 List<Cheque> clearedRows, BigDecimal clearedTotal, BigDecimal clearedNotRent, BigDecimal cleared,
                 BigDecimal previousOwner,
                 BigDecimal balance, BigDecimal penalty, BigDecimal pullout, BigDecimal otherCharges,
                 BigDecimal creditNotes, BigDecimal totalPayable, int pdcsHeldCount, BigDecimal pdcsHeldAmount,
                 BigDecimal depositHeld, BigDecimal deductions, BigDecimal deductionsVat, BigDecimal credits,
                 boolean draftExists, boolean depositApplied, BigDecimal forfeited,
                 BigDecimal depositBalance, BigDecimal net, boolean estimate) { }

    static Sheet sheet(MoveOutCaseDTO c, Lease lease, Inputs in) {
        List<LeaseLine> lines = in.lines();
        List<Cheque> register = in.register();
        LocalDate start = lease.getStartDate();
        boolean terminated = lease.getTerminatedOn() != null;
        LocalDate moveOut = terminated ? lease.getTerminatedOn() : c.requestedMoveOutDate();
        LocalDate acquired = lease.getAcquiredOn();
        boolean acquiredLate = acquired != null && start != null && acquired.isAfter(start);
        LocalDate from = acquiredLate ? acquired : start;
        int days = from == null || moveOut == null || moveOut.isBefore(from) ? 0
                : ProrationEngine.daysInclusive(from, moveOut);

        List<RentTerm> terms = (in.rentTerms() != null ? in.rentTerms()
                : lines.stream().map(l -> new RentTerm(l, null, nz(l.getNetAmount()))).toList()).stream()
                .filter(t -> behaviour(t.line()) == ChargeBehaviour.RENT
                        && t.line().getNetAmount() != null && t.line().getNetAmount().signum() > 0)
                .toList();
        Rent occupied = rentFor(lease, terms, from, moveOut);
        Rent before = acquiredLate ? rentFor(lease, terms, start, acquired.minusDays(1)) : Rent.NONE;

        // Who paid what: of every live row, the part that paid the deposit or a fee is not rent.
        Map<Cheque, BigDecimal> notRent = notRentShares(register, lines);
        List<Cheque> ours = register.stream()
                .filter(ch -> ch.getStatus() == ChequeStatus.CLEARED && !ch.isSettledBeforeAcquisition()
                        && ch.getPenaltyAssessmentId() == null)
                .sorted(BY_DATE).toList();
        BigDecimal clearedTotal = money(sum(ours, Cheque::getAmount));
        BigDecimal clearedNotRent = money(sum(ours, ch -> notRent.getOrDefault(ch, BigDecimal.ZERO)));
        BigDecimal cleared = clearedTotal.subtract(clearedNotRent);

        BigDecimal previousOwner = BigDecimal.ZERO.setScale(2);
        if (acquired != null) {
            List<Cheque> theirs = register.stream()
                    .filter(ch -> ch.getStatus() == ChequeStatus.CLEARED && ch.isSettledBeforeAcquisition()).toList();
            BigDecimal banked = money(sum(theirs, Cheque::getAmount))
                    .subtract(money(sum(theirs, ch -> notRent.getOrDefault(ch, BigDecimal.ZERO))));
            previousOwner = banked.subtract(before.net()).subtract(before.vat());
        }

        // Review r1 #5: a penalty's own collection row is in otherCharges, not here.
        List<Cheque> held = register.stream().filter(ch -> ch.getMode() == ChequeMode.PDC && ch.getStatus() != null
                && ch.getStatus().isUncleared() && ch.getPenaltyAssessmentId() == null).toList();

        BigDecimal balance = occupied.net().add(occupied.vat()).subtract(cleared).subtract(previousOwner);
        BigDecimal penalty = money(c.appliedPenalty());
        BigDecimal pullout = money(c.appliedPullout());
        BigDecimal other = money(in.otherCharges());
        BigDecimal crn = money(in.creditNotes());
        BigDecimal total = balance.add(penalty).add(pullout).add(other).subtract(crn);

        // The settlement draft, read the way SettlementService.buildStatement reads it.
        Draft draft = in.draft() == null ? Draft.NONE : in.draft();
        boolean vatLease = lines.stream().anyMatch(l -> LeaseVat.vatOf(l).signum() > 0);
        BigDecimal deductions = BigDecimal.ZERO, deductionsVat = BigDecimal.ZERO, credits = BigDecimal.ZERO;
        for (LeaseSettlementDeduction l : draft.lines()) {
            BigDecimal amount = money(l.getAmount());
            if (l.getType() == LineItemType.ADDITION) {
                credits = credits.add(amount);
            } else if (l.getMoveOutCaseId() == null) {
                // The case's own penalty and pull-out lines are on the sheet already, from the case.
                deductions = deductions.add(amount);
                deductionsVat = deductionsVat.add(SettlementService.deductionVat(vatLease, l.getCategory(), amount));
            }
        }
        BigDecimal depositHeld = money(in.depositHeld());
        BigDecimal deductionsGross = deductions.add(deductionsVat);
        boolean applied = draft.applyDeposit();
        BigDecimal forfeited = BigDecimal.ZERO.setScale(2);
        if (applied && draft.forfeit() && lease.getStatus() == LeaseStatus.TERMINATED) {
            // Client answer #15, as the settlement works it: at most what the balance leaves of the deposit.
            BigDecimal forfeitable = depositHeld.subtract(total.add(deductionsGross).subtract(credits))
                    .max(BigDecimal.ZERO).min(depositHeld);
            forfeited = money(draft.forfeitAmount() == null ? forfeitable : draft.forfeitAmount().min(forfeitable));
        }
        BigDecimal depositBalance = applied ? depositHeld.subtract(deductionsGross).add(credits).subtract(forfeited) : depositHeld;
        BigDecimal net = applied ? total.subtract(depositBalance) : total.add(deductionsGross).subtract(credits);
        return new Sheet(from, moveOut, terminated, days, occupied.rate(), occupied.basis(), occupied.termDays(),
                occupied.net(), occupied.vat(), ours, clearedTotal, clearedNotRent, cleared, previousOwner,
                balance, penalty, pullout, other, crn, total, held.size(), money(sum(held, Cheque::getAmount)),
                depositHeld, money(deductions), money(deductionsVat), money(credits), draft.exists(), applied, forfeited,
                money(depositBalance), money(net), c.status() != MoveOutCaseStatus.APPROVED);
    }

    /** The rent of some days; rate, basis and term days set when one line at one rate covers them all. */
    private record Rent(BigDecimal net, BigDecimal vat, BigDecimal rate, BigDecimal basis, Integer termDays) {
        static final Rent NONE = new Rent(BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2), null, null, null);
    }

    /**
     * The per-day rule (client hard requirement), worked as {@code HoldoverService.rentOn}
     * works the day rate, but on the effective terms: each term of a RENT line is its value
     * over the line's whole window ÷ the window's days, for the days from the term's date to
     * the next term's (the window's own bounds outside them), inside {@code from}–{@code to}.
     * Summed per line, then HALF_UP to fils once per line.
     */
    private static Rent rentFor(Lease lease, List<RentTerm> terms, LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) return Rent.NONE;
        Map<LeaseLine, List<RentTerm>> byLine = new java.util.LinkedHashMap<>();
        for (RentTerm t : terms) byLine.computeIfAbsent(t.line(), k -> new ArrayList<>()).add(t);
        BigDecimal net = BigDecimal.ZERO, vat = BigDecimal.ZERO;
        int segments = 0;
        BigDecimal rate = null, basis = null;
        Integer termDays = null;
        for (Map.Entry<LeaseLine, List<RentTerm>> e : byLine.entrySet()) {
            LeaseLine l = e.getKey();
            LocalDate ls = l.getPeriodStart() != null ? l.getPeriodStart() : lease.getStartDate();
            LocalDate le = l.getPeriodEnd() != null ? l.getPeriodEnd() : LeaseService.originalTermEnd(lease);
            if (ls == null || le == null || le.isBefore(ls)) continue;
            int window = ProrationEngine.daysInclusive(ls, le);
            List<RentTerm> ts = new ArrayList<>(e.getValue());
            ts.sort(Comparator.comparing(RentTerm::from, Comparator.nullsFirst(Comparator.naturalOrder())));
            BigDecimal lineTotal = BigDecimal.ZERO;
            for (int i = 0; i < ts.size(); i++) {
                RentTerm t = ts.get(i);
                LocalDate segStart = t.from() == null || t.from().isBefore(ls) ? ls : t.from();
                LocalDate segEnd = i + 1 < ts.size() && ts.get(i + 1).from() != null
                        && ts.get(i + 1).from().minusDays(1).isBefore(le) ? ts.get(i + 1).from().minusDays(1) : le;
                LocalDate a = segStart.isAfter(from) ? segStart : from;
                LocalDate b = segEnd.isBefore(to) ? segEnd : to;
                if (b.isBefore(a)) continue;
                BigDecimal r = ProrationEngine.dayRate(t.amount().max(BigDecimal.ZERO), ls, le);
                lineTotal = lineTotal.add(r.multiply(BigDecimal.valueOf(ProrationEngine.daysInclusive(a, b))));
                segments++;
                rate = r;
                basis = money(t.amount());
                termDays = window;
            }
            BigDecimal part = money(lineTotal);
            net = net.add(part);
            vat = vat.add(LeaseVat.vatOnPortion(l, part));
        }
        boolean one = segments == 1;
        return new Rent(money(net), money(vat), one ? rate : null, one ? basis : null, one ? termDays : null);
    }

    private static final Comparator<Cheque> BY_DATE = Comparator
            .comparing(Cheque::getChequeDate, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingInt(Cheque::getSeqNo);

    /**
     * The part of each live row (cleared or still held; not a penalty's own collection row)
     * that paid the security deposit or a fee rather than rent. By what the row says it is
     * ({@link ChequeRowKind}): a DEPOSIT or FEE row is all of it; a MIXED row (cheque 1 with
     * the extras folded in) carries the deposit and fee money no row of its own collects,
     * earliest first.
     *
     * <p>A row with no kind (written before the column existed) is the deposit only when we
     * can tell (review r1 #4): its narration says deposit; or, when no row is explicitly a
     * deposit (by kind or by narration), it is the only row of a deposit line's amount and
     * its narration does not read as a rent instalment ("Rent …", "Cheque 3", "Instalment 2").
     * Otherwise it counts toward rent: a guess would understate what the tenant owes.</p>
     */
    static Map<Cheque, BigDecimal> notRentShares(List<Cheque> register, List<LeaseLine> lines) {
        BigDecimal deposit = BigDecimal.ZERO, fees = BigDecimal.ZERO;
        List<BigDecimal> depositLines = new ArrayList<>();
        for (LeaseLine l : lines) {
            BigDecimal gross = nz(l.getNetAmount()).add(LeaseVat.vatOf(l));
            if (gross.signum() <= 0) continue;
            if (behaviour(l) == ChargeBehaviour.DEPOSIT) {
                deposit = deposit.add(gross);
                depositLines.add(gross);
            } else if (behaviour(l) != ChargeBehaviour.RENT) {
                fees = fees.add(gross);
            }
        }
        List<Cheque> live = register.stream()
                .filter(ch -> ch.getPenaltyAssessmentId() == null && ch.getStatus() != null
                        && (ch.getStatus() == ChequeStatus.CLEARED || ch.getStatus().isUncleared()))
                .sorted(BY_DATE).toList();
        Map<Cheque, BigDecimal> out = new IdentityHashMap<>();
        BigDecimal depositLeft = deposit, feesLeft = fees;
        for (Cheque ch : live) {
            if (ch.getRowKind() == ChequeRowKind.DEPOSIT) {
                out.put(ch, nz(ch.getAmount()));
                depositLeft = depositLeft.subtract(nz(ch.getAmount()));
            } else if (ch.getRowKind() == ChequeRowKind.FEE) {
                out.put(ch, nz(ch.getAmount()));
                feesLeft = feesLeft.subtract(nz(ch.getAmount()));
            }
        }
        depositLeft = depositLeft.max(BigDecimal.ZERO);
        feesLeft = feesLeft.max(BigDecimal.ZERO);
        boolean explicit = live.stream().anyMatch(ch -> ch.getRowKind() == ChequeRowKind.DEPOSIT
                || (ch.getRowKind() == null && saysDeposit(ch)));
        // No-kind rows whose narration says deposit.
        for (Cheque ch : live) {
            if (depositLeft.signum() <= 0) break;
            if (ch.getRowKind() != null || !saysDeposit(ch)) continue;
            BigDecimal take = nz(ch.getAmount()).min(depositLeft);
            out.put(ch, take);
            depositLeft = depositLeft.subtract(take);
        }
        // With no explicit deposit row: the one row of the deposit's amount, if it is not a rent instalment.
        if (!explicit) {
            for (BigDecimal g : depositLines) {
                if (depositLeft.signum() <= 0) break;
                List<Cheque> same = live.stream().filter(ch -> ch.getRowKind() == null && !out.containsKey(ch)
                        && nz(ch.getAmount()).compareTo(g) == 0).toList();
                if (same.size() == 1 && !readsAsInstalment(same.get(0))) {
                    BigDecimal take = nz(same.get(0).getAmount()).min(depositLeft);
                    out.put(same.get(0), take);
                    depositLeft = depositLeft.subtract(take);
                }
            }
        }
        // What is left rides on cheque 1 when it says it is MIXED (deposit, then fees). A no-kind
        // row is never guessed at here: we cannot tell, so it stays rent.
        for (Cheque ch : live) {
            if (depositLeft.signum() <= 0 && feesLeft.signum() <= 0) break;
            if (ch.getRowKind() != ChequeRowKind.MIXED) continue;
            BigDecimal room = nz(ch.getAmount());
            BigDecimal d = room.min(depositLeft).max(BigDecimal.ZERO);
            depositLeft = depositLeft.subtract(d);
            room = room.subtract(d);
            BigDecimal f = room.min(feesLeft).max(BigDecimal.ZERO);
            feesLeft = feesLeft.subtract(f);
            if (d.add(f).signum() > 0) out.put(ch, d.add(f));
        }
        return out;
    }

    private static final java.util.regex.Pattern INSTALMENT = java.util.regex.Pattern.compile(
            "^(rent|instal|install|cheque\\s*\\d|chq\\.?\\s*\\d|pdc\\s*\\d|payment\\s*\\d|\\d+(st|nd|rd|th)?\\s*(cheque|chq|instal))");

    private static boolean readsAsInstalment(Cheque c) {
        String n = c.getNarration() == null ? "" : c.getNarration().trim().toLowerCase(Locale.ROOT);
        return INSTALMENT.matcher(n).find();
    }

    private static ChargeBehaviour behaviour(LeaseLine l) {
        return l.getChargeType() == null || l.getChargeType().getBehaviour() == null
                ? ChargeBehaviour.FEE : l.getChargeType().getBehaviour();
    }

    private static boolean saysDeposit(Cheque c) {
        String n = c.getNarration() == null ? "" : c.getNarration().trim().toLowerCase(Locale.ROOT);
        return n.contains("deposit") || n.equals("sd");
    }

    private static BigDecimal sum(List<Cheque> rows, Function<Cheque, BigDecimal> f) {
        return rows.stream().map(f).filter(a -> a != null).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    // ------------------------------------------------------------------ the page

    String html(MoveOutCaseDTO c, Lease lease, Sheet s, LandlordOrg org, String logo) {
        boolean early = c.kind() == MoveOutKind.EARLY_TERMINATION;
        Unit unit = lease.getUnit();
        Property property = unit != null ? unit.getProperty() : null;
        String ref = ContractReceiptService.contractRef(lease);

        StringBuilder parties = new StringBuilder()
                .append("<tr>").append(cell("Building / المبنى", c.propertyName() != null ? c.propertyName()
                        : property != null ? property.getNameEn() : null))
                .append(cell("Tenant / المستأجر", (c.renterName() == null ? "" : c.renterName())
                        + (c.renterNameAr() == null || c.renterNameAr().isBlank() ? "" : " — " + c.renterNameAr())))
                .append("</tr><tr>")
                .append(cell("Flat No. / رقم الوحدة", c.unitNumber()))
                .append(cell("Unit type / نوع الوحدة", unit == null || unit.getType() == null ? null
                        : UNIT_TYPES.getOrDefault(unit.getType(), unit.getType().name())))
                .append("</tr><tr>")
                .append(cell("Contract No. / رقم العقد", ref))
                .append(cell("Mode / سبب الإخلاء", early ? "Early termination / إنهاء مبكر"
                        : "Normal vacating / إخلاء عادي"))
                .append("</tr>");

        StringBuilder rows = new StringBuilder()
                .append(text("Contract start date / تاريخ بداية العقد", day(c.contractStart())))
                .append(text("Contract end date / تاريخ نهاية العقد", day(c.expiryDate())));
        if (lease.getAcquiredOn() != null) {
            rows.append(text("Cut-off date (building acquired) / تاريخ الاستحواذ على المبنى",
                    day(lease.getAcquiredOn())));
        }
        rows.append(text("Vacating notice date / تاريخ إشعار الإخلاء", day(c.noticeDate())))
                .append(text(s.terminated() ? "Move-out date (termination date) / تاريخ الإخلاء (تاريخ الإنهاء)"
                        : "Move-out date (requested) / تاريخ الإخلاء (المطلوب)", day(s.moveOut())))
                .append(text("No. of days occupied / عدد أيام الإشغال", s.daysOccupied() + " ("
                        + day(s.occupiedFrom()) + " – " + day(s.moveOut()) + ")"));

        rows.append(heading("Rent calculation / احتساب الإيجار"))
                .append(amount("Contract rent / إيجار العقد", c.contractRent(), null));
        if (s.dayRate() != null) {
            rows.append(text("Rent per day (" + fmt(s.rentBasis()) + " ÷ " + s.termDays()
                    + " days) / الإيجار اليومي", s.dayRate().setScale(6, RoundingMode.HALF_UP).toPlainString()));
        }
        rows.append(amount("Occupied rent (" + (s.dayRate() == null
                ? "each period's rent per day" : "rent per day") + " × " + s.daysOccupied() + " days) / إيجار فترة الإشغال",
                s.occupiedRent(), null));
        if (s.occupiedVat().signum() != 0) {
            rows.append(amount("Add: VAT on occupied rent / يضاف: ضريبة القيمة المضافة", s.occupiedVat(), null));
        }
        rows.append(amount("Less: cleared payments" + (s.clearedNotRent().signum() > 0
                ? " (toward rent, see the table)" : "") + " / ناقص: المدفوعات المحصلة",
                s.cleared().negate(), "minus"));
        if (s.previousOwner().signum() != 0) {
            rows.append(amount("Less: amount received from previous owner / ناقص: المبلغ المستلم من المالك السابق",
                    s.previousOwner().negate(), "minus"));
        }
        rows.append(amount(s.balance().signum() >= 0 ? "Balance rent payable / رصيد الإيجار المستحق"
                : "Balance: rent paid ahead / رصيد إيجار مدفوع مقدماً", s.balance(), "sub"));

        String penaltyLabel;
        if (early) {
            penaltyLabel = "Add: early termination penalty"
                    + (c.penaltyMonths() == null ? "" : " (" + c.penaltyMonths() + " × " + fmt(c.monthlyRent()) + ")")
                    + " / يضاف: غرامة الإنهاء المبكر";
        } else {
            penaltyLabel = "Add: short-notice penalty" + (c.penaltyDays() == null
                    ? " (notice in time)" : " (" + c.penaltyDays() + " days)") + " / يضاف: غرامة الإشعار المتأخر";
        }
        rows.append(amount(penaltyLabel, s.penalty(), null));
        if (early || s.pullout().signum() != 0) {
            rows.append(amount("Add: cheque pull-out charge (" + c.pdcsReturned() + " × " + fmt(c.pulloutFeeEach())
                    + ") / يضاف: رسوم سحب الشيكات", s.pullout(), null));
        }
        if (s.otherCharges().signum() != 0) {
            rows.append(amount("Add: other charges outstanding (penalties, debit notes) / يضاف: رسوم أخرى مستحقة",
                    s.otherCharges(), null));
        }
        if (s.creditNotes().signum() != 0) {
            rows.append(amount("Less: credit notes / ناقص: الإشعارات الدائنة", s.creditNotes().negate(), "minus"));
        }
        rows.append(amount(s.totalPayable().signum() >= 0 ? "Total payable by the tenant / إجمالي المستحق على المستأجر"
                : "Total due to the tenant / إجمالي المستحق للمستأجر", s.totalPayable().abs(), "total"));
        rows.append(text("PDCs held with us (not counted above) / الشيكات الآجلة لدينا (غير محتسبة أعلاه)",
                s.pdcsHeldCount() + " — AED " + fmt(s.pdcsHeldAmount())));

        rows.append(heading("Security deposit / التأمين"))
                .append(amount(s.depositApplied() ? "Security deposit held / مبلغ التأمين المحتفظ به"
                        : "Security deposit held, refunded separately (not applied) / مبلغ التأمين، يرد منفصلاً",
                        s.depositHeld(), null))
                .append(amount("Less: deductions (inspection and others"
                        + (s.deductionsVat().signum() != 0 ? ", with VAT " + fmt(s.deductionsVat()) : "")
                        + ") / ناقص: الخصومات (المعاينة وغيرها)",
                        s.deductions().add(s.deductionsVat()).negate(), "minus"));
        if (s.credits().signum() != 0) {
            rows.append(amount("Add: refunds / credits / يضاف: مبالغ مستردة / أرصدة دائنة", s.credits(), null));
        }
        if (s.depositApplied()) {
            if (s.forfeited().signum() != 0) {
                rows.append(amount("Less: deposit forfeited / ناقص: التأمين المصادر", s.forfeited().negate(), "minus"));
            }
            rows.append(amount(s.depositBalance().signum() >= 0 ? "Balance refundable / الرصيد المسترد"
                            : "Deposit short by / عجز التأمين", s.depositBalance().abs(), "total"))
                    .append(amount(s.net().signum() >= 0
                            ? "Net payable by the tenant, deposit applied / الصافي المستحق على المستأجر بعد التأمين"
                            : "Net refundable to the tenant, deposit applied / الصافي المسترد للمستأجر بعد التأمين",
                            s.net().abs(), "net"));
        } else {
            rows.append(amount(s.net().signum() >= 0
                            ? "Payable by the tenant with deductions, deposit not applied / المستحق على المستأجر مع الخصومات"
                            : "Due to the tenant with credits, deposit not applied / المستحق للمستأجر مع الأرصدة",
                            s.net().abs(), "net"))
                    .append(amount("Security deposit refunded separately / التأمين المسترد منفصلاً",
                            s.depositBalance(), "total"));
        }

        StringBuilder cleared = new StringBuilder();
        for (Cheque ch : s.clearedRows()) {
            cleared.append("<tr><td>").append(day(ch.getChequeDate())).append("</td><td class=\"num\">")
                    .append(fmt(ch.getAmount())).append("</td><td>")
                    .append(ch.getChequeNumber() == null || ch.getChequeNumber().isBlank()
                            ? esc(String.valueOf(ch.getMode())) : esc(ch.getChequeNumber()))
                    .append("</td><td>").append(esc(ch.getPayeeBank() == null ? "" : ch.getPayeeBank()))
                    .append("</td><td>").append(day(ch.getClearedAt())).append("</td></tr>");
        }
        if (s.clearedRows().isEmpty()) {
            cleared.append("<tr><td colspan=\"5\">No cleared payments / لا توجد مدفوعات محصلة</td></tr>");
        }
        cleared.append("<tr class=\"total\"><td>TOTAL / الإجمالي</td><td class=\"num\">").append(fmt(s.clearedTotal()))
                .append("</td><td colspan=\"3\"></td></tr>");
        if (s.clearedNotRent().signum() > 0) {
            cleared.append("<tr><td>Less: security deposit and fees in these / ناقص: التأمين والرسوم</td>")
                    .append("<td class=\"num\">").append(fmt(s.clearedNotRent().negate()))
                    .append("</td><td colspan=\"3\"></td></tr>")
                    .append("<tr class=\"total\"><td>Toward rent / مقابل الإيجار</td><td class=\"num\">")
                    .append(fmt(s.cleared())).append("</td><td colspan=\"3\"></td></tr>");
        }

        List<String> remarks = new ArrayList<>();
        if (c.notes() != null && !c.notes().isBlank()) remarks.add(c.notes().trim());
        if (c.penaltyOverrideReason() != null) {
            remarks.add("Penalty changed from the standard " + fmt(c.standardPenalty()) + ": " + c.penaltyOverrideReason());
        }
        if (c.pulloutOverrideReason() != null) {
            remarks.add("Pull-out charge changed from the standard " + fmt(c.standardPullout()) + ": "
                    + c.pulloutOverrideReason());
        }
        String remark = remarks.isEmpty() ? "" : "<div class=\"remark\"><b>Remark / ملاحظة:</b> "
                + esc(String.join("; ", remarks)) + "</div>";
        String estimate = !s.estimate() ? "" : "<div class=\"estimate\">Estimate: the figures are provisional until"
                + " accounts approve this case. / تقديري: الأرقام مبدئية حتى اعتماد الحسابات.</div>";

        String status = c.status() == null ? "PREVIEW / معاينة" : switch (c.status()) {
            case APPROVED -> "APPROVED BY ACCOUNTS / معتمد من الحسابات";
            case SUBMITTED -> "SUBMITTED — awaiting accounts approval / بانتظار اعتماد الحسابات";
            case REJECTED -> "SENT BACK / أعيد للتعديل";
            case CANCELLED -> "CANCELLED / ملغى";
            default -> "DRAFT / مسودة";
        };
        return template()
                .replace("{{ORG_LOGO}}", logo == null ? "" : logo)
                .replace("{{ORG_NAME}}", org != null ? esc(org.getName()) : "Property Management")
                .replace("{{ORG_ADDRESS}}", org != null && org.getAddress() != null ? esc(org.getAddress()) : "")
                .replace("{{ORG_TRN}}", org != null && org.getTrn() != null ? "TRN: " + esc(org.getTrn()) : "")
                .replace("{{CONTRACT_NUMBER}}", esc(ref))
                .replace("{{AS_OF}}", DAY.format(LocalDate.now(clock)))
                .replace("{{STATUS}}", status)
                .replace("{{STATUS_CLASS}}", c.status() == MoveOutCaseStatus.APPROVED ? "final" : "draft")
                .replace("{{ESTIMATE}}", estimate)
                .replace("{{PARTY_ROWS}}", parties.toString())
                .replace("{{SHEET_ROWS}}", rows.toString())
                .replace("{{CLEARED_ROWS}}", cleared.toString())
                .replace("{{REMARK}}", remark)
                .replace("{{PREPARED_BY}}", esc(c.createdByName() == null ? "" : c.createdByName()))
                .replace("{{APPROVED_BY}}", esc(c.approvedByName() == null ? "" : c.approvedByName()))
                .replace("{{GENERATED_AT}}", LocalDateTime.now(clock)
                        .format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm", Locale.ENGLISH)));
    }

    private static String cell(String label, String value) {
        return "<td class=\"label\">" + esc(label) + "</td><td class=\"value\">"
                + esc(value == null || value.isBlank() ? "—" : value) + "</td>";
    }

    private static String heading(String label) {
        return "<tr class=\"heading\"><td colspan=\"2\">" + esc(label) + "</td></tr>";
    }

    private static String text(String label, String value) {
        return "<tr><td>" + esc(label) + "</td><td class=\"num\">" + esc(value == null ? "—" : value) + "</td></tr>";
    }

    private static String amount(String label, BigDecimal value, String cls) {
        return "<tr" + (cls == null ? "" : " class=\"" + cls + "\"") + "><td>" + esc(label)
                + "</td><td class=\"num\">" + fmt(value) + "</td></tr>";
    }

    private static String day(LocalDate d) {
        return d == null ? "—" : DAY.format(d);
    }

    private static String template() {
        try {
            return new String(new ClassPathResource("templates/move-out-ledger-template.html")
                    .getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load the move-out ledger template", e);
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal money(BigDecimal value) {
        return nz(value).setScale(2, RoundingMode.HALF_UP);
    }

    private static String fmt(BigDecimal amount) {
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.US);
        nf.setMinimumFractionDigits(2);
        nf.setMaximumFractionDigits(2);
        return nf.format(money(amount));
    }

    private static String esc(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
