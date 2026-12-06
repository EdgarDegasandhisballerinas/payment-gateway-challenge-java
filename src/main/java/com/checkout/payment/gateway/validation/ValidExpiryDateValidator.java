package com.checkout.payment.gateway.validation;

import com.checkout.payment.gateway.model.PostPaymentRequest;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.time.YearMonth;

public class ValidExpiryDateValidator
    implements ConstraintValidator<ValidExpiryDate, PostPaymentRequest> {

  @Override
  public boolean isValid(PostPaymentRequest request, ConstraintValidatorContext context) {
    if (request == null || request.getExpiryMonth() == null || request.getExpiryYear() == null) {
      return true;
    }
    int month = request.getExpiryMonth();
    int year = request.getExpiryYear();
    if (month < 1 || month > 12 || year < 1 || year > 9999) {
      return true;
    }
    return !YearMonth.of(year, month).isBefore(YearMonth.now());
  }
}