package com.checkout.payment.gateway.service;

import com.checkout.payment.gateway.exception.IdempotencyConflictException;
import com.checkout.payment.gateway.model.PostPaymentRequest;
import com.checkout.payment.gateway.model.PostPaymentResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

@Service
public class IdempotencyService {

  private final ConcurrentHashMap<String, PaymentRecord> records = new ConcurrentHashMap<>();

  /**
   * Returns the stored response when this key has already completed with the same payload.
   * Otherwise registers the key as in progress, or rejects a conflicting/replayed request.
   */
  public Optional<PostPaymentResponse> startOrReplay(String key, String fingerprint) {
    PaymentRecord existing = records.get(key);
    if (existing != null) {
      return replayOrReject(existing, fingerprint);
    }

    PaymentRecord inProgress = new PaymentRecord(fingerprint, false, null, null);
    PaymentRecord raced = records.putIfAbsent(key, inProgress);
    if (raced != null) {
      return replayOrReject(raced, fingerprint);
    }
    return Optional.empty();
  }

  public void complete(String key, PostPaymentResponse response) {
    records.computeIfPresent(key,
        (k, current) -> new PaymentRecord(current.fingerprint, true, response, null));
  }

  /**
   * Marks a key as failed but keeps the record. Deleting it would let a retry reach the bank again
   * when the bank actually accepted the payment but its response was lost — a duplicate
   * authorization risk. The key stays consumed; a merchant must use a new key to retry.
   */
  public void fail(String key, String failureMessage) {
    records.computeIfPresent(key,
        (k, current) -> new PaymentRecord(current.fingerprint, false, null, failureMessage));
  }

  public static String fingerprint(PostPaymentRequest request) {
    // CVV is sensitive authentication data under PCI DSS: never hash or store it.
    // A 3-4 digit CVV hashed into the fingerprint could be brute-forced offline.
    String canonical = String.join("|",
        String.valueOf(request.getCardNumber()),
        String.valueOf(request.getExpiryMonth()),
        String.valueOf(request.getExpiryYear()),
        String.valueOf(request.getCurrency()),
        String.valueOf(request.getAmount()));
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(canonical.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is not available", ex);
    }
  }

  private Optional<PostPaymentResponse> replayOrReject(PaymentRecord record, String fingerprint) {
    if (!record.fingerprint.equals(fingerprint)) {
      throw new IdempotencyConflictException(
          "Idempotency key already used with a different request",
          IdempotencyConflictException.CONFLICT_CODE);
    }
    if (record.failed) {
      throw new IdempotencyConflictException(
          "A request with the same Idempotency-Key previously failed; use a new key to retry",
          IdempotencyConflictException.CONFLICT_CODE);
    }
    if (record.completed) {
      return Optional.of(record.response);
    }
    throw new IdempotencyConflictException(
        "A request with the same Idempotency-Key is already in progress",
        IdempotencyConflictException.IN_PROGRESS_CODE);
  }

  private static final class PaymentRecord {

    private final String fingerprint;
    private final boolean completed;
    private final PostPaymentResponse response;
    private final boolean failed;
    private final String failureMessage;

    private PaymentRecord(String fingerprint, boolean completed, PostPaymentResponse response,
        String failureMessage) {
      this.fingerprint = fingerprint;
      this.completed = completed;
      this.response = response;
      this.failureMessage = failureMessage;
      this.failed = failureMessage != null;
    }
  }
}