package com.javatechie.modulithallocationservice.notification;

import com.javatechie.modulithallocationservice.event.VehicleEnteredEvent;
import com.javatechie.modulithallocationservice.event.VehicleExitedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationServiceTest {

    private final PrintStream originalOut = System.out;
    private final ByteArrayOutputStream captured = new ByteArrayOutputStream();
    private final NotificationService service = new NotificationService();

    @BeforeEach
    void captureStdout() {
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreStdout() {
        System.setOut(originalOut);
    }

    @Test
    void entryNotificationMentionsVehicleAndTime() {
        LocalDateTime entryTime = LocalDateTime.of(2026, 1, 1, 9, 30);

        service.notifyOnVehicleEntry(new VehicleEnteredEvent("KA01AB1234", entryTime));

        assertThat(captured.toString(StandardCharsets.UTF_8))
                .contains("KA01AB1234")
                .contains(entryTime.toString())
                .contains("Welcome!");
    }

    @Test
    void exitNotificationThanksTheVisitor() {
        LocalDateTime exitTime = LocalDateTime.of(2026, 1, 1, 11, 30);

        service.notifyOnVehicleExit(new VehicleExitedEvent("KA01AB1234", exitTime.minusHours(2), exitTime));

        assertThat(captured.toString(StandardCharsets.UTF_8))
                .contains("KA01AB1234")
                .contains("Thank you for visiting!");
    }
}
