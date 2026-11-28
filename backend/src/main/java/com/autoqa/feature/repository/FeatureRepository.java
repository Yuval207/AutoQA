package com.autoqa.feature.repository;

import com.autoqa.feature.entity.Feature;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

public interface FeatureRepository extends JpaRepository<Feature, UUID> {
    @Query("select f from Feature f where f.project.id = :projectId and f.specification.status <> 'SUPERSEDED' order by f.createdAt")
    List<Feature> findByProjectIdOrderByCreatedAt(@Param("projectId") UUID projectId);
    List<Feature> findBySpecificationId(UUID specificationId);
    @Transactional
    @Modifying
    @Query("delete from Feature f where f.project.id = :projectId")
    void deleteByProjectId(@Param("projectId") UUID projectId);
}
