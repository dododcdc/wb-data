package com.wbdata.common.observability;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestTraceFilterTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void generatesTraceIdSetsHeaderPopulatesAndClearsMdc() throws ServletException, IOException {
        RequestTraceFilter filter = new RequestTraceFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/datasources/plugins");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> insideMdc = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> insideMdc.set(MDC.get(RequestTraceFilter.MDC_KEY)));

        assertThat(insideMdc.get()).isNotBlank();
        assertThat(response.getHeader(RequestTraceFilter.REQUEST_ID_HEADER)).isEqualTo(insideMdc.get());
        assertThat(MDC.get(RequestTraceFilter.MDC_KEY)).isNull();
    }

    @Test
    void preservesValidIncomingRequestId() throws ServletException, IOException {
        RequestTraceFilter filter = new RequestTraceFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/auth/me");
        request.addHeader(RequestTraceFilter.REQUEST_ID_HEADER, "req-abc_123.xyz");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> insideMdc = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> insideMdc.set(MDC.get(RequestTraceFilter.MDC_KEY)));

        assertThat(insideMdc.get()).isEqualTo("req-abc_123.xyz");
        assertThat(response.getHeader(RequestTraceFilter.REQUEST_ID_HEADER)).isEqualTo("req-abc_123.xyz");
    }

    @Test
    void replacesUnsafeIncomingRequestIdAndClearsMdcOnException() {
        RequestTraceFilter filter = new RequestTraceFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/query/execute/1");
        request.addHeader(RequestTraceFilter.REQUEST_ID_HEADER, "bad\ninjection");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> insideMdc = new AtomicReference<>();

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            insideMdc.set(MDC.get(RequestTraceFilter.MDC_KEY));
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(insideMdc.get()).isNotBlank().isNotEqualTo("bad\ninjection").doesNotContain("\n");
        assertThat(response.getHeader(RequestTraceFilter.REQUEST_ID_HEADER)).isEqualTo(insideMdc.get());
        assertThat(MDC.get(RequestTraceFilter.MDC_KEY)).isNull();
    }
}
