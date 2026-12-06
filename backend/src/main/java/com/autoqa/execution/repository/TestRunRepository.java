package com.autoqa.execution.repository;

import com.autoqa.execution.entity.TestRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TestRunRepository extends JpaRepository<TestRun, UUID> {
    List<TestRun> findByProjectIdOrderByCreatedAtDesc(UUID projectId);
    Optional<TestRun> findFirstByProjectIdOrderByCreatedAtDesc(UUID projectId);
    List<TestRun> findByStatusIn(List<String> statuses);

    @Query(value = "SELECT * FROM test_runs WHERE status = 'QUEUED' ORDER BY created_at ASC LIMIT 1 FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<TestRun> claimNextQueuedRun();

    Optional<TestRun> findFirstByStatusOrderByCreatedAt(String status);
    long countByProjectId(UUID projectId);
    List<TestRun> findByProjectUserIdOrderByCreatedAtDesc(UUID userId);
}
