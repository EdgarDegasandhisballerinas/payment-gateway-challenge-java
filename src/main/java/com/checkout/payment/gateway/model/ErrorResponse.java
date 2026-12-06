package com.checkout.payment.gateway.model;

import com.checkout.payment.gateway.enums.PaymentStatus;
import com.fasterxml.jackson.annotation.JsonInclude;

public class ErrorResponse {
  private final String message;

  @JsonInclude(JsonInclude.Include.NON_NULL)
  private final PaymentStatus status;

  @JsonInclude(JsonInclude.Include.NON_NULL)
  private final String code;

  public ErrorResponse(String message) {
    this(message, null, null);
  }

  public ErrorResponse(String message, String code) {
    this(message, null, code);
  }

  public ErrorResponse(String message, PaymentStatus status) {
    this(message, status, null);
  }

  public ErrorResponse(String message, PaymentStatus status, String code) {
    this.message = message;
    this.status = status;
    this.code = code;
  }

  public String getMessage() {
    return message;
  }

  public PaymentStatus getStatus() {
    return status;
  }

  public String getCode() {
    return code;
  }

  @Override
  public String toString() {
    return "ErrorResponse{" +
        "message='" + message + '\'' +
        ", status='" + (status == null ? null : status.getValue()) + '\'' +
        ", code='" + code + '\'' +
        '}';
  }
}