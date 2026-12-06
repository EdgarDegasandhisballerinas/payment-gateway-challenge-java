package com.checkout.payment.gateway.observability;

import org.slf4j.MDC;

/** Trace id plumbing shared by the HTTP filter and the outbound bank client. */
public final class TraceContext {

  public static final String HEADER = "X-Trace-Id";
  public static final String MDC_KEY = "traceId";

  private TraceContext() {
  }

  public static String current() {
    return MDC.get(MDC_KEY);
  }

  public static void set(String traceId) {
    MDC.put(MDC_KEY, traceId);
  }

  public static void clear() {
    MDC.remove(MDC_KEY);
  }
}