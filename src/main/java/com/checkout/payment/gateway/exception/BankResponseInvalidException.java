package com.checkout.payment.gateway.exception;

/**
 * The bank responded, but its response cannot be trusted: a 5xx status, an empty body, a body
 * without the required {@code authorized} field, or a body that is not valid JSON. This is a
 * gateway/bank boundary defect, not a transient unavailability, so callers should not blindly
 * retry (see DESIGN.md decision 12).
 */
public class BankResponseInvalidException extends RuntimeException {

  public BankResponseInvalidException(String message) {
    super(message);
  }
}