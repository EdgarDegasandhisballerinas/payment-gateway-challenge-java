package com.checkout.payment.gateway.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.checkout.payment.gateway.model.PostPaymentResponse;
import com.checkout.payment.gateway.observability.PaymentMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

class PaymentsRepositoryTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final PaymentMetrics metrics = new PaymentMetrics(registry);
  private final PaymentsRepository repository = new PaymentsRepository(metrics);

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void addFailureIsLoggedWithContextAndCounted(CapturedOutput output) {
    // ConcurrentHashMap rejects a null key, exercising the repository's error path.
    PostPaymentResponse payment = new PostPaymentResponse();

    assertThrows(NullPointerException.class, () -> repository.add(payment));

    assertEquals(1.0, registry.get("repository.error")
        .tag("operation", "add").counter().count());
    assertTrue(output.getAll().contains("Failed to store payment"),
        "error log should name the failed operation");
    assertTrue(output.getAll().contains("NullPointerException"),
        "error log should carry the stack trace");
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void getFailureIsLoggedWithContextAndCounted(CapturedOutput output) {
    assertThrows(NullPointerException.class, () -> repository.get(null));

    assertEquals(1.0, registry.get("repository.error")
        .tag("operation", "get").counter().count());
    assertTrue(output.getAll().contains("Failed to look up payment"),
        "error log should name the failed operation");
    assertEquals(1.0, registry.get("repository.operation")
        .tag("operation", "get").counter().count(),
        "the failed attempt is still counted as a repository operation");
  }
}
