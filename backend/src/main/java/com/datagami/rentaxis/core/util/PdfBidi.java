package com.datagami.rentaxis.core.util;

/**
 * Left-to-right values on an Arabic PDF page (openhtmltopdf + ICU bidi).
 *
 * <p>The shared sanitiser ({@link PdfText}) strips bidi control characters, and openhtmltopdf starts a bidi
 * paragraph only at a block (a {@code div}, a table cell), never at an inline element: {@code <bdi>},
 * {@code <span dir="ltr">} and {@code unicode-bidi} on a span change nothing. On an Arabic page every cell is a
 * right-to-left paragraph, so a Latin value that starts or ends with punctuation prints it on the wrong side,
 * mirrored ("Rent (Feb)" as "(Rent (Feb"). A value with no right-to-left letter is therefore written as its own
 * left-to-right block, {@link #cell}; a value that holds Arabic stays in the page's direction, where a code before an
 * Arabic name ("A-02-02-001 — البنك") and a bracketed TRN after one already read right to left. A date is kept on
 * one line ({@link #nowrap}): "05/03/2026" may otherwise break after a slash in a narrow column.</p>
 */
public final class PdfBidi {

    /** The classes {@link #cell} and {@link #nowrap} write; add it to the page's stylesheet. */
    public static final String CSS = ".bidi-ltr { direction: ltr; } .nw { white-space: nowrap; }";

    private PdfBidi() {
    }

    /** True when {@code s} holds a right-to-left letter (Arabic, Hebrew…). */
    public static boolean hasRtl(String s) {
        if (s == null) return false;
        return s.codePoints().anyMatch(cp -> {
            byte d = Character.getDirectionality(cp);
            return d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC;
        });
    }

    /**
     * The markup of a value that fills its cell: {@code html} (already escaped) in a left-to-right block on an
     * Arabic page when {@code text} has no right-to-left letter, otherwise {@code html} as it is.
     */
    public static String cell(String html, String text, boolean rtlPage) {
        if (!rtlPage || text == null || text.isBlank() || hasRtl(text)) return html == null ? "" : html;
        return "<div class=\"bidi-ltr\">" + html + "</div>";
    }

    /** {@code html} kept on one line. */
    public static String nowrap(String html) {
        return "<span class=\"nw\">" + html + "</span>";
    }
}
