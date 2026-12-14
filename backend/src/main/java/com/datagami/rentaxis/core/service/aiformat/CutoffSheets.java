package com.datagami.rentaxis.core.service.aiformat;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Whether an upload looks like a previous owner's building-handover ("cut-off") workbook,
 * which belongs on the cut-over (acquisition) path rather than in the portfolio import:
 * a sheet named for the cut-off, or a header row that carries both a receivable column
 * ("Rent Receivable", "Net Receivable") and post-dated cheques ("PDC in hand"). A hint
 * for the screen only; it changes nothing the formatter does.
 */
final class CutoffSheets {

    private static final Pattern SHEET = Pattern.compile("(?i).*cut[\\s_-]*off.*");
    private static final Pattern RECEIVABLE = Pattern.compile("(?i).*receiv.*");
    private static final Pattern PDC = Pattern.compile("(?i).*\\bpdcs?\\b.*");
    static final int HEADER_ROWS = 30;

    private CutoffSheets() {
    }

    static boolean looksLikeCutoff(List<SourceTable> tables) {
        for (SourceTable t : tables) {
            if (SHEET.matcher(t.name()).matches()) return true;
            for (int r = 0; r < Math.min(HEADER_ROWS, t.rows().size()); r++) {
                boolean receivable = false, pdc = false;
                for (String v : t.rows().get(r)) {
                    if (v == null || v.isBlank() || v.length() > 60) continue;
                    String s = v.toLowerCase(Locale.ROOT);
                    receivable |= RECEIVABLE.matcher(s).matches();
                    pdc |= PDC.matcher(s).matches();
                }
                if (receivable && pdc) return true;
            }
        }
        return false;
    }
}
