package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.MoveOutSettings;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface MoveOutSettingsRepository extends JpaRepository<MoveOutSettings, UUID> {
    Optional<MoveOutSettings> findByTenantId(UUID tenantId);
}
