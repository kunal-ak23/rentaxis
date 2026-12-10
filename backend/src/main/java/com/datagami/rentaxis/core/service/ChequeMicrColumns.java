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
 * {@code AccountNo}, required on every cheque row.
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
     * when the columns are missing, else each missing or malformed value.
     */
    public static void validate(Row row, SheetCells.HeaderIndex hi, String sheet, int rowNum,
                                String routingHeader, String accountHeader, List<ImportErrorDTO> errors) {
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
            errors.add(new ImportErrorDTO(sheet, rowNum, routingHeader, routingHeader + " is required on a cheque row:"
                    + " the 9-digit bank and branch code on the cheque's MICR line"));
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
            errors.add(new ImportErrorDTO(sheet, rowNum, accountHeader, accountHeader + " is required on a cheque row:"
                    + " the drawer's account number on the cheque's MICR line"));
        } else if (ChequeMicr.accountProblem(account) != null) {
            errors.add(new ImportErrorDTO(sheet, rowNum, accountHeader, accountHeader + " '" + account
                    + "' must be " + ChequeMicr.ACCOUNT_MIN + " to " + ChequeMicr.ACCOUNT_MAX + " digits"));
        }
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
