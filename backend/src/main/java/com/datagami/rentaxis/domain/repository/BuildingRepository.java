package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.Building;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface BuildingRepository extends JpaRepository<Building, UUID> {
    List<Building> findByPropertyId(UUID propertyId);

    /** How many live (not archived) buildings each of these properties has: {@code [UUID propertyId, Long count]}. */
    @org.springframework.data.jpa.repository.Query(
            "select b.property.id, count(b) from Building b where b.property.id in :ids and b.archivedAt is null group by b.property.id")
    List<Object[]> countByPropertyIds(@org.springframework.data.repository.query.Param("ids") java.util.Collection<UUID> ids);
}
