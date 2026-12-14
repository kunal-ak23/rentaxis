package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.cheque.ChequeMicr;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;

import java.util.List;

/**
 * The two MICR columns of a cheque row in both import workbooks — the v1 portfolio
 * Cheques sheet (and its Leases sheet's booking-deposit cheque) and the cut-over
 * Cheques sheet (changeset 210, 7 Dec 2026 ruling): {@code RoutingNo} and
 * {@code AccountNo}, required on every cheque row of the portfolio workbook. The
 * cut-over workbook allows them blank (owner ruling 14 Dec 2026, see
 * {@link #validate(Row, SheetCells.HeaderIndex, String, int, String, String, List, List)});
 * both refuse an all-zero placeholder.
 *
 * <p>A workbook made from a template older than the columns is refused row by row,
 * with a message that says to download the new template: guessing the numbers is
 * not possible, and importing the cheques without them would post contracts the
 * interactive post refuses.</p>
 *
 * <p>Excel stores a typed number as a double: leading zeros go and anything over
 * 15 digits is rounded. The template formats both columns as text, and a cell Excel
 * holds as a number is refused in either column (review of #526): the zeros it
 * dropped cannot be told apart from a number that never had them, and the account
 * number is compared as the bank prints it. The message says to format the column
 * as Text and type the value again.</p>
 */
public final class ChequeMicrColumns {

    private ChequeMicrColumns() {
    }

    public static final String ROUTING = "RoutingNo";
    public static final String ACCOUNT = "AccountNo";

    public static String oldTemplate(String sheet, String routingHeader, String accountHeader) {
        return "This " + sheet + " sheet has no " + routingHeader + " and " + accountHeader
                + " columns, so it was made from an older template. Every cheque now needs the routing number"
                + " and account number from its MICR line. Download the new template, copy your rows into it"
                + " and fill in both columns for every cheque.";
    }

    /**
     * The routing cell as text, as the cell holds it. "" when absent or blank. A numeric
     * cell is not padded back to 9 digits: {@link #validate} refuses it before anything
     * reads it, so a guessed leading zero never reaches a cheque (review of #526).
     */
    public static String routing(Row row, SheetCells.HeaderIndex hi, String header) {
        return routing(row, hi.col(header));
    }

    /** The same, by column index (-1 = absent), for a sheet read with another header index. */
    public static String routing(Row row, int col) {
        return col < 0 ? "" : SheetCells.getCellString(row, col);
    }

    public static String account(Row row, SheetCells.HeaderIndex hi, String header) {
        return account(row, hi.col(header));
    }

    public static String account(Row row, int col) {
        return col < 0 ? "" : SheetCells.getCellString(row, col);
    }

    /**
     * Adds this cheque row's MICR problems to {@code errors}: the old-template refusal
     * when the columns are missing, else each missing, all-zero or malformed value.
     * The portfolio import's rule: both numbers are required.
     */
    public static void validate(Row row, SheetCells.HeaderIndex hi, String sheet, int rowNum,
                                String routingHeader, String accountHeader, List<ImportErrorDTO> errors) {
        validate(row, hi, sheet, rowNum, routingHeader, accountHeader, errors, null);
    }

