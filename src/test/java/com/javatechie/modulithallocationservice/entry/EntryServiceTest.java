package com.javatechie.modulithallocationservice.entry;

import com.javatechie.modulithallocationservice.event.VehicleEnteredEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;

@ExtendWith(MockitoExtension.class)
class EntryServiceTest {

    @Mock
    private ParkingEntryRepository repository;

    @Mock
    private ApplicationEventPublisher publisher;

    @InjectMocks
    private EntryService entryService;

    @Test
    void vehicleEntrySavesActiveEntryAndPublishesEvent() {
        entryService.vehicleEntry("KA01AB1234");

        ArgumentCaptor<ParkingEntry> entryCaptor = ArgumentCaptor.forClass(ParkingEntry.class);
        ArgumentCaptor<VehicleEnteredEvent> eventCaptor = ArgumentCaptor.forClass(VehicleEnteredEvent.class);

        InOrder order = inOrder(repository, publisher);
        order.verify(repository).save(entryCaptor.capture());
        order.verify(publisher).publishEvent(eventCaptor.capture());

        ParkingEntry saved = entryCaptor.getValue();
        assertThat(saved.getId()).isNull();
        assertThat(saved.getVehicleNumber()).isEqualTo("KA01AB1234");
        assertThat(saved.getEntryTime()).isNotNull();
        assertThat(saved.getExitTime()).isNull();
        assertThat(saved.isActive()).isTrue();

        VehicleEnteredEvent event = eventCaptor.getValue();
        assertThat(event.vehicleNumber()).isEqualTo("KA01AB1234");
        assertThat(event.entryTime()).isEqualTo(saved.getEntryTime());
    }
}
