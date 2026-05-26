package com.payments.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payments.config.PaymentProperties;
import com.payments.domain.IdempotencyRecord;
import com.payments.exception.IdempotencyConflictException;
import com.payments.repository.IdempotencyRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Two-layer idempotency cache.
 *
 * <pre>
 *  Request ──► Redis (fast path, TTL-based)
 *          └──► PostgreSQL (source of truth, survives Redis eviction)
 * </pre>
 *
 * <p>On cache miss the service checks PostgreSQL before processing,
 * ensuring correctness even after a Redis restart or eviction.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IdempotencyService {

    private static final String REDIS_PREFIX = "idempotency:";

    private final RedisTemplate<String, Object> redisTemplate;
    private final IdempotencyRepository idempotencyRepository;
    private final ObjectMapper objectMapper;
    private final PaymentProperties properties;

    // ── Cache lookup ──────────────────────────────────────────────────────────

    /**
     * Check if a request was already processed and has a completed response.
     *
     * @param idempotencyKey  the Idempotency-Key header value
     * @param requestBodyHash SHA-256 of the raw request body
     * @return the cached record if found and completed, empty otherwise
     * @throws IdempotencyConflictException if the key exists but the request body differs
     */
    public Optional<IdempotencyRecord> findExistingRecord(String idempotencyKey, String requestBodyHash) {
        // Fast path: Redis
        var redisKey = redisKey(idempotencyKey);
        var cached = redisTemplate.opsForValue().get(redisKey);

        if (cached instanceof IdempotencyRecord record && isCompleted(record)) {
            validateRequestHash(idempotencyKey, requestBodyHash, record.getRequestHash());
            log.debug("Idempotency cache hit (Redis): key={}", idempotencyKey);
            return Optional.of(record);
        }

        // Slow path: PostgreSQL (handles Redis eviction / restart)
        return idempotencyRepository.findById(idempotencyKey)
                .filter(IdempotencyService::isCompleted)
                .map(record -> {
                    validateRequestHash(idempotencyKey, requestBodyHash, record.getRequestHash());
                    log.debug("Idempotency cache hit (DB): key={}", idempotencyKey);
                    repopulateCache(record);
                    return record;
                });
    }

    // ── Idempotency claim (serializes concurrent access) ──────────────────────

    /**
     * Atomically attempts to claim an idempotency key for this request.
     * Uses a separate transaction so the INSERT can fail independently of the
     * outer transaction, allowing the caller to handle the conflict gracefully.
     *
     * @param key   the Idempotency-Key header value
     * @param hash  SHA-256 of the raw request body
     * @return empty if the caller successfully claimed the key, or the existing
     *         record if another request already claimed it
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<IdempotencyRecord> claimOrGet(String key, String hash) {
        try {
            var ttlHours = properties.getIdempotency().getTtlHours();
            var record = IdempotencyRecord.builder()
                    .idempotencyKey(key)
                    .requestHash(hash)
                    .responseBody("")
                    .httpStatus(0)
                    .expiresAt(Instant.now().plus(Duration.ofHours(ttlHours)))
                    .build();
            idempotencyRepository.saveAndFlush(record);
            log.debug("Idempotency key claimed: key={}", key);
            return Optional.empty();
        } catch (DataIntegrityViolationException e) {
            log.debug("Idempotency key already claimed: key={}", key);
            return idempotencyRepository.findById(key);
        }
    }

    /**
     * Complete a previously claimed idempotency record with the actual response.
     * Writes to both PostgreSQL (source of truth) and Redis (fast path cache).
     * Must be called within the same outer transaction that processed the request.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(String key, String requestHash, Object response, int httpStatus, UUID paymentId) {
        var record = idempotencyRepository.findById(key)
                .orElseThrow(() -> new IllegalStateException(
                        "Idempotency record not found for key: " + key));

        String serialized;
        try {
            serialized = objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialize idempotency response", e);
        }

        record.setRequestHash(requestHash);
        record.setResponseBody(serialized);
        record.setHttpStatus(httpStatus);
        record.setPaymentId(paymentId);

        idempotencyRepository.save(record);

        var ttlHours = properties.getIdempotency().getTtlHours();
        redisTemplate.opsForValue().set(
                redisKey(key), record,
                Duration.ofHours(ttlHours));

        log.debug("Idempotency record completed: key={} paymentId={}", key, paymentId);
    }

    private static boolean isCompleted(IdempotencyRecord record) {
        return record.getHttpStatus() > 0
                && record.getResponseBody() != null
                && !record.getResponseBody().isEmpty();
    }

    // ── Cache store ───────────────────────────────────────────────────────────

    @Transactional
    public IdempotencyRecord store(
            String idempotencyKey,
            String requestBodyHash,
            Object responseBody,
            int httpStatus,
            UUID paymentId
    ) {
        String serializedResponse;
        try {
            serializedResponse = objectMapper.writeValueAsString(responseBody);
        } catch (JsonProcessingException e) {
            throw new RuntimeException("Failed to serialise idempotency response", e);
        }

        var ttlHours = properties.getIdempotency().getTtlHours();
        var expiresAt = Instant.now().plus(Duration.ofHours(ttlHours));

        var record = IdempotencyRecord.builder()
                .idempotencyKey(idempotencyKey)
                .requestHash(requestBodyHash)
                .responseBody(serializedResponse)
                .httpStatus(httpStatus)
                .paymentId(paymentId)
                .expiresAt(expiresAt)
                .build();

        idempotencyRepository.save(record);

        // Write to Redis with TTL
        redisTemplate.opsForValue().set(
                redisKey(idempotencyKey),
                record,
                Duration.ofHours(ttlHours)
        );

        log.debug("Idempotency record stored: key={} paymentId={}", idempotencyKey, paymentId);
        return record;
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    public String hashRequestBody(String requestBody) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var hashBytes = digest.digest(requestBody.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    void validateRequestHash(String key, String incomingHash, String storedHash) {
        if (!incomingHash.equals(storedHash)) {
            log.warn("Idempotency conflict detected: key={}", key);
            throw new IdempotencyConflictException(key);
        }
    }

    private void repopulateCache(IdempotencyRecord record) {
        var remaining = Duration.between(Instant.now(), record.getExpiresAt());
        if (!remaining.isNegative()) {
            redisTemplate.opsForValue().set(
                    redisKey(record.getIdempotencyKey()),
                    record,
                    remaining
            );
        }
    }

    private String redisKey(String idempotencyKey) {
        return REDIS_PREFIX + idempotencyKey;
    }

    // ── Housekeeping ──────────────────────────────────────────────────────────

    /** Purge expired idempotency records nightly at 02:00. */
    @Scheduled(cron = "0 0 2 * * *")
    @Transactional
    public void purgeExpiredRecords() {
        int deleted = idempotencyRepository.deleteExpiredBefore(Instant.now());
        log.info("Purged expired idempotency records: count={}", deleted);
    }
}
