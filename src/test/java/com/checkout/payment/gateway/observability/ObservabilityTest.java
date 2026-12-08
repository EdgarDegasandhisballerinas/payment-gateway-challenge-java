package com.checkout.payment.gateway.observability;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.checkout.payment.gateway.exception.CommonExceptionHandler;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestTemplate;

@SpringBootTest
@AutoConfigureMockMvc
class ObservabilityTest {

  private static final String VALID_REQUEST = """
      {"card_number":"2222405343248877","expiry_month":12,"expiry_year":2030,
       "currency":"GBP","amount":100,"cvv":"123"}
      """;

  @Autowired
  private MockMvc mvc;
  @Autowired
  private MeterRegistry registry;
  @Autowired
  private RestTemplate restTemplate;
  @Autowired
  private CommonExceptionHandler handler;
  @Autowired
  private PaymentMetrics metrics;

  @Test
  void generatesTraceIdWhenCallerDoesNotSupplyOne() throws Exception {
    mvc.perform(get("/payment/" + UUID.randomUUID()))
        .andExpect(status().isNotFound())
        .andExpect(header().exists(TraceContext.HEADER));
  }

  @Test
  void propagatesCallerSuppliedTraceIdAcrossTheRequest() throws Exception {
    String traceId = "test-trace-" + UUID.randomUUID();

    mvc.perform(get("/payment/" + UUID.randomUUID())
            .header(TraceContext.HEADER, traceId))
        .andExpect(status().isNotFound())
        .andExpect(header().string(TraceContext.HEADER, traceId));
  }

  @Test
  void validationFailureDoesNotLeakCardNumberOrCvvIntoResponse() throws Exception {
    mvc.perform(post("/payment")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"card_number":"123","expiry_month":12,"expiry_year":2030,
                 "currency":"GBP","amount":100,"cvv":"1"}
                """))
        .andExpect(status().isBadRequest())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
            .jsonPath("$.message", containsString("cardNumber")))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
            .jsonPath("$.message", org.hamcrest.Matchers.not(containsString("123"))));
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void paymentLogsDoNotContainCardholderDataOrCvv(CapturedOutput output) throws Exception {
    MockRestServiceServer bank = MockRestServiceServer.bindTo(restTemplate).build();
    bank.expect(requestTo("http://localhost:8080/payments"))
        .andRespond(withSuccess("{\"authorized\":true}", MediaType.APPLICATION_JSON));

    mvc.perform(post("/payment")
            .contentType(MediaType.APPLICATION_JSON)
            .content(VALID_REQUEST))
        .andExpect(status().isOk());

    String logs = output.getAll();
    assertTrue(logs.contains("amount=100 currency=GBP"), "non-sensitive fields should be logged");
    assertFalse(logs.contains("2222405343248877"), "PAN must not appear in logs");
    assertFalse(logs.contains("12/2030"), "expiry date must not appear in logs");
    assertFalse(logs.contains("cvv=123"), "CVV must not appear in logs");
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void invalidPaymentIdIsLoggedWithTraceIdAndCounted(CapturedOutput output) throws Exception {
    String traceId = "bad-id-trace-" + UUID.randomUUID();
    double before = registry.get("request.rejected")
        .tag("reason", "invalid_payment_id").counter().count();

    mvc.perform(get("/payment/not-a-uuid").header(TraceContext.HEADER, traceId))
        .andExpect(status().isBadRequest());

    String logs = output.getAll();
    assertTrue(logs.contains(traceId), "log should carry the request traceId");
    assertTrue(logs.contains("Payment id rejected"), "type mismatch should be logged");
    assertTrue(logs.contains("not-a-uuid"), "log should include the rejected value");
    assertEquals(before + 1.0, registry.get("request.rejected")
        .tag("reason", "invalid_payment_id").counter().count());
  }

  @Test
  void unexpectedInternalErrorReturnsUnified500AndIsCounted() {
    double before = registry.get("internal.error").counter().count();

    var response = handler.handleUnexpected(new IllegalStateException("boom"));

    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
    assertEquals("Internal server error", response.getBody().getMessage());
    assertEquals(before + 1.0, registry.get("internal.error").counter().count());
  }

  @Test
  void customMetersAreRegisteredInTheApplicationContext() {
    assertNotNull(registry.get("payment.result")
        .tag("status", com.checkout.payment.gateway.enums.PaymentStatus.AUTHORIZED.getValue())
        .counter());
    assertNotNull(registry.get("bank.call.duration").tag("result", "success").timer());
    assertNotNull(registry.get("repository.operation").counter());
  }

  @Test
  void bankCallLatencyIsRecordedPerResult() {
    String[] results = {"success", "unavailable", "invalid_response", "invalid_request"};
    double[] before = new double[results.length];
    for (int i = 0; i < results.length; i++) {
      before[i] = bankTimerCount(results[i]);
    }

    metrics.recordBankSuccess(1_000_000L);
    metrics.recordBankUnavailable(1_000_000L);
    metrics.recordBankInvalidResponse(1_000_000L);
    metrics.recordBankInvalidRequest(1_000_000L);

    for (int i = 0; i < results.length; i++) {
      assertEquals(before[i] + 1.0, bankTimerCount(results[i]),
          "timer for result=" + results[i] + " should increase by exactly one");
    }
  }

  private double bankTimerCount(String result) {
    return registry.get("bank.call.duration").tag("result", result).timer().count();
  }
}