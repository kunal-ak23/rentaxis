package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.ContractAddendumSettings;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ContractAddendumSettingsRepository extends JpaRepository<ContractAddendumSettings, UUID> {
    Optional<ContractAddendumSettings> findByTenantId(UUID tenantId);
}
