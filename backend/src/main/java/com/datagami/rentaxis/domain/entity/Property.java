package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.Emirate;
import com.datagami.rentaxis.domain.entity.enums.PropertyType;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.UUID;

@Entity
@Table(name = "properties")
@Getter
@Setter
public class Property extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(name = "name_en", nullable = false)
    private String nameEn;

    @Column(name = "name_ar")
    private String nameAr;

    /**
     * Short building code the landlord uses on paper — "SMP_B1". Prefixed to the
     * contract number on documents ("SMP_B1/001") so a number is unambiguous
     * across a portfolio. Nullable, and unique per tenant when present
     * ({@code ux_properties_tenant_code}, changeset 83); a duplicate surfaces as
     * a 409 through {@code GlobalExceptionHandler}.
     */
    @Column(length = 20)
    private String code;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Emirate emirate;

    private String address;

    @Column(name = "makani_number")
    private String makaniNumber;

    @Enumerated(EnumType.STRING)
    private PropertyType type = PropertyType.RESIDENTIAL;

    @Column(name = "fixed_expenses")
    private BigDecimal fixedExpenses = BigDecimal.ZERO;

    /**
     * S16-14: the day this property's books open — its acquisition date, set when an
     * acquisition cut-over brings it in after go-live. Nothing on the property is
     * dated before it ({@code PostingService}). Null for every other property: the
     * organisation's books start applies.
     */
    @Column(name = "books_start_date")
    private java.time.LocalDate booksStartDate;

    /**
     * Changeset 227: when this was archived (null: live). An archived row is hidden from
     * the lists, pickers and dashboard counts by default and stays in reports and ledgers.
     * Set and cleared only by {@code PortfolioDeletionService}, never from a request body.
     */
    @com.fasterxml.jackson.annotation.JsonProperty(
            access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    @Column(name = "archived_at")
    private java.time.Instant archivedAt;

    /** The user who archived it; no foreign key (changeset 227). */
    @com.fasterxml.jackson.annotation.JsonProperty(
            access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    @Column(name = "archived_by")
    private UUID archivedBy;
}
