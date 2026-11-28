package com.autoqa.testplan.repository;

import com.autoqa.testplan.entity.TestScenario;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.UUID;

public interface TestScenarioRepository extends JpaRepository<TestScenario, UUID> {
    @EntityGraph(attributePaths = {"feature"})
    @Query("select s from TestScenario s where s.project.id = :projectId and s.feature.specification.status <> 'SUPERSEDED' order by s.createdAt")
    List<TestScenario> findByProjectIdOrderByCreatedAt(@Param("projectId") UUID projectId);

    @EntityGraph(attributePaths = {"feature"})
    @Query("select s from TestScenario s where s.project.id = :projectId and s.status = :status and s.feature.specification.status <> 'SUPERSEDED' order by s.createdAt")
    List<TestScenario> findByProjectIdAndStatusOrderByCreatedAt(@Param("projectId") UUID projectId, @Param("status") String status);

    List<TestScenario> findByFeatureIdOrderByCreatedAt(UUID featureId);
    long countByProjectId(UUID projectId);
    // Single bulk DELETE; the derived variant loads every row and deletes them one by one.
    @Transactional
    @Modifying
    @Query("delete from TestScenario s where s.project.id = :projectId")
    void deleteByProjectId(@Param("projectId") UUID projectId);
}
