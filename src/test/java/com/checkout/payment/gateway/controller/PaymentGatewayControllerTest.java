package com.checkout.payment.gateway.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.checkout.payment.gateway.enums.PaymentStatus;
import com.checkout.payment.gateway.model.PostPaymentResponse;
import com.checkout.payment.gateway.repository.PaymentsRepository;
import com.jayway.jsonpath.JsonPath;
import java.io.IOException;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.match.MockRestRequestMatchers;
import org.springframework.test.web.client.response.MockRestResponseCreators;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestTemplate;

@SpringBootTest
@AutoConfigureMockMvc
class PaymentGatewayControllerTest {

  private static final String BANK_URL = "http://localhost:8080/payments";
  private static final String BANK_AUTHORIZED = """
      {"authorized":true,"authorization_code":"test-auth-code"}
      """;
  private static final String BANK_DECLINED = """
      {"authorized":false,"authorization_code":""}
      """;
  private static final String VALID_REQUEST = request(q("2222405343248877"), "12", "2030",
      q("GBP"), "100", q("123"));

  @Autowired
  private MockMvc mvc;
  @Autowired
  private PaymentsRepository paymentsRepository;
  @Autowired
  private RestTemplate restTemplate;

  private MockRestServiceServer bankServer;

  @BeforeEach
  void setUp() {
    bankServer = MockRestServiceServer.bindTo(restTemplate).build();
  }

