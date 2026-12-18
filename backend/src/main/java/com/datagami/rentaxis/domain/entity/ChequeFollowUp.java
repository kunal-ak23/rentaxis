package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.ChequeFollowUpStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * One change of a returned cheque's follow-up status (changeset 231): what it was set to (null: cleared), the note
 * given, who set it and when. Append-only: the cheque row carries the current status, this table the history.
 */
@Entity
@Table(name = "cheque_follow_ups")
@Getter
@Setter
public class ChequeFollowUp extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "cheque_id", nullable = false)
    private UUID chequeId;

    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    private ChequeFollowUpStatus status;

    @Column(length = 500)
    private String note;

    @Column(name = "set_by")
    private UUID setBy;

    @Column(name = "set_by_name", length = 255)
    private String setByName;

    @Column(name = "set_at", nullable = false)
    private Instant setAt = Instant.now();
}
