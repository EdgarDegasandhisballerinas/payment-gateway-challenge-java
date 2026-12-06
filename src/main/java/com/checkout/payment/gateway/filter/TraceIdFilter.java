package com.checkout.payment.gateway.filter;

import com.checkout.payment.gateway.observability.TraceContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Establishes a trace id for every HTTP request: accepts an upstream id when present so a trace can
 * span systems, otherwise generates one. The id lives in MDC for the whole request and is echoed
 * in the response so callers can quote it when reporting an issue.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

  private static final Logger LOG = LoggerFactory.getLogger(TraceIdFilter.class);

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
      FilterChain filterChain) throws ServletException, IOException {
    String traceId = request.getHeader(TraceContext.HEADER);
    if (!StringUtils.hasText(traceId)) {
      traceId = UUID.randomUUID().toString();
    }
    TraceContext.set(traceId);
    response.setHeader(TraceContext.HEADER, traceId);

    long start = System.nanoTime();
    try {
      filterChain.doFilter(request, response);
    } finally {
      long elapsedMs = (System.nanoTime() - start) / 1_000_000;
      LOG.info("HTTP {} {} -> {} ({}ms)", request.getMethod(), request.getRequestURI(),
          response.getStatus(), elapsedMs);
      TraceContext.clear();
    }
  }
}