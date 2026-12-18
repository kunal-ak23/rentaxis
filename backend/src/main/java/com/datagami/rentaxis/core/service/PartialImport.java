package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Partial import of the portfolio workbook (ruling 15 Dec 2026): Approve imports the
 * valid rows and leaves out the rest, with the reason for each.
 *
 * <p>A row left out takes with it every row that needs it, and says so:</p>
 * <ul>
 *   <li>a Properties row: the Units, Tenancy Contracts and Parking rows of that property;</li>
 *   <li>a Units row: the contracts and parking bays of that unit;</li>
 *   <li>a Tenants row: that tenant's contracts;</li>
 *   <li>a Tenancy Contracts row: its Cheques rows;</li>
 *   <li>a Cheques row: its contract, and so all of that contract's cheques. A contract
 *       is imported with all its cheques or not at all (the posting's own rule: the
 *       cheques add up to the contract). Not a contract already in the system (review
 *       r1, #559): nothing of it is imported again, so a bad Cheques row of it is left
 *       out on its own and its other rows' status changes still apply.</li>
 * </ul>
 *
 * <p>The rows that stay are imported by the persist phase exactly as before: the rows
 * left out are removed from the workbook in memory first ({@link #remove}), so the
 * persist and the postings it makes are unchanged. The links are the importers' own
 * keys: a property by name, a unit by property, building and number, a tenant by email,
 * a contract by property, unit and tenant email (the Cheques sheet's key).</p>
 */
public final class PartialImport {

    /** The code of a "not added because …" row, translated by the web ({@code ImportErrors.import_notAdded}). */
    public static final String NOT_ADDED_CODE = "import.notAdded";

    /** The code of a contract left out because one of its cheques is ({@code ImportErrors.import_notAddedCheque}). */
    public static final String NOT_ADDED_CHEQUE_CODE = "import.notAddedCheque";

    /** The column the not-added download adds to every sheet. */
    public static final String REASON_HEADER = "Reason";

    private PartialImport() {
    }

    /** A sheet row as the errors name it: the sheet's name in the file, the 1-based row. */
    public record Ref(String sheet, int row) {
    }

    /** Which rows need which, read from the workbook alone. */
    public static final class Graph {
        private final Map<Ref, Set<Ref>> parents = new LinkedHashMap<>();
        private final Map<Ref, Set<Ref>> children = new LinkedHashMap<>();
        /** A Cheques row and the contract rows it pays (normally one). */
        private final Map<Ref, Set<Ref>> chequeContracts = new HashMap<>();
        private final Set<String> sheets = new LinkedHashSet<>();
        private final Map<String, String> kinds = new HashMap<>();

        private void link(Ref child, Ref parent) {
            if (parent == null || child.equals(parent)) return;
            parents.computeIfAbsent(child, k -> new LinkedHashSet<>()).add(parent);
            children.computeIfAbsent(parent, k -> new LinkedHashSet<>()).add(child);
        }

        private void sheet(Sheet s, String kind) {
            if (s == null) return;
            sheets.add(s.getSheetName());
            kinds.put(s.getSheetName(), kind);
        }

        /** Whether a row of this sheet can be left out on its own. */
        public boolean knows(String sheet) {
            return sheet != null && sheets.contains(sheet);
        }

        public Set<Ref> parentsOf(Ref r) {
            return parents.getOrDefault(r, Set.of());
        }

        public Set<Ref> childrenOf(Ref r) {
            return children.getOrDefault(r, Set.of());
        }

        Set<Ref> contractsPaidBy(Ref cheque) {
            return chequeContracts.getOrDefault(cheque, Set.of());
        }

        /** "property", "unit", "tenant", "contract", "cheque", "parking bay". */
        String kindOf(String sheet) {
            return kinds.getOrDefault(sheet, "row");
        }
    }

    /** The links of a portfolio (v1) workbook. */
    public static Graph graph(Workbook wb) {
        Graph g = new Graph();
        Sheet properties = wb.getSheet("Properties");
        Sheet units = wb.getSheet("Units");
        Sheet tenants = PortfolioSheets.tenants(wb);
        Sheet contracts = PortfolioSheets.contracts(wb);
        Sheet cheques = wb.getSheet("Cheques");
        Sheet parking = PortfolioSheets.parking(wb);
        g.sheet(properties, "property");
        g.sheet(units, "unit");
        g.sheet(tenants, "tenant");
        g.sheet(contracts, "contract");
        g.sheet(cheques, "cheque");
        g.sheet(parking, "parking bay");

        // The first row of a name is the one the import creates; a repeat is refused on
        // its own row and takes nothing with it.
        Map<String, Ref> propertyRow = new HashMap<>();
        if (properties != null) {
            for (int i = 1; i <= properties.getLastRowNum(); i++) {
                Row row = properties.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                String name = SheetCells.getCellString(row, 0);
                if (!name.isEmpty()) propertyRow.putIfAbsent(SheetCells.nameKey(name), new Ref(properties.getSheetName(), i + 1));
            }
        }

        Map<String, Ref> unitRow = new HashMap<>();
        Map<String, List<Ref>> unitRowsByNumber = new HashMap<>();
        if (units != null) {
            UnitsSheetColumns cols = UnitsSheetColumns.of(units);
            for (int i = 1; i <= units.getLastRowNum(); i++) {
                Row row = units.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                Ref ref = new Ref(units.getSheetName(), i + 1);
                UnitsSheetColumns.Cells c = cols.read(row);
                g.link(ref, propertyRow.get(SheetCells.nameKey(c.property())));
                if (c.unitNumber().isEmpty()) continue;
                unitRow.putIfAbsent(unitKey(c.property(), c.building(), c.unitNumber()), ref);
                unitRowsByNumber.computeIfAbsent(SheetCells.nameKey(c.property()) + "|" + UnitRules.normalise(c.unitNumber()),
                        k -> new ArrayList<>()).add(ref);
            }
        }

        Map<String, Ref> tenantRow = new HashMap<>();
        if (tenants != null) {
            for (int i = 1; i <= tenants.getLastRowNum(); i++) {
                Row row = tenants.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row)) continue;
                String email = SheetCells.getCellString(row, 2);
                if (!email.isEmpty()) tenantRow.putIfAbsent(SheetCells.nameKey(email), new Ref(tenants.getSheetName(), i + 1));
            }
        }

        Map<String, List<Ref>> contractRows = new HashMap<>();
        if (contracts != null) {
            SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(contracts);
            for (int i = 1; i <= contracts.getLastRowNum(); i++) {
                Row row = contracts.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row) || PortfolioSheets.vacantContract(row, hi)) continue;
                Ref ref = new Ref(contracts.getSheetName(), i + 1);
                String property = SheetCells.cell(row, hi, "PropertyName");
                String unit = SheetCells.cell(row, hi, "UnitNumber");
                String email = SheetCells.cell(row, hi, "RenterEmail");
                g.link(ref, propertyRow.get(SheetCells.nameKey(property)));
                g.link(ref, unitRow.get(unitKey(property, SheetCells.cell(row, hi, "BuildingName"), unit)));
                g.link(ref, tenantRow.get(SheetCells.nameKey(email)));
                contractRows.computeIfAbsent(PortfolioImportService.leaseKey(property, unit, email),
                        k -> new ArrayList<>()).add(ref);
            }
        }

        if (cheques != null) {
            SheetCells.HeaderIndex hi = new SheetCells.HeaderIndex(cheques);
            for (int i = 1; i <= cheques.getLastRowNum(); i++) {
                Row row = cheques.getRow(i);
                if (row == null || SheetCells.isRowEmpty(row) || PortfolioSheets.vacantCheque(row, hi)) continue;
                Ref ref = new Ref(cheques.getSheetName(), i + 1);
                String key = PortfolioImportService.leaseKey(SheetCells.cell(row, hi, "PropertyName"),
                        SheetCells.cell(row, hi, "UnitNumber"), SheetCells.cell(row, hi, "RenterEmail"));
                for (Ref contract : contractRows.getOrDefault(key, List.of())) {
                    g.link(ref, contract);
                    g.chequeContracts.computeIfAbsent(ref, k -> new LinkedHashSet<>()).add(contract);
                }
            }
        }

        if (parking != null) {
            for (ParkingSheet.Row r : ParkingSheet.read(parking, new ArrayList<>())) {
                Ref ref = new Ref(parking.getSheetName(), r.rowNum());
                g.link(ref, propertyRow.get(SheetCells.nameKey(r.property())));
                if (r.unit() == null || r.unit().isBlank()) continue;
                if (r.building() != null && !r.building().isBlank()) {
                    g.link(ref, unitRow.get(unitKey(r.property(), r.building(), r.unit())));
                } else {
                    for (Ref u : unitRowsByNumber.getOrDefault(SheetCells.nameKey(r.property()) + "|"
                            + UnitRules.normalise(r.unit()), List.of())) {
                        g.link(ref, u);
                    }
                }
            }
        }
        return g;
    }

    private static String unitKey(String property, String building, String unit) {
        return SheetCells.nameKey(property) + "|" + SheetCells.nameKey(building) + "|" + UnitRules.normalise(unit);
    }

    /**
     * Leaves out every row that needs a row in {@code roots}, and every contract one of
     * whose cheques is left out, adding each to {@code dropped}.
     *
     * @return one "Not added: …" row per row it left out, naming the row it needed
     */
    public static List<ImportErrorDTO> spread(Graph g, Set<Ref> dropped, Collection<Ref> roots) {
        return spread(g, dropped, roots, Set.of());
    }

    /**
     * As {@link #spread(Graph, Set, Collection)}; a Cheques row left out does not take
     * a contract in {@code existing} (one already in the system) with it.
     */
    public static List<ImportErrorDTO> spread(Graph g, Set<Ref> dropped, Collection<Ref> roots, Set<Ref> existing) {
        List<ImportErrorDTO> out = new ArrayList<>();
        Deque<Ref> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            Ref r = queue.poll();
            for (Ref contract : g.contractsPaidBy(r)) {
                if (existing.contains(contract)) continue;
                if (dropped.add(contract)) {
                    out.add(notAdded(contract, r, NOT_ADDED_CHEQUE_CODE, "Not added: its cheque on " + r.sheet() + " row "
                            + r.row() + " is not added, and a contract is imported with all its cheques or not at all."));
                    queue.add(contract);
                }
            }
            for (Ref child : g.childrenOf(r)) {
                if (dropped.add(child)) {
                    out.add(notAdded(child, r, NOT_ADDED_CODE, "Not added: its " + g.kindOf(r.sheet()) + " (" + r.sheet() + " row "
                            + r.row() + ") is not added."));
                    queue.add(child);
                }
            }
        }
        return out;
    }

    private static ImportErrorDTO notAdded(Ref row, Ref because, String code, String message) {
        ImportErrorDTO e = new ImportErrorDTO(row.sheet(), row.row(), null, message);
        e.setCode(code);
        e.setArgs(Map.of("sheet", row.sheet(), "row", String.valueOf(row.row()),
                "parentSheet", because.sheet(), "parentRow", String.valueOf(because.row())));
        return e;
    }

    /**
     * A not-added reason in the caller's language: the cascade codes have Arabic text
     * (the web's ImportErrors.import_notAdded / import_notAddedCheque); anything else
     * is its message.
     */
    public static String reasonText(ImportErrorDTO e, boolean arabic) {
        Map<String, String> a = e.getArgs();
        if (!arabic || e.getCode() == null || a == null) return e.getMessage();
        return switch (e.getCode()) {
            case NOT_ADDED_CODE -> "لم يُضف: يحتاج إلى السطر " + a.get("parentRow") + " من " + a.get("parentSheet")
                    + "، وهذا السطر لم يُضف.";
            case NOT_ADDED_CHEQUE_CODE -> "لم يُضف: الشيك الخاص به في السطر " + a.get("parentRow") + " من "
                    + a.get("parentSheet") + " لم يُضف، والعقد يُستورد مع جميع شيكاته أو لا يُستورد.";
            default -> e.getMessage();
        };
    }

    /** Takes the rows out of the workbook (in memory); the importers skip a missing row. */
    public static void remove(Workbook wb, Collection<Ref> rows) {
        for (Ref r : rows) {
            Sheet s = wb.getSheet(r.sheet());
            if (s == null || r.row() < 2) continue;
            Row row = s.getRow(r.row() - 1);
            if (row != null) s.removeRow(row);
        }
    }

    /**
     * The download of the rows not added (ruling 15 Dec 2026): the workbook with, on
     * each of its import sheets, only the rows not added and the rows they need, with
     * a {@value #REASON_HEADER} column saying why. The rows they need are kept so the
     * file uploads on its own: they were imported (or already existed), so uploading
     * it again uses them and creates nothing twice.
     *
     * @param notAdded the rows not added and why, as the preview listed them
     */
    public static byte[] notAddedWorkbook(Workbook wb, Map<Ref, String> notAdded) throws IOException {
        return notAddedWorkbook(wb, notAdded, false);
    }

    /**
     * The same, in Arabic when {@code arabic} (#555 review, minor 7): the Reason header,
     * the kept-row note and the cascade reasons ({@link #NOT_ADDED_CODE},
     * {@link #NOT_ADDED_CHEQUE_CODE}; see {@link #reasonText}). A row's own error is
     * the validator's sentence, which exists in English only.
     */
    public static byte[] notAddedWorkbook(Workbook wb, Map<Ref, String> notAdded, boolean arabic) throws IOException {
        Graph g = graph(wb);
        Map<Ref, String> keep = new LinkedHashMap<>(notAdded);
        Deque<Ref> queue = new ArrayDeque<>(notAdded.keySet());
        while (!queue.isEmpty()) {
            for (Ref p : g.parentsOf(queue.poll())) {
                if (!keep.containsKey(p)) {
                    keep.put(p, arabic
                            ? "استُورد أو كان موجودًا: أُبقي ليتمكن ما تحته من الإشارة إليه. رفع هذا الملف مرة أخرى"
                                    + " يستخدمه ولا يُنشئ شيئًا مرتين."
                            : "Imported, or already there: kept so the rows below can refer to it."
                                    + " Uploading this file again uses it; nothing is created twice.");
                    queue.add(p);
                }
            }
        }
        for (String name : g.sheets) {
            Sheet s = wb.getSheet(name);
            Row header = s.getRow(0);
            if (header == null) continue;
            // Past column G: the Units sheet reads column G as the DEWA number when it has
            // no DewaPremiseNo header (UnitsSheetColumns), and no reader goes past it.
            int reasonCol = Math.max(header.getLastCellNum(), 7);
            header.createCell(reasonCol).setCellValue(arabic ? "السبب" : REASON_HEADER);
            int target = 1;
            int last = s.getLastRowNum();
            for (int i = 1; i <= last; i++) {
                String reason = keep.get(new Ref(name, i + 1));
                Row src = s.getRow(i);
                if (reason == null || src == null) continue;
                Row dst = target == i ? src : s.createRow(target);
                for (int c = 0; c < src.getLastCellNum(); c++) {
                    Cell from = src.getCell(c);
                    if (from == null) continue;
                    copyValue(from, target == i ? from : dst.createCell(c));
                }
                dst.createCell(reasonCol).setCellValue(reason);
                target++;
            }
            for (int i = s.getLastRowNum(); i >= target; i--) {
                Row r = s.getRow(i);
                if (r != null) s.removeRow(r);
            }
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            return out.toByteArray();
        }
    }

    /** A cell's value (a formula's result, not the formula: its references point elsewhere now). */
    private static void copyValue(Cell from, Cell to) {
        if (from == to) {
            if (from.getCellType() == CellType.FORMULA) from.removeFormula();
            return;
        }
        to.setCellStyle(from.getCellStyle());
        CellType type = from.getCellType() == CellType.FORMULA ? from.getCachedFormulaResultType() : from.getCellType();
        switch (type) {
            case NUMERIC -> to.setCellValue(from.getNumericCellValue());
            case STRING -> to.setCellValue(from.getRichStringCellValue());
            case BOOLEAN -> to.setCellValue(from.getBooleanCellValue());
            case ERROR -> to.setCellErrorValue(from.getErrorCellValue());
            default -> to.setBlank();
        }
    }
}
