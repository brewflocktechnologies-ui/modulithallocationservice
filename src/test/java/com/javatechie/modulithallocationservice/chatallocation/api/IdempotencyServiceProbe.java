package com.javatechie.modulithallocationservice.chatallocation.api;

import org.springframework.stereotype.Component;

/** Test-only bridge to the package-private scheduled entry point of {@link IdempotencyService}. */
@Component
public class IdempotencyServiceProbe {

    private final IdempotencyService service;

    public IdempotencyServiceProbe(IdempotencyService service) {
        this.service = service;
    }

    public void runScheduledPurge() {
        service.scheduledPurge();
    }
}
