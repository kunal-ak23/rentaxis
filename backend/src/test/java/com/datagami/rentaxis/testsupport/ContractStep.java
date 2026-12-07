package com.datagami.rentaxis.testsupport;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * Stands in for <em>Generate contract</em> on a test's hand-drafted lease, just before
 * it is posted (owner, 7 Dec 2026): Draft → Generate contract → Pending Signature →
 * Post. {@code LeasePostingService} refuses to post a hand-drafted DRAFT
 * ({@code lease.contractNotGenerated}); rendering a real contract PDF for every lease
 * the suite posts would cost seconds each and tests nothing those tests are about.
 *
 * <p>Only the status moves — no document, no version bump — and only for a lease the
 * post would refuse: a renewal or transfer successor keeps posting from DRAFT, as it
 * does in the application, so its tests keep exercising that path.</p>
 *
 * <p>A plain JDBC update through the context's {@code JdbcTemplate}, which joins the
 * caller's transaction when there is one. {@link AbstractPostgresIT} hands it over
 * when a test instance is wired (the suite runs one class at a time).</p>
 */
public final class ContractStep {

    private static volatile JdbcTemplate jdbc;

    private ContractStep() {
    }

    static void use(JdbcTemplate template) {
        jdbc = template;
    }

    /** The lease's contract "generated": DRAFT → PENDING_SIGNATURE for a hand-drafted lease. Returns the id. */
    public static UUID generated(UUID leaseId) {
        if (jdbc == null) {
            throw new IllegalStateException("ContractStep needs a test extending AbstractPostgresIT");
        }
        jdbc.update("""
                update leases set status = 'PENDING_SIGNATURE'
                 where id = ? and status = 'DRAFT'
                   and renewed_from_lease_id is null and transferred_from_lease_id is null""", leaseId);
        return leaseId;
    }
}
