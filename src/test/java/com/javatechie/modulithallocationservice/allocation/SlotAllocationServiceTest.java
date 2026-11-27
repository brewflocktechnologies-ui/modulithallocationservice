package com.javatechie.modulithallocationservice.allocation;

import com.javatechie.modulithallocationservice.event.VehicleEnteredEvent;
import com.javatechie.modulithallocationservice.event.VehicleExitedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SlotAllocationServiceTest {

    private static final String VEHICLE = "KA01AB1234";

    @Mock
    private SlotRepository slotRepository;

    @InjectMocks
    private SlotAllocationService service;

    private VehicleEnteredEvent entered() {
        return new VehicleEnteredEvent(VEHICLE, LocalDateTime.now());
    }

    private VehicleExitedEvent exited() {
        LocalDateTime now = LocalDateTime.now();
        return new VehicleExitedEvent(VEHICLE, now.minusHours(1), now);
    }

    @Test
    void entryAllocatesFirstAvailableSlot() {
        Slot free = new Slot(1L, "A1", true, null);
        when(slotRepository.findFirstByAvailableTrue()).thenReturn(Optional.of(free));

        service.handleVehicleEntry(entered());

        ArgumentCaptor<Slot> captor = ArgumentCaptor.forClass(Slot.class);
        verify(slotRepository).save(captor.capture());
        assertThat(captor.getValue().isAvailable()).isFalse();
        assertThat(captor.getValue().getVehicleNumber()).isEqualTo(VEHICLE);
        assertThat(captor.getValue().getSlotCode()).isEqualTo("A1");
    }

    @Test
    void entryFailsWhenNoSlotIsAvailable() {
        when(slotRepository.findFirstByAvailableTrue()).thenReturn(Optional.empty());
        VehicleEnteredEvent event = entered();

        assertThatThrownBy(() -> service.handleVehicleEntry(event))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("No available slots");

        verify(slotRepository, never()).save(any(Slot.class));
    }

    @Test
    void exitFreesTheVehiclesSlot() {
        Slot occupied = new Slot(1L, "A1", false, VEHICLE);
        when(slotRepository.findByVehicleNumber(VEHICLE)).thenReturn(Optional.of(occupied));

        service.handleVehicleExit(exited());

        ArgumentCaptor<Slot> captor = ArgumentCaptor.forClass(Slot.class);
        verify(slotRepository).save(captor.capture());
        assertThat(captor.getValue().isAvailable()).isTrue();
        assertThat(captor.getValue().getVehicleNumber()).isNull();
    }

    @Test
    void exitFailsWhenVehicleHasNoSlot() {
        when(slotRepository.findByVehicleNumber(VEHICLE)).thenReturn(Optional.empty());
        VehicleExitedEvent event = exited();

        assertThatThrownBy(() -> service.handleVehicleExit(event))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("No slot found for vehicle " + VEHICLE);

        verify(slotRepository, never()).save(any(Slot.class));
    }
}
