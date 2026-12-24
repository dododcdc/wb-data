package com.wbdata.alert.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "wbdata.alert")
public class AlertProperties {

    private boolean enabled = true;

    private long scanFixedDelayMs = 30_000L;

    private long scanInitialDelayMs = 15_000L;

    private int startupLookbackMinutes = 10;

    private int deliveryRetentionDays = 90;

    private String cleanupCron = "0 40 3 * * *";

    private String publicBaseUrl = "";

    private boolean allowPrivateNetwork = true;

    private int connectTimeoutSeconds = 5;

    private int readTimeoutSeconds = 10;

    private int maxRetries = 2;
}
