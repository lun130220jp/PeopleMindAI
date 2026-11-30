package com.peoplemind.ai.common.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The {@link Clock} bean is always the real UTC system clock and is used for security
 * (token issue/expiry, leases). Business dates use {@code BusinessClock}, which honours
 * DEMO_CLOCK_DATE only in demo mode.
 */
@Configuration
public class ClockConfig {

    @Bean
    Clock systemClock() {
        return Clock.systemUTC();
    }
}
