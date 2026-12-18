package com.datagami.rentaxis.core.service;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.*;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

@Service
public class PortfolioTemplateService {

    public byte[] generateTemplate() throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            CellStyle headerStyle = createHeaderStyle(workbook);

            createPropertiesSheet(workbook, headerStyle);
            createUnitsSheet(workbook, headerStyle);
            createRentersSheet(workbook, headerStyle);
            createLeasesSheet(workbook, headerStyle);
            createChequesSheet(workbook, headerStyle);
            // Optional (changeset 175): one bay attached to a sample unit, one bookable.
            createParkingSheet(workbook, headerStyle, "Marina Heights", "Tower A", "101");

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    /**
     * The accounting-v2 cut-over workbook (spec §10.3 step 1): every live contract a
     * landlord is bringing off PACT, with its lines, its instruments and the ledger
     * accounts each building posts to.
     *
     * <p>A separate builder rather than a flag on {@link #generateTemplate()}, and
     * its own Properties / Units / Renters sheets rather than the v1 ones, for a
     * reason worth stating: <b>this workbook has to import as it stands</b>. Its
     * sample contract references its sample unit, which references its sample
     * property, and the cheque rows add up to the contract's lines to the fils —
     * so an accountant can download it, upload it unchanged, and see what a
     * cut-over produces before typing a single row of their own. Sharing the v1
     * sheets would have put the v1 sample property on the Properties sheet and
     * "Sample Tower" on the Contracts sheet, and the first thing the template did
     * would be to fail its own validation.</p>
     *
     * <p>The v1 template is therefore untouched, down to the byte.</p>
     */
    public byte[] generateCutOverTemplate() throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            CellStyle headerStyle = createHeaderStyle(workbook);

            createCutOverPropertiesSheet(workbook, headerStyle);
            createCutOverUnitsSheet(workbook, headerStyle);
            createCutOverRentersSheet(workbook, headerStyle);
            createContractsSheet(workbook, headerStyle);
            createContractChequesSheet(workbook, headerStyle);
            // Optional, and it imports as it stands too: the attached bay names the
            // sample unit above, on the sample property.
            createParkingSheet(workbook, headerStyle, "Sample Tower", "", "A-101");

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    /**
     * v1's six columns, then the six account names a building's postings need.
     *
     * <p>Four of them are the columns of the client's own "property mapping ledgers"
     * export, under the names it uses; the last two are the further roles a lease
     * must have mapped before it can post (spec §5.4), here so the accountant
     * supplies them in the same pass. A blank one is not a failure — the tenant's
     * account template fills it — but it is reported, because a role filled by
     * guesswork routes a whole tower's rent into another tower's ledger.</p>
     *
     * <p><b>The sample row leaves all six blank</b> (end-to-end run on main,
     * 2026-12-06). It used to name six "… ST1" accounts that no organisation's
     * chart has, so the template failed its own import with six "No ledger
     * account is named …" errors everywhere but in the tests that created those
     * accounts first. Blank, it imports in an organisation with only the default
     * chart: each role comes from the account template and is reported as a
     * warning. What the accountant types instead is said on each header cell's
     * comment, and in the "Before you upload" notes on the import-batches page.</p>
     */
    private void createCutOverPropertiesSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Properties");
        String[] headers = {"PropertyName", "PropertyNameAr", "Emirate", "Address", "Type", "MakaniNumber",
                "RentalIncomeAccount", "RentalReceivableAccount", "AdvanceRentAccount",
                "BankAccount", "PdcReceivableAccount", "SecurityDepositAccount"};
        createHeaderRow(sheet, headers, headerStyle);
        addDropdown(sheet, 1, 100, 2, 2, new String[]{"DUBAI", "ABU_DHABI", "SHARJAH", "AJMAN",
                "RAS_AL_KHAIMAH", "FUJAIRAH", "UMM_AL_QUWAIN"});
        addDropdown(sheet, 1, 100, 4, 4, new String[]{"RESIDENTIAL", "COMMERCIAL", "MIXED"});

        String[] accountKinds = {"rental income (income)", "rent receivable (asset)", "advance rent (liability)",
                "bank (asset)", "PDC receivable (asset)", "security deposit (liability)"};
        for (int i = 0; i < accountKinds.length; i++) {
            addComment(sheet, 6 + i, "The exact name of the " + accountKinds[i]
                    + " leaf account in your chart of accounts that this property posts to."
                    + " Leave it blank to take it from the account template; the import then reports a warning."
                    + " A name not in your chart is an error.");
        }

