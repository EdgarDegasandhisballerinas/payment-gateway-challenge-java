package com.checkout.payment.gateway.exception;

public class IdempotencyConflictException extends RuntimeException {

  public static final String CONFLICT_CODE = "IDEMPOTENCY_CONFLICT";
  public static final String IN_PROGRESS_CODE = "IDEMPOTENCY_IN_PROGRESS";

  private final String code;

  public IdempotencyConflictException(String message) {
    this(message, CONFLICT_CODE);
  }

  public IdempotencyConflictException(String message, String code) {
    super(message);
    this.code = code;
  }

  public String getCode() {
    return code;
  }
}