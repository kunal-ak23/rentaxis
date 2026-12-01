package com.datagami.rentaxis.core.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CsvLineTest {

    @Test
    void quotedCellsKeepTheirCommasAndDoubledQuotes() {
        assertThat(CsvLine.split("\"Tower A, Block 1\",101,\"say \"\"hi\"\"\",,"))
                .containsExactly("Tower A, Block 1", "101", "say \"hi\"", "", "");
    }

    @Test
    void plainCellsSplitOnCommasAndKeepSpaces() {
        assertThat(CsvLine.split(" a ,b,")).containsExactly(" a ", "b", "");
        assertThat(CsvLine.split("")).containsExactly("");
    }

    @Test
    void headerKeysIgnoreCaseSpacesAndABracketedUnit() {
        assertThat(UnitCsvImportService.fieldOf("Size (sqft)")).isEqualTo("size");
        assertThat(UnitCsvImportService.fieldOf("Expected Rent (AED)")).isEqualTo("rent");
        assertThat(UnitCsvImportService.fieldOf("Parking Spots")).isEqualTo("parking");
        assertThat(UnitCsvImportService.fieldOf("Notes")).isNull();
        assertThat(UnitCsvImportService.fieldOf("Size (m2)")).isNull();
    }
}
