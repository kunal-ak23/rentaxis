package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * The current stage of one posted contract's paper file (changeset 202). At most one row per
 * lease, written the first time the file moves; a posted contract with no row is
 * {@link HandoverStage#WITH_LEASING}. The history is {@link ContractHandoverEvent}.
 */
@Entity
@Table(name = "contract_handovers")
@Getter
@Setter
public class ContractHandover extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lease_id", nullable = false, unique = true)
    private Lease lease;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private HandoverStage stage = HandoverStage.WITH_LEASING;

    @Version
    @Column(nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @PreUpdate
    public void onUpdate() {
        this.updatedAt = Instant.now();
    }
}
