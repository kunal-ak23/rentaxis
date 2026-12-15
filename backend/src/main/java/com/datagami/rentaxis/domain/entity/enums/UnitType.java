package com.datagami.rentaxis.domain.entity.enums;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public enum UnitType {
    STUDIO, BHK1, BHK2, BHK3, PENTHOUSE, RETAIL, OFFICE;

    /**
     * What an import's UnitType cell may say, for the error a refused one gets. Case,
     * spaces, hyphens and underscores are ignored.
     */
    public static final String ACCEPTED_SPELLINGS =
            "Studio; 1BHK (also 1 BHK, BHK1, BHK-1, 1BR, 1 Bedroom, One Bedroom);"
                    + " 2BHK and 3BHK written the same ways; Penthouse or PH; Retail or Shop; Office";

    private static final Map<String, UnitType> SPELLINGS = new HashMap<>();

    static {
        for (UnitType t : values()) SPELLINGS.put(t.name(), t);
        String[] words = {"ONE", "TWO", "THREE"};
        UnitType[] bhk = {BHK1, BHK2, BHK3};
        for (int i = 0; i < 3; i++) {
            String n = String.valueOf(i + 1);
            for (String form : new String[]{n + "BHK", "BHK" + n, n + "BR", n + "BEDROOM", words[i] + "BEDROOM"}) {
                SPELLINGS.put(form, bhk[i]);
            }
        }
        SPELLINGS.put("PH", PENTHOUSE);
        SPELLINGS.put("SHOP", RETAIL);
    }

    /**
     * The unit type a spreadsheet or CSV cell names, or null when it names none
     * (15 Dec 2026: "1BHK" was refused on 57 rows of a live import). Case, spaces,
     * hyphens and underscores are ignored, so 1BHK, 1 BHK, BHK1, BHK-1, 1BR, 1 Bedroom
     * and One Bedroom are all {@link #BHK1}; PH is {@link #PENTHOUSE} and Shop is
     * {@link #RETAIL}. The one normaliser every import uses: the validator and the
     * persist step must agree on what a cell means.
     */
    public static UnitType parseOrNull(String raw) {
        if (raw == null) return null;
        String key = raw.toUpperCase(Locale.ROOT).replaceAll("[\\s_\\-]+", "");
        if (key.isEmpty()) return null;
        return SPELLINGS.get(key);
    }

    /** "Invalid unit type: 4BHK. Accepted: …" */
    public static String invalidMessage(String raw) {
        return "Invalid unit type: " + (raw == null ? "" : raw.trim()) + ". Accepted: " + ACCEPTED_SPELLINGS;
    }
}
