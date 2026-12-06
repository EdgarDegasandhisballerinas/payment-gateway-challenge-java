package com.checkout.payment.gateway.service;

import com.checkout.payment.gateway.exception.BankRequestInvalidException;
import com.checkout.payment.gateway.exception.BankResponseInvalidException;
import com.checkout.payment.gateway.exception.BankUnavailableException;
import com.checkout.payment.gateway.model.BankPaymentRequest;
import com.checkout.payment.gateway.model.BankPaymentResponse;
import com.checkout.payment.gateway.observability.PaymentMetrics;
import com.checkout.payment.gateway.observability.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@Service
public class BankClient {

  private static final Logger LOG = LoggerFactory.getLogger(BankClient.class);

  private final RestTemplate restTemplate;
  private final String bankUrl;
  private final PaymentMetrics metrics;

  public BankClient(RestTemplate restTemplate, @Value("${bank.api.url}") String bankUrl,
      PaymentMetrics metrics) {
    this.restTemplate = restTemplate;
    this.bankUrl = bankUrl;
    this.metrics = metrics;
  }

  public BankPaymentResponse authorize(BankPaymentRequest request) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    String traceId = TraceContext.current();
    if (StringUtils.hasText(traceId)) {
      headers.set(TraceContext.HEADER, traceId);
    }

    long start = System.nanoTime();
    try {
      LOG.debug("Calling bank at {} with traceId {}", bankUrl, traceId);
      ResponseEntity<BankPaymentResponse> response = restTemplate.exchange(
          bankUrl, HttpMethod.POST, new HttpEntity<>(request, headers), BankPaymentResponse.class);
      BankPaymentResponse body = response.getBody();
      if (body == null || body.getAuthorized() == null) {
        long elapsed = System.nanoTime() - start;
        LOG.error("Bank returned invalid response (status {}) after {}ms",
            response.getStatusCode(), elapsed / 1_000_000);
        metrics.recordBankInvalidResponse(elapsed);
        throw new BankResponseInvalidException("Bank returned an invalid response");
      }
      long elapsed = System.nanoTime() - start;
      LOG.info("Bank call succeeded in {}ms (authorized={})", elapsed / 1_000_000,
          body.getAuthorized());
      metrics.recordBankSuccess(elapsed);
      return body;
    } catch (HttpClientErrorException ex) {
      long elapsed = System.nanoTime() - start;
      LOG.error("Bank rejected gateway request (status {}) after {}ms: {}",
          ex.getStatusCode(), elapsed / 1_000_000, ex.getResponseBodyAsString());
      metrics.recordBankInvalidRequest(elapsed);
      // 4xx: the request we sent is wrong — a defect on our side, not retryable.
      throw new BankRequestInvalidException("Bank rejected the gateway request");
    } catch (HttpServerErrorException ex) {
      long elapsed = System.nanoTime() - start;
      LOG.error("Bank server error (status {}) after {}ms", ex.getStatusCode(),
          elapsed / 1_000_000);
      metrics.recordBankInvalidResponse(elapsed);
      // 5xx: the bank responded but could not fulfil the request; not a trustable response.
      throw new BankResponseInvalidException("Bank returned a server error");
    } catch (RestClientResponseException ex) {
      long elapsed = System.nanoTime() - start;
      LOG.error("Bank unexpected error response (status {}) after {}ms", ex.getStatusCode(),
          elapsed / 1_000_000);
      metrics.recordBankInvalidResponse(elapsed);
      // Any other error response carrying a status code is also an untrustworthy response.
      throw new BankResponseInvalidException("Bank returned an unexpected error response");
    } catch (RestClientException ex) {
      long elapsed = System.nanoTime() - start;
      if (ex.getCause() instanceof HttpMessageNotReadableException) {
        LOG.error("Bank returned unparseable response after {}ms", elapsed / 1_000_000);
        metrics.recordBankInvalidResponse(elapsed);
        // A response arrived but could not be parsed: the response is unusable.
        throw new BankResponseInvalidException("Bank returned an invalid response");
      }
      LOG.warn("Bank unreachable after {}ms: {}", elapsed / 1_000_000, ex.getMessage());
      metrics.recordBankUnavailable(elapsed);
      // Everything else in this branch is a transport-level failure (no response).
      throw new BankUnavailableException("Bank service unavailable");
    }
  }
}