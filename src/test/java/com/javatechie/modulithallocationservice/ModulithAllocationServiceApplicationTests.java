package com.javatechie.modulithallocationservice;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class ModulithAllocationServiceApplicationTests {

	@Test
	void contextLoads() {
		ApplicationModules modules = ApplicationModules.of(ModulithAllocationServiceApplication.class)
				.verify();
		new Documenter(modules).writeDocumentation();

	}

}
