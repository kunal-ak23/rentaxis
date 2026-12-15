package com.datagami.rentaxis.core.service.importpreview;

import com.datagami.rentaxis.core.service.UnitRules;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AreaUnit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Ruling 10 Dec 2026: an existing unit an import names is used as it is. Where the
 * file's type, size, area unit, rent or DEWA number differ from the stored unit, the
 * unit is not changed, and the preview lists each difference as "sheet says X, unit has
 * Y: not changed". Shared by the three imports, so they compare the same way.
 *
 * <p>A blank cell states nothing and is no difference.</p>
 */
public final class UnitDifferences {

    public static final String NOT_CHANGED = "not changed";

    private UnitDifferences() {}

    /**
     * @param type      the type cell as typed (blank: not stated)
     * @param sizeSqft  the size in square feet the file comes to, or null when blank or unreadable
     * @param areaUnit  the area unit the file states, or null when its cell is blank or absent
     * @param typedSize the size as typed, for the message
     * @param rent      the expected rent, or null when blank or unreadable
     * @param dewa      the DEWA premise number, normalised, or null when blank
     */
    public static List<ImportPlan.Difference> of(Unit stored, String type, BigDecimal sizeSqft, AreaUnit areaUnit,
                                                 String typedSize, BigDecimal rent, String dewa) {
        List<ImportPlan.Difference> out = new ArrayList<>();
        if (type != null && !type.isBlank()) {
            // 15 Dec 2026: "1BHK" on the sheet is the BHK1 the unit holds, not a difference.
            com.datagami.rentaxis.domain.entity.enums.UnitType parsed =
                    com.datagami.rentaxis.domain.entity.enums.UnitType.parseOrNull(type);
            String sheet = parsed != null ? parsed.name() : type.trim().toUpperCase(Locale.ROOT).replace(" ", "_");
            String held = stored.getType() == null ? "" : stored.getType().name();
            if (!sheet.equals(held)) out.add(new ImportPlan.Difference("UnitType", sheet, orNone(held)));
        }
        if (sizeSqft != null) {
            BigDecimal held = stored.getSizeSqft();
            if (held == null || held.setScale(2, RoundingMode.HALF_UP).compareTo(sizeSqft.setScale(2, RoundingMode.HALF_UP)) != 0) {
                AreaUnit typedIn = areaUnit == null ? AreaUnit.SQFT : areaUnit;
                out.add(new ImportPlan.Difference("Size", plain(typedSize) + " " + typedIn.name(), sizeOf(stored)));
            }
        }
        if (areaUnit != null) {
            AreaUnit held = stored.getAreaUnit() == null ? AreaUnit.SQFT : stored.getAreaUnit();
            if (held != areaUnit) out.add(new ImportPlan.Difference("AreaUnit", areaUnit.name(), held.name()));
        }
        if (rent != null) {
            BigDecimal held = stored.getExpectedRent();
            if (held == null || held.compareTo(rent) != 0) {
                out.add(new ImportPlan.Difference("ExpectedRent", money(rent), held == null ? "none" : money(held)));
            }
        }
        if (dewa != null) {
            String held = UnitRules.normaliseDewa(stored.getDewaPremiseNumber());
            if (!dewa.equals(held)) out.add(new ImportPlan.Difference("DewaPremiseNo", dewa, orNone(held)));
        }
        return out;
    }

    /** "sheet says 65,000.00, unit has 60,000.00: not changed", one per difference. */
    public static String sentence(List<ImportPlan.Difference> differences) {
        List<String> parts = new ArrayList<>();
        for (ImportPlan.Difference d : differences) {
            parts.add(d.field() + ": sheet says " + d.sheetValue() + ", unit has " + d.storedValue() + ": " + NOT_CHANGED);
        }
        return String.join("; ", parts);
    }

    private static String sizeOf(Unit u) {
        if (u.getSizeSqft() == null) return "none";
        AreaUnit unit = u.getAreaUnit() == null ? AreaUnit.SQFT : u.getAreaUnit();
        return unit.fromSqft(u.getSizeSqft()).stripTrailingZeros().toPlainString() + " " + unit.name();
    }

    private static String plain(String typed) {
        try {
            return new BigDecimal(typed.trim()).stripTrailingZeros().toPlainString();
        } catch (RuntimeException e) {
            return typed == null ? "" : typed.trim();
        }
    }

    private static String money(BigDecimal v) {
        return String.format(Locale.ROOT, "%,.2f", v);
    }

    private static String orNone(String s) {
        return s == null || s.isBlank() ? "none" : s;
    }
}
