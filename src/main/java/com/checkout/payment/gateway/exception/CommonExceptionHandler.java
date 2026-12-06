package com.checkout.payment.gateway.exception;

import com.checkout.payment.gateway.enums.PaymentStatus;
import com.checkout.payment.gateway.model.ErrorResponse;
import com.checkout.payment.gateway.observability.PaymentMetrics;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@ControllerAdvice
public class CommonExceptionHandler {

  private static final Logger LOG = LoggerFactory.getLogger(CommonExceptionHandler.class);
  private static final int MAX_LOGGED_VALUE_LENGTH = 64;

  private final PaymentMetrics metrics;

  public CommonExceptionHandler(PaymentMetrics metrics) {
    this.metrics = metrics;
  }

  @ExceptionHandler(PaymentNotFoundException.class)
  public ResponseEntity<ErrorResponse> handlePaymentNotFound(PaymentNotFoundException ex) {
    LOG.debug("Payment not found: {}", ex.getMessage());
    return new ResponseEntity<>(
        new ErrorResponse("Payment not found", "PAYMENT_NOT_FOUND"), HttpStatus.NOT_FOUND);
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<ErrorResponse> handleValidationException(
      MethodArgumentNotValidException ex) {
    String details = Stream.concat(
            ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage()),
            ex.getBindingResult().getGlobalErrors().stream()
                .map(error -> error.getDefaultMessage()))
        .collect(Collectors.joining("; "));
    LOG.info("Payment request rejected by validation: {}", details);
    metrics.recordPaymentResult(PaymentStatus.REJECTED);
    metrics.recordRequestRejectedValidation();
    return new ResponseEntity<>(
        new ErrorResponse("Invalid payment request: " + details, PaymentStatus.REJECTED,
            "PAYMENT_REJECTED"),
        HttpStatus.BAD_REQUEST);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ErrorResponse> handleUnreadableMessage(HttpMessageNotReadableException ex) {
    LOG.info("Payment request rejected: malformed JSON or missing required fields");
    metrics.recordPaymentResult(PaymentStatus.REJECTED);
    metrics.recordRequestRejectedMalformedJson();
    return new ResponseEntity<>(
        new ErrorResponse(
            "Invalid payment request: malformed JSON or missing required fields",
            PaymentStatus.REJECTED, "PAYMENT_REJECTED"),
        HttpStatus.BAD_REQUEST);
  }

  @ExceptionHandler(MethodArgumentTypeMismatchException.class)
  public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
    String requiredType = ex.getRequiredType() == null
        ? "unknown" : ex.getRequiredType().getSimpleName();
    LOG.info("Payment id rejected: parameter={} value={} expected={}",
        ex.getName(), sanitizeForLog(ex.getValue()), requiredType);
    metrics.recordRequestRejectedInvalidId();
    return new ResponseEntity<>(
        new ErrorResponse("Invalid payment id", "INVALID_PAYMENT_ID"), HttpStatus.BAD_REQUEST);
  }

  @ExceptionHandler(BankUnavailableException.class)
  public ResponseEntity<ErrorResponse> handleBankUnavailable(BankUnavailableException ex) {
    LOG.warn("Bank unavailable: {}", ex.getMessage());
    return new ResponseEntity<>(new ErrorResponse(ex.getMessage(), "BANK_UNAVAILABLE"),
        HttpStatus.SERVICE_UNAVAILABLE);
  }

  @ExceptionHandler(BankResponseInvalidException.class)
  public ResponseEntity<ErrorResponse> handleBankResponseInvalid(BankResponseInvalidException ex) {
    LOG.error("Invalid bank response: {}", ex.getMessage());
    return new ResponseEntity<>(
        new ErrorResponse(ex.getMessage(), "BANK_RESPONSE_INVALID"), HttpStatus.BAD_GATEWAY);
  }

  @ExceptionHandler(BankRequestInvalidException.class)
  public ResponseEntity<ErrorResponse> handleBankRequestInvalid(BankRequestInvalidException ex) {
    // BankClient already logged the 4xx at ERROR; avoid duplicate error alerts.
    LOG.warn("Bank rejected gateway request: {}", ex.getMessage());
    return new ResponseEntity<>(
        new ErrorResponse(ex.getMessage(), "BANK_REQUEST_INVALID"),
        HttpStatus.INTERNAL_SERVER_ERROR);
  }

  @ExceptionHandler(IdempotencyConflictException.class)
  public ResponseEntity<ErrorResponse> handleIdempotencyConflict(IdempotencyConflictException ex) {
    LOG.info("Idempotency conflict: {}", ex.getMessage());
    return new ResponseEntity<>(
        new ErrorResponse(ex.getMessage(), ex.getCode()), HttpStatus.CONFLICT);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorResponse> handleUnexpected(Exception ex) {
    LOG.error("Unexpected internal error", ex);
    metrics.recordInternalError();
    return new ResponseEntity<>(
        new ErrorResponse("Internal server error", "INTERNAL_ERROR"),
        HttpStatus.INTERNAL_SERVER_ERROR);
  }

  private static String sanitizeForLog(Object value) {
    if (value == null) {
      return "null";
    }
    String text = String.valueOf(value)
        .replace("\r", "\\r")
        .replace("\n", "\\n");
    return text.length() > MAX_LOGGED_VALUE_LENGTH
        ? text.substring(0, MAX_LOGGED_VALUE_LENGTH) + "..." : text;
  }
}