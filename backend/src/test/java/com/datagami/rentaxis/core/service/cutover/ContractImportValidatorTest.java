package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.AccountType;
import com.datagami.rentaxis.domain.entity.enums.ChargeBehaviour;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cut-over workbook's rules, with the database stubbed.
 *
 * <p>Everything the validator needs from the database arrives through
 * {@link ContractImportValidator.Lookups}, so the sheet rules can be exercised
 * without a Spring context — and the one production implementation of that
 * interface is the only place a repository is touched, which is also what keeps
 * the whole pass inside one read-only transaction (see the class Javadoc).</p>
 */
class ContractImportValidatorTest {

    // ------------------------------------------------------------------
    // the stub chart / catalogue
    // ------------------------------------------------------------------

    /** The six account names the sample property maps, plus the ones the lines name. */
    private final Map<String, ContractImportValidator.AccountMatch> chart = new LinkedHashMap<>();
    private final List<String> existingProperties = new ArrayList<>();
    private final List<String> existingRenterEmails = new ArrayList<>();
    /** S16-10: renters an earlier, POSTED workbook created: email → name. */
    private final Map<String, String> reusableRenters = new LinkedHashMap<>();
    private boolean hasTrn = true;
    /** Ruling 10 Dec 2026: the role → leaf an existing property maps today (the sample's six by default). */
    private final Map<AccountRole, String> existingMappings = new LinkedHashMap<>();
    /** Existing units, by "property|building|number" (lower-cased), and the open leases on them. */
    private final Map<String, com.datagami.rentaxis.domain.entity.Unit> existingUnits = new LinkedHashMap<>();
    private final Map<UUID, List<com.datagami.rentaxis.domain.entity.Lease>> openLeases = new LinkedHashMap<>();
    private final Map<String, String> existingContractRefs = new LinkedHashMap<>();

    ContractImportValidatorTest() {
        leaf("Rental Income ST1", AccountType.INCOME);
        leaf("Rent Receivable - ST1", AccountType.ASSET);
        leaf("Advance Rent - ST1", AccountType.LIABILITY);
        leaf("Sample Bank - ST1", AccountType.ASSET);
        leaf("PDC Receivable ST1", AccountType.ASSET);
        leaf("Security Deposit ST1", AccountType.LIABILITY);
        leaf("Admin Fee - ST1", AccountType.INCOME);
        existingMappings.put(AccountRole.RENTAL_INCOME, "Rental Income ST1");
        existingMappings.put(AccountRole.RENT_RECEIVABLE, "Rent Receivable - ST1");
        existingMappings.put(AccountRole.ADVANCE_RENT, "Advance Rent - ST1");
        existingMappings.put(AccountRole.BANK, "Sample Bank - ST1");
        existingMappings.put(AccountRole.PDC_RECEIVABLE, "PDC Receivable ST1");
        existingMappings.put(AccountRole.SECURITY_DEPOSIT, "Security Deposit ST1");
    }

    private void leaf(String name, AccountType type) {
        chart.put(name.toLowerCase(Locale.ROOT),
                new ContractImportValidator.AccountMatch(UUID.randomUUID(), name, false, true, type, false));
    }

    private ContractImportValidator.Lookups lookups() {
        return new ContractImportValidator.Lookups() {
            @Override public ContractImportValidator.ChargeTypeRef chargeType(String code) {
                return switch (code.toUpperCase(Locale.ROOT)) {
                    case "RENT" -> new ContractImportValidator.ChargeTypeRef(
                            "RENT", ChargeBehaviour.RENT, AccountRole.ADVANCE_RENT);
                    case "SECURITY_DEPOSIT" -> new ContractImportValidator.ChargeTypeRef(
                            "SECURITY_DEPOSIT", ChargeBehaviour.DEPOSIT, AccountRole.SECURITY_DEPOSIT);
                    case "ADMIN_FEE" -> new ContractImportValidator.ChargeTypeRef(
                            "ADMIN_FEE", ChargeBehaviour.FEE, AccountRole.ADMIN_FEE);
                    default -> null;
                };
            }

            @Override public ContractImportValidator.AccountMatch account(String name) {
                return chart.get(name.trim().toLowerCase(Locale.ROOT));
            }

            @Override public AccountType expectedTypeForRole(AccountRole role) {
                return switch (role) {
                    case RENTAL_INCOME, ADMIN_FEE -> AccountType.INCOME;
                    case RENT_RECEIVABLE, PDC_RECEIVABLE, BANK -> AccountType.ASSET;
                    case ADVANCE_RENT, SECURITY_DEPOSIT -> AccountType.LIABILITY;
                    default -> null;
                };
            }

            @Override public ContractImportValidator.PropertyMatch propertyNamed(String nameEn) {
                if (existingProperties.stream().noneMatch(n -> n.equalsIgnoreCase(nameEn))) return null;
                Map<AccountRole, ContractImportValidator.AccountMatch> mapped = new java.util.EnumMap<>(AccountRole.class);
                existingMappings.forEach((role, leaf) -> mapped.put(role, chart.get(leaf.toLowerCase(Locale.ROOT))));
                return new ContractImportValidator.PropertyMatch(UUID.nameUUIDFromBytes(nameEn.toLowerCase(Locale.ROOT).getBytes()),
                        nameEn, (int) existingProperties.stream().filter(n -> n.equalsIgnoreCase(nameEn)).count(), mapped);
            }

            @Override public com.datagami.rentaxis.domain.entity.Unit unitAt(String propertyName, String buildingName,
                                                                           String unitNumber) {
                return existingUnits.get((propertyName + "|" + buildingName + "|" + unitNumber).toLowerCase(Locale.ROOT));
            }

            @Override public List<com.datagami.rentaxis.domain.entity.Lease> openLeasesOn(UUID unitId) {
                return openLeases.getOrDefault(unitId, List.of());
            }

            @Override public boolean organisationHasTrn() {
                return hasTrn;
            }

            /** The matcher's answers, stubbed per email (the rule itself is CutoverRenterMatcherTest's). */
            @Override public CutoverRenterMatcher.Match renterMatch(String email, String name) {
                String e = email.trim().toLowerCase(Locale.ROOT);
                String held = reusableRenters.get(e);
                if (held != null) {
                    // Ruling 10 Dec 2026: used by email; another name is a warning.
                    return name == null || name.isBlank() || CutoverRenterMatcher.sameName(held, name)
                            ? new CutoverRenterMatcher.Match(UUID.randomUUID(), held, null)
                            : new CutoverRenterMatcher.Match(UUID.randomUUID(), held, null, false,
                            "belongs to the existing tenant '" + held + "'");
                }
                if (existingRenterEmails.stream().anyMatch(x -> x.equalsIgnoreCase(e))) {
                    return new CutoverRenterMatcher.Match(null, null, "2 tenants of this organisation share the email '"
                            + email + "', so the contract cannot be attached to one of them.");
                }
                return null;
            }

            @Override public String externalRefUsedBy(String contractNumber) {
                return existingContractRefs.get(contractNumber);
            }
        };
    }

