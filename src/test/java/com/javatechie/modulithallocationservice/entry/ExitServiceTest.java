package com.javatechie.modulithallocationservice.entry;

import com.javatechie.modulithallocationservice.event.VehicleExitedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ExitServiceTest {

    @Mock
    private ParkingEntryRepository repository;

    @Mock
    private ApplicationEventPublisher publisher;

    @InjectMocks
    private ExitService exitService;

    @Test
    void vehicleExitClosesEntryAndPublishesEvent() {
        LocalDateTime entryTime = LocalDateTime.now().minusHours(2);
        ParkingEntry active = new ParkingEntry(1L, "KA01AB1234", entryTime, null, true);
        when(repository.findByVehicleNumberAndActiveTrue("KA01AB1234")).thenReturn(Optional.of(active));

        exitService.vehicleExit("KA01AB1234");

        ArgumentCaptor<ParkingEntry> entryCaptor = ArgumentCaptor.forClass(ParkingEntry.class);
        verify(repository).save(entryCaptor.capture());
        ParkingEntry saved = entryCaptor.getValue();
        assertThat(saved.isActive()).isFalse();
        assertThat(saved.getExitTime()).isNotNull().isAfterOrEqualTo(entryTime);

        ArgumentCaptor<VehicleExitedEvent> eventCaptor = ArgumentCaptor.forClass(VehicleExitedEvent.class);
        verify(publisher).publishEvent(eventCaptor.capture());
        VehicleExitedEvent event = eventCaptor.getValue();
        assertThat(event.vehicleNumber()).isEqualTo("KA01AB1234");
        assertThat(event.entryTime()).isEqualTo(entryTime);
        assertThat(event.exitTime()).isEqualTo(saved.getExitTime());
    }

    @Test
    void vehicleExitFailsWhenNoActiveEntryExists() {
        when(repository.findByVehicleNumberAndActiveTrue("UNKNOWN")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> exitService.vehicleExit("UNKNOWN"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("No active entry found for vehicle UNKNOWN");

        verify(repository, never()).save(any(ParkingEntry.class));
        verifyNoInteractions(publisher);
    }
}
