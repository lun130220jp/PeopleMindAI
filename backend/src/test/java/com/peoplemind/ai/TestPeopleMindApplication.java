package com.peoplemind.ai;

import org.springframework.boot.SpringApplication;

public class TestPeopleMindApplication {

	public static void main(String[] args) {
		SpringApplication.from(PeopleMindApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