    // ------------------------------------------------------------------
    // the fixture workbook
    // ------------------------------------------------------------------

    private static void row(Sheet s, int r, String... values) {
        Row row = s.createRow(r);
        for (int c = 0; c < values.length; c++) row.createCell(c).setCellValue(values[c]);
    }

    /**
     * Two contracts on one property. SAMPLE-0001 is VAT-free — 51,000 rent + 5,000
     * deposit against two cheques of 31,000 and 25,000. SAMPLE-0002 carries VAT on its
     * rent line, so its cheque is the GROSS 21,000 + 1,050 = 22,050 (review R5):
     * the deposit's own VatApplicable flag is ignored, because a deposit is never
     * taxed (LeaseVat).
     */
    private static Workbook workbook(boolean withContracts) {
        Workbook wb = new XSSFWorkbook();
        Sheet props = wb.createSheet("Properties");
        row(props, 0, "PropertyName", "PropertyNameAr", "Emirate", "Address", "Type", "MakaniNumber",
                "RentalIncomeAccount", "RentalReceivableAccount", "AdvanceRentAccount", "BankAccount",
                "PdcReceivableAccount", "SecurityDepositAccount");
        row(props, 1, "Sample Tower", "", "DUBAI", "", "RESIDENTIAL", "",
                "Rental Income ST1", "Rent Receivable - ST1", "Advance Rent - ST1",
                "Sample Bank - ST1", "PDC Receivable ST1", "Security Deposit ST1");

        Sheet units = wb.createSheet("Units");
        row(units, 0, "PropertyName", "BuildingName", "UnitNumber", "UnitType", "SizeSqft", "ExpectedRent");
        row(units, 1, "Sample Tower", "", "101", "BHK1", "", "");
        row(units, 2, "Sample Tower", "", "102", "BHK1", "", "");

        Sheet renters = wb.createSheet("Renters");
        row(renters, 0, "Name", "NameAr", "Email", "Phone");
        row(renters, 1, "Sample Renter One", "", "sample.renter.one@example.com", "+971500000001");
        row(renters, 2, "Sample Renter Two", "", "sample.renter.two@example.com", "050 000 0002");

        if (!withContracts) return wb;

        Sheet contracts = wb.createSheet("Contracts");
        row(contracts, 0, "ContractNumber", "EjariNumber", "PropertyName", "BuildingName", "UnitNumber",
                "RenterEmail", "ContractDate", "StartDate", "EndDate", "GracePeriodDays",
                "LineNo", "ChargeTypeCode", "CreditAccount", "GrossAmount", "DiscountAmount",
                "VatApplicable", "Narration");
        row(contracts, 1, "SAMPLE-0001", "EJ-1", "Sample Tower", "", "101", "sample.renter.one@example.com",
                "2026-09-11", "2026-09-24", "2027-09-23", "5",
                "1", "RENT", "Advance Rent - ST1", "51000.00", "0", "false", "Annual rent");
        row(contracts, 2, "SAMPLE-0001", "", "", "", "", "", "", "", "", "",
                "2", "SECURITY_DEPOSIT", "", "5000.00", "0", "false", "Security deposit");
        row(contracts, 3, "SAMPLE-0002", "EJ-2", "Sample Tower", "", "102", "sample.renter.two@example.com",
                "2026-09-11", "2026-10-01", "2027-09-30", "",
                "1", "RENT", "", "21000.00", "0", "true", "Annual rent");

        Sheet cheques = wb.createSheet("Cheques");
        row(cheques, 0, "ContractNumber", "SeqNo", "PostingDate", "ChequeNumber", "ChequeDate",
                "PayeeBank", "DebitAccount", "Amount", "Narration", "Mode", "Status",
                "DepositedDate", "ClearedDate", "BouncedDate", "RoutingNo", "AccountNo");
        row(cheques, 1, "SAMPLE-0001", "1", "2026-09-11", "100001", "2026-09-24", "Sample Bank", "",
                "31000.00", "Rent - 1st Installment", "PDC", "CLEARED", "2026-09-24", "2026-09-25", "",
                "302620122", "0101234567001");
        row(cheques, 2, "SAMPLE-0001", "2", "2026-09-11", "100002", "2027-03-24", "Sample Bank", "",
                "25000.00", "Rent - 2nd Installment", "PDC", "REGISTERED", "", "", "",
                "302620122", "0101234567001");
        row(cheques, 3, "SAMPLE-0002", "1", "2026-09-11", "100201", "2026-10-01", "Sample Bank", "",
                "22050.00", "Rent - 1st Installment", "PDC", "REGISTERED", "", "", "",
                "303320101", "0019876543210");
        return wb;
    }

    // ------------------------------------------------------------------
    // changeset 210: the MICR line's routing and account numbers
    // ------------------------------------------------------------------

