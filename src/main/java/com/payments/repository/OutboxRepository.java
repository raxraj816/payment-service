package com.payments.repository;

import com.payments.domain.OutboxRecord;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface OutboxRepository extends JpaRepository<OutboxRecord, UUID> {

    List<OutboxRecord> findByPublishedAtIsNullOrderByCreatedAtAsc(Pageable pageable);
}
