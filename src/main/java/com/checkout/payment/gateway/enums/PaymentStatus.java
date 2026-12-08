package com.checkout.payment.gateway.enums;

import com.fasterxml.jackson.annotation.JsonValue;

public enum PaymentStatus {
  AUTHORIZED("Authorized"),
  DECLINED("Declined"),
  REJECTED("Rejected");

  private final String displayValue;

  PaymentStatus(String displayValue) {
    this.displayValue = displayValue;
  }

  @JsonValue
  public String getValue() {
    return this.displayValue;
  }
}