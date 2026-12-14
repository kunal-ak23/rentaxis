package com.datagami.rentaxis.core.service.aiformat;

import java.util.ArrayList;
import java.util.List;

/**
 * What the model maps a building-handover ("cut-off") file into on the cut-over path:
 * not the cut-over workbook itself, whose Contracts and Cheques sheets are accounting
 * (one row per contract <em>line</em>, instruments that must sum to the contract value,
 * a settlement row for what the previous owner collected), but the plain facts the
 * file states — properties, units, one row per let unit, and the post-dated cheques
 * with whether each is an original or its replacement. {@link CutoverAssembler} turns
 * these into the cut-over template deterministically; the model never does arithmetic.
 */
public final class AcquisitionSchema {

    public static final String PROPERTIES = "Properties";
    public static final String UNITS = "Units";
    public static final String LEASES = "Leases";
    public static final String INSTRUMENTS = "Instruments";

    public static final String ROLE_ORIGINAL = "ORIGINAL";
    public static final String ROLE_REPLACEMENT = "REPLACEMENT";

    private static final TemplateSchema SCHEMA = build();

    private AcquisitionSchema() {
    }

    public static TemplateSchema schema() {
        return SCHEMA;
    }

    private static TemplateSchema build() {
        List<TemplateSchema.SheetSpec> sheets = new ArrayList<>();
        sheets.add(sheet(PROPERTIES,
                col("PropertyName", true, "Palm Crest Residences"),
                col("PropertyNameAr", false, ""),
                col("Emirate", false, "DUBAI", "DUBAI", "ABU_DHABI", "SHARJAH", "AJMAN", "RAS_AL_KHAIMAH",
                        "FUJAIRAH", "UMM_AL_QUWAIN"),
                col("Address", false, "Al Barsha South"),
                col("Type", false, "RESIDENTIAL", "RESIDENTIAL", "COMMERCIAL", "MIXED")));
        sheets.add(sheet(UNITS,
                col("PropertyName", true, "Palm Crest Residences"),
                col("BuildingName", false, ""),
                col("UnitNumber", true, "101"),
                col("UnitType", false, "BHK1", "STUDIO", "BHK1", "BHK2", "BHK3", "PENTHOUSE", "RETAIL", "OFFICE"),
                col("Size", false, "73.5"),
                col("AreaUnit", false, "SQM", "SQFT", "SQM"),
                col("ExpectedRent", false, "48000"),
                col("DewaPremiseNo", false, "600000001")));
        sheets.add(sheet(LEASES,
                col("PropertyName", true, "Palm Crest Residences"),
                col("BuildingName", false, ""),
                col("UnitNumber", true, "101"),
                col("TenantName", true, "Tenant 001"),
                col("TenantNameAr", false, ""),
                col("Email", false, "tenant001@example.com"),
                col("Phone", false, "+971500000001"),
                col("EmiratesId", false, "784-0000-0000001-1"),
                col("StartDate", true, "2026-01-15"),
                col("EndDate", true, "2027-01-14"),
                col("AnnualRent", true, "48000"),
                col("Discount", false, "2000"),
                col("NetAnnualRent", false, "46000"),
                col("Deposit", false, "2400"),
                col("ContractNumber", false, ""),
                col("EjariNumber", false, "")));
        sheets.add(sheet(INSTRUMENTS,
                col("PropertyName", true, "Palm Crest Residences"),
                col("BuildingName", false, ""),
                col("UnitNumber", true, "101"),
                col("Role", true, ROLE_ORIGINAL, ROLE_ORIGINAL, ROLE_REPLACEMENT),
                col("ChequeNumber", false, "000123"),
                col("ChequeDate", true, "2027-03-15"),
                col("Bank", false, "Sample Bank"),
                col("Amount", true, "12000"),
                col("Mode", false, "Cheque")));
        return new TemplateSchema(List.copyOf(sheets));
    }

    private static TemplateSchema.SheetSpec sheet(String name, Col... cols) {
        List<TemplateSchema.ColumnSpec> out = new ArrayList<>();
        for (int i = 0; i < cols.length; i++) {
            Col c = cols[i];
            TemplateSchema.Kind kind = !c.allowed.isEmpty() ? TemplateSchema.Kind.ENUM
                    : c.name.endsWith("Date") ? TemplateSchema.Kind.DATE : TemplateSchema.Kind.TEXT;
            out.add(new TemplateSchema.ColumnSpec(c.name, i, c.allowed, c.required, kind, c.example));
        }
        return new TemplateSchema.SheetSpec(name, List.copyOf(out));
    }

    private record Col(String name, boolean required, String example, List<String> allowed) {
    }

    private static Col col(String name, boolean required, String example, String... allowed) {
        return new Col(name, required, example, List.of(allowed));
    }
}
