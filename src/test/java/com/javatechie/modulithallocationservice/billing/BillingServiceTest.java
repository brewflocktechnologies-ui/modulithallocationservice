package com.javatechie.modulithallocationservice.billing;

import com.javatechie.modulithallocationservice.event.VehicleExitedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class BillingServiceTest {

    @Mock
    private BillingRecordRepository billingRecordRepository;

    @InjectMocks
    private BillingService billingService;

    private BillingRecord handle(LocalDateTime entry, LocalDateTime exit) {
        billingService.handleVehicleExit(new VehicleExitedEvent("KA01AB1234", entry, exit));
        ArgumentCaptor<BillingRecord> captor = ArgumentCaptor.forClass(BillingRecord.class);
        verify(billingRecordRepository).save(captor.capture());
        return captor.getValue();
    }

    @Test
    void chargesFiftyPerHourForLongStays() {
        LocalDateTime exit = LocalDateTime.of(2026, 1, 1, 12, 0);

        BillingRecord record = handle(exit.minusHours(2), exit);

        assertThat(record.getId()).isNull();
        assertThat(record.getVehicleNumber()).isEqualTo("KA01AB1234");
        assertThat(record.getAmount()).isCloseTo(100.0, within(0.001));
        assertThat(record.getBillingTime()).isEqualTo(exit);
    }

    @Test
    void appliesMinimumChargeForShortStays() {
        LocalDateTime exit = LocalDateTime.of(2026, 1, 1, 12, 0);

        BillingRecord record = handle(exit.minusMinutes(6), exit);

        assertThat(record.getAmount()).isCloseTo(20.0, within(0.001));
    }
}
