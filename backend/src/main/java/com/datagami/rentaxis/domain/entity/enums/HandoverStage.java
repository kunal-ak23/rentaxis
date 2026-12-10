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
 * <p>An optional item (client meeting 2026-12-07: the third-party payment declaration, needed only
 * when someone other than the tenant pays the cheques) is either ticked or marked "Not
 * applicable"; either way it no longer holds the file.</p>
 *
 * <p>Internal bookkeeping only: nothing here is shown to a renter, and nothing here posts to
 * the journal.</p>
 */
public enum HandoverStage {

    /** The default for every posted contract that has never moved: leasing still holds the file. */
    WITH_LEASING(Team.LEASING,
            List.of("SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS", "THIRD_PARTY_DECLARATION"),
            List.of("THIRD_PARTY_DECLARATION")),
    SUBMITTED_TO_ACCOUNTS(Team.ACCOUNTS, List.of("LEDGER_CHECKED", "DOCUMENTS_COMPLETE", "CHEQUE_COUNT_MATCHES"), List.of()),
    VERIFIED_BY_ACCOUNTS(Team.ACCOUNTS, List.of("CHEQUES_SCANNED", "CHEQUES_SENT_TO_BANK"), List.of()),
    CHEQUES_SENT_TO_BANK(Team.ACCOUNTS, List.of("FILE_ARCHIVED"), List.of()),
    FILED(Team.ACCOUNTS, List.of(), List.of());

    /** Who holds the file at a stage, and so who may move it on. */
    public enum Team { LEASING, ACCOUNTS }

    private final Team team;
    private final List<String> checklist;
    private final List<String> optionalItems;

    HandoverStage(Team team, List<String> checklist, List<String> optionalItems) {
        this.team = team;
        this.checklist = checklist;
        this.optionalItems = optionalItems;
    }

    public Team team() {
        return team;
    }

    /** The items the holding team ticks before the file can move on to {@link #next()}. Empty at the last stage. */
    public List<String> checklist() {
        return checklist;
    }

    /** The checklist items that may be marked "Not applicable" instead of ticked. */
    public List<String> optionalItems() {
        return optionalItems;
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