    /**
     * Owner ruling 14 Dec 2026: on the cut-over sheet a blank RoutingNo and/or AccountNo
     * is not an error. Each such cheque row carries exactly one warning, naming what is
     * missing and that it must be filled in before the cheque is deposited.
     */
    @Test
    void aBlankRoutingOrAccountNumberIsOneWarningPerChequeRowNotAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 14, "");          // row 2: routing blank
            set(wb, "Cheques", 2, 14, "");          // row 3: both blank
            set(wb, "Cheques", 2, 15, "   ");
            set(wb, "Cheques", 3, 15, "");          // row 4: account blank
            assertThat(errors(wb)).isEmpty();
            List<ImportErrorDTO> micr = warnings(wb).stream()
                    .filter(w -> "Cheques".equals(w.getSheet()) && w.getMessage().contains("routing/account missing"))
                    .toList();
            assertThat(micr).extracting(ImportErrorDTO::getRow, ImportErrorDTO::getField)
                    .containsExactly(Tuple.tuple(2, "RoutingNo"), Tuple.tuple(3, "RoutingNo"), Tuple.tuple(4, "AccountNo"));
            assertThat(micr.get(0).getMessage()).isEqualTo("RoutingNo is blank. The cheque is imported marked"
                    + " \"routing/account missing\": the routing number from its MICR line must be filled in on the"
                    + " cheque's details before it is deposited.");
            assertThat(micr.get(1).getMessage()).startsWith("RoutingNo and AccountNo are blank.")
                    .contains("the routing and account numbers from its MICR line must be filled in")
                    .contains("before it is deposited");
            assertThat(micr.get(2).getMessage()).startsWith("AccountNo is blank.");
        }
        // A complete workbook warns about none of its cheques.
        try (Workbook wb = workbook(true)) {
            assertThat(warnings(wb)).noneMatch(w -> w.getMessage().contains("routing/account missing"));
        }
    }

    @Test
    void aGivenMicrNumberIsStillCheckedWhenTheOtherIsBlank() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 14, "");
            set(wb, "Cheques", 2, 15, "12AB");
            assertThat(errors(wb)).singleElement().satisfies(e -> {
                assertThat(e.getRow()).isEqualTo(3);
                assertThat(e.getField()).isEqualTo("AccountNo");
                assertThat(e.getMessage()).contains("must be 6 to 23 digits");
            });
            assertThat(warnings(wb)).filteredOn(w -> w.getMessage().contains("routing/account missing"))
                    .singleElement().satisfies(w -> assertThat(w.getMessage()).startsWith("RoutingNo is blank."));
        }
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 14, "30262012");
            assertThat(errors(wb)).singleElement().satisfies(e -> {
                assertThat(e.getField()).isEqualTo("RoutingNo");
                assertThat(e.getMessage()).contains("must be exactly 9 digits");
            });
        }
    }

    /** Owner ruling 14 Dec 2026: an all-zero routing or account number is a placeholder, refused. */
    @Test
    void anAllZeroRoutingOrAccountNumberIsRefusedAsAPlaceholder() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 14, "000000000");
            set(wb, "Cheques", 2, 15, "0000000000000");
            set(wb, "Cheques", 3, 14, "000-000-000");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getRow, ImportErrorDTO::getField).containsExactlyInAnyOrder(
                    Tuple.tuple(2, "RoutingNo"), Tuple.tuple(3, "AccountNo"), Tuple.tuple(4, "RoutingNo"));
            assertThat(errors(wb)).allSatisfy(e -> assertThat(e.getMessage())
                    .contains("is all zeros, which is a placeholder and not a real")
                    .contains("or leave the cell blank"));
            assertThat(errors(wb)).filteredOn(e -> e.getRow() == 2).singleElement()
                    .satisfies(e -> assertThat(e.getMessage()).startsWith("RoutingNo '000000000' is all zeros"));
            // Refused, not warned about as blank.
            assertThat(warnings(wb)).noneMatch(w -> w.getMessage().contains("routing/account missing"));
        }
    }

    @Test
    void aWorkbookFromTheOldTemplateIsRefusedRowByRowWithTheNewTemplateNamed() throws Exception {
        try (Workbook wb = workbook(true)) {
            Row header = wb.getSheet("Cheques").getRow(0);
            header.removeCell(header.getCell(15));
            header.removeCell(header.getCell(14));
            List<ImportErrorDTO> errs = errors(wb);
            assertThat(errs).hasSize(3).allSatisfy(e -> {
                assertThat(e.getSheet()).isEqualTo("Cheques");
                assertThat(e.getMessage()).contains("older template").contains("Download the new template");
            });
            assertThat(errs).extracting(ImportErrorDTO::getRow).containsExactly(2, 3, 4);
        }
    }

    @Test
    void excelNumbersInTheMicrColumnsAreRefusedWithFormatAsText() throws Exception {
        try (Workbook wb = workbook(true)) {
            Row r = wb.getSheet("Cheques").getRow(1);
            // A number cell may already have lost its leading zeros: refused in both
            // columns, the message says to format the column as Text.
            r.getCell(14).setCellValue(30262012d);
            r.getCell(15).setCellValue(1012345678d);
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage).containsExactlyInAnyOrder(
                    Tuple.tuple("RoutingNo", "RoutingNo is stored as a number in Excel, which drops leading zeros."
                            + " Format the RoutingNo column as Text so leading zeros are kept, and type the routing number again"),
                    Tuple.tuple("AccountNo", "AccountNo is stored as a number in Excel, which drops leading zeros."
                            + " Format the AccountNo column as Text so leading zeros are kept, and type the account number again"));
            // Even a 9-digit routing number with nothing lost: the column is the problem.
            r.getCell(14).setCellValue(302620122d);
            r.getCell(15).setCellValue("0101234567001");
            assertThat(errors(wb)).singleElement().satisfies(e -> {
                assertThat(e.getField()).isEqualTo("RoutingNo");
                assertThat(e.getMessage()).contains("Format the RoutingNo column as Text so leading zeros are kept");
            });
            // More than 15 digits as a number: the last ones are already rounded.
            r.getCell(14).setCellValue("302620122");
            r.getCell(15).setCellValue(1234567890123456d);
            assertThat(errors(wb)).singleElement().satisfies(e -> {
                assertThat(e.getField()).isEqualTo("AccountNo");
                assertThat(e.getMessage()).contains("Format the column as Text");
            });
            // Typed as text, both pass.
            r.getCell(15).setCellValue("0101234567001");
            assertThat(errors(wb)).isEmpty();
        }
    }

    @Test
    void aCashRowNeedsNoMicrNumbers() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 3, "");
            set(wb, "Cheques", 2, 9, "CASH");
            set(wb, "Cheques", 2, 14, "");
            set(wb, "Cheques", 2, 15, "");
            assertThat(errors(wb)).isEmpty();
        }
    }

    private List<ImportErrorDTO> errors(Workbook wb) {
        return validator(LATER_TODAY).validate(wb, lookups()).errors();
    }

    private List<ImportErrorDTO> warnings(Workbook wb) {
        return validator(LATER_TODAY).validate(wb, lookups()).warnings();
    }

    /**
     * This sheet's timeline runs into 2027; its bank dates are history only once
     * "today" is after them (break-it R2 money2 review M1), so the validator is given
     * a day well after it. The rule itself is held below against a pinned today.
     */
    private static final LocalDate LATER_TODAY = LocalDate.of(2030, 1, 1);

    private static ContractImportValidator validator(LocalDate today) {
        ContractImportValidator v = new ContractImportValidator();
        v.setManualPostingDates(new com.datagami.rentaxis.core.service.ledger.ManualPostingDates(java.time.Clock.fixed(
                today.atTime(10, 0).atZone(com.datagami.rentaxis.core.service.ledger.ManualPostingDates.BUSINESS_ZONE).toInstant(),
                com.datagami.rentaxis.core.service.ledger.ManualPostingDates.BUSINESS_ZONE)));
        return v;
    }

    /**
     * PR #524 review: a size with more than two decimals is rounded half-up to two, with a
     * warning, not refused. Non-numeric and non-positive sizes still are.
     */
    @Test
    void aSizeWithMoreThanTwoDecimalsIsRoundedWithAWarning() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Units", 1, 4, "850.125");
            assertThat(errors(wb)).isEmpty();
            assertThat(warnings(wb)).anySatisfy(w -> {
                assertThat(w.getSheet()).isEqualTo("Units");
                assertThat(w.getRow()).isEqualTo(2);
                assertThat(w.getField()).isEqualTo("SizeSqft");
                assertThat(w.getMessage()).isEqualTo("Size 850.125 has more than two decimals; it is imported as 850.13");
            });
        }
        for (String bad : List.of("0", "-5.123", "abc")) {
            try (Workbook wb = workbook(true)) {
                set(wb, "Units", 1, 4, bad);
                assertThat(errors(wb)).as(bad).anySatisfy(e -> {
                    assertThat(e.getSheet()).isEqualTo("Units");
                    assertThat(e.getField()).isEqualTo("SizeSqft");
                });
            }
        }
        // The persist phase reads the size the way the validator rounded it.
        try (Workbook wb = workbook(true)) {
            set(wb, "Units", 1, 4, "850.125");
            com.datagami.rentaxis.core.service.UnitsSheetColumns cols =
                    com.datagami.rentaxis.core.service.UnitsSheetColumns.of(wb.getSheet("Units"));
            assertThat(cols.sizeSqft(cols.read(wb.getSheet("Units").getRow(1)), "Units", 2,
                    new java.util.ArrayList<>(), new java.util.ArrayList<>())).isEqualByComparingTo("850.13");
        }
    }

    /** PR #524 review: an unpadded contract date that could be month-first is a warning, not an error. */
    @Test
    void anAmbiguousUnpaddedContractDateIsAWarning() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 6, "11/9/2026");
            assertThat(errors(wb)).isEmpty();
            assertThat(warnings(wb)).anySatisfy(w -> {
                assertThat(w.getSheet()).isEqualTo("Contracts");
                assertThat(w.getRow()).isEqualTo(2);
                assertThat(w.getField()).isEqualTo("ContractDate");
                assertThat(w.getMessage()).contains("11/9/2026 read as 11 September 2026 (day/month)");
            });
        }
    }

    /** Break-it R2 money2 review N2: a pre-2000 contract or bank date fails at preview, not at bulk post. */
    @Test
    void aDateBefore2000IsARowError() throws Exception {
        try (Workbook wb = workbook(true)) {
            assertThat(errors(wb)).isEmpty();
            set(wb, "Contracts", 1, 6, "1999-12-31");
            List<ImportErrorDTO> errs = errors(wb);
            assertThat(errs).anySatisfy(e -> {
                assertThat(e.getField()).isEqualTo("ContractDate");
                assertThat(e.getMessage()).contains("outside 2000-01-01 to 2099-12-31");
            });
        }
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 11, "1999-06-01");
            assertThat(errors(wb)).anySatisfy(e -> {
                assertThat(e.getField()).isEqualTo("DepositedDate");
                assertThat(e.getMessage()).contains("outside");
            });
        }
    }

    /** Break-it R2 money2 review M1: a cut-over bank event dated after today is a row error, not a future CRT/CBR. */
    @Test
    void aBankDateAfterTodayIsARowError() throws Exception {
        try (Workbook wb = workbook(true)) {
            // Row 1 is CLEARED with DepositedDate 2026-09-24 and ClearedDate 2026-09-25.
            assertThat(validator(LocalDate.of(2026, 9, 25)).validate(wb, lookups()).errors()).isEmpty();
            List<ImportErrorDTO> errs = validator(LocalDate.of(2026, 9, 24)).validate(wb, lookups()).errors();
            assertThat(errs).extracting(ImportErrorDTO::getField).containsExactly("ClearedDate");
            assertThat(errs.get(0).getMessage()).contains("after today");
            set(wb, "Cheques", 1, 12, "2126-09-25");
            assertThat(validator(LocalDate.of(2026, 9, 28)).validate(wb, lookups()).errors())
                    .extracting(ImportErrorDTO::getField).contains("ClearedDate");
        }
    }

    private static void set(Workbook wb, String sheet, int row, int col, String value) {
        Row r = wb.getSheet(sheet).getRow(row);
        if (r.getCell(col) == null) r.createCell(col);
        r.getCell(col).setCellValue(value);
    }

    // ------------------------------------------------------------------
    // discrimination
    // ------------------------------------------------------------------

    @Test
    void aWorkbookWithAContractsSheetIsAV2Workbook() throws Exception {
        try (Workbook v2 = workbook(true); Workbook v1 = workbook(false)) {
            assertThat(ContractImportValidator.isV2Workbook(v2)).isTrue();
            assertThat(ContractImportValidator.isV2Workbook(v1)).isFalse();
        }
    }

    @Test
    void aWellFormedWorkbookHasNoErrors() throws Exception {
        try (Workbook wb = workbook(true)) {
            assertThat(errors(wb)).isEmpty();
        }
    }

    @Test
    void aWorkbookWithoutAContractsSheetIsRejectedBeforeAnythingElseIsRead() throws Exception {
        try (Workbook wb = workbook(false)) {
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getMessage)
                    .contains(Tuple.tuple("Contracts", "Sheet 'Contracts' is missing"));
        }
    }

    // ------------------------------------------------------------------
    // the Σ rule (R5) — gross, not net
    // ------------------------------------------------------------------

    /** Σ cheque amounts must equal Σ (line net + its VAT), the rule LeasePostingService enforces at post. */
    @Test
    void chequesThatDoNotAddUpToTheContractValueAreAnErrorShowingBothFigures() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 7, "20000.00");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Cheques", "Amount"));
            assertThat(errors(wb)).extracting(ImportErrorDTO::getMessage)
                    .anyMatch(m -> m.contains("51000.00") && m.contains("56000.00"));
        }
    }

    /**
     * The VAT-bearing contract is the one the brief's net-only rule let through:
     * 21,000 of rent plus 5% is 22,050, and a cheque grid that adds up to the NET
     * passes import validation and then fails bulk post.
     */
    @Test
    void aVatBearingContractIsMeasuredAgainstItsGrossNotItsNet() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 3, 7, "21000.00");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getMessage)
                    .anyMatch(m -> m.contains("SAMPLE-0002") && m.contains("22050.00"));
        }
    }

    /** A deposit line is never taxed, whatever its flag says — LeaseVat owns that rule. */
    @Test
    void aVatFlaggedDepositLineAddsNoVatToTheExpectedTotal() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 2, 15, "true");
            assertThat(errors(wb)).isEmpty();
        }
    }

    // ------------------------------------------------------------------
    // cross-sheet references
    // ------------------------------------------------------------------

    @Test
    void aChequeReferencingAnUnknownContractIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 0, "NOPE/1");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Cheques", "ContractNumber"));
        }
    }

    @Test
    void aContractWhoseUnitIsNotOnTheUnitsSheetIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 4, "999");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("UnitNumber");
        }
    }

    @Test
    void aContractWhoseRenterIsNotOnTheRentersSheetIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 5, "nobody@example.com");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("RenterEmail");
        }
    }

    @Test
    void aContractWithNoChequeRowsIsAWarningNotAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 3, 0, "SAMPLE-0001");
            set(wb, "Cheques", 3, 3, "100003");
            set(wb, "Cheques", 3, 7, "0.01");
            // SAMPLE-0002 now has no rows at all; SAMPLE-0001's total no longer matches, which
            // is a separate error — the warning is what this pins.
            assertThat(warnings(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Cheques", "ContractNumber"));
            assertThat(warnings(wb)).extracting(ImportErrorDTO::getMessage)
                    .anyMatch(m -> m.contains("SAMPLE-0002") && m.contains("cannot be posted"));
        }
    }

    // ------------------------------------------------------------------
    // dates
    // ------------------------------------------------------------------

    @Test
    void contractDateBeforeStartDateIsAllowedButEndBeforeStartIsNot() throws Exception {
        try (Workbook wb = workbook(true)) {
            assertThat(errors(wb)).isEmpty();          // the fixture already dates the contract before the start
            set(wb, "Contracts", 1, 8, "2026-09-01");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("EndDate");
        }
    }

    /** Break round 1: the same 50-year cap as the lease wizard and LeaseService. */
    @Test
    void aContractTermOverFiftyYearsIsARowError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 8, "2999-09-23");
            assertThat(errors(wb)).anyMatch(e -> "EndDate".equals(e.getField())
                    && e.getMessage().contains("at most 50 years")
                    && e.getMessage().contains("24/09/2026") && e.getMessage().contains("23/09/2999"));
        }
    }

    @Test
    void exactlyFiftyYearsIsNotATermError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 8, "2076-09-23");
            assertThat(errors(wb)).noneMatch(e -> e.getMessage().contains("at most 50 years"));
            set(wb, "Contracts", 1, 8, "2076-09-24");
            assertThat(errors(wb)).anyMatch(e -> e.getMessage().contains("at most 50 years"));
        }
    }

    /** The PACT exports print dd-MM-yyyy; a pasted cell must not be a parse failure. */
    @Test
    void theClientsOwnDateFormatIsAccepted() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 6, "11-09-2026");
            set(wb, "Contracts", 1, 7, "24/09/2026");
            assertThat(errors(wb)).isEmpty();
        }
    }

    @Test
    void anUnparseableDateNamesTheColumnAndTheExpectedFormat() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 7, "next tuesday");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("StartDate");
                        assertThat((String) t.toList().get(1)).contains("YYYY-MM-DD");
                    });
        }
    }

    // ------------------------------------------------------------------
    // cheque statuses and their dates
    // ------------------------------------------------------------------

    @Test
    void anUnknownChequeStatusIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 10, "SETTLED");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("Status");
        }
    }

    @Test
    void aClearedChequeWithoutAClearedDateIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 12, "");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("ClearedDate");
        }
    }

    /**
     * PACT's exports record a cheque's realisation, not the day it went to the bank,
     * so a sheet that gives only a cleared date is the ordinary case — it is banked
     * on the day it cleared rather than refused over a date nobody has (review I3).
     */
    @Test
    void aClearedPostDatedChequeWithoutADepositedDateIsBankedOnTheDayItCleared() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 11, "");
            assertThat(errors(wb)).isEmpty();
            assertThat(ContractImportValidator.depositedOnFor(ChequeMode.PDC, ChequeStatus.CLEARED,
                    null, LocalDate.of(2026, 9, 25), null))
                    .isEqualTo(LocalDate.of(2026, 9, 25));
        }
    }

    /** A cash or transfer receipt is never banked, so it never acquires a deposit date. */
    @Test
    void aReceiptThatIsNotAChequeIsNeverBanked() {
        assertThat(ContractImportValidator.depositedOnFor(ChequeMode.CASH, ChequeStatus.CLEARED,
                null, LocalDate.of(2026, 9, 25), null)).isNull();
    }

    /** A date the sheet DOES give is never overridden by the stand-in, in any branch. */
    @Test
    void anExplicitDepositedDateWins() {
        LocalDate typed = LocalDate.of(2026, 9, 24);
        assertThat(ContractImportValidator.depositedOnFor(ChequeMode.PDC, ChequeStatus.CLEARED,
                typed, LocalDate.of(2026, 9, 25), null)).isEqualTo(typed);
        assertThat(ContractImportValidator.depositedOnFor(ChequeMode.PDC, ChequeStatus.BOUNCED,
                typed, LocalDate.of(2026, 9, 25), LocalDate.of(2026, 9, 26))).isEqualTo(typed);
        assertThat(ContractImportValidator.depositedOnFor(ChequeMode.PDC, ChequeStatus.DEPOSITED,
                typed, null, null)).isEqualTo(typed);
    }

    @Test
    void aDepositedChequeWithoutADepositedDateIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 10, "DEPOSITED");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("DepositedDate");
        }
    }

    /** The bounce date has no stand-in: nothing else on the row says when it was returned. */
    @Test
    void aBouncedChequeNeedsItsBouncedDate() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 10, "BOUNCED");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("BouncedDate");
        }
    }

    @Test
    void aBouncedChequeWithOnlyItsBouncedDateIsBankedOnThatDay() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 10, "BOUNCED");
            set(wb, "Cheques", 2, 13, "2027-03-26");
            assertThat(errors(wb)).isEmpty();
            assertThat(ContractImportValidator.depositedOnFor(ChequeMode.PDC, ChequeStatus.BOUNCED,
                    null, null, LocalDate.of(2027, 3, 26)))
                    .isEqualTo(LocalDate.of(2027, 3, 26));
        }
    }

    @Test
    void aRegisteredChequeThatCarriesALifecycleDateIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 12, "2027-03-25");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("ClearedDate");
        }
    }

    @Test
    void lifecycleDatesMustRunInOrder() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 12, "2026-09-23");   // cleared before it was deposited
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("ClearedDate");
                        assertThat((String) t.toList().get(1)).contains("DepositedDate");
                    });
        }
    }

    /** Only a post-dated cheque is deposited; cash and transfers are received straight to CLEARED. */
    @Test
    void aNonChequeReceiptCannotBeDeposited() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 3, "");             // a CASH row carries no cheque number
            set(wb, "Cheques", 2, 9, "CASH");
            set(wb, "Cheques", 2, 10, "DEPOSITED");
            set(wb, "Cheques", 2, 11, "2027-03-25");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("Status");
                        assertThat((String) t.toList().get(1)).contains("CASH");
                    });
        }
    }

    @Test
    void anOnlineReceiptIsRefusedBecauseTheGatewayCreatesThoseRows() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 3, "");
            set(wb, "Cheques", 2, 9, "ONLINE");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("Mode");
        }
    }

    // ------------------------------------------------------------------
    // cheque numbers and sequence
    // ------------------------------------------------------------------

    @Test
    void twoChequeRowsOfOneContractCannotShareAChequeNumber() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 3, "100001");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("ChequeNumber");
                        assertThat((String) t.toList().get(1)).contains("100001");
                    });
        }
    }

    /** Different leases may reuse a number — ux_cheques_lease_number is per lease. */
    @Test
    void twoContractsMayReuseAChequeNumber() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 3, 3, "100001");
            assertThat(errors(wb)).isEmpty();
        }
    }

    @Test
    void aPostDatedChequeWithoutANumberIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 3, "");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("ChequeNumber");
        }
    }

    @Test
    void aCashReceiptCannotCarryAChequeNumber() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 9, "CASH");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("ChequeNumber");
                        assertThat((String) t.toList().get(1)).contains("CASH");
                    });
        }
    }

    @Test
    void aDuplicateSeqNoWithinAContractIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 2, 1, "1");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("SeqNo");
        }
    }

    // ------------------------------------------------------------------
    // lines
    // ------------------------------------------------------------------

    @Test
    void anUnknownChargeTypeCodeIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 11, "MAGIC");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("ChargeTypeCode");
        }
    }

    /** The catalogue is looked up case-insensitively (R8), so a lower-case code is fine. */
    @Test
    void aChargeTypeCodeIsMatchedWithoutRegardToCase() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 11, "rent");
            assertThat(errors(wb)).isEmpty();
        }
    }

    @Test
    void aDuplicateLineNoWithinAContractIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 2, 10, "1");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("LineNo");
        }
    }

    @Test
    void aDiscountLargerThanTheGrossIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 2, 14, "6000.00");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("DiscountAmount");
        }
    }

    @Test
    void aZeroGrossAmountIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 2, 13, "0");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("GrossAmount");
        }
    }

    /** external_contract_ref is varchar(64); a longer reference would fail at insert. */
    @Test
    void aContractNumberLongerThanTheColumnIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            String tooLong = "X".repeat(65);
            set(wb, "Contracts", 1, 0, tooLong);
            set(wb, "Cheques", 1, 0, tooLong);
            set(wb, "Cheques", 2, 0, tooLong);
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("ContractNumber");
        }
    }

    // ------------------------------------------------------------------
    // account names (R10) — resolved by name, never guessed
    // ------------------------------------------------------------------

    @Test
    void anUnknownMappingAccountNameIsAnErrorNamingTheCellAndTheValue() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Properties", 1, 9, "Bank Of Nowhere");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("Properties");
                        assertThat(t.toList().get(1)).isEqualTo("BankAccount");
                        assertThat((String) t.toList().get(2)).contains("Bank Of Nowhere");
                    });
        }
    }

    @Test
    void anAmbiguousMappingAccountNameIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            chart.put("sample bank - st1", new ContractImportValidator.AccountMatch(
                    UUID.randomUUID(), "Sample Bank - ST1", false, true, AccountType.ASSET, true));
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("BankAccount");
                        assertThat((String) t.toList().get(1)).contains("More than one");
                    });
        }
    }

    @Test
    void aGroupAccountCannotPlayARole() throws Exception {
        try (Workbook wb = workbook(true)) {
            chart.put("sample bank - st1", new ContractImportValidator.AccountMatch(
                    UUID.randomUUID(), "Sample Bank - ST1", true, true, AccountType.ASSET, false));
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("BankAccount");
                        assertThat((String) t.toList().get(1)).contains("group");
                    });
        }
    }

    @Test
    void anAccountOfTheWrongTypeForItsRoleIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Properties", 1, 9, "Rental Income ST1");   // income leaf as the BANK account
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("BankAccount");
                        assertThat((String) t.toList().get(1)).contains("ASSET");
                    });
        }
    }

    @Test
    void aRoleTheSheetLeavesBlankIsReportedAsUnmapped() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Properties", 1, 10, "");
            assertThat(warnings(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("PdcReceivableAccount");
                        assertThat((String) t.toList().get(1)).contains("PDC_RECEIVABLE");
                    });
        }
    }

    @Test
    void aLineCreditAccountTheChartDoesNotHaveIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 12, "Rental Income Nowhere");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Contracts", "CreditAccount"));
        }
    }

    /**
     * A RENT line credits ADVANCE_RENT, which is a liability: rent is unearned when
     * the contract posts. Pointing the override at the income leaf is the mistake
     * the brief's own sample made, and LeaseService throws on it — which in a bulk
     * import would lose the workbook instead of naming the cell.
     */
    @Test
    void aCreditAccountOfTheWrongTypeForItsChargeTypeIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 12, "Rental Income ST1");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("CreditAccount");
                        assertThat((String) t.toList().get(1)).contains("LIABILITY");
                    });
        }
    }

    @Test
    void anInactiveAccountCannotBeNamed() throws Exception {
        try (Workbook wb = workbook(true)) {
            chart.put("sample bank - st1", new ContractImportValidator.AccountMatch(
                    UUID.randomUUID(), "Sample Bank - ST1", false, false, AccountType.ASSET, false));
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("BankAccount");
                        assertThat((String) t.toList().get(1)).contains("inactive");
                    });
        }
    }

    @Test
    void aChequeDebitAccountTheChartDoesNotHaveIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Cheques", 1, 6, "Bank Of Nowhere");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Cheques", "DebitAccount"));
        }
    }

    // ------------------------------------------------------------------
    // duplicates, in the sheet and in the database (R10)
    // ------------------------------------------------------------------

    @Test
    void aPropertyNamedTwiceInTheSheetIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            row(wb.getSheet("Properties"), 2, "Sample Tower", "", "DUBAI", "", "RESIDENTIAL", "");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Properties", "PropertyName"));
        }
    }

    /** Ruling 10 Dec 2026: an existing property is used, not refused, when its columns agree with its ledgers. */
    @Test
    void aPropertyThatAlreadyExistsInTheOrganisationIsReused() throws Exception {
        try (Workbook wb = workbook(true)) {
            existingProperties.add("sample tower");
            com.datagami.rentaxis.core.service.importpreview.ImportPlan plan =
                    new com.datagami.rentaxis.core.service.importpreview.ImportPlan();
            assertThat(validator(LATER_TODAY).validate(wb, lookups(), plan).errors()).isEmpty();
            assertThat(plan.rows()).filteredOn(r -> r.kind() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.PROPERTY)
                    .singleElement().satisfies(r -> {
                        assertThat(r.action()).isEqualTo(com.datagami.rentaxis.core.service.importpreview.ImportPlan.Action.REUSE);
                        assertThat(r.reason()).contains("not changed");
                    });
            // Blank columns are fine: the property keeps its own ledgers.
            for (int c = 6; c <= 11; c++) set(wb, "Properties", 1, c, "");
            assertThat(errors(wb)).isEmpty();
            // No "taken from the template" warnings for a property whose ledgers are its own.
            assertThat(warnings(wb)).noneMatch(w -> "import.roleFromTemplate".equals(w.getCode()));
        }
    }

    /** An import never remaps an existing property's ledgers: a column naming another leaf is a row error. */
    @Test
    void aColumnNamingAnotherLeafForAnExistingPropertyIsRefused() throws Exception {
        try (Workbook wb = workbook(true)) {
            existingProperties.add("sample tower");
            set(wb, "Properties", 1, 6, "Admin Fee - ST1");
            assertThat(errors(wb)).singleElement().satisfies(e -> {
                assertThat(e.getSheet()).isEqualTo("Properties");
                assertThat(e.getField()).isEqualTo("RentalIncomeAccount");
                assertThat(e.getMessage()).contains("already maps RENTAL_INCOME to 'Rental Income ST1'")
                        .contains("never remaps");
            });
        }
        try (Workbook wb = workbook(true)) {
            // A role the property has no account for: naming one would still change its ledgers.
            existingProperties.clear();
            existingProperties.add("sample tower");
            existingMappings.remove(AccountRole.BANK);
            assertThat(errors(wb)).singleElement().satisfies(e -> {
                assertThat(e.getField()).isEqualTo("BankAccount");
                assertThat(e.getMessage()).contains("has no account for BANK");
            });
        }
    }

    @Test
    void aPropertyNameTheOrganisationUsesTwiceIsRefused() throws Exception {
        try (Workbook wb = workbook(true)) {
            existingProperties.add("sample tower");
            existingProperties.add("Sample Tower");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> assertThat((String) t.toList().get(1)).contains("2 properties of this organisation"));
        }
    }

    @Test
    void aRenterEmailTwoRentersShareIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            existingRenterEmails.add("sample.renter.one@example.com");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Renters", "Email"));
        }
    }

    /** S16-10: a later workbook lists a renter an earlier, posted workbook created — matched, not refused. */
    @Test
    void aRenterAnEarlierPostedWorkbookCreatedIsMatched() throws Exception {
        try (Workbook wb = workbook(true)) {
            reusableRenters.put("sample.renter.one@example.com", "Sample  renter one");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getSheet).doesNotContain("Renters");
        }
    }

    /** S16-10: …or does not list them at all and names them only on Contracts — matched by email (ruling 10 Dec 2026). */
    @Test
    void aContractMayNameAnExistingRenterByEmail() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Renters", 1, 2, "someone.else@example.com");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Contracts", "RenterEmail"));
            reusableRenters.put("sample.renter.one@example.com", "Sample Renter One");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .doesNotContain(Tuple.tuple("Contracts", "RenterEmail"));
            set(wb, "Contracts", 0, 17, "RenterName");
            set(wb, "Contracts", 1, 17, "Somebody Else");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .doesNotContain(Tuple.tuple("Contracts", "RenterEmail"));
            assertThat(warnings(wb)).extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Contracts", "RenterName"));
        }
    }

    /** As #524: an existing renter's email under another name is used, with a warning; the renter is not renamed. */
    @Test
    void anExistingRentersEmailUnderAnotherNameIsAWarning() throws Exception {
        try (Workbook wb = workbook(true)) {
            reusableRenters.put("sample.renter.one@example.com", "Somebody Else");
            assertThat(errors(wb)).filteredOn(e -> "Renters".equals(e.getSheet())).isEmpty();
            assertThat(warnings(wb)).filteredOn(e -> "Renters".equals(e.getSheet()))
                    .singleElement().satisfies(e -> assertThat(e.getMessage()).contains("Somebody Else"));
        }
    }

    /** R1 P3-3: VAT contracts into an organisation with no TRN import, with a warning that later credit notes need it. */
    @Test
    void vatContractsWithoutATrnWarn() throws Exception {
        try (Workbook wb = workbook(true)) {
            assertThat(warnings(wb)).noneMatch(w -> "VatApplicable".equals(w.getField()));
            hasTrn = false;
            assertThat(warnings(wb)).filteredOn(w -> "VatApplicable".equals(w.getField())).singleElement()
                    .satisfies(w -> assertThat(w.getMessage()).contains("no TRN"));
            assertThat(errors(wb)).noneMatch(e -> "VatApplicable".equals(e.getField()));
        }
    }

    /** Client request 2026-10-29: a tenant needs an email and a mobile, in the import as on the form. */
    @Test
    void aRenterWithoutAMobileIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Renters", 1, 3, "");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .contains(Tuple.tuple("Renters", 2, "Phone", "Mobile is required"));
            set(wb, "Renters", 1, 3, "call the office");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .contains(Tuple.tuple("Renters", 2, "Phone", "Mobile may contain only digits, spaces, +, - and parentheses (7-15 digits)"));
            set(wb, "Renters", 1, 3, "\u00A0");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getRow, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .as("a cell holding only a non-breaking space is empty")
                    .contains(Tuple.tuple("Renters", 2, "Phone", "Mobile is required"));
            set(wb, "Renters", 1, 3, "٠٥٠ ١٢٣ ٤٥٦٧");
            assertThat(errors(wb)).noneMatch(e -> "Phone".equals(e.getField()));
        }
    }

    @Test
    void aRenterEmailRepeatedInTheSheetIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Renters", 2, 2, "sample.renter.one@example.com");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Renters", "Email"));
        }
    }

    @Test
    void aUnitListedTwiceOnTheUnitsSheetIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Units", 2, 2, "101");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Units", "UnitNumber"));
        }
    }

    // ------------------------------------------------------------------
    // one live tenancy per unit
    // ------------------------------------------------------------------

    /** Two contracts on one unit would be two live tenancies the moment the batch posts. */
    @Test
    void twoContractsOnOneUnitIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 3, 4, "101");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("UnitNumber");
                        assertThat((String) t.toList().get(1)).contains("SAMPLE-0001");
                    });
        }
    }

    private com.datagami.rentaxis.domain.entity.Lease openLease(String email, String start, String end) {
        com.datagami.rentaxis.domain.entity.Renter r = new com.datagami.rentaxis.domain.entity.Renter();
        r.setEmail(email);
        r.setNameEn("Existing Renter");
        com.datagami.rentaxis.domain.entity.Lease l = new com.datagami.rentaxis.domain.entity.Lease();
        l.setId(UUID.randomUUID());
        l.setRenter(r);
        l.setStartDate(java.time.LocalDate.parse(start));
        l.setEndDate(java.time.LocalDate.parse(end));
        l.setStatus(com.datagami.rentaxis.domain.entity.enums.LeaseStatus.ACTIVE);
        return l;
    }

    private com.datagami.rentaxis.domain.entity.Unit existingUnit101() {
        existingProperties.add("sample tower");
        com.datagami.rentaxis.domain.entity.Unit u = new com.datagami.rentaxis.domain.entity.Unit();
        u.setId(UUID.randomUUID());
        u.setUnitNumber("101");
        u.setType(com.datagami.rentaxis.domain.entity.enums.UnitType.BHK1);
        u.setExpectedRent(new java.math.BigDecimal("60000"));
        existingUnits.put("sample tower||101", u);
        return u;
    }

    /** Ruling 10 Dec 2026, as #524: an overlapping different open contract on the existing unit is an error. */
    @Test
    void anOverlappingContractOnAnExistingUnitIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            com.datagami.rentaxis.domain.entity.Unit u = existingUnit101();
            openLeases.put(u.getId(), List.of(openLease("someone.else@example.com", "2026-01-01", "2026-12-31")));
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("UnitNumber");
                        assertThat((String) t.toList().get(1)).contains("Existing Renter").contains("overlaps it");
                    });
        }
    }

    /** …and the same contract (renter and dates) is skipped, with its cheque rows, and says so. */
    @Test
    void theSameContractOnAnExistingUnitIsSkippedWithItsCheques() throws Exception {
        try (Workbook wb = workbook(true)) {
            com.datagami.rentaxis.domain.entity.Unit u = existingUnit101();
            openLeases.put(u.getId(), List.of(openLease("sample.renter.one@example.com", "2026-09-24", "2027-09-23")));
            com.datagami.rentaxis.core.service.importpreview.ImportPlan plan =
                    new com.datagami.rentaxis.core.service.importpreview.ImportPlan();
            var outcome = validator(LATER_TODAY).validate(wb, lookups(), plan);
            assertThat(outcome.errors()).isEmpty();
            assertThat(outcome.warnings()).anySatisfy(w -> assertThat(w.getMessage()).contains("not imported again"));
            var p = plan.finish(outcome.errors(), outcome.warnings());
            assertThat(p.summary().get(com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.CONTRACT))
                    .isEqualTo(new com.datagami.rentaxis.core.service.importpreview.ImportPlan.Counts(1, 0, 1, 0));
            assertThat(p.summary().get(com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.CHEQUE))
                    .isEqualTo(new com.datagami.rentaxis.core.service.importpreview.ImportPlan.Counts(1, 0, 2, 0));
            assertThat(p.summary().get(com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.UNIT))
                    .isEqualTo(new com.datagami.rentaxis.core.service.importpreview.ImportPlan.Counts(1, 1, 0, 0));
        }
    }

    /** The differences an existing unit's row carries are listed, not applied. */
    @Test
    void anExistingUnitsDifferencesAreListed() throws Exception {
        try (Workbook wb = workbook(true)) {
            existingUnit101();
            set(wb, "Units", 1, 5, "65000");
            com.datagami.rentaxis.core.service.importpreview.ImportPlan plan =
                    new com.datagami.rentaxis.core.service.importpreview.ImportPlan();
            validator(LATER_TODAY).validate(wb, lookups(), plan);
            assertThat(plan.rows()).filteredOn(r -> r.kind() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Kind.UNIT
                            && r.action() == com.datagami.rentaxis.core.service.importpreview.ImportPlan.Action.REUSE)
                    .singleElement().satisfies(r -> assertThat(r.differences()).containsExactly(
                            new com.datagami.rentaxis.core.service.importpreview.ImportPlan.Difference(
                                    "ExpectedRent", "65,000.00", "60,000.00")));
        }
    }

    // ------------------------------------------------------------------
    // one ContractNumber is one contract (review C1)
    // ------------------------------------------------------------------

    /**
     * The exact silent merge the review found: two DIFFERENT contracts typed with
     * one number became ONE lease on the first one's unit, holding both contracts'
     * lines, with the second renter never leased and their unit never claimed. The
     * Sigma guard passed because both sides merged under the same key.
     */
    @Test
    void twoDifferentContractsTypedWithOneNumberAreRefused() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 3, 0, "SAMPLE-0001");   // row 4 is a different contract
            set(wb, "Cheques", 3, 0, "SAMPLE-0001");
            set(wb, "Cheques", 3, 1, "3");

            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("Contracts");
                        assertThat((String) t.toList().get(2)).contains("SAMPLE-0001");
                        assertThat((String) t.toList().get(2)).contains("row 2");
                    });
            // And ONLY that: the merged contract's lines and cheques no longer add
            // up either, but a second error about money would send the accountant
            // to the wrong cell entirely (review M7).
            assertThat(errors(wb)).extracting(ImportErrorDTO::getMessage)
                    .noneMatch(m -> m.contains("but the contract's lines come to"));
        }
    }

    /**
     * A contract whose identity is broken gets no SECOND complaint about its money.
     * Merged under one number its lines and cheques will not agree, but that
     * arithmetic is a consequence of the merge, not a fault in the figures, and
     * sending the accountant to a cheque cell would be sending them to the wrong
     * one (review M7).
     */
    @Test
    void aContractWithAHeaderConflictReportsNoChequeMismatch() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 3, 0, "SAMPLE-0001");
            set(wb, "Cheques", 3, 0, "SAMPLE-0001");
            set(wb, "Cheques", 3, 1, "3");
            set(wb, "Cheques", 3, 7, "19999.00");   // and now the merged sides really do differ

            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("UnitNumber");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getMessage)
                    .noneMatch(m -> m.contains("but the contract's lines come to"));
        }
    }

    /** The conflicting cell is named, not just the row. */
    @Test
    void aLaterRowThatContradictsItsContractsHeaderNamesTheColumn() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 2, 4, "102");          // line 2 claims a different unit
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getSheet, ImportErrorDTO::getField)
                    .contains(Tuple.tuple("Contracts", "UnitNumber"));
        }
    }

    @Test
    void aLaterRowThatContradictsTheHeaderDatesIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 2, 7, "2026-10-15");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("StartDate");
        }
    }

    /** Blank is how a continuation row is meant to look, and stays fine. */
    @Test
    void aLaterRowRepeatingTheHeaderVerbatimIsFine() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 2, 2, "Sample Tower");
            set(wb, "Contracts", 2, 4, "101");
            set(wb, "Contracts", 2, 5, "sample.renter.one@example.com");
            set(wb, "Contracts", 2, 6, "2026-09-11");
            assertThat(errors(wb)).isEmpty();
        }
    }

    /** A number this organisation already imported would be a second lease for one contract. */
    @Test
    void aContractNumberTheOrganisationAlreadyHoldsIsAnError() throws Exception {
        try (Workbook wb = workbook(true)) {
            existingContractRefs.put("SAMPLE-0001", "import batch 'September cut-over' (REVERSED)");
            assertThat(errors(wb))
                    .extracting(ImportErrorDTO::getField, ImportErrorDTO::getMessage)
                    .anySatisfy(t -> {
                        assertThat(t.toList().get(0)).isEqualTo("ContractNumber");
                        assertThat((String) t.toList().get(1)).contains("September cut-over");
                    });
        }
    }

    /** M7: a structural error must not also fire a misleading Sigma error. */
    @Test
    void anOverLongContractNumberDoesNotAlsoReportAChequeMismatch() throws Exception {
        try (Workbook wb = workbook(true)) {
            String tooLong = "X".repeat(65);
            set(wb, "Contracts", 1, 0, tooLong);
            set(wb, "Contracts", 2, 0, tooLong);
            set(wb, "Cheques", 1, 0, tooLong);
            set(wb, "Cheques", 2, 0, tooLong);
            assertThat(errors(wb)).extracting(ImportErrorDTO::getField).contains("ContractNumber");
            assertThat(errors(wb)).extracting(ImportErrorDTO::getMessage)
                    .noneMatch(m -> m.contains("but the contract's lines come to"));
        }
    }

    // ------------------------------------------------------------------
    // the grid that came back is the grid that went in
    // ------------------------------------------------------------------

    /**
     * Half a grid stamped with its replay instructions and half not would be a
     * batch that posts some cheques on the days they really moved and the rest on
     * the day somebody clicked Post (review M4).
     */
    @Test
    void aGridThatComesBackADifferentLengthIsRefusedRatherThanHalfStamped() {
        org.assertj.core.api.Assertions.assertThatCode(
                        () -> ContractImportPersistService.requireWholeGrid("SAMPLE-0001", 3, 3))
                .doesNotThrowAnyException();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> ContractImportPersistService.requireWholeGrid("SAMPLE-0001", 3, 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SAMPLE-0001")
                .hasMessageContaining("partial grid");
    }

    // ------------------------------------------------------------------
    // every error carries its address
    // ------------------------------------------------------------------

    @Test
    void everyErrorNamesItsSheetRowAndColumn() throws Exception {
        try (Workbook wb = workbook(true)) {
            set(wb, "Contracts", 1, 11, "MAGIC");
            set(wb, "Cheques", 1, 10, "SETTLED");
            set(wb, "Properties", 1, 9, "Bank Of Nowhere");
            assertThat(errors(wb)).isNotEmpty().allSatisfy(e -> {
                assertThat(e.getSheet()).isNotBlank();
                assertThat(e.getRow()).isGreaterThan(0);
                assertThat(e.getField()).isNotBlank();
                assertThat(e.getMessage()).isNotBlank();
            });
        }
    }
}