        addRow(sheet, 1, "Sample Tower", "", "DUBAI", "Sample Street, Sample District", "RESIDENTIAL", "",
                "", "", "", "", "", "");

        autoSizeColumns(sheet, headers.length);
    }

    /** A note on a header cell: what the column wants, readable in Excel by hovering. */
    private void addComment(XSSFSheet sheet, int col, String text) {
        XSSFDrawing drawing = sheet.createDrawingPatriarch();
        XSSFClientAnchor anchor = sheet.getWorkbook().getCreationHelper().createClientAnchor();
        anchor.setCol1(col);
        anchor.setCol2(col + 3);
        anchor.setRow1(0);
        anchor.setRow2(5);
        Comment comment = drawing.createCellComment(anchor);
        comment.setString(new XSSFRichTextString(text));
        sheet.getRow(0).getCell(col).setCellComment(comment);
    }

    private void createCutOverUnitsSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Units");
        String[] headers = UNITS_HEADERS;
        createHeaderRow(sheet, headers, headerStyle);
        addDropdown(sheet, 1, 1000, 3, 3,
                new String[]{"STUDIO", "BHK1", "BHK2", "BHK3", "PENTHOUSE", "RETAIL", "OFFICE"});
        addAreaUnitColumn(sheet, 1000);
        addRow(sheet, 1, "Sample Tower", "", "A-101", "BHK1", "850", "SQFT", "51000", "");
        addRow(sheet, 2, "Sample Tower", "", "A-102", "OFFICE", "111.48", "SQM", "21000", "");
        autoSizeColumns(sheet, headers.length);
    }

    private void createCutOverRentersSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Renters");
        String[] headers = {"Name", "NameAr", "Email", "Phone"};
        createHeaderRow(sheet, headers, headerStyle);
        addRow(sheet, 1, "Sample Renter One", "", "sample.renter.one@example.com", "+971500000000");
        addRow(sheet, 2, "Sample Renter Two", "", "sample.renter.two@example.com", "+971500000001");
        autoSizeColumns(sheet, headers.length);
    }

    /**
     * One row per contract <em>line</em>. Rows sharing a ContractNumber are one
     * contract, and only the first carries the header fields — which is how PACT's
     * own listings print, and how an export pasted in will already be shaped.
     *
     * <p>{@code CreditAccount} is left blank in the sample deliberately. A RENT line
     * credits ADVANCE_RENT, not rental income — rent is unearned on the day the
     * contract posts and is recognised day by day afterwards (spec §6.1) — so the
     * account it wants is the one the Properties sheet already named for that role.
     * The column is for the exception, not the rule, and a name of the wrong type
     * for the line's charge type is refused with the cell reference.</p>
     */
    private void createContractsSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Contracts");
        String[] headers = {
                "ContractNumber", "EjariNumber", "PropertyName", "BuildingName", "UnitNumber",
                "RenterEmail", "ContractDate", "StartDate", "EndDate", "GracePeriodDays",
                "LineNo", "ChargeTypeCode", "CreditAccount", "GrossAmount", "DiscountAmount",
                "VatApplicable", "Narration"};
        createHeaderRow(sheet, headers, headerStyle);
        addDropdown(sheet, 1, 5000, 15, 15, new String[]{"false", "true"});

        addRow(sheet, 1, "SAMPLE-0001", "EJ-2026-0001", "Sample Tower", "", "A-101",
                "sample.renter.one@example.com",
                "2026-09-11", "2026-09-24", "2027-09-23", "5",
                "1", "RENT", "", "51000.00", "0", "false", "Annual rent");
        addRow(sheet, 2, "SAMPLE-0001", "", "", "", "", "", "", "", "", "",
                "2", "SECURITY_DEPOSIT", "", "5000.00", "0", "false", "Security deposit");
        // A second contract that charges VAT, so the template shows what a commercial
        // letting looks like and its cheque is the GROSS: 21,000 + 5% = 22,050.
        addRow(sheet, 3, "SAMPLE-0002", "EJ-2026-0002", "Sample Tower", "", "A-102",
                "sample.renter.two@example.com",
                "2026-09-11", "2026-10-01", "2027-09-30", "",
                "1", "RENT", "", "21000.00", "0", "true", "Annual rent (VAT applicable)");

        autoSizeColumns(sheet, headers.length);
    }

    /**
     * The instruments, and what had already happened to each one on the day the
     * books were cut over.
     *
     * <p>Σ of the Amount column must equal the contract's lines <em>including
     * VAT</em>, to the fils — the sample's 31,000 + 25,000 against 51,000 + 5,000 —
     * because that is the rule the contract posting itself enforces. The three date
     * columns are what let the bulk post replay a cheque's history on the days it
     * really happened rather than on the day of the import.</p>
     */
    private void createContractChequesSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Cheques");
        String[] headers = {
                "ContractNumber", "SeqNo", "PostingDate", "ChequeNumber", "ChequeDate",
                "PayeeBank", "DebitAccount", "Amount", "Narration", "Mode", "Status",
                "DepositedDate", "ClearedDate", "BouncedDate",
                // Changeset 210: required on every PDC row (the cheque's MICR line).
                ChequeMicrColumns.ROUTING, ChequeMicrColumns.ACCOUNT};
        createHeaderRow(sheet, headers, headerStyle);
        textColumns(workbook, sheet, 14, 15);
        addDropdown(sheet, 1, 5000, 9, 9, new String[]{"PDC", "CASH", "TRANSFER"});
        addDropdown(sheet, 1, 5000, 10, 10, new String[]{"REGISTERED", "DEPOSITED", "CLEARED", "BOUNCED"});

        addRow(sheet, 1, "SAMPLE-0001", "1", "2026-09-11", "100001", "2026-09-24", "Sample Bank", "",
                "31000.00", "Rent - 1st Installment", "PDC", "CLEARED", "", "2026-09-25", "", "302620122", "1012345678901");
        addRow(sheet, 2, "SAMPLE-0001", "2", "2026-09-11", "100002", "2027-03-24", "Sample Bank", "",
                "25000.00", "Rent - 2nd Installment", "PDC", "REGISTERED", "", "", "", "302620122", "1012345678901");
        addRow(sheet, 3, "SAMPLE-0002", "1", "2026-09-11", "100003", "2026-10-01", "Sample Bank", "",
                "22050.00", "Rent - 1st Installment", "PDC", "REGISTERED", "", "", "", "303320101", "0019876543210");

        autoSizeColumns(sheet, headers.length);
    }

    /**
     * Attached parking (2026-10-17 ruling): the optional Parking sheet, in both
     * workbooks. A bay with an AttachedUnitNumber is allocated to that unit and is
     * never bookable; a blank one leaves the bay bookable by any renter of the
     * property. BuildingName scopes the bay to one tower (blank = all towers) and,
     * when given, is the building the attached unit is looked up in. Re-importing a
     * bay that already exists updates its level, covered flag and attachment in place.
     *
     * <p>The two sample rows are one of each, on the workbook's own sample property,
     * so the template imports unchanged.</p>
     *
     * <p>Changeset 198: three optional bay-type columns follow — Handicap, Visitor and
     * EvCharging (TRUE/FALSE, blank = FALSE). A visitor bay is never bookable by tenants.</p>
     */
    private void createParkingSheet(XSSFWorkbook workbook, CellStyle headerStyle,
                                    String sampleProperty, String sampleBuilding, String sampleUnit) {
        XSSFSheet sheet = workbook.createSheet(PortfolioSheets.PARKING);
        java.util.List<String> all = new java.util.ArrayList<>(PortfolioSheets.PARKING_HEADERS);
        all.addAll(ParkingSheet.TYPE_HEADERS);
        String[] headers = all.toArray(String[]::new);
        createHeaderRow(sheet, headers, headerStyle);
        addDropdown(sheet, 1, 5000, 4, 4, new String[]{"TRUE", "FALSE"});
        for (int c = 6; c < headers.length; c++) {
            addDropdown(sheet, 1, 5000, c, c, new String[]{"TRUE", "FALSE"});
        }

        addRow(sheet, 1, sampleProperty, sampleBuilding, "P-001", "B1", "TRUE", sampleUnit, "FALSE", "FALSE", "TRUE");
        addRow(sheet, 2, sampleProperty, sampleBuilding, "P-002", "B1", "FALSE", "", "TRUE", "FALSE", "FALSE");

        autoSizeColumns(sheet, headers.length);
    }

    private void createPropertiesSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Properties");
        String[] headers = {"PropertyName", "PropertyNameAr", "Emirate", "Address", "Type", "MakaniNumber"};
        createHeaderRow(sheet, headers, headerStyle);

        // Dropdown: Emirate (column C)
        String[] emirates = {"DUBAI", "ABU_DHABI", "SHARJAH", "AJMAN", "RAS_AL_KHAIMAH", "FUJAIRAH", "UMM_AL_QUWAIN"};
        addDropdown(sheet, 1, 100, 2, 2, emirates);

        // Dropdown: Type (column E)
        String[] types = {"RESIDENTIAL", "COMMERCIAL", "MIXED"};
        addDropdown(sheet, 1, 100, 4, 4, types);

        // Example rows
        addRow(sheet, 1, "Marina Heights", "مارينا هايتس", "DUBAI", "Dubai Marina, Plot 45", "RESIDENTIAL", "12345-67890");
        addRow(sheet, 2, "Business Central", "بزنس سنترال", "DUBAI", "Business Bay, Tower Rd", "COMMERCIAL", "98765-43210");
        addRow(sheet, 3, "Sharjah Residences", "شارقة ريزيدنسز", "SHARJAH", "Al Majaz 3", "RESIDENTIAL", "");

        autoSizeColumns(sheet, headers.length);
    }

    private void createUnitsSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Units");
        String[] headers = UNITS_HEADERS;
        createHeaderRow(sheet, headers, headerStyle);

        // Dropdown: UnitType (column D)
        String[] unitTypes = {"STUDIO", "BHK1", "BHK2", "BHK3", "PENTHOUSE", "RETAIL", "OFFICE"};
        addDropdown(sheet, 1, 100, 3, 3, unitTypes);
        addAreaUnitColumn(sheet, 1000);

        // Example rows
        addRow(sheet, 1, "Marina Heights", "Tower A", "101", "BHK1", "850", "SQFT", "60000", "");
        addRow(sheet, 2, "Marina Heights", "Tower A", "102", "BHK2", "1200", "SQFT", "85000", "");
        addRow(sheet, 3, "Marina Heights", "Tower B", "201", "STUDIO", "500", "SQFT", "40000", "");
        addRow(sheet, 4, "Business Central", "", "G01", "OFFICE", "185.8", "SQM", "150000", "");

        autoSizeColumns(sheet, headers.length);
    }

    /**
     * Changeset 209 (7 Dec 2026): both workbooks' Units sheet. {@code Size} is the neutral
     * name of the old {@code SizeSqft} (still accepted), and {@code AreaUnit} next to it says
     * what the size is in — SQFT or SQM, blank is SQFT. See {@link UnitsSheetColumns}.
     */
    static final String[] UNITS_HEADERS = {"PropertyName", "BuildingName", "UnitNumber", "UnitType",
            UnitsSheetColumns.SIZE, UnitsSheetColumns.AREA_UNIT, "ExpectedRent", "DewaPremiseNo"};

    /** The AreaUnit column (index 5): a SQFT / SQM dropdown and a note on its header. */
    private void addAreaUnitColumn(XSSFSheet sheet, int lastRow) {
        addDropdown(sheet, 1, lastRow, 5, 5, new String[]{"SQFT", "SQM"});
        addComment(sheet, 5, "What the Size column is in: SQFT (square feet) or SQM (square metres)."
                + " Blank is SQFT. A size in SQM is stored converted to square feet (x 10.7639)"
                + " and shown in square metres.");
    }

    private void createRentersSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet(PortfolioSheets.TENANTS);
        String[] headers = {"Name", "NameAr", "Email", "Phone"};
        createHeaderRow(sheet, headers, headerStyle);

        // Example rows
        addRow(sheet, 1, "Ahmed Ali", "أحمد علي", "ahmed@email.com", "+971501234567");
        addRow(sheet, 2, "Sara Khan", "سارة خان", "sara@email.com", "+971509876543");
        addRow(sheet, 3, "Mohammed Hassan", "محمد حسن", "mohammed@email.com", "+971551234567");

        autoSizeColumns(sheet, headers.length);
    }

    private void createLeasesSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet(PortfolioSheets.CONTRACTS);
        String[] headers = {
                "PropertyName", "BuildingName", "UnitNumber", "RenterEmail",
                "StartDate", "EndDate",
                "RentAmount", "DepositAmount", "PaymentTerms", "PaymentMethod", "EjariNumber",
                // Lease-agreement fields (added 2026-05-02):
                "MonthlyRent",
                "AdminFee", "ParkingRemoteFee",
                "RentVatApplicable", "AdminFeeVatApplicable",
                "SecurityDepositVatApplicable", "ParkingRemoteVatApplicable",
                "DepositPaymentMethod", "AgreementDate", "Status",
                "BookingDeposit_Amount", "BookingDeposit_Number", "BookingDeposit_Date", "BookingDeposit_Bank",
                // Changeset 210: required with the booking deposit (the cheque's MICR line).
                PortfolioImportPersistService.BOOKING_ROUTING, PortfolioImportPersistService.BOOKING_ACCOUNT
        };
        createHeaderRow(sheet, headers, headerStyle);
        textColumns(workbook, sheet, 25, 26);

        // Dropdown: PaymentMethod (column J / index 9), DepositPaymentMethod (column S / index 18)
        String[] methods = {"CHEQUE", "BANK_TRANSFER", "ONLINE", "CASH"};
        addDropdown(sheet, 1, 1000, 9, 9, methods);
        addDropdown(sheet, 1, 1000, 18, 18, methods);

        // Dropdown: Status (column U / index 20)
        String[] statuses = {"ACTIVE", "DRAFT"};
        addDropdown(sheet, 1, 1000, 20, 20, statuses);

        // Example rows
        // Dates day first, as a UAE user types them (7 Dec 2026); YYYY-MM-DD is accepted too.
        addRow(sheet, 1, "Marina Heights", "Tower A", "101", "ahmed@email.com", "01/01/2026", "31/12/2026",
                "60000", "5000", "12", "CHEQUE", "EJ-2026-001",
                "", "0", "0",
                "", "", "", "",
                "", "", "ACTIVE",
                "", "", "", "");
        addRow(sheet, 2, "Marina Heights", "Tower A", "102", "sara@email.com", "01/03/2026", "28/02/2027",
                "", "10000", "4", "CHEQUE", "EJ-2026-002",
                "7000", "500", "100",
                "", "", "", "",
                "BANK_TRANSFER", "15/02/2026", "DRAFT",
                "10000", "BD-001", "15/02/2026", "Sample Bank", "302620122", "1012345678901");

        autoSizeColumns(sheet, headers.length);
    }

    private void createChequesSheet(XSSFWorkbook workbook, CellStyle headerStyle) {
        XSSFSheet sheet = workbook.createSheet("Cheques");
        String[] headers = {
                "PropertyName", "UnitNumber", "RenterEmail",
                "InstallmentNo", "DueDate", "ChequeOrPaymentDate",
                "UniqueId", "Bank", "Amount", "Method",
                // Changeset 210: required on every CHEQUE row (the cheque's MICR line).
                ChequeMicrColumns.ROUTING, ChequeMicrColumns.ACCOUNT,
                // Optional; blank and dated before today = deposited (owner, 18 Dec 2026).
                "Status"
        };
        createHeaderRow(sheet, headers, headerStyle);
        textColumns(workbook, sheet, 10, 11);

        // Dropdown: Method (column J / index 9)
        String[] methods = {"CHEQUE", "BANK_TRANSFER", "ONLINE", "CASH"};
        addDropdown(sheet, 1, 1000, 9, 9, methods);
        // Dropdown: Status (column M / index 12), with its help on the header.
        addDropdown(sheet, 1, 1000, 12, 12, new String[]{"CLEARED", "DEPOSITED", "BOUNCED", "IN_HAND"});
        addHelp(workbook, sheet, 12, "Optional. Left blank, a cheque dated before today is taken as deposited on its"
                + " date when the contract is posted (cash and transfers as received), not cleared: bank"
                + " reconciliation clears it against the statement. CLEARED, DEPOSITED or BOUNCED say what the bank"
                + " did; IN_HAND is a cheque still held. Uploading the file again moves on a cheque not yet cleared"
                + " (in hand to deposited, cleared or bounced; deposited to cleared or bounced), never back; a"
                + " cleared or bounced cheque is never changed.");

        // Example rows tied to the second Leases example row (sara@email.com, 4 cheques over 12 months).
        // The Amounts are the rent instalments the renter writes, VAT included when
        // the rent carries it, and must add up to the rent exactly — MonthlyRent
        // 7,000 × 12 = 84,000 here (the validator is exact, like the post). With a
        // Cheques sheet the lease's rent IS this sum; the deposit and fees get
        // cheque rows of their own, generated by the import.
        addRow(sheet, 1, "Marina Heights", "102", "sara@email.com",
                "1", "01/03/2026", "01/03/2026", "CHQ-1001", "Sample Bank", "21000", "CHEQUE", "302620122", "1012345678901", "CLEARED");
        addRow(sheet, 2, "Marina Heights", "102", "sara@email.com",
                "2", "01/06/2026", "01/06/2026", "CHQ-1002", "Sample Bank", "21000", "CHEQUE", "302620122", "1012345678901", "CLEARED");
        addRow(sheet, 3, "Marina Heights", "102", "sara@email.com",
                "3", "01/09/2026", "01/09/2026", "CHQ-1003", "Sample Bank", "21000", "CHEQUE", "302620122", "1012345678901", "CLEARED");
        addRow(sheet, 4, "Marina Heights", "102", "sara@email.com",
                "4", "01/12/2026", "01/12/2026", "CHQ-1004", "Sample Bank", "21000", "CHEQUE", "302620122", "1012345678901", "IN_HAND");

        autoSizeColumns(sheet, headers.length);
    }

    private CellStyle createHeaderStyle(XSSFWorkbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        font.setColor(IndexedColors.WHITE.getIndex());
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setBorderBottom(BorderStyle.THIN);
        return style;
    }

    private void createHeaderRow(XSSFSheet sheet, String[] headers, CellStyle style) {
        Row row = sheet.createRow(0);
        for (int i = 0; i < headers.length; i++) {
            Cell cell = row.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(style);
        }
    }

    private void addRow(Sheet sheet, int rowNum, String... values) {
        Row row = sheet.createRow(rowNum);
        for (int i = 0; i < values.length; i++) {
            row.createCell(i).setCellValue(values[i]);
        }
    }

    /**
     * Changeset 210: the MICR columns hold digit strings. As Text, Excel keeps their
     * leading zeros and every digit of a long account number.
     */
    private void textColumns(XSSFWorkbook workbook, XSSFSheet sheet, int... cols) {
        CellStyle text = workbook.createCellStyle();
        text.setDataFormat(workbook.createDataFormat().getFormat("@"));
        for (int c : cols) {
            sheet.setDefaultColumnStyle(c, text);
        }
    }

    /** A note on a header cell: the column's help, shown when the cell is hovered. */
    private void addHelp(XSSFWorkbook workbook, XSSFSheet sheet, int col, String text) {
        XSSFDrawing drawing = sheet.createDrawingPatriarch();
        XSSFClientAnchor anchor = workbook.getCreationHelper().createClientAnchor();
        anchor.setCol1(col);
        anchor.setCol2(col + 4);
        anchor.setRow1(0);
        anchor.setRow2(5);
        Comment comment = drawing.createCellComment(anchor);
        comment.setString(workbook.getCreationHelper().createRichTextString(text));
        sheet.getRow(0).getCell(col).setCellComment(comment);
    }

    private void addDropdown(XSSFSheet sheet, int firstRow, int lastRow, int firstCol, int lastCol, String[] values) {
        DataValidationHelper helper = sheet.getDataValidationHelper();
        DataValidationConstraint constraint = helper.createExplicitListConstraint(values);
        CellRangeAddressList range = new CellRangeAddressList(firstRow, lastRow, firstCol, lastCol);
        DataValidation validation = helper.createValidation(constraint, range);
        validation.setShowErrorBox(true);
        validation.setErrorStyle(DataValidation.ErrorStyle.STOP);
        validation.createErrorBox("Invalid Value", "Please select a value from the dropdown list.");
        sheet.addValidationData(validation);
    }

    private void autoSizeColumns(XSSFSheet sheet, int columnCount) {
        for (int i = 0; i < columnCount; i++) {
            sheet.autoSizeColumn(i);
        }
    }
}
