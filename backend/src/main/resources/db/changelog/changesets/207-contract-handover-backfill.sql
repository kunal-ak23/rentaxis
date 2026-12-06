-- Changeset 207 (PR #514, ruling 2026-12-06): every contract already posted when contract-file
-- tracking goes live is FILED, with one history entry that names no person. Contracts posted
-- after the deploy have no row and start WITH_LEASING, as the service reads a missing row.
--
-- "Posted" is any status but DRAFT and PENDING_SIGNATURE: active, expired, terminated, closed,
-- renewed, and PACT-migrated contracts whose posted_at is null alike.
--
-- Idempotent: a lease that already has a row is skipped, and the history entry is written only
-- for the rows this statement inserts (the CTE's RETURNING), never for a file someone moved.
-- The panel renders the entry from system_note's key, in the reader's language; note stays null.
--
-- ContractHandoverIT runs this file as it is, so the test and the deploy run the same SQL.
WITH backfilled AS (
    INSERT INTO contract_handovers (id, tenant_id, lease_id, stage, version, created_at, updated_at)
    SELECT gen_random_uuid(), l.tenant_id, l.id, 'FILED', 0, now(), now()
      FROM leases l
     WHERE l.status NOT IN ('DRAFT', 'PENDING_SIGNATURE')
       AND NOT EXISTS (SELECT 1 FROM contract_handovers h WHERE h.lease_id = l.id)
    RETURNING tenant_id, lease_id, created_at
)
INSERT INTO contract_handover_events (id, tenant_id, lease_id, from_stage, to_stage, action, note,
                                      checked_items, moved_by, moved_by_name, moved_at, system_note)
SELECT gen_random_uuid(), b.tenant_id, b.lease_id, 'WITH_LEASING', 'FILED', 'ADVANCE', NULL,
       '[]'::jsonb, NULL, NULL, b.created_at, 'FILED_BEFORE_TRACKING'
  FROM backfilled b;
