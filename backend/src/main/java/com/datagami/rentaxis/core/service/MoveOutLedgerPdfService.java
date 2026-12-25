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
        Sheet sheet = sheet(c, lease, lines, register, depositLedger.depositHeld(lease),
                penaltyAssessments.outstandingForLease(lease.getId()), inspectionDeductions(lease));
        byte[] pdf = receipts.renderPdf(html(c, lease, sheet, org, logo));
        String ref = ContractReceiptService.contractRef(lease).replaceAll("[^A-Za-z0-9-]", "-");
        return new RentReceiptService.Receipt(pdf, "move-out-ledger-" + ref + ".pdf");
    }

    /**
     * The settlement draft's deductions (inspection damage, cleaning, …) other than the
     * lines a move-out case placed there: the case's penalty and pull-out charge are on
     * the sheet already, from the case. Net of VAT; zero when there is no draft yet.
     */
    private BigDecimal inspectionDeductions(Lease lease) {
        return settlementRepository.findByLeaseId(lease.getId())
                .map(s -> settlementLineRepository.findBySettlementIdOrderByCreatedAtAsc(s.getId()).stream()
                        .filter(l -> l.getType() != LineItemType.ADDITION && l.getMoveOutCaseId() == null)
                        .map(LeaseSettlementDeduction::getAmount)
                        .filter(a -> a != null)
                        .reduce(BigDecimal.ZERO, BigDecimal::add))
                .orElse(BigDecimal.ZERO);
    }

    // ------------------------------------------------------------------ the figures

    /**
     * Every figure on the sheet.
     *
     * @param occupiedFrom   the contract's start, or the acquisition date of a building bought
     *                       with the tenant in it (what came before is the previous owner's)
     * @param daysOccupied   occupiedFrom to the move-out date, inclusive
     * @param dayRate        rent ÷ term days, when one rent line covers the days occupied; null
     *                       when an escalating contract's periods each have their own
     * @param rentBasis      that line's rent, and {@code termDays} its days
     * @param occupiedRent   Σ day rate × days occupied, per rent line, HALF_UP to fils
     * @param occupiedVat    the VAT on it (a VAT lease only)
     * @param clearedRows    our cleared payments: the Payment Cleared table
     * @param clearedTotal   Σ of that table
     * @param clearedNotRent the part of it that paid the security deposit or a fee, not rent
     * @param cleared        clearedTotal − clearedNotRent: what the sheet takes off the rent
     * @param previousOwner  an acquired lease: what the previous owner banked (its rent part)
     *                       less the rent of their own days; zero otherwise
     * @param balance        occupiedRent + occupiedVat − cleared − previousOwner
     * @param otherCharges   approved penalties and debit notes still outstanding
     * @param totalPayable   balance + penalty + pull-out + otherCharges (−ve: owed to the tenant)
     * @param depositHeld    the security deposit held on the ledger
     * @param deductions     the settlement draft's other deductions (inspection and the like)
     * @param depositBalance depositHeld − deductions (−ve: the deposit falls short)
     * @param net            totalPayable − depositBalance: what is left with the deposit applied
     * @param estimate       accounts have not approved the case yet
     */
    record Sheet(LocalDate occupiedFrom, LocalDate moveOut, int daysOccupied,
                 BigDecimal dayRate, BigDecimal rentBasis, Integer termDays,
                 BigDecimal occupiedRent, BigDecimal occupiedVat,
                 List<Cheque> clearedRows, BigDecimal clearedTotal, BigDecimal clearedNotRent, BigDecimal cleared,
                 BigDecimal previousOwner,
                 BigDecimal balance, BigDecimal penalty, BigDecimal pullout, BigDecimal otherCharges,
                 BigDecimal totalPayable, int pdcsHeldCount, BigDecimal pdcsHeldAmount,
                 BigDecimal depositHeld, BigDecimal deductions, BigDecimal depositBalance, BigDecimal net,
                 boolean estimate) { }

    static Sheet sheet(MoveOutCaseDTO c, Lease lease, List<LeaseLine> lines, List<Cheque> register,
                       BigDecimal depositHeld, BigDecimal otherCharges, BigDecimal deductions) {
        LocalDate start = lease.getStartDate();
        LocalDate moveOut = c.requestedMoveOutDate();
        LocalDate acquired = lease.getAcquiredOn();
        boolean acquiredLate = acquired != null && start != null && acquired.isAfter(start);
        LocalDate from = acquiredLate ? acquired : start;
        int days = from == null || moveOut == null || moveOut.isBefore(from) ? 0
                : ProrationEngine.daysInclusive(from, moveOut);

        List<LeaseLine> rent = lines.stream().filter(l -> behaviour(l) == ChargeBehaviour.RENT
                && l.getNetAmount() != null && l.getNetAmount().signum() > 0).toList();
        Rent occupied = rentFor(lease, rent, from, moveOut);
        Rent before = acquiredLate ? rentFor(lease, rent, start, acquired.minusDays(1)) : Rent.NONE;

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

        BigDecimal balance = occupied.net().add(occupied.vat()).subtract(cleared).subtract(previousOwner);
        BigDecimal penalty = money(c.appliedPenalty());
        BigDecimal pullout = money(c.appliedPullout());
        BigDecimal other = money(otherCharges);
        BigDecimal total = balance.add(penalty).add(pullout).add(other);
        BigDecimal held = money(depositHeld);
        BigDecimal less = money(deductions);
        BigDecimal depositBalance = held.subtract(less);
        return new Sheet(from, moveOut, days, occupied.rate(), occupied.basis(), occupied.termDays(),
                occupied.net(), occupied.vat(), ours, clearedTotal, clearedNotRent, cleared, previousOwner,
                balance, penalty, pullout, other, total, c.pdcsHeldCount(), money(c.pdcsHeldAmount()),
                held, less, depositBalance, total.subtract(depositBalance),
                c.status() != MoveOutCaseStatus.APPROVED);
    }

    /** The rent of some days; rate, basis and term days set when one line covers them all. */
    private record Rent(BigDecimal net, BigDecimal vat, BigDecimal rate, BigDecimal basis, Integer termDays) {
        static final Rent NONE = new Rent(BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2), null, null, null);
    }

    /**
     * The per-day rule (client hard requirement), worked as {@code HoldoverService.rentOn}
     * works the day rate: each RENT line's net ÷ the days of its own window, times the days
     * of that window inside {@code from}–{@code to}; HALF_UP to fils once per line.
     */
    private static Rent rentFor(Lease lease, List<LeaseLine> rent, LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) return Rent.NONE;
        BigDecimal net = BigDecimal.ZERO, vat = BigDecimal.ZERO;
        LeaseLine only = null;
        BigDecimal rate = null;
        int termDays = 0, used = 0;
        for (LeaseLine l : rent) {
            LocalDate ls = l.getPeriodStart() != null ? l.getPeriodStart() : lease.getStartDate();
            LocalDate le = l.getPeriodEnd() != null ? l.getPeriodEnd() : LeaseService.originalTermEnd(lease);
            if (ls == null || le == null || le.isBefore(ls)) continue;
            LocalDate a = ls.isAfter(from) ? ls : from;
            LocalDate b = le.isBefore(to) ? le : to;
            if (b.isBefore(a)) continue;
            BigDecimal r = ProrationEngine.dayRate(l.getNetAmount(), ls, le);
            BigDecimal part = money(r.multiply(BigDecimal.valueOf(ProrationEngine.daysInclusive(a, b))));
            net = net.add(part);
            vat = vat.add(LeaseVat.vatOnPortion(l, part));
            used++;
            only = l;
            rate = r;
            termDays = ProrationEngine.daysInclusive(ls, le);
        }
        boolean one = used == 1;
        return new Rent(money(net), money(vat), one ? rate : null, one ? money(only.getNetAmount()) : null,
                one ? termDays : null);
    }

    private static final Comparator<Cheque> BY_DATE = Comparator
            .comparing(Cheque::getChequeDate, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingInt(Cheque::getSeqNo);

    /**
     * The part of each live row (cleared or still held; not a penalty's own collection row)
     * that paid the security deposit or a fee rather than rent. By what the row says it is
     * ({@link ChequeRowKind}): a DEPOSIT or FEE row is all of it; a MIXED row (cheque 1 with
     * the extras folded in) carries the deposit and fee money no row of its own collects,
     * earliest first. A row with no kind (written before the column existed) is taken for
     * the deposit when its narration says deposit, or when it is the only row of the deposit's
     * amount; what is left of the deposit then comes off the earliest such rows, as
     * {@code InstalmentVat} does.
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
        // A row with no kind that is plainly the deposit.
        for (BigDecimal g : depositLines) {
            if (depositLeft.signum() <= 0) break;
            Cheque hit = live.stream().filter(ch -> ch.getRowKind() == null && !out.containsKey(ch)
                    && saysDeposit(ch) && nz(ch.getAmount()).compareTo(g) == 0).findFirst().orElse(null);
            if (hit == null) {
                List<Cheque> same = live.stream().filter(ch -> ch.getRowKind() == null && !out.containsKey(ch)
                        && nz(ch.getAmount()).compareTo(g) == 0).toList();
                if (same.size() == 1 && !saysRent(same.get(0))) hit = same.get(0);
            }
            if (hit != null) {
                BigDecimal take = nz(hit.getAmount()).min(depositLeft);
                out.put(hit, take);
                depositLeft = depositLeft.subtract(take);
            }
        }
        // What is left rides on cheque 1: MIXED rows (deposit, then fees), then rows with no kind.
        for (boolean mixed : new boolean[]{true, false}) {
            for (Cheque ch : live) {
                if (depositLeft.signum() <= 0 && (feesLeft.signum() <= 0 || !mixed)) break;
                boolean eligible = mixed ? ch.getRowKind() == ChequeRowKind.MIXED
                        : ch.getRowKind() == null && !out.containsKey(ch);
                if (!eligible) continue;
                BigDecimal room = nz(ch.getAmount()).subtract(out.getOrDefault(ch, BigDecimal.ZERO));
                BigDecimal d = room.min(depositLeft).max(BigDecimal.ZERO);
                depositLeft = depositLeft.subtract(d);
                room = room.subtract(d);
                BigDecimal f = mixed ? room.min(feesLeft).max(BigDecimal.ZERO) : BigDecimal.ZERO;
                feesLeft = feesLeft.subtract(f);
                if (d.add(f).signum() > 0) out.merge(ch, d.add(f), BigDecimal::add);
            }
        }
        return out;
    }

    private static ChargeBehaviour behaviour(LeaseLine l) {
        return l.getChargeType() == null || l.getChargeType().getBehaviour() == null
                ? ChargeBehaviour.FEE : l.getChargeType().getBehaviour();
    }

    private static boolean saysDeposit(Cheque c) {
        String n = c.getNarration() == null ? "" : c.getNarration().trim().toLowerCase(Locale.ROOT);
        return n.contains("deposit") || n.equals("sd");
    }

    private static boolean saysRent(Cheque c) {
        String n = c.getNarration() == null ? "" : c.getNarration().trim().toLowerCase(Locale.ROOT);
        return n.startsWith("rent");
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
                .append(text("Move-out date / تاريخ الإخلاء", day(s.moveOut())))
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
        rows.append(amount(s.totalPayable().signum() >= 0 ? "Total payable by the tenant / إجمالي المستحق على المستأجر"
                : "Total due to the tenant / إجمالي المستحق للمستأجر", s.totalPayable().abs(), "total"));
        rows.append(text("PDCs held with us (not counted above) / الشيكات الآجلة لدينا (غير محتسبة أعلاه)",
                s.pdcsHeldCount() + " — AED " + fmt(s.pdcsHeldAmount())));

        rows.append(heading("Security deposit / التأمين"))
                .append(amount("Security deposit held / مبلغ التأمين المحتفظ به", s.depositHeld(), null))
                .append(amount("Less: deductions (inspection and others) / ناقص: الخصومات (المعاينة وغيرها)",
                        s.deductions().negate(), "minus"))
                .append(amount(s.depositBalance().signum() >= 0 ? "Balance refundable / الرصيد المسترد"
                        : "Deposit short by / عجز التأمين", s.depositBalance().abs(), "total"))
                .append(amount(s.net().signum() >= 0
                        ? "Net payable by the tenant, deposit applied / الصافي المستحق على المستأجر بعد التأمين"
                        : "Net refundable to the tenant, deposit applied / الصافي المسترد للمستأجر بعد التأمين",
                        s.net().abs(), "net"));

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
