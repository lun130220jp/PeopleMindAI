package com.peoplemind.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PeopleMindApplication {

    public static void main(String[] args) {
        SpringApplication.run(PeopleMindApplication.class, args);
    }
}
