package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import com.datagami.rentaxis.domain.entity.ParkingSpot;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Review of #528 (I1): what a cut-over workbook's Parking row may do to a bay the
 * property already has. The Units CSV rules (ruling 10 Dec 2026), shared by the
 * preview's planner and the persist phase so both say the same thing:
 *
 * <ul>
 *   <li>already attached to the row's unit, or the row names no unit: nothing to do;</li>
 *   <li>free: attached to the row's unit;</li>
 *   <li>attached to another unit, a visitor bay, inactive, or held by a booking: a row
 *       error.</li>
 * </ul>
 *
 * <p>An existing bay's level, covered flag, types and towers are never changed, and an
 * import never detaches one: every difference is listed instead ("sheet says X, bay
 * has Y: not changed"). A bay the property does not have is created from the row as
 * before.</p>
 */
public final class ExistingBayRules {

    private ExistingBayRules() {
    }

    /**
     * Why this existing bay may not be attached to the row's unit, or null when it may.
     * The caller has already answered "attached to this very unit" (nothing to do).
     */
    public static String attachProblem(ParkingSpot bay, String bayNumber, BooleanSupplier openBooking) {
        if (bay.isVisitor()) {
            return "Parking bay '" + bayNumber + "' is a visitor bay and cannot be attached to a unit";
        }
        if (bay.getAttachedUnitId() != null) {
            return "Parking bay '" + bayNumber + "' is already attached to another unit; detach it on the Parking tab first";
        }
        if (!bay.isActive()) {
            return "Parking bay '" + bayNumber + "' is inactive; reactivate it on the Parking tab first";
        }
        if (openBooking.getAsBoolean()) {
            return "Parking bay '" + bayNumber + "' has an approved or pending booking for today or later";
        }
        return null;
    }

    /**
     * Where the row and the bay disagree on the bay's own details, none of which the
     * import changes.
     *
     * @param sheetTowers the row's BuildingName ("" for all towers)
     * @param bayTowers   the bay's towers by name, joined ("" for all towers)
     */
    public static List<ImportPlan.Difference> differences(ParkingSpot bay, ParkingSheet.Row row,
                                                          String sheetTowers, String bayTowers) {
        List<ImportPlan.Difference> out = new ArrayList<>();
        String sheetLevel = row.level() == null ? "" : row.level().trim();
        String bayLevel = bay.getLevel() == null ? "" : bay.getLevel().trim();
        if (!sheetLevel.equals(bayLevel)) out.add(new ImportPlan.Difference("Level", blank(sheetLevel), blank(bayLevel)));
        if (row.covered() != bay.isCovered()) {
            out.add(new ImportPlan.Difference("Covered", yesNo(row.covered()), yesNo(bay.isCovered())));
        }
        type(out, "Handicap", row.handicap(), bay.isHandicap());
        type(out, "Visitor", row.visitor(), bay.isVisitor());
        type(out, "EvCharging", row.evCharging(), bay.isEvCharging());
        if (!sheetTowers.trim().equalsIgnoreCase(bayTowers.trim())) {
            out.add(new ImportPlan.Difference("BuildingName", towers(sheetTowers), towers(bayTowers)));
        }
        return out;
    }

    private static void type(List<ImportPlan.Difference> out, String field, Boolean sheet, boolean bay) {
        if (sheet != null && !Objects.equals(sheet, bay)) {
            out.add(new ImportPlan.Difference(field, yesNo(sheet), yesNo(bay)));
        }
    }

    private static String yesNo(boolean b) {
        return b ? "Yes" : "No";
    }

    private static String blank(String s) {
        return s.isEmpty() ? "(blank)" : s;
    }

    private static String towers(String s) {
        return s.isBlank() ? "(all towers)" : s;
    }
}
