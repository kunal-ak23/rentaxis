package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.domain.entity.enums.AreaUnit;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PR #524 review: the Units tab's CSV upload takes an optional AreaUnit column (SQFT /
 * SQM, blank SQFT), read by header name, and converts the size to square feet the way
 * the portfolio workbook does. A file with the older SizeSqft header and no AreaUnit
 * column reads as before.
 */
class UnitCsvImportAreaUnitTest {

    private static UnitCsvImportService.Parsed parse(String csv) throws Exception {
        return UnitCsvImportService.parse(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aSizeInSquareMetresIsStoredInSquareFeet_andTheUnitRemembersSqm() throws Exception {
        UnitCsvImportService.Parsed p = parse("""
                UnitNumber,Size,AreaUnit
                101,79,SQM
                102,850,sqft
                103,900,
                """);
        assertThat(p.errors()).isEmpty();
        assertThat(p.rows().get(0).unit().getSizeSqft()).isEqualByComparingTo("850.35");
        assertThat(p.rows().get(0).unit().getAreaUnit()).isEqualTo(AreaUnit.SQM);
        assertThat(p.rows().get(1).unit().getSizeSqft()).isEqualByComparingTo("850");
        assertThat(p.rows().get(1).unit().getAreaUnit()).isEqualTo(AreaUnit.SQFT);
        assertThat(p.rows().get(2).unit().getAreaUnit()).isEqualTo(AreaUnit.SQFT);
    }

    @Test
    void theOldSizeSqftHeaderStillReadsAsSquareFeet() throws Exception {
        UnitCsvImportService.Parsed byName = parse("""
                Building,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status
                ,101,BHK1,850,60000,VACANT
                """);
        assertThat(byName.errors()).isEmpty();
        assertThat(byName.rows().get(0).unit().getSizeSqft()).isEqualByComparingTo("850");
        assertThat(byName.rows().get(0).unit().getAreaUnit()).isEqualTo(AreaUnit.SQFT);

        UnitCsvImportService.Parsed positional = parse("""
                unitNumber,type,sizeSqft,expectedRent,status
                101,BHK1,850,60000,VACANT
                """);
        assertThat(positional.errors()).isEmpty();
        assertThat(positional.rows().get(0).unit().getSizeSqft()).isEqualByComparingTo("850");
    }

    @Test
    void anUnknownAreaUnitOrABadSizeIsARowError() throws Exception {
        UnitCsvImportService.Parsed p = parse("""
                UnitNumber,Size,AreaUnit
                101,79,acres
                102,abc,SQM
                103,0,SQM
                """);
        assertThat(p.rows()).isEmpty();
        assertThat(p.errors()).containsExactly(
                "Row 2: AreaUnit 'acres' is not SQFT or SQM (blank is SQFT)",
                "Row 3: Invalid Size 'abc'",
                "Row 4: " + UnitRules.sizeProblem(java.math.BigDecimal.ZERO));
    }
}
