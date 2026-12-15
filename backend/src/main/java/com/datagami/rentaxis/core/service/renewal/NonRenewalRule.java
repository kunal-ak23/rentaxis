package com.datagami.rentaxis.core.service.renewal;

import java.time.LocalDate;

/**
 * What a "non-renewal unit" is (client request, 15 Dec 2026: the dashboard's "Non Renewal Buildings" card and the
 * building-wise, month-wise Non-renewal report). One rule, read by both.
 *
 * <p><b>The definition.</b> A unit is a non-renewal unit when a contract on it
 * <ol>
 *   <li>went on the books and was neither renewed nor terminated: status ACTIVE, NOTICE_GIVEN, ON_HOLD or EXPIRED,
 *       with no termination date;</li>
 *   <li>ends (its end date) inside the window asked for: today to three months ahead on the dashboard, the months
 *       picked on the report;</li>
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
 * A contract ending in the window with none of the three signals is not counted: nobody has said it will not be
 * renewed. A transfer to another unit is not a renewal, so a contract under notice whose renter is moving to another
 * unit still counts for the unit it leaves.</p>
 *
 * <p>{@link #WHERE} is the rule as a where clause over {@code leases l}; it binds {@code :nrFrom} and {@code :nrTo}
 * (the window, both inclusive). The caller adds the organisation ({@code l.tenant_id}) and the property scope.</p>
 */
public final class NonRenewalRule {

    /** The dashboard card's window: contracts ending within this many months from today. */
    public static final int DASHBOARD_MONTHS = 3;

    /**
     * The rule over {@code leases l}; the subqueries bind the organisation to the lease's own. Wrapped in brackets
     * with a space either side, so it follows an {@code and} safely (a text block drops the trailing space).
     */
    public static final String WHERE = " (" + """
            l.status in ('ACTIVE', 'NOTICE_GIVEN', 'ON_HOLD', 'EXPIRED')
              and l.unit_id is not null
              and l.terminated_on is null
              and l.end_date >= :nrFrom and l.end_date <= :nrTo
              and (l.not_renewing_at is not null
                   or l.status = 'NOTICE_GIVEN'
                   or l.notice_date is not null
                   or exists (select 1 from renewal_opportunities ro
                              where ro.lease_id = l.id and ro.tenant_id = l.tenant_id and ro.intent = 'MOVE_OUT'))
              and not exists (select 1 from leases s
                              where s.renewed_from_lease_id = l.id and s.tenant_id = l.tenant_id)
            """ + ") ";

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
