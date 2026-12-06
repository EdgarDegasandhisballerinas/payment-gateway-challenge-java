package com.checkout.payment.gateway.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.checkout.payment.gateway.enums.PaymentStatus;
import com.checkout.payment.gateway.exception.BankRequestInvalidException;
import com.checkout.payment.gateway.exception.BankResponseInvalidException;
import com.checkout.payment.gateway.exception.BankUnavailableException;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PaymentGatewayServiceTest {

  @Mock
  private PaymentsRepository paymentsRepository;
  @Mock
  private BankClient bankClient;

  private PaymentGatewayService service;
  private PaymentMetrics metrics;

  @BeforeEach
  void setUp() {
    metrics = new PaymentMetrics(new SimpleMeterRegistry());
    service = new PaymentGatewayService(
        paymentsRepository, bankClient, new IdempotencyService(), metrics);
  }

  @Test
  void processPaymentMapsAuthorizedResponseAndStoresIt() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(true));

    PostPaymentResponse result = service.processPayment(validRequest());

    assertEquals(PaymentStatus.AUTHORIZED, result.getStatus());
    assertEquals("8877", result.getCardNumberLastFour());
    assertEquals(12, result.getExpiryMonth());
    assertEquals(2030, result.getExpiryYear());
    assertEquals("GBP", result.getCurrency());
    assertEquals(100, result.getAmount());
    assertNotNull(result.getId());
    verify(paymentsRepository).add(result);

    ArgumentCaptor<BankPaymentRequest> requestCaptor =
        ArgumentCaptor.forClass(BankPaymentRequest.class);
    verify(bankClient).authorize(requestCaptor.capture());
    BankPaymentRequest bankRequest = requestCaptor.getValue();
    assertEquals("2222405343248877", bankRequest.getCardNumber());
    assertEquals("12/2030", bankRequest.getExpiryDate());
    assertEquals("GBP", bankRequest.getCurrency());
    assertEquals(100, bankRequest.getAmount());
    assertEquals("123", bankRequest.getCvv());
  }

  @Test
  void processPaymentKeepsLeadingZerosInLastFour() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(true));
    PostPaymentRequest request = validRequest();
    request.setCardNumber("2222405343240123");

    PostPaymentResponse result = service.processPayment(request);

    assertEquals("0123", result.getCardNumberLastFour());
  }

  @Test
  void processPaymentMapsDeclinedResponse() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(false));

    PostPaymentResponse result = service.processPayment(validRequest());

    assertEquals(PaymentStatus.DECLINED, result.getStatus());
    verify(paymentsRepository).add(result);
  }

  @Test
  void processPaymentDoesNotStoreWhenBankUnavailable() {
    when(bankClient.authorize(any(BankPaymentRequest.class)))
        .thenThrow(new BankUnavailableException("Bank service unavailable"));

    assertThrows(BankUnavailableException.class, () -> service.processPayment(validRequest()));
    verify(paymentsRepository, never()).add(any());
  }

  @Test
  void getPaymentByIdThrowsWhenPaymentDoesNotExist() {
    UUID id = UUID.randomUUID();
    when(paymentsRepository.get(id)).thenReturn(Optional.empty());

    assertThrows(PaymentNotFoundException.class, () -> service.getPaymentById(id));
  }

  @Test
  void sameIdempotencyKeyReplaysTheFirstResponse() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(true));

    PostPaymentResponse first = service.processPayment(validRequest(), "idem-key-1");
    PostPaymentResponse replay = service.processPayment(validRequest(), "idem-key-1");

    assertEquals(first.getId(), replay.getId());
    assertEquals(first.getStatus(), replay.getStatus());
    assertEquals(first.getAmount(), replay.getAmount());
    verify(bankClient, times(1)).authorize(any(BankPaymentRequest.class));
    verify(paymentsRepository, times(1)).add(any());
  }

  @Test
  void fingerprintIgnoresCvvBecauseItIsSensitiveAuthenticationData() {
    PostPaymentRequest request = validRequest();
    String original = IdempotencyService.fingerprint(request);

    request.setCvv("456");

    assertEquals(original, IdempotencyService.fingerprint(request));
  }

  @Test
  void differentCvvWithSameKeyStillReplaysTheFirstResponse() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(true));

    PostPaymentRequest retry = validRequest();
    retry.setCvv("456");
    PostPaymentResponse first = service.processPayment(validRequest(), "idem-cvv-ignored");
    PostPaymentResponse replay = service.processPayment(retry, "idem-cvv-ignored");

    assertEquals(first.getId(), replay.getId());
    verify(bankClient, times(1)).authorize(any(BankPaymentRequest.class));
  }

  @Test
  void sameIdempotencyKeyReplaysDeclinedResponse() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(false));

    PostPaymentResponse first = service.processPayment(validRequest(), "idem-declined");
    PostPaymentResponse replay = service.processPayment(validRequest(), "idem-declined");

    assertEquals(PaymentStatus.DECLINED, replay.getStatus());
    assertEquals(first.getId(), replay.getId());
    verify(bankClient, times(1)).authorize(any(BankPaymentRequest.class));
  }

  @Test
  void sameIdempotencyKeyWithDifferentPayloadThrowsConflict() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(true));

    service.processPayment(validRequest(), "idem-key-2");
    PostPaymentRequest different = validRequest();
    different.setAmount(999);

    assertThrows(IdempotencyConflictException.class,
        () -> service.processPayment(different, "idem-key-2"));
    verify(bankClient, times(1)).authorize(any(BankPaymentRequest.class));
  }

  @ParameterizedTest
  @MethodSource("bankFailures")
  void bankFailureNeverStoresAndKeepsFailedIdempotencyKey(RuntimeException failure) {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenThrow(failure);

    String key = "idem-key-3-" + failure.getClass().getSimpleName();
    assertThrows(failure.getClass(), () -> service.processPayment(validRequest(), key));
    verify(paymentsRepository, never()).add(any());

    assertThrows(IdempotencyConflictException.class,
        () -> service.processPayment(validRequest(), key));

    verify(bankClient, times(1)).authorize(any(BankPaymentRequest.class));
    verify(paymentsRepository, never()).add(any());
  }

  @Test
  void metricsTrackPaymentResultAndIdempotencyReplay() {
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(true));

    service.processPayment(validRequest(), "metrics-key");
    service.processPayment(validRequest(), "metrics-key");

    assertEquals(1.0, metrics.registry().get("payment.result")
        .tag("status", PaymentStatus.AUTHORIZED.getValue()).counter().count());
    assertEquals(1.0, metrics.registry().get("idempotency.outcome")
        .tag("result", "replay").counter().count());
  }

  @Test
  void metricsTrackBankFailureWithoutRecordingPayment() {
    when(bankClient.authorize(any(BankPaymentRequest.class)))
        .thenThrow(new BankUnavailableException("Bank service unavailable"));

    assertThrows(BankUnavailableException.class, () -> service.processPayment(validRequest()));

    assertEquals(0.0, metrics.registry().get("payment.result")
        .tag("status", PaymentStatus.AUTHORIZED.getValue()).counter().count());
    assertEquals(0.0, metrics.registry().get("payment.result")
        .tag("status", PaymentStatus.DECLINED.getValue()).counter().count());
  }

  private static Stream<RuntimeException> bankFailures() {
    return Stream.of(
        new BankUnavailableException("Bank service unavailable"),
        new BankResponseInvalidException("Bank returned an invalid response"),
        new BankRequestInvalidException("Bank rejected the gateway request"));
  }

  @Test
  @Timeout(10)
  void concurrentRequestsWithSameKeyOnlyReachBankOnce() throws Exception {
    CountDownLatch storingResponse = new CountDownLatch(1);
    CountDownLatch finishFirst = new CountDownLatch(1);
    when(bankClient.authorize(any(BankPaymentRequest.class))).thenReturn(bankResponse(true));
    doAnswer(invocation -> {
      storingResponse.countDown();
      finishFirst.await(5, TimeUnit.SECONDS);
      return null;
    }).when(paymentsRepository).add(any());

    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<PostPaymentResponse> first = executor.submit(
          () -> service.processPayment(validRequest(), "idem-concurrent"));
      assertTrue(storingResponse.await(5, TimeUnit.SECONDS));

      Future<PostPaymentResponse> second = executor.submit(
          () -> service.processPayment(validRequest(), "idem-concurrent"));
      ExecutionException failure = assertThrows(ExecutionException.class,
          () -> second.get(5, TimeUnit.SECONDS));
      assertTrue(failure.getCause() instanceof IdempotencyConflictException);
      assertEquals(IdempotencyConflictException.IN_PROGRESS_CODE,
          ((IdempotencyConflictException) failure.getCause()).getCode());

      finishFirst.countDown();
      assertEquals(PaymentStatus.AUTHORIZED, first.get(5, TimeUnit.SECONDS).getStatus());
      verify(bankClient, times(1)).authorize(any(BankPaymentRequest.class));
    } finally {
      executor.shutdownNow();
    }
  }

  private PostPaymentRequest validRequest() {
    PostPaymentRequest request = new PostPaymentRequest();
    request.setCardNumber("2222405343248877");
    request.setExpiryMonth(12);
    request.setExpiryYear(2030);
    request.setCurrency("GBP");
    request.setAmount(100);
    request.setCvv("123");
    return request;
  }

  private BankPaymentResponse bankResponse(boolean authorized) {
    BankPaymentResponse response = new BankPaymentResponse();
    response.setAuthorized(authorized);
    response.setAuthorizationCode("test-auth-code");
    return response;
  }
}