    /**
     * The same, with a blank value allowed when {@code blankWarnings} is not null: the
     * cut-over import's rule (owner ruling 14 Dec 2026). A blank RoutingNo and/or AccountNo
     * is then not an error but one warning per row, added to {@code blankWarnings}; the
     * cheque is imported marked "routing/account missing" ({@code Cheque.micrMissingAtImport})
     * and cannot be deposited until both are filled in. A value that is given is still
     * checked: a number cell, an all-zero placeholder or a malformed value is an error.
     * Missing columns are still the old-template refusal.
     */
    public static void validate(Row row, SheetCells.HeaderIndex hi, String sheet, int rowNum,
                                String routingHeader, String accountHeader, List<ImportErrorDTO> errors,
                                List<ImportErrorDTO> blankWarnings) {
        boolean blankAllowed = blankWarnings != null;
        if (!hi.has(routingHeader) || !hi.has(accountHeader)) {
            errors.add(new ImportErrorDTO(sheet, rowNum, routingHeader, oldTemplate(sheet, routingHeader, accountHeader)));
            return;
        }
        String routing = routing(row, hi, routingHeader);
        String account = account(row, hi, accountHeader);
        // A number cell is refused first, whatever it holds: its leading zeros may be gone.
        if (isNumeric(row, hi, routingHeader)) {
            errors.add(new ImportErrorDTO(sheet, rowNum, routingHeader, numericCell(routingHeader, "routing number")));
        } else if (ChequeMicr.normalize(routing) == null) {
            if (!blankAllowed) {
                errors.add(new ImportErrorDTO(sheet, rowNum, routingHeader, routingHeader + " is required on a cheque row:"
                        + " the 9-digit bank and branch code on the cheque's MICR line"));
            }
        } else if (ChequeMicr.allZero(routing)) {
            errors.add(new ImportErrorDTO(sheet, rowNum, routingHeader, allZero(routingHeader, routing, "routing number", blankAllowed)));
        } else if (ChequeMicr.routingProblem(routing) != null) {
            errors.add(new ImportErrorDTO(sheet, rowNum, routingHeader,
                    routingHeader + " '" + routing + "' must be exactly 9 digits"));
        }
        if (isNumeric(row, hi, accountHeader) && account.length() > 15) {
            errors.add(new ImportErrorDTO(sheet, rowNum, accountHeader, accountHeader + " has more than 15 digits and"
                    + " Excel stored it as a number, which rounds the last digits. Format the column as Text and"
                    + " type the account number again"));
        } else if (isNumeric(row, hi, accountHeader)) {
            errors.add(new ImportErrorDTO(sheet, rowNum, accountHeader, numericCell(accountHeader, "account number")));
        } else if (ChequeMicr.normalize(account) == null) {
            if (!blankAllowed) {
                errors.add(new ImportErrorDTO(sheet, rowNum, accountHeader, accountHeader + " is required on a cheque row:"
                        + " the drawer's account number on the cheque's MICR line"));
            }
        } else if (ChequeMicr.allZero(account)) {
            errors.add(new ImportErrorDTO(sheet, rowNum, accountHeader, allZero(accountHeader, account, "account number", blankAllowed)));
        } else if (ChequeMicr.accountProblem(account) != null) {
            errors.add(new ImportErrorDTO(sheet, rowNum, accountHeader, accountHeader + " '" + account
                    + "' must be " + ChequeMicr.ACCOUNT_MIN + " to " + ChequeMicr.ACCOUNT_MAX + " digits"));
        }
        if (blankAllowed) {
            String w = blankWarning(blankCell(row, hi, routingHeader), blankCell(row, hi, accountHeader),
                    routingHeader, accountHeader);
            if (w != null) {
                blankWarnings.add(new ImportErrorDTO(sheet, rowNum,
                        blankCell(row, hi, routingHeader) ? routingHeader : accountHeader, w));
            }
        }
    }

    /** Blank, and not a number cell (a number cell is refused as one, whatever it holds). */
    private static boolean blankCell(Row row, SheetCells.HeaderIndex hi, String header) {
        return !isNumeric(row, hi, header) && ChequeMicr.normalize(SheetCells.getCellString(row, hi.col(header))) == null;
    }

    /**
     * The cut-over dry run's one warning for a cheque row with a blank routing and/or
     * account number, or null when neither is blank.
     */
    static String blankWarning(boolean routingBlank, boolean accountBlank, String routingHeader, String accountHeader) {
        if (!routingBlank && !accountBlank) return null;
        String which = routingBlank && accountBlank ? routingHeader + " and " + accountHeader + " are"
                : (routingBlank ? routingHeader : accountHeader) + " is";
        String what = routingBlank && accountBlank ? "routing and account numbers"
                : routingBlank ? "routing number" : "account number";
        return which + " blank. The cheque is imported marked \"routing/account missing\": the " + what
                + " from its MICR line must be filled in on the cheque's details before it is deposited.";
    }

    /** An all-zero value: a placeholder, not the number on the cheque. */
    static String allZero(String header, String value, String what, boolean blankAllowed) {
        return header + " '" + value + "' is all zeros, which is a placeholder and not a real " + what
                + ". Type the " + what + " from the cheque's MICR line"
                + (blankAllowed ? ", or leave the cell blank and fill it in on the cheque before it is deposited" : "");
    }

    /** A cell Excel holds as a number: its leading zeros may already be gone. */
    static String numericCell(String header, String what) {
        return header + " is stored as a number in Excel, which drops leading zeros. Format the " + header
                + " column as Text so leading zeros are kept, and type the " + what + " again";
    }

    private static boolean isNumeric(Row row, SheetCells.HeaderIndex hi, String header) {
        return isNumeric(row, hi.col(header));
    }

    private static boolean isNumeric(Row row, int c) {
        if (c < 0) return false;
        Cell cell = row.getCell(c);
        return cell != null && (cell.getCellType() == CellType.NUMERIC
                || (cell.getCellType() == CellType.FORMULA && cell.getCachedFormulaResultType() == CellType.NUMERIC));
    }
}
