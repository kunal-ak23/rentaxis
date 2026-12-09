package com.datagami.rentaxis.core.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Break-it R3 data3 F3: the cut-over and portfolio importers read dates through
 * {@link SheetCells#parseDateOrNull}. The day-first patterns resolved SMART, so a
 * typo like 31/11/2026 became 2026-11-30 and a lease was posted on a date nobody
 * typed. Every form must now resolve STRICT, like ISO already did.
 */
class SheetCellsDateTest {

    @ParameterizedTest
    @ValueSource(strings = {"31/11/2026", "31-11-2026", "31/02/2026", "30/02/2026", "29/02/2026", "29-02-2027",
            "2026-02-30", "2027-02-29", "2026-13-01", "00/01/2026", "32/01/2026"})
    void impossibleCalendarDatesAreNotDatesInAnyForm(String raw) {
        assertThat(SheetCells.parseDateOrNull(raw)).as(raw).isNull();
    }

    @Test
    void realDatesStillParseInEveryAcceptedForm() {
        assertThat(SheetCells.parseDateOrNull("30/11/2026")).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(SheetCells.parseDateOrNull("28-02-2026")).isEqualTo(LocalDate.of(2026, 2, 28));
        assertThat(SheetCells.parseDateOrNull(" 2026-09-01 ")).isEqualTo(LocalDate.of(2026, 9, 1));
        // 2028 is a leap year: 29 February exists.
        assertThat(SheetCells.parseDateOrNull("29/02/2028")).isEqualTo(LocalDate.of(2028, 2, 29));
        assertThat(SheetCells.parseDateOrNull("29-02-2028")).isEqualTo(LocalDate.of(2028, 2, 29));
        assertThat(SheetCells.parseDateOrNull("2028-02-29")).isEqualTo(LocalDate.of(2028, 2, 29));
    }

    @Test
    void blankAndGarbageAreNull() {
        assertThat(SheetCells.parseDateOrNull(null)).isNull();
        assertThat(SheetCells.parseDateOrNull("  ")).isNull();
        assertThat(SheetCells.parseDateOrNull("11/31/2026")).isNull();
        assertThat(SheetCells.parseDateOrNull("46296")).isNull();
    }

    /** 7 Dec 2026 meeting: what a person types in Excel — no leading zeros, a two-digit year. */
    @Test
    void unpaddedDayAndMonthAndTwoDigitYearsAreDayFirstDates() {
        assertThat(SheetCells.parseDateOrNull("1/2/2026")).isEqualTo(LocalDate.of(2026, 2, 1));
        assertThat(SheetCells.parseDateOrNull("1-2-2026")).isEqualTo(LocalDate.of(2026, 2, 1));
        assertThat(SheetCells.parseDateOrNull("15/3/2026")).isEqualTo(LocalDate.of(2026, 3, 15));
        assertThat(SheetCells.parseDateOrNull("5/11/2026")).isEqualTo(LocalDate.of(2026, 11, 5));
        assertThat(SheetCells.parseDateOrNull("01/02/26")).isEqualTo(LocalDate.of(2026, 2, 1));
        assertThat(SheetCells.parseDateOrNull("31-12-26")).isEqualTo(LocalDate.of(2026, 12, 31));
        assertThat(SheetCells.parseDateOrNull("29/02/28")).isEqualTo(LocalDate.of(2028, 2, 29));
    }

    /** Still strict, and month-first is still refused wherever it cannot be day-first. */
    @ParameterizedTest
    @ValueSource(strings = {"12/31/2026", "2/30/2026", "31/2/26", "29/2/27", "1/13/2026", "12/31/26",
            "1/2/202", "1/2/2", "001/02/2026", "1//2026", "1/2/-26",
            // PR #524 review: a two-digit year only as dd/MM/yy.
            "1/2/26", "01/2/26", "1/02/26", "1-2-26"})
    void unpaddedAndShortYearFormsStayStrict(String raw) {
        assertThat(SheetCells.parseDateOrNull(raw)).as(raw).isNull();
    }

    /** PR #524 review: an unpadded date that reads differently month-first gets a warning, and is still read day-first. */
    @Test
    void anUnpaddedDateThatCouldBeMonthFirstIsWarnedAbout() {
        assertThat(SheetCells.ambiguousDateWarningOrNull("3/4/2026"))
                .isEqualTo("3/4/2026 read as 3 April 2026 (day/month). Check it is not a US-style month/day date.");
        assertThat(SheetCells.ambiguousDateWarningOrNull(" 3-04-2026 ")).startsWith("3-04-2026 read as 3 April 2026");
        assertThat(SheetCells.ambiguousDateWarningOrNull("12/1/2027")).startsWith("12/1/2027 read as 12 January 2027");
        assertThat(SheetCells.parseDateOrNull("3/4/2026")).isEqualTo(LocalDate.of(2026, 4, 3));
    }

    @ParameterizedTest
    @ValueSource(strings = {"13/4/2026", "4/13/2026", "4/4/2026", "03/04/2026", "03-04-2026", "2026-04-03",
            "03/04/26", "31/2/2026", "", "garbage"})
    void unambiguousPaddedOrUnreadableDatesAreNotWarnedAbout(String raw) {
        assertThat(SheetCells.ambiguousDateWarningOrNull(raw)).as(raw).isNull();
    }

    @Test
    void theWarningIsAddedForTheRowAndField() {
        java.util.List<com.datagami.rentaxis.api.dto.ImportErrorDTO> warnings = new java.util.ArrayList<>();
        SheetCells.warnIfAmbiguousDate("5/6/2026", "Leases", 3, "StartDate", warnings);
        SheetCells.warnIfAmbiguousDate("25/6/2026", "Leases", 3, "EndDate", warnings);
        assertThat(warnings).singleElement().satisfies(w -> {
            assertThat(w.getSheet()).isEqualTo("Leases");
            assertThat(w.getRow()).isEqualTo(3);
            assertThat(w.getField()).isEqualTo("StartDate");
            assertThat(w.getMessage()).isEqualTo(
                    "StartDate: 5/6/2026 read as 5 June 2026 (day/month). Check it is not a US-style month/day date.");
        });
    }

    @Test
    void theHelpSaysATwoDigitYearIs20YY() {
        assertThat(SheetCells.DATE_FORMATS_HELP).contains("DD/MM/YY").contains("20YY");
    }
}
