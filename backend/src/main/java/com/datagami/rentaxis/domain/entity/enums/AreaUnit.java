package com.datagami.rentaxis.domain.entity.enums;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/**
 * The unit a unit's size was entered in (changeset 209, 7 Dec 2026 ruling: "give a
 * dropdown in UI and a column for unit selection in Excel").
 *
 * <p><b>Storage.</b> {@code units.size_sqft} stays the one canonical figure, always in
 * square feet: the contract PDF's area in square metres, the approval sheets' "Area (Sq
 * Ft)", the lease checklist, the mobile API and every report read it as square feet, and
 * every one of them stays right. A size entered in square metres is converted on the way
 * in ({@link #toSqft}); {@code units.area_unit} only remembers which unit the person used,
 * so the size is shown back to them in it ({@link #fromSqft}).</p>
 */
public enum AreaUnit {
    SQFT,
    SQM;

    /** Square feet in one square metre (1 m = 3.28084 ft), as {@code ContractGenerationService} uses it. */
    public static final BigDecimal SQFT_PER_SQM = new BigDecimal("10.7639");

    /** The size in square feet, to the 0.01 that {@code size_sqft} holds; null stays null. */
    public BigDecimal toSqft(BigDecimal size) {
        if (size == null) return null;
        return this == SQM ? size.multiply(SQFT_PER_SQM).setScale(2, RoundingMode.HALF_UP) : size;
    }

    /** A stored square-feet size in this unit, to 0.01; null stays null. */
    public BigDecimal fromSqft(BigDecimal sqft) {
        if (sqft == null) return null;
        return this == SQM ? sqft.divide(SQFT_PER_SQM, 2, RoundingMode.HALF_UP) : sqft;
    }

    /**
     * A spreadsheet cell as an area unit: blank is {@link #SQFT} (every workbook before
     * changeset 209 meant square feet); "SQFT", "sq ft", "sq. ft.", "ft2", "SQM", "sq m",
     * "m2", "m²" in any case. Null when it is none of them.
     */
    public static AreaUnit parseOrNull(String raw) {
        if (raw == null || raw.isBlank()) return SQFT;
        String v = raw.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s._-]", "").replace('²', '2');
        return switch (v) {
            case "SQFT", "SQFEET", "FT2", "SFT", "SQUAREFEET", "SQUAREFOOT" -> SQFT;
            case "SQM", "SQMETRE", "SQMETER", "M2", "SQMT", "SQUAREMETRE", "SQUAREMETER", "SQUAREMETRES", "SQUAREMETERS" -> SQM;
            default -> null;
        };
    }
}
