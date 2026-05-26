package com.payments.observability;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Populates SLF4J MDC with per-request context for structured logging.
 *
 * <p>Fields added to every log line within a request:
 * <ul>
 *   <li>{@code requestId}       — random UUID assigned to this request</li>
 *   <li>{@code idempotencyKey}  — Idempotency-Key header (if present)</li>
 *   <li>{@code method}          — HTTP method</li>
 *   <li>{@code path}            — request URI</li>
 * </ul>
 *
 * <p>traceId and spanId are injected by Micrometer Tracing / Brave automatically.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class MdcFilter implements Filter {

    public static final String MDC_REQUEST_ID      = "requestId";
    public static final String MDC_IDEMPOTENCY_KEY = "idempotencyKey";
    public static final String MDC_PAYMENT_ID      = "paymentId";
    public static final String MDC_METHOD          = "method";
    public static final String MDC_PATH            = "path";

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {

        var httpReq = (HttpServletRequest) req;
        var httpRes = (HttpServletResponse) res;

        try {
            MDC.put(MDC_REQUEST_ID, UUID.randomUUID().toString());
            MDC.put(MDC_METHOD, httpReq.getMethod());
            MDC.put(MDC_PATH, httpReq.getRequestURI());

            var idempotencyKey = httpReq.getHeader("Idempotency-Key");
            if (idempotencyKey != null) {
                MDC.put(MDC_IDEMPOTENCY_KEY, idempotencyKey);
            }

            chain.doFilter(req, res);
        } finally {
            // Always clear MDC — thread pool reuse would otherwise leak context
            MDC.clear();
        }
    }

    /** Utility: set paymentId in MDC once it is known (called by the service layer). */
    public static void setPaymentId(String paymentId) {
        MDC.put(MDC_PAYMENT_ID, paymentId);
    }
}
