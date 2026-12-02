package com.datagami.rentaxis.domain.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * An organisation's own wording for the contract's addendum: the numbered
 * "Additional Terms and Conditions" printed after the tenancy form, and the
 * grace-period clause a contract can add to them (changeset 200).
 *
 * <p>A null column means the built-in text; an organisation with no row prints
 * exactly what every contract printed before this table existed.</p>
 */
@Entity
@Table(name = "contract_addendum_settings")
@Getter
@Setter
public class ContractAddendumSettings extends BaseTenantEntity {

    /** One numbered clause, English and Arabic, plain text. */
    public record Clause(String en, String ar) { }

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    /** The clauses in print order; null = the built-in terms. */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "clauses", columnDefinition = "jsonb")
    private List<Clause> clauses;

    /** Grace clause template with {start} and {end}; null = the built-in text. */
    @Column(name = "grace_clause_en", columnDefinition = "TEXT")
    private String graceClauseEn;

    @Column(name = "grace_clause_ar", columnDefinition = "TEXT")
    private String graceClauseAr;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;
}
