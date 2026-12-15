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
        // #555 review, minor 5: the dotted form the parser reads is warned about too.
        assertThat(SheetCells.ambiguousDateWarningOrNull("3.4.2026")).startsWith("3.4.2026 read as 3 April 2026");
        assertThat(SheetCells.parseDateOrNull("3.4.2026")).isEqualTo(LocalDate.of(2026, 4, 3));
    }

    @ParameterizedTest
    @ValueSource(strings = {"13/4/2026", "4/13/2026", "4/4/2026", "03/04/2026", "03-04-2026", "2026-04-03",
            "03/04/26", "31/2/2026", "03.04.2026", "13.4.2026", "", "garbage"})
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

    // ------------------------------------------------------------------
    // 15 Dec 2026: a client's AI-formatted workbooks were refused for dates in
    // year/month/day and other unambiguous orders.

    private static final LocalDate JAN_15 = LocalDate.of(2026, 1, 15);

    @ParameterizedTest
    @ValueSource(strings = {
            // year first, any of the three separators, padded or not
            "2026/01/15", "2026.01.15", "2026-01-15", "2026/1/15", "2026.1.15", "2026-1-15",
            // day first with dots
            "15.01.2026", "15.1.2026",
            // English month names, short and full, any case
            "15-Jan-2026", "15 Jan 2026", "Jan 15, 2026", "January 15, 2026", "15 January 2026",
            "15-JAN-2026", "15-january-2026", "jan 15 2026", "JANUARY 15, 2026", "15 Jan. 2026", "Jan. 15, 2026",
            // an ISO date-time pasted as text
            "2026-01-15 00:00:00", "2026-01-15T10:30", "2026-01-15 00:00:00.000",
            // an Excel date serial: a date column that lost its format, a formula's result, a date-time
            "46037", "46037.0", "46037.75"})
    void unambiguousFormsAreRead(String raw) {
        assertThat(SheetCells.parseDateOrNull(raw)).as(raw).isEqualTo(JAN_15);
    }

    @Test
    void monthNamesCoverEveryMonthShortAndFull() {
        String[] full = {"January", "February", "March", "April", "May", "June", "July", "August", "September",
                "October", "November", "December"};
        for (int m = 1; m <= 12; m++) {
            LocalDate first = LocalDate.of(2026, m, 1);
            assertThat(SheetCells.parseDateOrNull("1 " + full[m - 1] + " 2026")).as(full[m - 1]).isEqualTo(first);
            assertThat(SheetCells.parseDateOrNull("1-" + full[m - 1].substring(0, 3) + "-2026")).isEqualTo(first);
            assertThat(SheetCells.parseDateOrNull(full[m - 1] + " 1, 2026")).isEqualTo(first);
        }
        assertThat(SheetCells.parseDateOrNull("1 Sept 2026")).isEqualTo(LocalDate.of(2026, 9, 1));
    }

    @Test
    void anExcelDateCellAndANumberStoredDateReadTheSame() throws Exception {
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            org.apache.poi.ss.usermodel.Row row = wb.createSheet("S").createRow(0);
            org.apache.poi.ss.usermodel.CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.getCreationHelper().createDataFormat().getFormat("dd-mmm-yyyy"));
            org.apache.poi.ss.usermodel.Cell dated = row.createCell(0);
            dated.setCellValue(JAN_15);
            dated.setCellStyle(dateStyle);
            row.createCell(1).setCellValue(46037d); // the same date with its format lost
            row.createCell(2).setCellFormula("DATE(2026,1,15)");
            wb.getCreationHelper().createFormulaEvaluator().evaluateAll();
            assertThat(SheetCells.getCellString(row, 0)).isEqualTo("2026-01-15");
            assertThat(SheetCells.getCellString(row, 1)).isEqualTo("46037");
            assertThat(SheetCells.getCellString(row, 2)).isEqualTo("46037.0");
            for (int c = 0; c <= 2; c++) {
                assertThat(SheetCells.parseDateOrNull(SheetCells.getCellString(row, c))).as("col " + c).isEqualTo(JAN_15);
            }
        }
    }

    /** A number is a date only as a five-digit serial inside the window: never a year, a day count or an amount. */
    @ParameterizedTest
    @ValueSource(strings = {"2026", "12", "0", "1", "365", "1234", "20000", "80000", "99999", "123456", "250000",
            "-46037", "46037abc", "4603.7", "46,037", "1E5"})
    void otherNumbersAreNotDates(String raw) {
        assertThat(SheetCells.parseDateOrNull(raw)).as(raw).isNull();
    }

    @Test
    void theSerialWindowEdgesAreDates() {
        assertThat(SheetCells.parseDateOrNull("20001")).isEqualTo(LocalDate.of(1954, 10, 4));
        assertThat(SheetCells.parseDateOrNull("79999")).isEqualTo(LocalDate.of(2119, 1, 10));
        assertThat(SheetCells.parseDateOrNull("46296")).isEqualTo(LocalDate.of(2026, 10, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026/02/30", "2026.02.30", "2026/2/29", "2026-2-30", "2026/13/01", "2026/00/10",
            "30.02.2026", "31.04.2026", "30-Feb-2026", "Feb 30, 2026", "31 April 2026", "29 February 2027",
            "2026-02-30 00:00:00"})
    void impossibleDatesInTheNewFormsAreRefused(String raw) {
        assertThat(SheetCells.parseDateOrNull(raw)).as(raw).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"hello", "TBC", "N/A", "Janx 15, 2026", "15 Foo 2026", "15 Ja 2026", "Jan 2026",
            "January 2026", "15 January", "15th January 2026", "15-Jan-26", "2026/01", "15/01", "2026/15/01",
            "01/15/2026", "2026/01/15/01", "15..01.2026", "01.02.26", "15 - Jan - 2026x", "Jan 15 2026 extra",
            "2026 Jan 15"})
    void junkAndMonthFirstAreStillRefused(String raw) {
        assertThat(SheetCells.parseDateOrNull(raw)).as(raw).isNull();
    }

    /** Ambiguous numbers stay day-first and keep their warning; the new forms are never ambiguous. */
    @Test
    void dayFirstStaysTheReadingOfAnAmbiguousDate() {
        assertThat(SheetCells.parseDateOrNull("03/04/2026")).isEqualTo(LocalDate.of(2026, 4, 3));
        assertThat(SheetCells.parseDateOrNull("03-04-2026")).isEqualTo(LocalDate.of(2026, 4, 3));
        assertThat(SheetCells.parseDateOrNull("03.04.2026")).isEqualTo(LocalDate.of(2026, 4, 3));
        assertThat(SheetCells.parseDateOrNull("2026/03/04")).as("year first is y/m/d").isEqualTo(LocalDate.of(2026, 3, 4));
        assertThat(SheetCells.ambiguousDateWarningOrNull("3/4/2026")).startsWith("3/4/2026 read as 3 April 2026");
        for (String raw : new String[]{"2026/3/4", "2026.3.4", "2026-3-4", "3 Apr 2026", "Apr 3, 2026", "46115"}) {
            assertThat(SheetCells.ambiguousDateWarningOrNull(raw)).as(raw).isNull();
        }
    }

    @Test
    void theHelpListsTheNewForms() {
        assertThat(SheetCells.DATE_FORMATS_HELP).contains("YYYY/MM/DD").contains("YYYY.MM.DD")
                .contains("15-Jan-2026").contains("Jan 15, 2026").contains("15 January 2026")
                .contains("Excel date");
    }
}
