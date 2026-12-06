package com.checkout.payment.gateway.service;

import com.checkout.payment.gateway.enums.PaymentStatus;
import com.checkout.payment.gateway.exception.IdempotencyConflictException;
import com.checkout.payment.gateway.exception.PaymentNotFoundException;
import com.checkout.payment.gateway.model.BankPaymentRequest;
import com.checkout.payment.gateway.model.BankPaymentResponse;
import com.checkout.payment.gateway.model.PostPaymentRequest;
import com.checkout.payment.gateway.model.PostPaymentResponse;
import com.checkout.payment.gateway.observability.PaymentMetrics;
import com.checkout.payment.gateway.repository.PaymentsRepository;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class PaymentGatewayService {

  private static final Logger LOG = LoggerFactory.getLogger(PaymentGatewayService.class);

  private final PaymentsRepository paymentsRepository;
  private final BankClient bankClient;
  private final IdempotencyService idempotencyService;
  private final PaymentMetrics metrics;

  public PaymentGatewayService(PaymentsRepository paymentsRepository, BankClient bankClient,
      IdempotencyService idempotencyService, PaymentMetrics metrics) {
    this.paymentsRepository = paymentsRepository;
    this.bankClient = bankClient;
    this.idempotencyService = idempotencyService;
    this.metrics = metrics;
  }

  public PostPaymentResponse getPaymentById(UUID id) {
    LOG.debug("Requesting access to payment with ID {}", id);
    return paymentsRepository.get(id)
        .orElseThrow(() -> new PaymentNotFoundException("Invalid ID"));
  }

  public PostPaymentResponse processPayment(PostPaymentRequest paymentRequest) {
    return processPayment(paymentRequest, null);
  }

  public PostPaymentResponse processPayment(PostPaymentRequest paymentRequest,
      String idempotencyKey) {
    boolean idempotent = StringUtils.hasText(idempotencyKey);
    if (idempotent) {
      Optional<PostPaymentResponse> replay;
      try {
        replay = idempotencyService.startOrReplay(
            idempotencyKey, IdempotencyService.fingerprint(paymentRequest));
      } catch (IdempotencyConflictException ex) {
        metrics.recordIdempotencyConflict();
        throw ex;
      }
      if (replay.isPresent()) {
        LOG.info("Idempotency key {} matched an existing payment {}; replaying",
            idempotencyKey, replay.get().getId());
        metrics.recordIdempotencyReplay();
        return replay.get();
      }
    }

    try {
      PostPaymentResponse response = callBankAndCreatePayment(paymentRequest);
      if (idempotent) {
        idempotencyService.complete(idempotencyKey, response);
      }
      return response;
    } catch (RuntimeException ex) {
      if (idempotent) {
        idempotencyService.fail(idempotencyKey, ex.getMessage());
      }
      throw ex;
    }
  }

  private PostPaymentResponse callBankAndCreatePayment(PostPaymentRequest paymentRequest) {

    LOG.debug("Processing payment amount={} currency={}",
        paymentRequest.getAmount(), paymentRequest.getCurrency());

    BankPaymentRequest bankRequest = new BankPaymentRequest(
        paymentRequest.getCardNumber(),
        paymentRequest.getExpiryDate(),
        paymentRequest.getCurrency(),
        paymentRequest.getAmount(),
        paymentRequest.getCvv());
    BankPaymentResponse bankResponse = bankClient.authorize(bankRequest);

    PostPaymentResponse response = new PostPaymentResponse();
    response.setId(UUID.randomUUID());
    response.setStatus(Boolean.TRUE.equals(bankResponse.getAuthorized())
        ? PaymentStatus.AUTHORIZED : PaymentStatus.DECLINED);
    response.setCardNumberLastFour(lastFourDigits(paymentRequest.getCardNumber()));
    response.setExpiryMonth(paymentRequest.getExpiryMonth());
    response.setExpiryYear(paymentRequest.getExpiryYear());
    response.setCurrency(paymentRequest.getCurrency());
    response.setAmount(paymentRequest.getAmount());

    paymentsRepository.add(response);
    metrics.recordPaymentResult(response.getStatus());
    LOG.info("Payment {} created with status {}", response.getId(), response.getStatus());
    return response;
  }

  private String lastFourDigits(String cardNumber) {
    return cardNumber.substring(cardNumber.length() - 4);
  }
}