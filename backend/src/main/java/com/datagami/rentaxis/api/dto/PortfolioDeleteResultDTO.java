package com.datagami.rentaxis.api.dto;

import java.util.List;
import java.util.UUID;

/** A completed hard delete: what was removed, by kind (the counts the audit log holds). */
public record PortfolioDeleteResultDTO(
        String entityType,
        UUID id,
        String nameEn,
        List<PortfolioDeleteCheckDTO.Count> removed) {
}
