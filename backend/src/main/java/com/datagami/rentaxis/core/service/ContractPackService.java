package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.lease.LeaseClosureService;
import com.datagami.rentaxis.core.service.lease.LeaseDepositLedger;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.rentalindex.RentalIndexMath;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.LeaseLine;
import com.datagami.rentaxis.domain.entity.LeaseRentFreePeriod;
import com.datagami.rentaxis.domain.entity.OrgSettings;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.PropertyAmenity;
import com.datagami.rentaxis.domain.entity.RenewalIndexCheck;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeRowKind;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.LeaseLineRepository;
import com.datagami.rentaxis.domain.repository.LeaseRentFreePeriodRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.OrgSettingsRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.PropertyAmenityRepository;
import com.datagami.rentaxis.domain.repository.RenewalIndexCheckRepository;
import com.datagami.rentaxis.domain.repository.RenterRatingRepository;
import com.datagami.rentaxis.domain.repository.UnitListingRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.HtmlUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The contract pack (client, 5 Dec 2026): one PDF holding the contract as the
 * landlord files it — the DLD-style tenancy form, the addendum and the lease
 * agreement (the contract exactly as {@link ContractGenerationService} renders it),
 * then the internal approval form (the new-lease rent approval sheet, or the
 * renewal approval form for a renewal) and the lease contract preparation
 * checklist, every field the system holds filled in.
 *
 * <p>The approval form and the checklist are internal paper, printed for
 * signature (the in-system approval workflow is pending with the client). They are
 * never part of what a renter downloads: the pack has its own admin-only endpoint
 * and the renter-facing contract downloads are untouched.</p>
 *
 * <p>Tenant isolation: every statistic about other contracts (average rent in the
 * building, vacancy, the unit's last letting, the renter's history) is read with
 * the lease's own organisation in the query, not only through the Hibernate
 * filter, and the whole pack is read in one read-only transaction.</p>
 */
