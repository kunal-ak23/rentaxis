package com.datagami.rentaxis.core.service.importpreview;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review of #528 (M3): the fingerprint is the plan's structure, never its wording. A
 * warning that reads differently tomorrow ("ended 3 days ago") must not make a preview
 * stale; a different action, target, state or difference must.
 */
class ImportPlanFingerprintTest {

    private static final byte[] FILE = { 1, 2, 3 };

    private static ImportPlan.Preview plan(String reason, String warning, ImportPlan.Action action, String state,
                                           String stored) {
        ImportPlan p = new ImportPlan();
        p.add("Units", 2, ImportPlan.Kind.UNIT, "Tower / A-101", action, reason,
                List.of(new ImportPlan.Difference("ExpectedRent", "25,000.00", stored)), "unit-1", state);
        return p.finish(List.of(), List.of(new ImportErrorDTO("Units", 2, "EndDate", warning)));
    }

    private static String fp(ImportPlan.Preview p) {
        return ImportPlan.fingerprint(FILE, p);
    }

    @Test
    void theWordingOfReasonsAndWarningsDoesNotChangeIt() {
        String today = fp(plan("Uses existing unit A-101", "Ended 3 days ago", ImportPlan.Action.REUSE, "s", "21,000.00"));
        String tomorrow = fp(plan("Uses the existing unit A-101", "Ended 4 days ago", ImportPlan.Action.REUSE, "s", "21,000.00"));
        assertThat(tomorrow).isEqualTo(today);
    }

    @Test
    void anActionAStateOrADifferenceDoes() {
        String base = fp(plan("r", "w", ImportPlan.Action.REUSE, "attached=null", "21,000.00"));
        assertThat(fp(plan("r", "w", ImportPlan.Action.SKIP, "attached=null", "21,000.00"))).isNotEqualTo(base);
        assertThat(fp(plan("r", "w", ImportPlan.Action.REUSE, "attached=x", "21,000.00"))).isNotEqualTo(base);
        assertThat(fp(plan("r", "w", ImportPlan.Action.REUSE, "attached=null", "22,000.00"))).isNotEqualTo(base);
    }

    /**
     * #555 review, minor 2: a partial Approve is offered only when it would write
     * something on a row that is not left out.
     */
    @Test
    void aPartialApproveWritesSomethingOrIsNotOffered() {
        ImportPlan.Row skip = row("Units", 2, ImportPlan.Kind.UNIT, ImportPlan.Action.SKIP, List.of());
        ImportPlan.Row reuse = row("Properties", 2, ImportPlan.Kind.PROPERTY, ImportPlan.Action.REUSE,
                List.of(new ImportPlan.Difference("Address", "a", "b", false)));
        ImportPlan.Row filled = row("Tenants", 2, ImportPlan.Kind.RENTER, ImportPlan.Action.REUSE,
                List.of(new ImportPlan.Difference("Phone", "+971501234567", "", true)));
        ImportPlan.Row created = row("Units", 3, ImportPlan.Kind.UNIT, ImportPlan.Action.CREATE, List.of());
        ImportPlan.Row buildingOfABadRow = row("Units", 4, ImportPlan.Kind.BUILDING, ImportPlan.Action.CREATE, List.of());
        ImportPlan.Row badUnit = row("Units", 4, ImportPlan.Kind.UNIT, ImportPlan.Action.ERROR, List.of());

        assertThat(ImportPlan.writesSomething(List.of(skip, reuse, badUnit))).as("all already there").isFalse();
        assertThat(ImportPlan.writesSomething(List.of(skip, buildingOfABadRow, badUnit)))
                .as("the building of a row that is left out is not created").isFalse();
        assertThat(ImportPlan.writesSomething(List.of(skip, filled, badUnit))).as("a blank filled in").isTrue();
        assertThat(ImportPlan.writesSomething(List.of(skip, created, badUnit))).isTrue();
    }

    private static ImportPlan.Row row(String sheet, int row, ImportPlan.Kind kind, ImportPlan.Action action,
                                      List<ImportPlan.Difference> differences) {
        return new ImportPlan.Row(sheet, row, kind, "x", action, null, differences, List.of(), List.of(), null, null);
    }
}