  @Test
  void whenPaymentWithIdExistThenCorrectPaymentIsReturned() throws Exception {
    PostPaymentResponse payment = new PostPaymentResponse();
    payment.setId(UUID.randomUUID());
    payment.setAmount(10);
    payment.setCurrency("USD");
    payment.setStatus(PaymentStatus.AUTHORIZED);
    payment.setExpiryMonth(12);
    payment.setExpiryYear(2024);
    payment.setCardNumberLastFour("4321");

    paymentsRepository.add(payment);

    mvc.perform(get("/payment/" + payment.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(payment.getId().toString()))
        .andExpect(jsonPath("$.status").value(payment.getStatus().getValue()))
        .andExpect(jsonPath("$.cardNumberLastFour").value("4321"))
        .andExpect(jsonPath("$.expiryMonth").value(payment.getExpiryMonth()))
        .andExpect(jsonPath("$.expiryYear").value(payment.getExpiryYear()))
        .andExpect(jsonPath("$.currency").value(payment.getCurrency()))
        .andExpect(jsonPath("$.amount").value(payment.getAmount()));
  }

  @Test
  void whenPaymentWithIdDoesNotExistThen404IsReturned() throws Exception {
    mvc.perform(get("/payment/" + UUID.randomUUID()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.message").value("Payment not found"))
        .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
  }

  @Test
  void whenIdIsNotAUuidThen400WithErrorResponseIsReturned() throws Exception {
    mvc.perform(get("/payment/not-a-uuid"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("Invalid payment id"));
  }

  @Test
  void whenValidPaymentIsAuthorizedThen200IsReturned() throws Exception {
    expectBankCall(BANK_AUTHORIZED);

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").isNotEmpty())
        .andExpect(jsonPath("$.status").value(PaymentStatus.AUTHORIZED.getValue()))
        .andExpect(jsonPath("$.cardNumberLastFour").value("8877"))
        .andExpect(jsonPath("$.expiryMonth").value(12))
        .andExpect(jsonPath("$.expiryYear").value(2030))
        .andExpect(jsonPath("$.currency").value("GBP"))
        .andExpect(jsonPath("$.amount").value(100));

    bankServer.verify();
  }

  @Test
  void whenBankDeclinesPaymentThenDeclinedStatusIsReturned() throws Exception {
    expectBankCall(BANK_DECLINED);

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value(PaymentStatus.DECLINED.getValue()));

    bankServer.verify();
  }

  @Test
  void createdPaymentCanBeQueriedBackById() throws Exception {
    expectBankCall(BANK_AUTHORIZED);

    String created = mvc.perform(post("/payment")
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    String id = JsonPath.read(created, "$.id");

    mvc.perform(get("/payment/" + id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(id))
        .andExpect(jsonPath("$.cardNumberLastFour").value("8877"));

    bankServer.verify();
  }

  @Test
  void whenCardEndsWithLeadingZeroThenFourDigitsArePreserved() throws Exception {
    expectBankSuccess();
    String body = request(q("2222405343240123"), "12", "2030", q("GBP"), "100", q("123"));

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cardNumberLastFour").value("0123"));

    bankServer.verify();
  }

  @ParameterizedTest
  @MethodSource("invalidRequests")
  void invalidRequestsReturn400RejectedAndNeverCallBank(String body) throws Exception {
    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.status").value(PaymentStatus.REJECTED.getValue()))
        .andExpect(jsonPath("$.message").isNotEmpty());

    bankServer.verify();
  }

  @Test
  void outOfRangeMonthReportsOnlyTheFieldError() throws Exception {
    String body = request(q("2222405343248877"), "13", "2030", q("GBP"), "100", q("123"));

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message", containsString("expiryMonth")))
        .andExpect(jsonPath("$.message",
            not(containsString("Expiry date must be in the future"))));

    bankServer.verify();
  }

  @Test
  void currentMonthIsStillAccepted() throws Exception {
    YearMonth now = YearMonth.now();
    expectBankSuccess();
    String body = request(q("2222405343248877"), String.valueOf(now.getMonthValue()),
        String.valueOf(now.getYear()), q("GBP"), "100", q("123"));

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk());

    bankServer.verify();
  }

  @ParameterizedTest
  @MethodSource("validBoundaryRequests")
  void boundaryValuesWithinRulesAreAccepted(String body) throws Exception {
    expectBankSuccess();

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value(PaymentStatus.AUTHORIZED.getValue()));

    bankServer.verify();
  }

  @Test
  void malformedJsonReturns400Rejected() throws Exception {
    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON)
            .content("{\"card_number\":"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.status").value(PaymentStatus.REJECTED.getValue()))
        .andExpect(jsonPath("$.message", containsString("malformed JSON")));

    bankServer.verify();
  }

  @Test
  void bank200WithoutAuthorizedFieldReturns502() throws Exception {
    bankServer.expect(requestTo(BANK_URL))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.message").value("Bank returned an invalid response"));

    bankServer.verify();
  }

  @Test
  void bank200WithEmptyBodyReturns502() throws Exception {
    bankServer.expect(requestTo(BANK_URL)).andRespond(withSuccess("", MediaType.APPLICATION_JSON));

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.message").value("Bank returned an invalid response"));

    bankServer.verify();
  }

  @Test
  void bank200WithMalformedJsonReturns502() throws Exception {
    bankServer.expect(requestTo(BANK_URL))
        .andRespond(withSuccess("<html>error</html>", MediaType.APPLICATION_JSON));

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.message").value("Bank returned an invalid response"));

    bankServer.verify();
  }

  @Test
  void bank5xxReturns502() throws Exception {
    bankServer.expect(requestTo(BANK_URL))
        .andRespond(MockRestResponseCreators.withServiceUnavailable());

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.message").value("Bank returned a server error"));

    bankServer.verify();
  }

  @Test
  void bank4xxReturns500() throws Exception {
    bankServer.expect(requestTo(BANK_URL)).andRespond(withBadRequest());

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.message").value("Bank rejected the gateway request"))
        .andExpect(jsonPath("$.code").value("BANK_REQUEST_INVALID"));

    bankServer.verify();
  }

  @Test
  void bankConnectionFailureReturns503() throws Exception {
    bankServer.expect(requestTo(BANK_URL))
        .andRespond(withException(new IOException("connection refused")));

    mvc.perform(post("/payment").contentType(MediaType.APPLICATION_JSON).content(VALID_REQUEST))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.message").value("Bank service unavailable"));

    bankServer.verify();
  }

  @Test
  void sameIdempotencyKeyReplaysTheFirstResponse() throws Exception {
    String key = UUID.randomUUID().toString();
    expectBankSuccess();

    String firstBody = mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    String replayBody = mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();

    assertEquals(firstBody, replayBody);
    bankServer.verify();
  }

  @Test
  void sameIdempotencyKeyReplaysDeclinedResponse() throws Exception {
    String key = UUID.randomUUID().toString();
    bankServer.expect(requestTo(BANK_URL)).andRespond(withSuccess(
        BANK_DECLINED, MediaType.APPLICATION_JSON));

    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value(PaymentStatus.DECLINED.getValue()));
    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value(PaymentStatus.DECLINED.getValue()));

    bankServer.verify();
  }

  @Test
  void sameIdempotencyKeyWithDifferentPayloadReturns409() throws Exception {
    String key = UUID.randomUUID().toString();
    expectBankSuccess();

    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk());

    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST.replace("\"amount\":100", "\"amount\":999")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"))
        .andExpect(jsonPath("$.message", containsString("different request")));

    bankServer.verify();
  }

