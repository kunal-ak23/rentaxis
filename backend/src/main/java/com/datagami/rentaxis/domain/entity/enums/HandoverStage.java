package com.datagami.rentaxis.domain.entity.enums;

import java.util.List;

/**
 * Where a posted contract's paper file is on its way from leasing to accounts (client meeting
 * 2026-11-27, item B1 "Leasing-to-accounts handover"). The stages run in declaration order; a
 * file moves forward one stage at a time, or back one stage with a note.
 *
 * <p>Each stage names the team that holds the file and the checklist that team ticks before
 * the file can leave it. The checklist items are fixed keys (their labels live in the web's
 * i18n, {@code ContractHandover.checklist.*}), not configuration.</p>
 *
 * <p>Internal bookkeeping only: nothing here is shown to a renter, and nothing here posts to
 * the journal.</p>
 */
public enum HandoverStage {

    /** The default for every posted contract that has never moved: leasing still holds the file. */
    WITH_LEASING(Team.LEASING, List.of("SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS")),
    SUBMITTED_TO_ACCOUNTS(Team.ACCOUNTS, List.of("LEDGER_CHECKED", "DOCUMENTS_COMPLETE", "CHEQUE_COUNT_MATCHES")),
    VERIFIED_BY_ACCOUNTS(Team.ACCOUNTS, List.of("CHEQUES_SCANNED", "CHEQUES_SENT_TO_BANK")),
    CHEQUES_SENT_TO_BANK(Team.ACCOUNTS, List.of("FILE_ARCHIVED")),
    FILED(Team.ACCOUNTS, List.of());

    /** Who holds the file at a stage, and so who may move it on. */
    public enum Team { LEASING, ACCOUNTS }

    private final Team team;
    private final List<String> checklist;

    HandoverStage(Team team, List<String> checklist) {
        this.team = team;
        this.checklist = checklist;
    }

    public Team team() {
        return team;
    }

    /** The items the holding team ticks before the file can move on to {@link #next()}. Empty at the last stage. */
    public List<String> checklist() {
        return checklist;
    }

    /** The stage after this one, or {@code null} at {@link #FILED}. */
    public HandoverStage next() {
        HandoverStage[] all = values();
        return ordinal() + 1 < all.length ? all[ordinal() + 1] : null;
    }

    /** The stage before this one, or {@code null} at {@link #WITH_LEASING}. */
    public HandoverStage previous() {
        return ordinal() > 0 ? values()[ordinal() - 1] : null;
    }
}
