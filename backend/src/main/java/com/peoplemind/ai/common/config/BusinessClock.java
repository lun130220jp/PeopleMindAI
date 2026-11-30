package com.peoplemind.ai.common.config;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.stereotype.Component;

/**
 * Business date source. In demo mode with DEMO_CLOCK_DATE set, "today" is the fixed simulation date;
 * otherwise it is the real system date in the application time zone (Asia/Hong_Kong). Security-relevant instants
 * (token expiry, approval expiry, leases) always use the real {@link Clock}; requests can never change either.
 */
@Component
public class BusinessClock {

    private final ZoneId zone;
    private final LocalDate simulationDate;
    private final Clock clock;

    public BusinessClock(PeopleMindProperties props, Clock clock) {
        this.zone = ZoneId.of(props.timezone() == null ? "Asia/Hong_Kong" : props.timezone());
        this.clock = clock;
        String demoDate = props.demoClockDate();
        this.simulationDate = props.demoMode() && demoDate != null && !demoDate.isBlank() ? LocalDate.parse(demoDate) : null;
    }

    public LocalDate today() {
        return simulationDate != null ? simulationDate : LocalDate.now(clock.withZone(zone));
    }

    public ZoneId zone() {
        return zone;
    }

    /** The real (injected) instant - technical timestamps never use the simulated business date. */
    public java.time.Instant instant() {
        return clock.instant();
    }

    public boolean simulated() {
        return simulationDate != null;
    }
}
