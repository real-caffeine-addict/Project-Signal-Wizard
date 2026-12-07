package com.psw.gateway.filter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.psw.common.enums.AlertSeverity;
import com.psw.common.enums.Services;
import com.psw.gateway.model.AlertRecord;
import com.psw.gateway.client.IncidentClient;
import com.psw.gateway.model.RequestContext;
import com.psw.gateway.utility.ContextInitUtil;
import com.psw.gateway.utility.ExceptionParserUtil;
import com.psw.gateway.utility.GwLogger;
import com.psw.gateway.utility.IncidentHandler;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;

class ContextInitFilterIntegrationTests {
    private final IncidentHandler incidentHandler = mock(IncidentHandler.class);
    private final GwLogger gwLogger = new GwLogger(incidentHandler, new ExceptionParserUtil());
    private final ContextInitFilter filter = new ContextInitFilter(
            new ContextInitUtil(), gwLogger, new ExceptionParserUtil());
    private final ListAppender<ILoggingEvent> requestLogs = new ListAppender<>();
    private final ListAppender<ILoggingEvent> alertLogs = new ListAppender<>();

    @Test
    void contextInitializationFailureStillProducesErrorResponseAndOneRequestLog() throws Exception {
        ContextInitUtil failing = mock(ContextInitUtil.class);
        doThrow(new IllegalStateException("cannot resolve headers")).when(failing).headerResolver(any(), any());
        ContextInitFilter failingFilter = new ContextInitFilter(failing, gwLogger, new ExceptionParserUtil());
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/app/documents/41");
        MockHttpServletResponse response = new MockHttpServletResponse();

        failingFilter.doFilter(request, response, (req, res) -> {
            throw new AssertionError("Downstream processing must not run after initialization fails");
        });

        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsString()).isEqualTo("Internal server error");
        assertThat(requestLogs.list).hasSize(1);
        assertThat(alertLogs.list).hasSize(1);
        assertThat(structuredArgument(alertLogs.list.getFirst()))
                .contains(((RequestContext) request.getAttribute("context")).getRequestId().toString());
    }

    @Test
    void explicitContextStatusWinsAndPersistedIncidentIdIsReturnedInHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/failure");
        MockHttpServletResponse response = new MockHttpServletResponse();
        IncidentClient client = mock(IncidentClient.class);
        when(client.logIncident(any())).thenReturn(42L);
        ExceptionParserUtil parser = new ExceptionParserUtil();
        GwLogger logger = new GwLogger(new IncidentHandler(parser, client), parser);
        ContextInitFilter incidentFilter = new ContextInitFilter(new ContextInitUtil(), logger, parser);

        incidentFilter.doFilter(request, response, (req, res) -> {
            RequestContext context = (RequestContext) req.getAttribute("context");
            context.setStatus(503);
            context.setResponseBody("temporarily unavailable");
            ((HttpServletResponse) res).setStatus(202);
            context.getAlerts().add(AlertRecord.builder()
                    .logId(UUID.randomUUID())
                    .requestId(context.getRequestId())
                    .timestamp(Instant.now())
                    .severity(AlertSeverity.MAJOR)
                    .sourceComponent(Services.LOGGER)
                    .description("Downstream service is unavailable")
                    .debuggingData(Map.of())
                    .build());
        });

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).isEqualTo("temporarily unavailable");
        assertThat(response.getHeader("X-log-ID")).isEqualTo("42");
        assertThat(requestLogs.list).hasSize(1);
        assertThat(alertLogs.list).hasSize(1);
    }

    @BeforeEach
    void captureTechnicalLogs() {
        requestLogs.start();
        alertLogs.start();
        requestLogger().addAppender(requestLogs);
        alertLogger().addAppender(alertLogs);
    }

    @AfterEach
    void stopCapturingTechnicalLogs() {
        requestLogger().detachAppender(requestLogs);
        alertLogger().detachAppender(alertLogs);
    }

    @Test
    void createsAndEnrichesOneContextForTheWholeLifecycle() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/projects/12");
        request.setRemoteAddr("192.0.2.4");
        request.addHeader("X-Forwarded-For", "198.51.100.7");
        request.addHeader("Authorization", "Bearer secret");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<RequestContext> observed = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> {
            RequestContext context = (RequestContext) req.getAttribute("context");
            observed.set(context);
            context.setResponseBody("{\"accepted\":true}");
            ((HttpServletResponse) res).setStatus(202);
        });

        RequestContext context = observed.get();
        assertThat(request.getAttribute("context")).isSameAs(context);
        assertThat(context.getRequestId()).isNotNull();
        assertThat(context.getMethod()).isEqualTo("POST");
        assertThat(context.getPath()).isEqualTo("/projects/12");
        assertThat(context.getPeerIp()).isEqualTo("192.0.2.4");
        assertThat(context.getForwardedIp()).isEqualTo("198.51.100.7");
        assertThat(context.getImportantHeaders().get("Authorization"))
                .containsExactly("[redacted]");
        assertThat(context.getStatus()).isEqualTo(202);
        assertThat(context.getElapsed()).isNotNegative();
        assertThat(response.getStatus()).isEqualTo(202);
        assertThat(response.getContentAsString()).isEqualTo("{\"accepted\":true}");
        assertThat(requestLogs.list).hasSize(1);
    }

    @Test
    void requestAndAlertLogsRetainTheSameRequestId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/alerts");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<UUID> requestId = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> {
            RequestContext context = (RequestContext) req.getAttribute("context");
            requestId.set(context.getRequestId());
            context.getAlerts().add(AlertRecord.builder()
                    .logId(UUID.randomUUID())
                    .requestId(context.getRequestId())
                    .timestamp(Instant.now())
                    .severity(AlertSeverity.INFO)
                    .sourceComponent(Services.LOGGER)
                    .description("diagnostic")
                    .debuggingData(Map.of())
                    .build());
        });

        assertThat(requestLogs.list).hasSize(1);
        assertThat(alertLogs.list).hasSize(1);
        assertThat(structuredArgument(requestLogs.list.getFirst())).contains(requestId.get().toString());
        assertThat(structuredArgument(alertLogs.list.getFirst())).contains(requestId.get().toString());
    }

    @Test
    void downstreamExceptionProducesErrorResponseAndTechnicalLogs() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/failure");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            throw new ServletException("downstream failed");
        });

        RequestContext context = (RequestContext) request.getAttribute("context");
        assertThat(Objects.requireNonNull(context).getStatus()).isEqualTo(500);
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsString()).isEqualTo("Internal server error");
        assertThat(requestLogs.list).hasSize(1);
        assertThat(alertLogs.list).hasSize(1);
        assertThat(structuredArgument(requestLogs.list.getFirst())).contains(context.getRequestId().toString());
        assertThat(structuredArgument(alertLogs.list.getFirst())).contains(context.getRequestId().toString());
    }

    @Test
    void unknownRoute404WithNoAlert () throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/unknown-route");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            throw new NoResourceFoundException(
                    HttpMethod.GET,
                    "/unknown-route",
                    "/unknown-route"
            );
        });

        RequestContext context = (RequestContext) request.getAttribute("context");
        assertThat(Objects.requireNonNull(context).getStatus()).isEqualTo(404);
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).isEqualTo("Not found");
        assertThat(requestLogs.list).hasSize(1);
        assertThat(structuredArgument(requestLogs.list.getFirst())).contains(context.getRequestId().toString());
        assertThat(alertLogs.list).isEmpty();
        verifyNoInteractions(incidentHandler);
    }

    @Test
    void committedDownstreamResponseIsNotRewrittenAfterException() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/committed");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            ((HttpServletResponse) res).setStatus(201);
            res.getWriter().write("already sent");
            res.flushBuffer();
            throw new ServletException("late failure");
        });

        assertThat(response.isCommitted()).isTrue();
        assertThat(response.getStatus()).isEqualTo(201);
        assertThat(response.getContentAsString()).isEqualTo("already sent");
        assertThat(requestLogs.list).hasSize(1);
        assertThat(alertLogs.list).anySatisfy(event -> assertThat(structuredArgument(event))
                .contains("Response ownership violation detected")
                .contains(((RequestContext) request.getAttribute("context")).getRequestId().toString()));
    }

    @Test
    void emptyContextBodyUsesFallbackWithoutAppendingDownstreamBody() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/body");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            ((RequestContext) req.getAttribute("context")).setResponseBody("");
            res.setContentType("application/json");
            res.getWriter().write("{\"value\":1}");
        });

        assertThat(response.getContentAsString()).isEqualTo("{}");
        assertThat(response.getHeader("X-log-ID")).isNull();
        assertThat(requestLogs.list).hasSize(1);
    }

    @Test
    void responseBodyIsRedactedInCanonicalRequestLog() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/secret");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
            RequestContext context = (RequestContext) req.getAttribute("context");
            context.setResponseBody("token=do-not-log");
        });

        assertThat(structuredArgument(requestLogs.list.getFirst()))
                .contains("[REDACTED]")
                .doesNotContain("do-not-log");
    }

    @Test
    void concurrentRequestsDoNotShareContextOrRequestIds() throws Exception {
        AtomicReference<RequestContext> firstContext = new AtomicReference<>();
        AtomicReference<RequestContext> secondContext = new AtomicReference<>();
        CountDownLatch bothInsideChain = new CountDownLatch(2);
        CountDownLatch releaseChains = new CountDownLatch(1);

        Thread first = requestThread("/concurrent/one", firstContext, bothInsideChain, releaseChains);
        Thread second = requestThread("/concurrent/two", secondContext, bothInsideChain, releaseChains);
        first.start();
        second.start();

        assertThat(bothInsideChain.await(5, TimeUnit.SECONDS)).isTrue();
        releaseChains.countDown();
        first.join(5_000);
        second.join(5_000);

        assertThat(first.isAlive()).isFalse();
        assertThat(second.isAlive()).isFalse();
        assertThat(firstContext.get()).isNotSameAs(secondContext.get());
        assertThat(firstContext.get().getRequestId())
                .isNotEqualTo(secondContext.get().getRequestId());
    }

    private Thread requestThread(String path,
                                 AtomicReference<RequestContext> observed,
                                 CountDownLatch bothInsideChain,
                                 CountDownLatch releaseChains) {
        return new Thread(() -> {
            try {
                filter.doFilter(new MockHttpServletRequest("GET", path),
                        new MockHttpServletResponse(), (request, response) -> {
                            observed.set((RequestContext) request.getAttribute("context"));
                            bothInsideChain.countDown();
                            try {
                                if (!releaseChains.await(5, TimeUnit.SECONDS)) {
                                    throw new ServletException("timed out waiting for concurrent request");
                                }
                            } catch (InterruptedException exception) {
                                Thread.currentThread().interrupt();
                                throw new ServletException("concurrent request interrupted", exception);
                            }
                        });
            } catch (Exception exception) {
                throw new AssertionError(exception);
            }
        });
    }

    private String structuredArgument(ILoggingEvent event) {
        return event.getArgumentArray()[0].toString();
    }

    private Logger requestLogger() {
        return (Logger) LoggerFactory.getLogger("logRequest");
    }

    private Logger alertLogger() {
        return (Logger) LoggerFactory.getLogger("alertLogger");
    }
}
