package com.checkout.payment.gateway.exception;

/**
 * The bank rejected our request with a 4xx status. Since the gateway validates every field before
 * calling the bank, a 4xx means the gateway built an invalid bank request — a defect on our side,
 * not a transient failure. Retrying the same request cannot succeed.
 */
public class BankRequestInvalidException extends RuntimeException {

  public BankRequestInvalidException(String message) {
    super(message);
  }
}