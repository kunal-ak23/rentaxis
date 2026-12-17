package com.datagami.rentaxis.api.dto.moveout;

import com.datagami.rentaxis.domain.entity.enums.ClearanceDocumentKind;

import java.time.Instant;
import java.util.UUID;

/** A clearance document on a move-out case; downloaded through the lease attachment endpoint. */
public record ClearanceDocumentDTO(UUID id, ClearanceDocumentKind kind, String name, String fileType, Long fileSize,
                                   Instant uploadedAt) { }
