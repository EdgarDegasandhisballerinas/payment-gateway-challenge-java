package com.checkout.payment.gateway.observability;

import com.checkout.payment.gateway.enums.PaymentStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * All custom meters in one place so metric names and tag keys stay consistent. HTTP request count
 * and latency are provided automatically by Spring Boot Actuator; these cover business outcomes,
 * the bank dependency and the in-process stores.
 */
@Component
public class PaymentMetrics {

  private final MeterRegistry registry;

  private final Counter paymentAuthorized;
  private final Counter paymentDeclined;
  private final Counter paymentRejected;
  private final Counter requestRejectedInvalidId;
  private final Counter requestRejectedValidation;
  private final Counter requestRejectedMalformedJson;
  private final Counter internalError;
  private final Counter idempotencyReplay;
  private final Counter idempotencyConflict;
  private final Counter bankSuccess;
  private final Counter bankUnavailable;
  private final Counter bankInvalidResponse;
  private final Counter bankInvalidRequest;
  private final Counter repositoryAdd;
  private final Counter repositoryGet;
  private final Counter repositoryAddError;
  private final Counter repositoryGetError;

  private final Timer bankSuccessTimer;
  private final Timer bankUnavailableTimer;
  private final Timer bankInvalidResponseTimer;
  private final Timer bankInvalidRequestTimer;

  public PaymentMetrics(MeterRegistry registry) {
    this.registry = registry;
    this.paymentAuthorized = counter(
        "payment.result", "status", PaymentStatus.AUTHORIZED.getValue());
    this.paymentDeclined = counter("payment.result", "status", PaymentStatus.DECLINED.getValue());
    this.paymentRejected = counter("payment.result", "status", PaymentStatus.REJECTED.getValue());
    this.requestRejectedInvalidId = rejectionCounter("invalid_payment_id");
    this.requestRejectedValidation = rejectionCounter("validation_failure");
    this.requestRejectedMalformedJson = rejectionCounter("malformed_json");
    this.internalError = Counter.builder("internal.error")
        .description("Unexpected internal errors")
        .register(registry);
    this.idempotencyReplay = counter("idempotency.outcome", "result", "replay");
    this.idempotencyConflict = counter("idempotency.outcome", "result", "conflict");
    this.bankSuccess = counter("bank.call", "result", "success");
    this.bankUnavailable = counter("bank.call", "result", "unavailable");
    this.bankInvalidResponse = counter("bank.call", "result", "invalid_response");
    this.bankInvalidRequest = counter("bank.call", "result", "invalid_request");
    this.repositoryAdd = counter("repository.operation", "operation", "add");
    this.repositoryGet = counter("repository.operation", "operation", "get");
    this.repositoryAddError = counter("repository.error", "operation", "add");
    this.repositoryGetError = counter("repository.error", "operation", "get");
    this.bankSuccessTimer = bankTimer("success");
    this.bankUnavailableTimer = bankTimer("unavailable");
    this.bankInvalidResponseTimer = bankTimer("invalid_response");
    this.bankInvalidRequestTimer = bankTimer("invalid_request");
  }

  private Timer bankTimer(String result) {
    return Timer.builder("bank.call.duration")
        .description("Latency of calls to the acquiring bank")
        .tag("result", result)
        .publishPercentiles(0.5, 0.95, 0.99)
        .register(registry);
  }

  private Counter counter(String name, String tagKey, String tagValue) {
    return Counter.builder(name)
        .description(name.replace('.', ' '))
        .tag(tagKey, tagValue)
        .register(registry);
  }

  private Counter rejectionCounter(String reason) {
    return Counter.builder("request.rejected")
        .description("Requests rejected before reaching business logic")
        .tag("reason", reason)
        .register(registry);
  }

  public void recordPaymentResult(PaymentStatus status) {
    switch (status) {
      case AUTHORIZED -> paymentAuthorized.increment();
      case DECLINED -> paymentDeclined.increment();
      case REJECTED -> paymentRejected.increment();
    }
  }

  public void recordRequestRejectedInvalidId() {
    requestRejectedInvalidId.increment();
  }

  public void recordRequestRejectedValidation() {
    requestRejectedValidation.increment();
  }

  public void recordRequestRejectedMalformedJson() {
    requestRejectedMalformedJson.increment();
  }

  public void recordInternalError() {
    internalError.increment();
  }

  public void recordIdempotencyReplay() {
    idempotencyReplay.increment();
  }

  public void recordIdempotencyConflict() {
    idempotencyConflict.increment();
  }

  public void recordBankSuccess(long elapsedNanos) {
    bankSuccessTimer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    bankSuccess.increment();
  }

  public void recordBankUnavailable(long elapsedNanos) {
    bankUnavailableTimer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    bankUnavailable.increment();
  }

  public void recordBankInvalidResponse(long elapsedNanos) {
    bankInvalidResponseTimer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    bankInvalidResponse.increment();
  }

  public void recordBankInvalidRequest(long elapsedNanos) {
    bankInvalidRequestTimer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    bankInvalidRequest.increment();
  }

  public void recordRepositoryAdd() {
    repositoryAdd.increment();
  }

  public void recordRepositoryGet() {
    repositoryGet.increment();
  }

  public void recordRepositoryAddError() {
    repositoryAddError.increment();
  }

  public void recordRepositoryGetError() {
    repositoryGetError.increment();
  }

  public MeterRegistry registry() {
    return registry;
  }
}