package com.psw.gateway.utility;

import com.psw.common.dto.IncidentDto;
import com.psw.common.enums.AlertSeverity;
import com.psw.common.enums.Services;
import com.psw.gateway.model.AlertRecord;
import com.psw.gateway.client.IncidentClient;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Component
public class IncidentHandler {
    private final ExceptionParserUtil parser;
    private final IncidentClient client;
    private static final Set<String> REQUIRED_SUPPORT_DESCRIPTIONS = Set.of(
            "Unknown exception thrown",
            "Downstream service is unavailable",
            "Authentication error",
            "Request had more than one MAJOR or CRITICAL alert"
    ); //TODO: to be completed.

    public IncidentHandler (ExceptionParserUtil parser,
                            IncidentClient client) {
        this.parser = parser;
        this.client = client;
    }
    protected AlertRecord createIncidentIfRequired(AlertRecord alert){
        if (!(REQUIRED_SUPPORT_DESCRIPTIONS.contains(alert.description()) || alert.debuggingData() != null))
            return null;
        try {
            return AlertRecord.builder()
                    .logId(alert.logId())
                    .requestId(alert.requestId())
                    .incidentId(logIncident(alert))
                    .timestamp(alert.timestamp())
                    .severity(alert.severity())
                    .sourceComponent(alert.sourceComponent())
                    .description(alert.description())
                    .debuggingData(alert.debuggingData())
                    .build();
        }catch (Exception e) {
            return AlertRecord.builder()
                    .logId(UUID.randomUUID())
                    .requestId(alert.requestId())
                    .timestamp(Instant.now())
                    .severity(AlertSeverity.CRITICAL)
                    .sourceComponent(Services.LOGGER)
                    .description("Failed to log incident for" + alert.description())
                    .debuggingData(parser.exceptionParser(e))
                    .build();
        }
    }


    private Long logIncident (AlertRecord alert) {
        IncidentDto payload = new IncidentDto(
                alert.logId().toString(),
                alert.requestId().toString(),
                alert.timestamp(),
                alert.severity().name(),
                alert.sourceComponent().name(),
                alert.description(),
                alert.debuggingData().toString()
        );
        return client.logIncident(payload);
    }
}
