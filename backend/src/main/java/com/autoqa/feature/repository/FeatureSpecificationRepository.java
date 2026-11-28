package com.autoqa.feature.repository;

import com.autoqa.feature.entity.FeatureSpecification;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

public interface FeatureSpecificationRepository extends JpaRepository<FeatureSpecification, UUID> {
    @Query("select s from FeatureSpecification s where s.project.id = :projectId and s.status <> 'SUPERSEDED' order by s.createdAt desc")
    List<FeatureSpecification> findByProjectIdOrderByCreatedAtDesc(@Param("projectId") UUID projectId);

    @Modifying
    @Query("update FeatureSpecification s set s.status = 'SUPERSEDED' where s.project.id = :projectId " +
           "and s.status <> 'SUPERSEDED' and (s.filename = :filename or s.filename = 'auto-detected-features.md')")
    void supersedeRepositoryPlan(@Param("projectId") UUID projectId, @Param("filename") String filename);
    @Transactional
    @Modifying
    @Query("delete from FeatureSpecification s where s.project.id = :projectId")
    void deleteByProjectId(@Param("projectId") UUID projectId);
}