@Service
public class ContractPackService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter PRINTED = DateTimeFormatter.ofPattern("dd MMM yyyy hh:mm a", Locale.ENGLISH);

    /** A contract that is on the books and occupying its unit: what "active contracts" means on the forms. */
    static final Set<LeaseStatus> LIVE = EnumSet.of(LeaseStatus.ACTIVE, LeaseStatus.NOTICE_GIVEN, LeaseStatus.ON_HOLD);
    /** Never signed: not a letting of the unit. */
    static final Set<LeaseStatus> UNSIGNED = EnumSet.of(LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE);

    private final LeaseRepository leases;
    private final LeaseLineRepository lines;
    private final ChequeRepository cheques;
    private final UnitRepository units;
    private final LandlordOrgRepository orgs;
    private final OrgSettingsRepository orgSettings;
    private final PropertyAmenityRepository amenities;
    private final ParkingSpotRepository parkingSpots;
    private final RenewalIndexCheckRepository indexChecks;
    private final RenterRatingRepository ratings;
    private final UnitListingRepository listings;
    private final LeaseRentFreePeriodRepository rentFreePeriods;
    private final ContractGenerationService contracts;
    private final LeaseAccessPolicy access;

    private LeaseClosureService closure;
    private LeaseDepositLedger depositLedger;

    public ContractPackService(LeaseRepository leases, LeaseLineRepository lines, ChequeRepository cheques,
                               UnitRepository units, LandlordOrgRepository orgs, OrgSettingsRepository orgSettings,
                               PropertyAmenityRepository amenities, ParkingSpotRepository parkingSpots,
                               RenewalIndexCheckRepository indexChecks, RenterRatingRepository ratings,
                               UnitListingRepository listings, LeaseRentFreePeriodRepository rentFreePeriods,
                               ContractGenerationService contracts, LeaseAccessPolicy access) {
        this.leases = leases;
        this.lines = lines;
        this.cheques = cheques;
        this.units = units;
        this.orgs = orgs;
        this.orgSettings = orgSettings;
        this.amenities = amenities;
        this.parkingSpots = parkingSpots;
        this.indexChecks = indexChecks;
        this.ratings = ratings;
        this.listings = listings;
        this.rentFreePeriods = rentFreePeriods;
        this.contracts = contracts;
        this.access = access;
    }

    /** The old contract's outstanding balance; absent in narrow tests, where the row stays blank. */
    @Autowired(required = false)
    public void setClosure(LeaseClosureService closure) {
        this.closure = closure;
    }

    /** The deposit actually held, from the ledger; absent in narrow tests, where the nominal line prints. */
    @Autowired(required = false)
    public void setDepositLedger(LeaseDepositLedger depositLedger) {
        this.depositLedger = depositLedger;
    }

    /** The pack's bytes and the name it downloads under. */
    public record Pack(byte[] pdf, String fileName) {
    }

    /**
     * The whole pack, in the client's order: tenancy form, addendum, lease agreement
     * (one rendering of the contract), then the approval form for this kind of
     * contract, then the checklist. Writes nothing.
     */
    @Transactional(readOnly = true)
    public Pack pack(UUID leaseId) {
        UUID tenantId = TenantContextHolder.getTenantId();
        Lease lease = leases.findById(leaseId)
                .filter(l -> tenantId == null || tenantId.equals(l.getTenantId()))
                .orElse(null);
        access.requireReadable(lease);

        String number = lease.getContractNumber() != null ? String.valueOf(lease.getContractNumber()) : "DRAFT";
        List<byte[]> parts = new ArrayList<>();
        parts.add(contracts.renderPdf(contracts.renderContractHtml(lease, number)));
        // Changeset 219: each additional bay's parking contract follows the lease agreement.
        parts.addAll(contracts.parkingContractPdfs(lease, number));
        parts.add(contracts.renderPdf(approvalHtml(lease, number)));
        parts.add(contracts.renderPdf(checklistHtml(lease, number)));
        return new Pack(merge(parts), "contract-pack-" + number + ".pdf");
    }

    /** The approval form this contract needs: the renewal form for a renewal, else the new-lease sheet. */
    String approvalHtml(Lease lease, String number) {
        return isRenewal(lease) ? renewalApprovalHtml(lease, number) : newLeaseApprovalHtml(lease, number);
    }

    static boolean isRenewal(Lease lease) {
        return lease.getRenewedFromLeaseId() != null;
    }

    // ------------------------------------------------------------------
    // figures
    // ------------------------------------------------------------------

    /**
     * A contract's money terms as the forms state them, from its own lines and its
     * payment schedule (the cheque register rows the contract prints).
     *
     * @param annualRent      the contract rent per year, as page 1 states it
     * @param contractRent    every rent line over the term
     * @param deposit         every deposit line
     * @param adminFee        lines on the admin-fee role (admin fee, renewal fee)
     * @param parkingFee      parking-income lines not named "additional"
     * @param additionalParkingFee lines on the additional-parking role (changeset 219), and
     *                        parking-income lines named "additional" (made before it)
     * @param cheques         post-dated cheques on the schedule, all kinds
     * @param rentCheques     post-dated cheques carrying rent
     * @param cash            instalments to be paid in cash
     * @param bankTransfer    instalments to be paid by transfer or online
     */
    record Terms(BigDecimal annualRent, BigDecimal contractRent, BigDecimal deposit, BigDecimal adminFee,
                 BigDecimal parkingFee, BigDecimal additionalParkingFee, int cheques, int rentCheques,
                 BigDecimal cash, BigDecimal bankTransfer) {
    }

    Terms terms(Lease lease) {
        List<LeaseLine> ls = lines.findByLease_IdOrderBySeqNoAsc(lease.getId());
        BigDecimal contractRent = BigDecimal.ZERO, deposit = BigDecimal.ZERO, admin = BigDecimal.ZERO,
                parking = BigDecimal.ZERO, additional = BigDecimal.ZERO;
        for (LeaseLine l : ls) {
            if (l.getChargeType() == null) continue;
            BigDecimal net = nz(l.getNetAmount());
            ChargeBehaviour behaviour = l.getChargeType().getBehaviour();
            AccountRole role = l.getChargeType().getRole();
            if (behaviour == ChargeBehaviour.RENT) {
                contractRent = contractRent.add(net);
            } else if (behaviour == ChargeBehaviour.DEPOSIT) {
                deposit = deposit.add(net);
            } else if (role == AccountRole.ADMIN_FEE) {
                admin = admin.add(net);
            } else if (role == AccountRole.ADDITIONAL_PARKING_INCOME) {
                // Changeset 219: the additional-parking role, not a name that says "additional".
                additional = additional.add(net);
            } else if (role == AccountRole.PARKING_INCOME) {
                // Before changeset 219 an organisation made its own "Additional parking" type on
                // the parking role; such a line still counts as additional parking.
                String name = l.getChargeType().getNameEn();
                if (name != null && name.toLowerCase(Locale.ROOT).contains("additional")) additional = additional.add(net);
                else parking = parking.add(net);
            }
        }
        int chequeCount = 0, rentCheques = 0;
        BigDecimal cash = BigDecimal.ZERO, transfer = BigDecimal.ZERO;
        for (Cheque c : ContractGenerationService.printableCheques(lease,
                cheques.findByLease_IdOrderBySeqNoAsc(lease.getId()))) {
            ChequeMode mode = c.getMode() == null ? ChequeMode.PDC : c.getMode();
            switch (mode) {
                case PDC -> {
                    chequeCount++;
                    if (c.getRowKind() == null || c.getRowKind() == ChequeRowKind.RENT
                            || c.getRowKind() == ChequeRowKind.MIXED) rentCheques++;
                }
                case CASH -> cash = cash.add(nz(c.getAmount()));
                case TRANSFER, ONLINE -> transfer = transfer.add(nz(c.getAmount()));
            }
        }
        return new Terms(ContractGenerationService.annualRent(lease, ls), contractRent, deposit, admin, parking,
                additional, chequeCount, rentCheques, cash, transfer);
    }

    /**
     * The building's figures for the approval forms. "The building" is the unit's
     * building, or — for a property whose units name none — the property's units
     * without one. Rents are the live contracts on other units of the same type —
     * never a contract on this contract's own unit (a renewal's predecessor, or an
     * outgoing tenant on notice, would be the unit comparing with itself) — each the
     * contract's own rent line per year, as {@link ContractGenerationService#annualRent}
     * states the offered rent, so the average and the offer compare like for like.
     */
    record BuildingStats(BigDecimal averageRent, BigDecimal maxRent, BigDecimal minRent, int comparables,
                         int vacantAll, int vacantSameType) {
    }

    BuildingStats buildingStats(Lease lease) {
        List<Unit> place = placeUnits(lease);
        Unit unit = lease.getUnit();
        int vacantAll = 0, vacantSameType = 0;
        Map<UUID, Unit> byId = new HashMap<>();
        for (Unit u : place) {
            byId.put(u.getId(), u);
            if (u.getStatus() == UnitStatus.VACANT) {
                vacantAll++;
                if (u.getType() == unit.getType()) vacantSameType++;
            }
        }
        List<BigDecimal> rents = new ArrayList<>();
        if (!byId.isEmpty()) {
            List<Lease> comparables = new ArrayList<>();
            for (Lease other : leases.findPackLeasesOnUnits(lease.getTenantId(), byId.keySet())) {
                if (!LIVE.contains(other.getStatus())) continue;
                if (other.getUnit().getId().equals(unit.getId())) continue;
                Unit u = byId.get(other.getUnit().getId());
                if (u == null || u.getType() != unit.getType()) continue;
                if (other.getStartDate() == null || other.getEndDate() == null) continue;
                comparables.add(other);
            }
            if (!comparables.isEmpty()) {
                // One read for every comparable's lines; the ids come from the tenant-scoped query above.
                Map<UUID, List<LeaseLine>> linesByLease = new HashMap<>();
                for (LeaseLine l : lines.findByLeaseIdsOrderBySeqNo(comparables.stream().map(Lease::getId).toList())) {
                    linesByLease.computeIfAbsent(l.getLease().getId(), k -> new ArrayList<>()).add(l);
                }
                for (Lease other : comparables) {
                    BigDecimal annual = ContractGenerationService.annualRent(other, linesByLease.getOrDefault(other.getId(), List.of()));
                    // A contract with no rent line says nothing about the building's rents; averaged in as
                    // 0 it would drag the average and the minimum down.
                    if (annual.signum() > 0) rents.add(annual);
                }
            }
        }
        if (rents.isEmpty()) return new BuildingStats(null, null, null, 0, vacantAll, vacantSameType);
        BigDecimal sum = rents.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return new BuildingStats(
                sum.divide(BigDecimal.valueOf(rents.size()), 2, RoundingMode.HALF_UP),
                rents.stream().max(Comparator.naturalOrder()).orElseThrow(),
                rents.stream().min(Comparator.naturalOrder()).orElseThrow(),
                rents.size(), vacantAll, vacantSameType);
    }

    private List<Unit> placeUnits(Lease lease) {
        Unit unit = lease.getUnit();
        UUID propertyId = unit.getProperty().getId();
        return unit.getBuilding() != null
                ? units.findPackPlaceInBuilding(lease.getTenantId(), propertyId, unit.getBuilding().getId())
                : units.findPackPlaceWithoutBuilding(lease.getTenantId(), propertyId);
    }

    /**
     * The unit's last letting before this contract: the latest signed contract on
     * the unit that started before this one. Its end is the day it actually ended
     * (an early termination), and the unit stood empty from the day after that to
     * the day before this contract starts.
     */
    record PreviousLetting(Lease lease, BigDecimal annualRent, LocalDate start, LocalDate end, Long daysVacant) {
    }

    Optional<PreviousLetting> previousLetting(Lease lease) {
        if (lease.getStartDate() == null) return Optional.empty();
        Optional<Lease> prev = leases.findPackLeasesOnUnits(lease.getTenantId(), List.of(lease.getUnit().getId()))
                .stream()
                .filter(l -> !l.getId().equals(lease.getId()))
                .filter(ContractPackService::wasLet)
                .filter(l -> l.getStartDate() != null && l.getStartDate().isBefore(lease.getStartDate()))
                .max(Comparator.comparing(Lease::getStartDate));
        return prev.map(p -> {
            LocalDate end = effectiveEnd(p);
            return new PreviousLetting(p, ContractGenerationService.annualRent(p, lines.findByLease_IdOrderBySeqNoAsc(p.getId())),
                    p.getStartDate(), end, daysVacant(end, lease.getStartDate()));
        });
    }

    /** Signed and on the books at some point: not a draft, nor a draft withdrawn as terminated or closed. */
    static boolean wasLet(Lease l) {
        if (l.getStatus() == null || UNSIGNED.contains(l.getStatus())) return false;
        if (l.getStatus() == LeaseStatus.TERMINATED || l.getStatus() == LeaseStatus.CLOSED) {
            return l.getPostedAt() != null || l.getRenterAcceptedAt() != null;
        }
        return true;
    }

    /** The day a letting actually ended: its termination date when it ended early. */
    static LocalDate effectiveEnd(Lease l) {
        LocalDate end = l.getEndDate();
        if (l.getTerminatedOn() != null && (end == null || l.getTerminatedOn().isBefore(end))) return l.getTerminatedOn();
        return end;
    }

    /** Whole days the unit stood empty between a letting ending on {@code previousEnd} and one starting on {@code start}. */
    static Long daysVacant(LocalDate previousEnd, LocalDate start) {
        if (previousEnd == null || start == null) return null;
        return Math.max(0L, ChronoUnit.DAYS.between(previousEnd, start) - 1);
    }

    /** {@code (to − from) ÷ from} as a percentage to two places; null without a base. */
    public static BigDecimal increasePercent(BigDecimal from, BigDecimal to) {
        if (from == null || to == null || from.signum() == 0) return null;
        return to.subtract(from).multiply(BigDecimal.valueOf(100)).divide(from, 2, RoundingMode.HALF_UP);
    }

    /** The rental-index check made for this renewal, latest first; none for a renewal drafted without one. */
    Optional<RenewalIndexCheck> indexCheck(Lease lease) {
        if (!isRenewal(lease)) return Optional.empty();
        return indexChecks.findBySuccessorLeaseIdOrderByDecidedAtDesc(lease.getId()).stream()
                .filter(c -> lease.getTenantId().equals(c.getTenantId()))
                .findFirst();
    }

    /** The contract this renewal replaces, of the same organisation. */
    Optional<Lease> predecessor(Lease lease) {
        if (!isRenewal(lease)) return Optional.empty();
        return leases.findById(lease.getRenewedFromLeaseId())
                .filter(p -> lease.getTenantId().equals(p.getTenantId()));
    }

    /**
     * The deposit a contract that follows another (a renewal or a unit transfer) holds from it,
     * read from the ledger rather than from any contract's DEPOSIT line: a carried-forward
     * renewal has no DEPOSIT line of its own, so a renewal of a renewal would read 0, and a
     * deposit partly forfeited or refunded would print in full. Until the contract posts the
     * money is still on the contract it follows; the carry {@code JV} moves it at posting, so
     * a posted contract that carried its deposit holds it itself.
     *
     * <p>Read as the contract's own organisation: the ledger's reads depend on the tenant
     * filter, which a super admin's request has off, and without a tenant the ledger
     * refuses rather than answer "nothing held".</p>
     */
    Optional<BigDecimal> depositHeld(Lease lease) {
        if (depositLedger == null || lease.predecessorId() == null) return Optional.empty();
        return asTenantOf(lease, () -> {
            Lease holder = lease.getPostedAt() != null && lease.isCarryDepositForward() ? lease
                    : leases.findByIdScopedToTenant(lease.predecessorId()).orElse(null);
            return holder == null ? Optional.<BigDecimal>empty() : Optional.of(depositLedger.depositHeld(holder));
        });
    }

    /** {@code read} with the tenant context set to the contract's organisation, restored afterwards. */
    private static <T> T asTenantOf(Lease lease, Supplier<T> read) {
        UUID previous = TenantContextHolder.getTenantId();
        if (lease.getTenantId().equals(previous)) return read.get();
        TenantContextHolder.setTenantId(lease.getTenantId());
        try {
            return read.get();
        } finally {
            if (previous == null) TenantContextHolder.clear();
            else TenantContextHolder.setTenantId(previous);
        }
    }

    /** The earliest start of any signed contract of this renter with the organisation, this one included. */
    LocalDate relationshipSince(Lease lease) {
        LocalDate first = lease.getStartDate();
        for (Lease l : leases.findPackLeasesOfRenter(lease.getTenantId(), lease.getRenter().getId())) {
            if (!wasLet(l) || l.getStartDate() == null) continue;
            if (first == null || l.getStartDate().isBefore(first)) first = l.getStartDate();
        }
        return first;
    }

    // ------------------------------------------------------------------
    // the forms
    // ------------------------------------------------------------------

    String newLeaseApprovalHtml(Lease lease, String number) {
        Map<String, String> v = common(lease, number);
        Terms t = terms(lease);
        BuildingStats stats = buildingStats(lease);
        Optional<PreviousLetting> prev = previousLetting(lease);
        Unit unit = lease.getUnit();
        Property property = unit.getProperty();

        v.put("LOCATION", text(property.getAddress()));
        facilities(lease, v);
        var listing = listings.findByUnitId(unit.getId()).filter(l -> lease.getTenantId().equals(l.getTenantId()));
        v.put("WASHROOMS", listing.map(l -> l.getBathrooms() == null ? "" : String.valueOf(l.getBathrooms())).orElse(""));
        v.put("FURNISHED", listing.map(l -> l.getFurnishing() == null ? "" : switch (l.getFurnishing()) {
            case UNFURNISHED -> "Unfurnished";
            case SEMI_FURNISHED -> "Semi-furnished";
            case FULLY_FURNISHED -> "Furnished";
        }).orElse(""));

        v.put("AVERAGE_RENT", stats.averageRent() == null ? ""
                : money(stats.averageRent()) + " <span class=\"note\">(" + stats.comparables() + " active "
                        + (stats.comparables() == 1 ? "contract" : "contracts") + ")</span>");
        v.put("VACANT_ALL", String.valueOf(stats.vacantAll()));
        v.put("VACANT_TYPE", String.valueOf(stats.vacantSameType()));
        v.put("OFFERED_RENT", money(t.annualRent()));
        v.put("LAST_RENT", prev.map(p -> money(p.annualRent())).orElse(""));
        v.put("LAST_START", prev.map(p -> date(p.start())).orElse(""));
        v.put("LAST_END", prev.map(p -> date(p.end())).orElse(""));
        v.put("DAYS_VACANT", prev.map(p -> p.daysVacant() == null ? "" : String.valueOf(p.daysVacant())).orElse(""));

        // Deviation from policy: what the contract proposes, against the standard
        // where the system knows one (the unit's last rent); the RERA figure and the
        // organisation's standard fees are not held, so those cells stay to be written in.
        v.put("DEV_LAST_STANDARD", prev.map(p -> money(p.annualRent())).orElse(""));
        v.put("DEV_LAST_PROPOSED", money(t.annualRent()));
        v.put("DEV_LAST_DEVIATION", prev.map(p -> deviation(p.annualRent(), t.annualRent())).orElse(""));
        v.put("DEV_RERA_PROPOSED", money(t.annualRent()));
        v.put("DEV_FEE_PROPOSED", money(t.adminFee()));
        v.put("DEV_PARKING_PROPOSED", money(t.additionalParkingFee()));
        v.put("DEV_RENT_FREE_PROPOSED", rentFree(lease));
        return ContractGenerationService.substituteAll(resource("templates/contract-pack/new-lease-approval.html"), v);
    }

    String renewalApprovalHtml(Lease lease, String number) {
        Map<String, String> v = common(lease, number);
        Terms t = terms(lease);
        BuildingStats stats = buildingStats(lease);
        Optional<Lease> prev = predecessor(lease);
        Optional<Terms> was = prev.map(this::terms);
        Optional<RenewalIndexCheck> check = indexCheck(lease);

        v.put("CURRENT_RENT", was.map(w -> money(w.annualRent())).orElse(""));
        v.put("CURRENT_CHEQUES", was.map(w -> String.valueOf(w.rentCheques())).orElse(""));
        v.put("CURRENT_ADMIN_FEE", was.map(w -> money(w.adminFee())).orElse(""));
        // What the tenancy being renewed holds as deposit, from the ledger (a renewal of a
        // carried-forward renewal has no DEPOSIT line to read).
        Optional<BigDecimal> held = depositHeld(lease);
        v.put("CURRENT_DEPOSIT", held.isPresent() ? money(held.get()) : was.map(w -> money(w.deposit())).orElse(""));
        int bays = parkingSpots.findActiveAttachedTo(lease.getTenantId(), List.of(lease.getUnit().getId())).size();
        v.put("PARKING_ALLOCATION", bays == 0 ? "None" : bays + (bays == 1 ? " bay" : " bays"));
        v.put("CURRENT_ADDITIONAL_PARKING", was.map(w -> money(w.additionalParkingFee())).orElse(""));

        // Payment status of the old contract: what is still owed on it and how many
        // of its cheques bounced.
        Optional<BigDecimal> owed = prev.flatMap(this::outstanding);
        long bounced = prev.map(p -> cheques.findByLease_IdOrderBySeqNoAsc(p.getId()).stream()
                .filter(c -> c.getBouncedAt() != null || c.getStatus() == ChequeStatus.BOUNCED).count()).orElse(0L);
        v.put("PAYMENT_STATUS", prev.isEmpty() ? "" : "Outstanding balance: AED "
                + owed.map(this::money).orElse("not available") + "; bounced cheques: " + bounced);
        v.put("OUTSTANDING", owed.map(this::money).orElse(""));

        v.put("PROPOSED_RENT", money(t.annualRent()));
        v.put("PROPOSED_CHEQUES", String.valueOf(t.rentCheques()));
        v.put("PROPOSED_FEE", money(t.adminFee()));
        v.put("PROPOSED_ADDITIONAL_PARKING", money(t.additionalParkingFee()));
        v.put("RERA_REFERENCE", check.map(c -> money(c.getAverage())).orElse(""));
        // From the two annual rents printed beside it, so the form never contradicts itself.
        BigDecimal increase = increasePercent(was.map(Terms::annualRent).orElse(null), t.annualRent());
        v.put("RENT_INCREASE", percent(increase));

        boolean extension = isExtension(lease.getStartDate(), lease.getEndDate());
        Integer wholeMonths = LeaseRenewalService.wholeMonthTerm(lease.getStartDate(), lease.getEndDate());
        long months = wholeMonths != null ? wholeMonths : lease.getStartDate() == null || lease.getEndDate() == null ? 12
                : Period.between(lease.getStartDate(), lease.getEndDate().plusDays(1)).toTotalMonths();
        v.put("EXTENSION", extension ? checked("Yes") + " " + box("No") : box("Yes") + " " + checked("No"));
        v.put("EXTENSION_PERIOD", extension ? months + (months == 1 ? " month" : " months")
                + " (" + date(lease.getStartDate()) + " – " + date(lease.getEndDate()) + ")" : "");
        v.put("EXTENSION_RENT", extension ? money(t.contractRent()) : "");
        v.put("EXTENSION_INCREMENT", extension ? percent(increase) : "");

        v.put("AVERAGE_RENT", stats.averageRent() == null ? ""
                : money(stats.averageRent()) + " <span class=\"note\">(" + stats.comparables() + ")</span>");
        v.put("MAX_RENT", stats.maxRent() == null ? "" : money(stats.maxRent()));
        v.put("MIN_RENT", stats.minRent() == null ? "" : money(stats.minRent()));
        v.put("VACANT_ALL", String.valueOf(stats.vacantAll()));
        Map<String, String> fac = new HashMap<>();
        facilities(lease, fac);
        String gymPool = "GYM: " + (fac.get("GYM").isEmpty() ? "—" : fac.get("GYM"))
                + ", Pool: " + (fac.get("POOL").isEmpty() ? "—" : fac.get("POOL"));
        v.put("GYM_POOL", fac.get("GYM").isEmpty() && fac.get("POOL").isEmpty() ? "" : gymPool);

        // The cap is annualised by the rental index's own rule (RentalIndexMath), so the offered rent
        // beside it is too: by the pack's 360–370-day year a 2 Jan – 31 Dec renewal would read a
        // fraction over a cap the index check recorded as met.
        BigDecimal indexRent = lease.getStartDate() == null || lease.getEndDate() == null ? t.annualRent()
                : RentalIndexMath.annualise(t.contractRent(), lease.getStartDate(), lease.getEndDate());
        v.put("DEV_RERA_STANDARD", check.map(c -> money(c.getCapRent())).orElse(""));
        v.put("DEV_RERA_PROPOSED", money(indexRent));
        v.put("DEV_RERA_DEVIATION", check.map(c -> deviation(c.getCapRent(), indexRent)).orElse(""));
        v.put("DEV_CHEQUES_STANDARD", was.map(w -> String.valueOf(w.rentCheques())).orElse(""));
        v.put("DEV_CHEQUES_PROPOSED", String.valueOf(t.rentCheques()));
        v.put("DEV_FEE_PROPOSED", money(t.adminFee()));
        v.put("DEV_PARKING_PROPOSED", money(t.additionalParkingFee()));
        v.put("DEV_RENT_FREE_PROPOSED", rentFree(lease));

        LocalDate since = relationshipSince(lease);
        v.put("RELATIONSHIP", since == null ? "" : relationship(since, LocalDate.now()));
        v.put("RATING", ratings.findByTenantIdAndRenterId(lease.getTenantId(), lease.getRenter().getId())
                .map(r -> "Rating " + r.getGrade().name() + " (" + r.getScore() + "/100)").orElse(""));
        return ContractGenerationService.substituteAll(resource("templates/contract-pack/renewal-approval.html"), v);
    }

    String checklistHtml(Lease lease, String number) {
        Map<String, String> v = common(lease, number);
        Terms t = terms(lease);
        boolean renewal = isRenewal(lease);
        Unit unit = lease.getUnit();
        Property property = unit.getProperty();

        v.put("KIND_NEW", renewal ? box("New") : checked("New"));
        v.put("KIND_RENEWAL", renewal ? checked("Renewal") : box("Renewal"));
        boolean commercial = ContractGenerationService.isCommercial(property, unit);
        v.put("USE_RESIDENTIAL", commercial ? box("Residential") : checked("Residential"));
        v.put("USE_COMMERCIAL", commercial ? checked("Commercial") : box("Commercial"));
        v.put("ANNUAL_RENT", money(t.annualRent()));

        Optional<Terms> was = predecessor(lease).map(this::terms);
        // The previous contract's annual rent, the figure the renewal form prints as its
        // current annual rent: one previous rent per pack.
        BigDecimal previousRent = !renewal ? null : was.map(Terms::annualRent).orElse(null);
        v.put("PREVIOUS_RENT", previousRent == null ? "" : money(previousRent));
        Optional<RenewalIndexCheck> check = indexCheck(lease);
        v.put("RERA_RENT", check.map(c -> money(c.getAverage())).orElse(""));
        v.put("RERA_INCREASE", check.map(c -> c.getAllowedPercent() + "% / AED "
                + money(nz(c.getCapRent()).subtract(nz(c.getBaseRent())))).orElse(""));
        // A contract that carries the deposit forward (a renewal, or a unit transfer, which
        // always does) charges none of its own: the deposit it holds is the one held on the
        // contract it follows, moved across when it posts — what is actually held, not a line.
        BigDecimal carried = lease.predecessorId() != null && lease.isCarryDepositForward() && t.deposit().signum() == 0
                ? depositHeld(lease).orElse(null) : null;
        v.put("DEPOSIT", carried == null ? money(t.deposit()) : money(carried) + " (carried forward)");
        v.put("ADMIN_FEE", money(t.adminFee()));
        v.put("PARKING_FEE", money(t.parkingFee()));
        v.put("ADDITIONAL_PARKING_FEE", money(t.additionalParkingFee()));
        v.put("PARKING_SPACES", String.valueOf(
                parkingSpots.findActiveAttachedTo(lease.getTenantId(), List.of(unit.getId())).size()));
        v.put("CHEQUE_COUNT", String.valueOf(t.cheques()));
        v.put("CASH", money(t.cash()));
        v.put("BANK_TT", money(t.bankTransfer()));
        int n = t.rentCheques();
        v.put("CHEQUES_4", n == 4 ? checked("4") : box("4"));
        v.put("CHEQUES_6", n == 6 ? checked("6") : box("6"));
        v.put("CHEQUES_OTHER", n != 4 && n != 6 && n > 0 ? checked("Other: " + n) : box("Other: ______"));
        v.put("PAYEE", text(payee(lease)));
        return ContractGenerationService.substituteAll(resource("templates/contract-pack/lease-checklist.html"), v);
    }

    /** The values every form shares: the organisation's header, the contract, the tenant, the unit. */
    private Map<String, String> common(Lease lease, String number) {
        LandlordOrg org = orgs.findById(lease.getTenantId())
                .orElseThrow(() -> new NotFoundException("Landlord organization not found for tenant"));
        Unit unit = lease.getUnit();
        Property property = unit.getProperty();
        Renter renter = lease.getRenter();
        Map<String, String> v = new HashMap<>();
        v.put("FORM_CSS", resource("templates/contract-pack/forms.css"));
        v.put("LOGO_CELL", contracts.landlordLogoCell(lease.getTenantId(), org));
        v.put("ORG_NAME", text(org.getName()));
        v.put("ORG_ADDRESS", text(org.getAddress()));
        v.put("ORG_PHONE", text(org.getPhone()));
        v.put("CONTRACT_NUMBER", text(number));
        v.put("CONTRACT_KIND", ContractGenerationService.contractKind(lease));
        v.put("PRINTED", PRINTED.format(LocalDateTime.now()));
        LocalDate requested = lease.getContractDate() != null ? lease.getContractDate() : lease.getAgreementDate();
        v.put("REQUEST_DATE", date(requested));
        v.put("START", date(lease.getStartDate()));
        v.put("END", date(lease.getEndDate()));
        v.put("TENANT", text(renter.getNameEn()));
        v.put("TENANT_PHONE", text(renter.getPhone()));
        v.put("TENANT_EMAIL", text(renter.getEmail()));
        v.put("BUILDING", text(unit.getBuilding() != null && unit.getBuilding().getNameEn() != null
                ? unit.getBuilding().getNameEn() : property.getNameEn()));
        v.put("UNIT_NO", text(unit.getUnitNumber()));
        v.put("UNIT_TYPE", ContractGenerationService.unitTypeWords(unit.getType()));
        v.put("UNIT_SIZE", unit.getSizeSqft() == null ? "" : unit.getSizeSqft().stripTrailingZeros().toPlainString());
        return v;
    }

    /**
     * The building facilities the property's amenity list names (Facilities in the
     * app): "Yes" where one matches, blank where none does — no amenity on record is
     * not the same as "no".
     */
    private void facilities(Lease lease, Map<String, String> v) {
        UUID propertyId = lease.getUnit().getProperty().getId();
        List<PropertyAmenity> list = amenities.findByTenantIdAndPropertyIdAndActiveTrueOrderByCreatedAtAsc(
                lease.getTenantId(), propertyId);
        String gym = "", pool = "", kids = "", chiller = "", parking = "";
        List<String> others = new ArrayList<>();
        for (PropertyAmenity a : list) {
            String name = a.getNameEn() == null ? "" : a.getNameEn();
            String n = name.toLowerCase(Locale.ROOT);
            if (n.contains("gym") || n.contains("fitness")) gym = "Yes";
            else if (n.contains("pool") || n.contains("swim")) pool = "Yes";
            else if (n.contains("kid") || n.contains("play") || n.contains("child")) kids = "Yes";
            else if (n.contains("chiller")) chiller = "Yes";
            else if (n.contains("parking")) parking = "Yes";
            else if (!name.isBlank()) others.add(name.strip());
        }
        long bays = parkingSpots.countByTenantIdAndPropertyIdAndActiveTrue(lease.getTenantId(), propertyId);
        if (bays > 0) parking = "Yes (" + bays + (bays == 1 ? " bay)" : " bays)");
        v.put("GYM", gym);
        v.put("POOL", pool);
        v.put("KIDS", kids);
        v.put("CHILLER", chiller);
        v.put("PARKING", parking);
        v.put("OTHERS_1", others.isEmpty() ? "" : text(others.get(0)));
        v.put("OTHERS_2", others.size() < 2 ? "" : text(String.join(", ", others.subList(1, others.size()))));
    }

    /** The grace period and any rent-free windows, as the contract states them; blank with neither. */
    private String rentFree(Lease lease) {
        List<String> parts = new ArrayList<>();
        if (lease.getGraceStartDate() != null && lease.getGraceEndDate() != null) {
            parts.add("Grace " + date(lease.getGraceStartDate()) + " – " + date(lease.getGraceEndDate())
                    + " (" + (ChronoUnit.DAYS.between(lease.getGraceStartDate(), lease.getGraceEndDate()) + 1) + " days)");
        }
        for (LeaseRentFreePeriod p : rentFreePeriods.findByLease_IdOrderByFromDateAsc(lease.getId())) {
            parts.add("Rent-free " + date(p.getFromDate()) + " – " + date(p.getToDate())
                    + " (" + (ChronoUnit.DAYS.between(p.getFromDate(), p.getToDate()) + 1) + " days)");
        }
        return String.join("<br/>", parts);
    }

    /** Who the cheques are made out to: the first payee name in Settings, else the organisation's name. */
    private String payee(Lease lease) {
        for (OrgSettings s : orgSettings.findByTenantIdOrderByIdAsc(lease.getTenantId())) {
            List<String> names = s.getValidPayeeNames();
            if (names != null) {
                for (String n : names) if (n != null && !n.isBlank()) return n.strip();
            }
        }
        return orgs.findById(lease.getTenantId()).map(LandlordOrg::getName).orElse("");
    }

    private Optional<BigDecimal> outstanding(Lease previous) {
        if (closure == null) return Optional.empty();
        return closure.receivableBalanceIfKnown(previous);
    }

    /**
     * Whether a renewal's term is an extension (the form's "&lt;12 months"): shorter
     * than a 12-month term from its start. A whole-month term is counted in months by
     * the renewals' own convention ({@link LeaseRenewalService#wholeMonthTerm}); any
     * other term is a year when it runs 360 days or more — the tolerance within which
     * the annual rent is not restated — so 2 Jan – 31 Dec is a year, not an extension.
     */
    public static boolean isExtension(LocalDate start, LocalDate end) {
        if (start == null || end == null) return false;
        Integer months = LeaseRenewalService.wholeMonthTerm(start, end);
        if (months != null) return months < 12;
        return ChronoUnit.DAYS.between(start, end) + 1 < 360;
    }

    /** "2 years 3 months (since 01 Jan 2024)". */
    static String relationship(LocalDate since, LocalDate today) {
        if (since.isAfter(today)) return "From " + DATE.format(since);
        Period p = Period.between(since, today);
        String span = p.getYears() > 0
                ? p.getYears() + (p.getYears() == 1 ? " year " : " years ") + p.getMonths() + (p.getMonths() == 1 ? " month" : " months")
                : p.getMonths() + (p.getMonths() == 1 ? " month" : " months");
        return span + " (since " + DATE.format(since) + ")";
    }

    /** "+6,000.00 (+10.00%)" from a standard to a proposed amount. */
    private String deviation(BigDecimal standard, BigDecimal proposed) {
        if (standard == null || proposed == null) return "";
        BigDecimal diff = proposed.subtract(standard);
        BigDecimal pct = increasePercent(standard, proposed);
        return (diff.signum() >= 0 ? "+" : "") + money(diff) + (pct == null ? "" : " (" + percent(pct) + ")");
    }

    private static String percent(BigDecimal pct) {
        if (pct == null) return "";
        return (pct.signum() > 0 ? "+" : "") + pct.setScale(2, RoundingMode.HALF_UP).toPlainString() + "%";
    }

    /** An empty tick box and its label, kept on one line. */
    private static String box(String label) {
        return "<span style=\"white-space:nowrap;\"><span class=\"cb\">&#160;</span>" + label + "</span>";
    }

    /** A ticked box and its label, kept on one line. */
    private static String checked(String label) {
        return "<span style=\"white-space:nowrap;\"><span class=\"cb on\">X</span>" + label + "</span>";
    }

    String money(BigDecimal amount) {
        if (amount == null) return "";
        DecimalFormat df = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(Locale.ENGLISH));
        return df.format(amount.setScale(2, RoundingMode.HALF_UP));
    }

    private static String date(LocalDate d) {
        return d == null ? "" : DATE.format(d);
    }

    private static String text(String s) {
        return s == null ? "" : HtmlUtils.htmlEscape(s.strip(), "UTF-8");
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String resource(String path) {
        try {
            return new String(new ClassPathResource(path).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load " + path, e);
        }
    }

    /** One PDF out of several, in order. */
    static byte[] merge(List<byte[]> pdfs) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFMergerUtility merger = new PDFMergerUtility();
            for (byte[] pdf : pdfs) merger.addSource(new RandomAccessReadBuffer(pdf));
            merger.setDestinationStream(out);
            merger.mergeDocuments(IOUtils.createMemoryOnlyStreamCache());
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to combine the contract pack", e);
        }
    }
}
