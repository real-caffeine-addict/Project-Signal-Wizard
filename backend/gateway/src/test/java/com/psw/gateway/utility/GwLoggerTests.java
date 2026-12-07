package com.psw.gateway.utility;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.psw.common.enums.AlertSeverity;
import com.psw.common.enums.Services;
import com.psw.gateway.model.AlertRecord;
import com.psw.gateway.model.RequestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class GwLoggerTests {
    private final IncidentHandler incidentHandler = mock(IncidentHandler.class);
    private final GwLogger logger = new GwLogger(incidentHandler, new ExceptionParserUtil());
    private final ListAppender<ILoggingEvent> requestAppender = new ListAppender<>();
    private final ListAppender<ILoggingEvent> alertAppender = new ListAppender<>();

    @Test
    void syntheticIncidentFailureStillLogsOriginalAlertsAndReturnsFirstAvailableId() {
        AlertRecord first = alert(AlertSeverity.MAJOR, "first");
        AlertRecord second = AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(first.requestId())
                .timestamp(Instant.now())
                .severity(AlertSeverity.CRITICAL)
                .sourceComponent(Services.LOGGER)
                .description("second")
                .build();
        AlertRecord firstPersisted = AlertRecord.builder()
                .logId(first.logId())
                .requestId(first.requestId())
                .incidentId(91L)
                .timestamp(first.timestamp())
                .severity(first.severity())
                .sourceComponent(first.sourceComponent())
                .description(first.description())
                .build();
        AlertRecord secondPersisted = AlertRecord.builder()
                .logId(second.logId())
                .requestId(second.requestId())
                .incidentId(92L)
                .timestamp(second.timestamp())
                .severity(second.severity())
                .sourceComponent(second.sourceComponent())
                .description(second.description())
                .build();
        when(incidentHandler.createIncidentIfRequired(org.mockito.ArgumentMatchers.argThat(
                item -> item.description().equals("Request had more than one MAJOR or CRITICAL alert"))))
                .thenThrow(new IllegalStateException("synthetic incident failed"));
        when(incidentHandler.createIncidentIfRequired(first)).thenReturn(firstPersisted);
        when(incidentHandler.createIncidentIfRequired(second)).thenReturn(secondPersisted);

        Long result = logger.logRequest(context(List.of(first, second)));

        assertThat(result).isEqualTo(91L);
        assertThat(requestAppender.list).hasSize(1);
        assertThat(alertAppender.list).hasSize(3);
        assertThat(alertAppender.list.getFirst().getArgumentArray()[0].toString())
                .contains("Failed to log incident", first.requestId().toString());
        verify(incidentHandler).createIncidentIfRequired(first);
        verify(incidentHandler).createIncidentIfRequired(second);
    }

    @BeforeEach
    void attachAppenders() {
        requestAppender.start();
        alertAppender.start();
        ((Logger) LoggerFactory.getLogger("logRequest")).addAppender(requestAppender);
        ((Logger) LoggerFactory.getLogger("alertLogger")).addAppender(alertAppender);
    }

    @AfterEach
    void detachAppenders() {
        ((Logger) LoggerFactory.getLogger("logRequest")).detachAppender(requestAppender);
        ((Logger) LoggerFactory.getLogger("alertLogger")).detachAppender(alertAppender);
    }

    @Test
    void requestWithoutAlertsWritesOneRequestLogAndReturnsNoIncidentId() {
        Long result = logger.logRequest(context(List.of()));

        assertThat(result).isNull();
        assertThat(requestAppender.list).hasSize(1);
        assertThat(alertAppender.list).isEmpty();
    }

    @Test
    void nonSevereAlertsAreEachEmittedOnceAtTheirMappedLevels() {
        List<AlertRecord> alerts = List.of(
                alert(AlertSeverity.INFO, "info"),
                alert(AlertSeverity.WARN, "warn"),
                alert(AlertSeverity.MINOR, "minor"));

        logger.logRequest(context(alerts));

        assertThat(alertAppender.list).extracting(ILoggingEvent::getLevel)
                .containsExactly(Level.INFO, Level.WARN, Level.ERROR);
        verify(incidentHandler, never()).createIncidentIfRequired(org.mockito.ArgumentMatchers.any());
        assertThat(requestAppender.list.getFirst().getArgumentArray()[0].toString())
                .contains("alerts").contains("3");
    }

    @Test
    void severeAlertWithoutIncidentIsLoggedOnceAndReturnsNoId() {
        AlertRecord alert = alert(AlertSeverity.MAJOR, "major");
        when(incidentHandler.createIncidentIfRequired(alert)).thenReturn(null);

        assertThat(logger.logRequest(context(List.of(alert)))).isNull();

        assertThat(alertAppender.list).hasSize(1);
        verify(incidentHandler).createIncidentIfRequired(alert);
    }

    @Test
    void severeAlertWithIncidentIsLoggedOnceAndReturnsId() {
        AlertRecord alert = alert(AlertSeverity.CRITICAL, "critical");
        AlertRecord persisted = AlertRecord.builder()
                .logId(alert.logId())
                .requestId(alert.requestId())
                .incidentId(91L)
                .timestamp(alert.timestamp())
                .severity(alert.severity())
                .sourceComponent(alert.sourceComponent())
                .description(alert.description())
                .debuggingData(alert.debuggingData())
                .build();
        when(incidentHandler.createIncidentIfRequired(alert)).thenReturn(persisted);

        assertThat(logger.logRequest(context(List.of(alert)))).isEqualTo(91L);

        assertThat(alertAppender.list).hasSize(1);
    }

    @Test
    void persistenceFailureAlertIsLoggedOnceAndDoesNotExposeIncidentId() {
        AlertRecord alert = alert(AlertSeverity.MAJOR, "major");
        AlertRecord fallback = AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(alert.requestId())
                .timestamp(Instant.now())
                .severity(AlertSeverity.CRITICAL)
                .sourceComponent(Services.INCIDENTS)
                .description("Failed to log incident")
                .debuggingData(Map.of("message", "offline"))
                .build();
        when(incidentHandler.createIncidentIfRequired(alert)).thenReturn(fallback);

        assertThat(logger.logRequest(context(List.of(alert)))).isNull();
        assertThat(alertAppender.list).hasSize(1);
    }

    @Test
    void multipleSevereAlertsCreateOneSyntheticAlertAndProcessEachOriginalOnce() {
        AlertRecord first = alert(AlertSeverity.MAJOR, "first");
        AlertRecord second = alert(AlertSeverity.CRITICAL, "second");
        AlertRecord synthetic = AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(first.requestId())
                .incidentId(7L)
                .timestamp(Instant.now())
                .severity(AlertSeverity.CRITICAL)
                .sourceComponent(Services.LOGGER)
                .description("Request had more than one MAJOR or CRITICAL alert")
                .build();
        when(incidentHandler.createIncidentIfRequired(org.mockito.ArgumentMatchers.argThat(
                item -> item.description().equals("Request had more than one MAJOR or CRITICAL alert"))))
                .thenReturn(synthetic);
        when(incidentHandler.createIncidentIfRequired(first)).thenReturn(null);
        when(incidentHandler.createIncidentIfRequired(second)).thenReturn(null);

        assertThat(logger.logRequest(context(List.of(first, second)))).isEqualTo(7L);

        assertThat(alertAppender.list).hasSize(3);
        verify(incidentHandler).createIncidentIfRequired(first);
        verify(incidentHandler).createIncidentIfRequired(second);
    }

    @Test
    void unicodeAndMultilineDiagnosticsRemainInStructuredAlertData() {
        UUID requestId = UUID.randomUUID();
        AlertRecord alert = AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(requestId)
                .timestamp(Instant.now())
                .severity(AlertSeverity.INFO)
                .sourceComponent(Services.GATEWAY)
                .description("תקלה – failure")
                .debuggingData(Map.of("diagnostic", "שורה ראשונה\nsecond line ☃"))
                .build();

        logger.logRequest(context(List.of(alert)));

        assertThat(alertAppender.list).hasSize(1);
        assertThat(alertAppender.list.getFirst().getArgumentArray()[0].toString())
                .contains("תקלה – failure")
                .contains("שורה ראשונה\nsecond line ☃");
    }

    @Test
    void severalQualifyingAlertsAreEachProcessedExactlyOnce() {
        AlertRecord first = alert(AlertSeverity.MAJOR, "first");
        AlertRecord second = AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(first.requestId())
                .timestamp(Instant.now())
                .severity(AlertSeverity.MAJOR)
                .sourceComponent(Services.LOGGER)
                .description("second")
                .build();
        AlertRecord third = AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(first.requestId())
                .timestamp(Instant.now())
                .severity(AlertSeverity.CRITICAL)
                .sourceComponent(Services.LOGGER)
                .description("third")
                .build();
        AlertRecord synthetic = AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(first.requestId())
                .timestamp(Instant.now())
                .severity(AlertSeverity.CRITICAL)
                .sourceComponent(Services.LOGGER)
                .description("Request had more than one MAJOR or CRITICAL alert")
                .build();
        when(incidentHandler.createIncidentIfRequired(org.mockito.ArgumentMatchers.argThat(
                item -> item.description().equals("Request had more than one MAJOR or CRITICAL alert"))))
                .thenReturn(synthetic);

        logger.logRequest(context(List.of(first, second, third)));

        verify(incidentHandler, times(1)).createIncidentIfRequired(first);
        verify(incidentHandler, times(1)).createIncidentIfRequired(second);
        verify(incidentHandler, times(1)).createIncidentIfRequired(third);
        assertThat(alertAppender.list).hasSize(4);
    }

    private RequestContext context(List<AlertRecord> alerts) {
        UUID requestId = alerts.isEmpty() ? UUID.randomUUID() : alerts.getFirst().requestId();
        return RequestContext.builder()
                .requestId(requestId).peerIp("127.0.0.1").forwardedIp("10.0.0.1")
                .importantHeaders(Map.of()).otherHeaders(Map.of()).path("/test").method("GET")
                .status(200).startedAt(Instant.now()).elapsed(1L)
                .alerts(new ArrayList<>(alerts)).build();
    }

    private AlertRecord alert(AlertSeverity severity, String description) {
        return AlertRecord.builder()
                .logId(UUID.randomUUID())
                .requestId(UUID.randomUUID())
                .timestamp(Instant.now())
                .severity(severity)
                .sourceComponent(Services.LOGGER)
                .description(description)
                .build();
    }
}
