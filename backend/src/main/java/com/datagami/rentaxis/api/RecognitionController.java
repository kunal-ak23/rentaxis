package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.recognition.RecognitionEntryDTO;
import com.datagami.rentaxis.api.dto.recognition.RecognitionRunResultDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.recognition.RecognitionService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Month-end close for per-day rent recognition (spec §8.4), plus the lease page's
 * <b>Recognition schedule</b> tab (§11).
 *
 * <p><b>Nothing here is {@code @Transactional}, deliberately.</b>
 * {@link RecognitionService#runTo} posts each entry in a transaction of that
 * entry's own and holds none across the loop; a transaction opened out here would
 * put that back, and with it two pooled connections held for the whole duration of
 * a run over thousands of rows.</p>
 *
 * <p><b>Two base paths, one controller.</b> The close lives under
 * {@code /api/v1/finance/recognition} with the rest of finance; the schedule is a
 * sub-resource of a lease and belongs at {@code /api/v1/leases/&#123;id&#125;/recognition},
 * where the lease page looks for its tabs. They are one feature and one role
 * story, so they are one file, with the shared prefix on the class and the rest on
 * each method.</p>
 */
@RestController
@RequestMapping("/api/v1")
public class RecognitionController {

    /** Spec §8.4's refusal, worded once. */
    static final String FUTURE_PERIOD = "Cannot recognise income for periods that have not ended";

    /** The other refusal: a close has to be a close of <em>something</em>. */
    static final String NO_TENANT = "Select an organisation first";

    private static final String FINANCE_ROLES = "hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')";

    private final RecognitionService recognition;
    private final LeaseService leaseService;

    /** From the bean, never {@code LocalDate.now()} — "today" has to be fixable in a test. */
    private final Clock clock;
    private final com.datagami.rentaxis.core.service.recognition.RecognitionRunLog runLog;
    private final com.datagami.rentaxis.core.service.recognition.LockedMonthsCatchUp lockedCatchUp;

    public RecognitionController(RecognitionService recognition, LeaseService leaseService, Clock clock,
                                 com.datagami.rentaxis.core.service.recognition.RecognitionRunLog runLog,
                                 com.datagami.rentaxis.core.service.recognition.LockedMonthsCatchUp lockedCatchUp) {
        this.recognition = recognition;
        this.leaseService = leaseService;
        this.clock = clock;
        this.runLog = runLog;
        this.lockedCatchUp = lockedCatchUp;
    }

    /** F14-27: whether the close is behind, and what the last nightly pass could not post. */
    public record RecognitionStatusDTO(int behind, java.math.BigDecimal behindAmount, LocalDate oldestPeriodEnd,
                                       LocalDate lastRunFor, java.time.Instant lastRunFinishedAt,
                                       Integer lastRunPosted, Integer lastRunFailed, List<String> lastRunErrors,
                                       int lockedUnrecognised, java.math.BigDecimal lockedUnrecognisedAmount,
                                       LocalDate booksLockedThrough) { }

    @GetMapping("/finance/recognition/status")
    @PreAuthorize(FINANCE_ROLES)
    public ResponseEntity<RecognitionStatusDTO> status() {
        requireTenantSelected();
        var behind = recognition.behind(LocalDate.now(clock));
        var last = runLog.last(com.datagami.rentaxis.core.tenant.TenantContextHolder.getTenantId()).orElse(null);
        var stranded = recognition.lockedUnrecognisedAll();
        return ResponseEntity.ok(new RecognitionStatusDTO(behind.behind(), behind.behindAmount(), behind.oldestPeriodEnd(),
                last == null ? null : last.runFor(), last == null ? null : last.finishedAt(),
                last == null ? null : last.posted(), last == null ? null : last.failed(),
                last == null ? List.of() : last.errors(),
                stranded.months(), stranded.amount(), recognition.booksLockedThroughForStatus()));
    }

    /**
     * Everything still waiting to be recognised as of {@code to}, oldest period
     * first — the list the close screen shows beside the button.
     *
     * <p>Guarded by the same future-date rule as the run, because the two are read
     * together: a list offering rows the run would then refuse describes a close
     * that cannot happen.</p>
     *
     * @param to defaults to today
     */
    @GetMapping("/finance/recognition/pending")
    @PreAuthorize(FINANCE_ROLES)
    public ResponseEntity<List<RecognitionEntryDTO>> pending(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        requireTenantSelected();
        return ResponseEntity.ok(recognition.pending(notInTheFuture(to)));
    }

    /**
     * Post every planned row whose period ended on or before {@code to}.
     *
     * <p>{@code preview=true} answers what the run would do and writes nothing —
     * no journals, no status changes — and says so: the response's {@code posted}
     * is 0 and {@code wouldPost} carries the count.</p>
     *
     * @param to      defaults to today; a date in the future is a 400
     * @param preview default false
     */
    @PostMapping("/finance/recognition/run")
    @PreAuthorize(FINANCE_ROLES)
    public ResponseEntity<RecognitionRunResultDTO> run(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "false") boolean preview) {
        requireTenantSelected();
        LocalDate through = notInTheFuture(to);
        // PR #400 review P2-1: a real run also recognises months the lock closed while
        // still PLANNED, dated the first day after the lock (never inside it).
        var catchUp = preview ? null : lockedCatchUp.run(LocalDate.now(clock), false);
        return ResponseEntity.ok(RecognitionRunResultDTO.from(recognition.runTo(through, preview), catchUp));
    }

    /**
     * PR #400 review P2-1: <b>Catch up locked months</b>. Months the period lock closed
     * while their recognition was still PLANNED (books locked before the lock refused
     * that) are recognised as one catch-up per lease and account pair, dated the first
     * day after the lock. {@code preview=true} says what it would post and writes nothing.
     */
    @PostMapping("/finance/recognition/catch-up-locked")
    @PreAuthorize(FINANCE_ROLES)
    public ResponseEntity<com.datagami.rentaxis.core.service.recognition.LockedMonthsCatchUp.Result> catchUpLocked(
            @RequestParam(defaultValue = "false") boolean preview) {
        requireTenantSelected();
        return ResponseEntity.ok(lockedCatchUp.run(LocalDate.now(clock), preview));
    }

    /**
     * The lease's whole schedule, every status, oldest period first.
     *
     * <p>PROPERTY_MANAGER reads this and the finance endpoints above, deliberately,
     * are closed to them: the schedule is part of the contract they manage, while
     * running a close is an act on the organisation's books. The role gate is not
     * the whole answer either — a manager assigned to one building must not read
     * another building's lease by id, so {@code LeaseService.requireReadableLease}
     * applies {@code LeaseAccessPolicy} before a single row is read.</p>
     */
    /**
     * Owner request (2026-09-29): the monthly rent a draft will recognise, for the New
     * Contract wizard's Review step — the posting's own ProrationEngine rule, nothing written.
     */
    @GetMapping("/leases/{id}/recognition/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<com.datagami.rentaxis.core.service.recognition.RecognitionService.RentMonth>> preview(
            @PathVariable UUID id) {
        leaseService.requireReadableLease(id);
        return ResponseEntity.ok(recognition.previewRentSchedule(id));
    }

    /**
     * Plan A7: <b>Run recognition</b> for one terminated (or expired) contract now, up
     * to the day it ended — not past it, and not past today — instead of waiting for
     * the month-end close. Idempotent with that close: a row either run posts first is
     * not posted again. Finance roles only, like the close itself.
     */
    @PostMapping("/leases/{id}/recognition/run")
    @PreAuthorize(FINANCE_ROLES)
    public ResponseEntity<RecognitionService.EndedLeaseRun> runForEndedLease(@PathVariable UUID id) {
        requireTenantSelected();
        leaseService.requireReadableLease(id);
        return ResponseEntity.ok(recognition.runForEndedLease(id, LocalDate.now(clock)));
    }

    @GetMapping("/leases/{id}/recognition")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<List<RecognitionEntryDTO>> schedule(@PathVariable UUID id) {
        leaseService.requireReadableLease(id);
        return ResponseEntity.ok(recognition.scheduleFor(id));
    }

    /**
     * A close needs an organisation to close.
     *
     * <p>{@code ApiSecurityFilter} authorises a SUPER_ADMIN unconditionally but only
     * populates {@code TenantContextHolder} {@code if (requestedTenantId != null)},
     * so a platform admin who has not picked an organisation in the switcher reaches
     * these two endpoints with an empty context. That is fail-<em>safe</em> — there
     * is no ambient tenant to post into, and the Hibernate filter stays off over a
     * query that carries its tenant id explicitly — but it reached
     * {@code RecognitionService.requireTenant()} and came back as an opaque 500 on a
     * finance endpoint. The service's refusal stays exactly as loud as it was; this
     * is the boundary saying the same thing in a sentence the caller can act on.</p>
     *
     * <p>Only these two. The lease schedule takes an id, which already resolves to
     * exactly one organisation, and a tenant-less SUPER_ADMIN reading it is the same
     * platform-wide read {@code LeaseController} already allows.</p>
     *
     * <p>The wording and the exception follow {@code PromotionAdminController.requireTenant()},
     * which is the same guard for the same reason.</p>
     */
    private void requireTenantSelected() {
        if (TenantContextHolder.getTenantId() == null) {
            throw new BusinessRuleViolationException(NO_TENANT);
        }
    }

    /**
     * {@code to}, defaulted to today and refused if it is later than today.
     *
     * <p>Income is recognised for periods that have <em>ended</em>. Letting a close
     * run to a future date would post a {@code CIL} dated ahead of itself for a
     * month the tenancy has not yet been lived through, and the next real run would
     * find nothing left to do — the error would surface a month later as a gap, not
     * as a refusal. {@link RecognitionService#runTo} does not clamp; this is the
     * boundary that says no.</p>
     */
    private LocalDate notInTheFuture(LocalDate to) {
        LocalDate today = LocalDate.now(clock);
        if (to == null) {
            return today;
        }
        if (to.isAfter(today)) {
            throw new BusinessRuleViolationException(FUTURE_PERIOD);
        }
        return to;
    }
}
