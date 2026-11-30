package com.peoplemind.ai.identity;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
public class PasswordConfig {

    /** BCrypt cost 12 by default; tests may lower it via peoplemind.security.bcrypt-strength. */
    @Bean
    PasswordEncoder passwordEncoder(PeopleMindProperties props) {
        int strength = props.security().bcryptStrength();
        return new BCryptPasswordEncoder(strength >= 4 && strength <= 31 ? strength : 12);
    }
}
