package com.payments.controller;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.charset.StandardCharsets;

/**
 * Servlet filter that buffers the raw request body and exposes it as a
 * request attribute ({@value #RAW_BODY_ATTR}).
 *
 * <p>This is necessary because {@link jakarta.servlet.http.HttpServletRequest}
 * input streams can only be read once. Jackson reads the stream to deserialise
 * the DTO; we need the raw bytes earlier to compute the SHA-256 hash used for
 * idempotency conflict detection.
 *
 * <p>Only applies to POST/PUT/PATCH requests to avoid buffering large bodies
 * on GET or DELETE calls.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RawBodyFilter implements Filter {

    public static final String RAW_BODY_ATTR = "rawRequestBody";

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {

        if (request instanceof HttpServletRequest httpReq) {
            var method = httpReq.getMethod();
            if ("POST".equalsIgnoreCase(method)
                    || "PUT".equalsIgnoreCase(method)
                    || "PATCH".equalsIgnoreCase(method)) {

                var wrapper = new CachingRequestWrapper(httpReq);
                wrapper.setAttribute(RAW_BODY_ATTR, wrapper.getCachedBody());
                chain.doFilter(wrapper, response);
                return;
            }
        }

        chain.doFilter(request, response);
    }

    /**
     * Wraps the request to buffer the body bytes and allow multiple reads.
     */
    private static class CachingRequestWrapper extends HttpServletRequestWrapper {

        private final byte[] cachedBodyBytes;

        CachingRequestWrapper(HttpServletRequest request) throws IOException {
            super(request);
            this.cachedBodyBytes = request.getInputStream().readAllBytes();
        }

        String getCachedBody() {
            return new String(cachedBodyBytes, StandardCharsets.UTF_8);
        }

        @Override
        public ServletInputStream getInputStream() {
            var byteArrayInputStream = new ByteArrayInputStream(cachedBodyBytes);
            return new ServletInputStream() {
                @Override public boolean isFinished() { return byteArrayInputStream.available() == 0; }
                @Override public boolean isReady()    { return true; }
                @Override public void setReadListener(ReadListener l) {}
                @Override public int read()           { return byteArrayInputStream.read(); }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
