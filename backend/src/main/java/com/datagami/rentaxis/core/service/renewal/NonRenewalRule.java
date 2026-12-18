package com.datagami.rentaxis.core.service.renewal;

import java.time.LocalDate;

/**
 * What a "non-renewal unit" is (client request, 15 Dec 2026: the dashboard's "Non Renewal Buildings" card and the
 * building-wise, month-wise Non-renewal report). One rule, read by both.
 *
 * <p><b>The definition.</b> A unit is a non-renewal unit when a contract on it
 * <ol>
 *   <li>went on the books and was not terminated early: status ACTIVE, NOTICE_GIVEN, ON_HOLD (a holdover) or
 *       EXPIRED, with no termination date; the report also takes CLOSED (an expiry settled and closed), so a past
 *       month lists the contracts that ran out in it whether or not they have been closed since;</li>
 *   <li>leaves inside the window asked for, where the day it leaves ({@link #LEAVES}) is, under notice, the
 *       earlier of the intended move-out date (when on file) and the end date, and its end date otherwise. The
 *       window is today to three months ahead on the dashboard, the months picked on the report (past months
 *       allowed);</li>
 *   <li>carries an explicit signal that it will not be renewed, any one of:
 *     <ul>
 *       <li>the staff "Not renewing" mark ({@code leases.not_renewing_at}, changeset 174);</li>
 *       <li>a notice to vacate, from the renter or the landlord (status NOTICE_GIVEN, or a notice date on file,
 *           changeset 94);</li>
 *       <li>the renter's answer "Move out" to the renewal prompt ({@code renewal_opportunities.intent});</li>
 *     </ul></li>
 *   <li>and no renewal has been drafted or posted from it: no contract names it as {@code renewed_from_lease_id}
 *       (the same test {@code RenewalMarkService} applies before it lets a contract be marked).</li>
 * </ol>
 * On the dashboard a <b>holdover</b> (ON_HOLD, its end date already past) with a signal is counted too, whenever it
 * ended: the renter is still in the unit and has said they will not renew. Its remark is "Holdover". An EXPIRED
 * contract counts on the dashboard only when its end date is today or later (the window), and a CLOSED one never.
 * A contract ending in the window with none of the three signals is not counted: nobody has said it will not be
 * renewed. A transfer to another unit is not a renewal, so a contract under notice whose renter is moving to another
 * unit still counts for the unit it leaves.</p>
 *
 * <p>{@link #DASHBOARD} and {@link #REPORT} are the rule as where clauses over {@code leases l}; both bind
 * {@code :nrFrom} and {@code :nrTo} (the window, both inclusive). The caller adds the organisation
 * ({@code l.tenant_id}) and the property scope.</p>
 */
public final class NonRenewalRule {

    /** The dashboard card's window: contracts ending within this many months from today. */
    public static final int DASHBOARD_MONTHS = 3;

    /**
     * The day the contract leaves: under notice, the earlier of the intended move-out date and the end date (a
     * move-out given as after the end cannot carry the contract past it, out of the window); else the end date.
     * {@code least} ignores a null, so a notice with no move-out date on file leaves on the end date.
     */
    public static final String LEAVES =
            "(case when l.status = 'NOTICE_GIVEN' then least(l.intended_move_out_date, l.end_date)"
                    + " else l.end_date end)";

    /** A holdover: ON_HOLD with its end date before the window's first day. */
    public static final String HOLDOVER = "(l.status = 'ON_HOLD' and l.end_date < :nrFrom)";

    /**
     * The explicit signal alone, as a bracketed condition over {@code leases l}: the "Not renewing" mark, a notice to
     * vacate, or the renter's "Move out" answer. Home's renewals figures (Dec 2026) read it to tell a contract marked
     * not renewing from one still pending.
     */
    public static final String SIGNAL = """
            (l.not_renewing_at is not null
                   or l.status = 'NOTICE_GIVEN'
                   or l.notice_date is not null
                   or exists (select 1 from renewal_opportunities ro
                              where ro.lease_id = l.id and ro.tenant_id = l.tenant_id and ro.intent = 'MOVE_OUT'))""";

    private static final String SIGNAL_AND_NO_RENEWAL = """
              and l.unit_id is not null
              and l.terminated_on is null
              and """ + SIGNAL + """

              and not exists (select 1 from leases s
                              where s.renewed_from_lease_id = l.id and s.tenant_id = l.tenant_id)
            """;

    /**
     * The dashboard's rule: leaving in the window, or a holdover. Wrapped in brackets with a space either side, so it
     * follows an {@code and} safely (a text block drops the trailing space).
     */
    public static final String DASHBOARD = " (l.status in ('ACTIVE', 'NOTICE_GIVEN', 'ON_HOLD', 'EXPIRED')"
            + " and ((" + LEAVES + " >= :nrFrom and " + LEAVES + " <= :nrTo) or " + HOLDOVER + ")\n"
            + SIGNAL_AND_NO_RENEWAL + ") ";

    /** The report's rule: leaving in the months picked, past months included, closed expiries included. */
    public static final String REPORT = " (l.status in ('ACTIVE', 'NOTICE_GIVEN', 'ON_HOLD', 'EXPIRED', 'CLOSED')"
            + " and " + LEAVES + " >= :nrFrom and " + LEAVES + " <= :nrTo\n"
            + SIGNAL_AND_NO_RENEWAL + ") ";

    private NonRenewalRule() {
    }

    /**
     * {@code end} in whole months from {@code today}, rounded up, at least 1: the "N" of "Expiring in next N months".
     * A contract ending on today's day of the month three months on is "next 3 months"; one day later, "next 4".
     */
    public static int monthsAhead(LocalDate today, LocalDate end) {
        if (end == null || !end.isAfter(today)) {
            return 1;
        }
        int n = 1;
        while (today.plusMonths(n).isBefore(end)) {
            n++;
        }
        return n;
    }
}