  @Test
  void concurrentRequestWithSameKeyReturnsInProgressCode() throws Exception {
    String key = UUID.randomUUID().toString();
    CountDownLatch firstAtBank = new CountDownLatch(1);
    CountDownLatch releaseBank = new CountDownLatch(1);
    bankServer.expect(requestTo(BANK_URL))
        .andRespond(request -> {
          firstAtBank.countDown();
          try {
            releaseBank.await(5, TimeUnit.SECONDS);
          } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
          }
          return withSuccess(BANK_AUTHORIZED, MediaType.APPLICATION_JSON).createResponse(request);
        });

    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      Future<?> first = executor.submit(() -> {
        try {
          mvc.perform(post("/payment")
              .header("Idempotency-Key", key)
              .contentType(MediaType.APPLICATION_JSON)
              .content(VALID_REQUEST));
        } catch (Exception ex) {
          throw new IllegalStateException(ex);
        }
      });
      assertTrue(firstAtBank.await(5, TimeUnit.SECONDS));

      mvc.perform(post("/payment")
              .header("Idempotency-Key", key)
              .contentType(MediaType.APPLICATION_JSON)
              .content(VALID_REQUEST))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("IDEMPOTENCY_IN_PROGRESS"))
          .andExpect(jsonPath("$.message", containsString("already in progress")));

      releaseBank.countDown();
      first.get(5, TimeUnit.SECONDS);
      bankServer.verify();
    } finally {
      releaseBank.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void invalidRequestWithKeyDoesNotReserveTheKey() throws Exception {
    String key = UUID.randomUUID().toString();
    String invalid = request(q("123"), "12", "2030", q("GBP"), "100", q("123"));
    expectBankSuccess();

    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(invalid))
        .andExpect(status().isBadRequest());

    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk());

    bankServer.verify();
  }

  @Test
  void bankFailureKeepsFailedKeyAndBlocksRetry() throws Exception {
    String key = UUID.randomUUID().toString();
    bankServer.expect(requestTo(BANK_URL))
        .andRespond(MockRestResponseCreators.withServiceUnavailable());

    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.code").value("BANK_RESPONSE_INVALID"));

    mvc.perform(post("/payment")
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"))
        .andExpect(jsonPath("$.message", containsString("previously failed")));

    bankServer.verify();
  }

  @Test
  void blankIdempotencyKeyIsTreatedAsNoKey() throws Exception {
    expectBankSuccess();
    expectBankSuccess();

    String firstBody = mvc.perform(post("/payment")
            .header("Idempotency-Key", "   ")
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    String secondBody = mvc.perform(post("/payment")
            .header("Idempotency-Key", "   ")
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();

    String firstId = JsonPath.read(firstBody, "$.id");
    String secondId = JsonPath.read(secondBody, "$.id");
    assertNotEquals(firstId, secondId);
    bankServer.verify();
  }

  private static Stream<String> invalidRequests() {
    String year = String.valueOf(YearMonth.now().plusYears(2).getYear());
    return Stream.of(
        request("null", "12", year, q("GBP"), "100", q("123")),
        request(q("222240534324"), "12", year, q("GBP"), "100", q("123")),
        request(q("22224053432488771234"), "12", year, q("GBP"), "100", q("123")),
        request(q("222240534324887a"), "12", year, q("GBP"), "100", q("123")),
        request("2222405343248877", "12", year, q("GBP"), "100", q("123")),
        request(q("2222405343248877"), "0", year, q("GBP"), "100", q("123")),
        request(q("2222405343248877"), "13", year, q("GBP"), "100", q("123")),
        request(q("2222405343248877"), "null", year, q("GBP"), "100", q("123")),
        request(q("2222405343248877"), "12", "2020", q("GBP"), "100", q("123")),
        request(q("2222405343248877"), "12", year, q("JPY"), "100", q("123")),
        request(q("2222405343248877"), "12", year, q("GBP"), "100", q("12")),
        request(q("2222405343248877"), "12", year, q("GBP"), "100", q("12345")),
        request(q("2222405343248877"), "12", year, q("GBP"), "\"100\"", q("123")),
        request(q("2222405343248877"), "\"12\"", year, q("GBP"), "100", q("123")),
        request(q("2222405343248877"), "12", q("2030"), q("GBP"), "100", q("123")),
        request(q("2222405343248877"), "12", year, q("GBP"), "100.5", q("123")),
        request(q("2222405343248877"), "12", year, q("GBP"), "-1", q("123"))
    );
  }

  private static Stream<String> validBoundaryRequests() {
    String year = String.valueOf(YearMonth.now().plusYears(2).getYear());
    return Stream.of(
        request(q("22224053432488"), "12", year, q("GBP"), "100", q("123")),
        request(q("2222405343248877123"), "1", year, q("USD"), "0", q("1234")),
        request(q("2222405343248877"), "12", year, q("EUR"), "100", q("123"))
    );
  }

  private static String q(String value) {
    return "\"" + value + "\"";
  }

  private static String request(String cardNumber, String month, String year, String currency,
      String amount, String cvv) {
    return """
        {"card_number":%s,"expiry_month":%s,"expiry_year":%s,
         "currency":%s,"amount":%s,"cvv":%s}
        """.formatted(cardNumber, month, year, currency, amount, cvv);
  }

  @Test
  void traceIdIsForwardedToBank() throws Exception {
    String traceId = "bank-trace-" + UUID.randomUUID();
    bankServer.expect(requestTo(BANK_URL))
        .andExpect(MockRestRequestMatchers.header(
            com.checkout.payment.gateway.observability.TraceContext.HEADER, traceId))
        .andRespond(withSuccess(BANK_AUTHORIZED, MediaType.APPLICATION_JSON));

    mvc.perform(post("/payment")
            .header(com.checkout.payment.gateway.observability.TraceContext.HEADER, traceId)
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk());

    bankServer.verify();
  }

  private void expectBankSuccess() {
    bankServer.expect(requestTo(BANK_URL))
        .andExpect(method(HttpMethod.POST))
        .andRespond(withSuccess(BANK_AUTHORIZED, MediaType.APPLICATION_JSON));
  }

  private void expectBankCall(String bankResponseJson) {
    bankServer.expect(requestTo(BANK_URL))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().json("""
            {"card_number":"2222405343248877","expiry_date":"12/2030",
             "currency":"GBP","amount":100,"cvv":"123"}
            """))
        .andExpect(MockRestRequestMatchers.jsonPath("$.card_number").value("2222405343248877"))
        .andExpect(MockRestRequestMatchers.jsonPath("$.cvv").value("123"))
        .andRespond(withSuccess(bankResponseJson, MediaType.APPLICATION_JSON));
  }
}