package com.checkout.payment.gateway.repository;

import com.checkout.payment.gateway.model.PostPaymentResponse;
import com.checkout.payment.gateway.observability.PaymentMetrics;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentsRepository {

  private static final Logger LOG = LoggerFactory.getLogger(PaymentsRepository.class);

  private final ConcurrentHashMap<UUID, PostPaymentResponse> payments = new ConcurrentHashMap<>();
  private final PaymentMetrics metrics;

  public PaymentsRepository(PaymentMetrics metrics) {
    this.metrics = metrics;
  }

  public void add(PostPaymentResponse payment) {
    payments.put(payment.getId(), payment);
    metrics.recordRepositoryAdd();
    LOG.debug("Stored payment {} with status {}", payment.getId(), payment.getStatus());
  }

  public Optional<PostPaymentResponse> get(UUID id) {
    metrics.recordRepositoryGet();
    Optional<PostPaymentResponse> result = Optional.ofNullable(payments.get(id));
    LOG.debug("Lookup payment {} -> {}", id, result.isPresent() ? "found" : "not found");
    return result;
  }
}