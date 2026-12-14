package com.datagami.rentaxis.core.util;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

class UnitFloorsTest {

    @Test
    void readsTheFloorFromTheUnitNumber() {
        assertThat(UnitFloors.floorOf("07-01")).isEqualTo("7");
        assertThat(UnitFloors.floorOf("702")).isEqualTo("7");
        assertThat(UnitFloors.floorOf("1203")).isEqualTo("12");
        assertThat(UnitFloors.floorOf("M-1501")).isEqualTo("15");
        assertThat(UnitFloors.floorOf("B1204")).isEqualTo("12");
        assertThat(UnitFloors.floorOf("00-01")).isEqualTo("0");
        assertThat(UnitFloors.floorOf("Shop 1")).isEqualTo("Shop");
        assertThat(UnitFloors.floorOf("12")).isEmpty();
        assertThat(UnitFloors.floorOf(null)).isEmpty();
    }

    @Test
    void lettersInAFloorAreKeptAsWritten() {
        assertThat(UnitFloors.floorOf("G-01")).isEqualTo("G");
        assertThat(UnitFloors.floorOf("M-02")).isEqualTo("M");
        assertThat(UnitFloors.floorOf("B1-03")).isEqualTo("B1");
        assertThat(UnitFloors.floorOf("B01-03")).isEqualTo("B01");
    }

    /** "07-01" and "702" are one floor, so the filter lists it once and finds both. */
    @Test
    void numberedFloorsWrittenDifferentlyAreOneFloor() {
        TreeSet<String> floors = new TreeSet<>(UnitFloors.FLOOR_ORDER);
        for (String n : List.of("07-01", "702", "08-01", "G-01", "1001")) {
            floors.add(UnitFloors.floorOf(n));
        }
        assertThat(floors).containsExactly("7", "8", "10", "G");
    }

    /** Equal by value but spelt differently: two entries, never one swallowing the other. */
    @Test
    void floorOrderNeverMergesDistinctLabels() {
        TreeSet<String> floors = new TreeSet<>(UnitFloors.FLOOR_ORDER);
        floors.addAll(List.of("B1", "B01", "", "2", "G"));
        assertThat(floors).containsExactly("2", "B01", "B1", "G", "");
    }
}
