package com.javatechie.modulithallocationservice;

import com.javatechie.modulithallocationservice.allocation.Slot;
import com.javatechie.modulithallocationservice.allocation.SlotRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;

@ExtendWith(MockitoExtension.class)
class ModulithAllocationServiceApplicationUnitTests {

    @Mock
    private SlotRepository slotRepository;

    @Test
    void initSlotsSeedsThreeSlotsWhenTableIsEmpty() throws Exception {
        when(slotRepository.count()).thenReturn(0L);

        CommandLineRunner runner = new ModulithAllocationServiceApplication().initSlots(slotRepository);
        runner.run();

        ArgumentCaptor<Slot> captor = ArgumentCaptor.forClass(Slot.class);
        verify(slotRepository, times(3)).save(captor.capture());
        List<Slot> saved = captor.getAllValues();
        assertThat(saved).extracting(Slot::getSlotCode).containsExactly("A1", "A2", "B1");
        assertThat(saved).allSatisfy(slot -> {
            assertThat(slot.isAvailable()).isTrue();
            assertThat(slot.getVehicleNumber()).isNull();
            assertThat(slot.getId()).isNull();
        });
    }

    @Test
    void initSlotsDoesNothingWhenSlotsAlreadyExist() throws Exception {
        when(slotRepository.count()).thenReturn(3L);

        new ModulithAllocationServiceApplication().initSlots(slotRepository).run();

        verify(slotRepository, never()).save(any(Slot.class));
    }

    @Test
    void mainDelegatesToSpringApplicationRun() {
        String[] args = {"--spring.profiles.active=test"};
        try (MockedStatic<SpringApplication> springApplication = mockStatic(SpringApplication.class)) {
            ModulithAllocationServiceApplication.main(args);

            springApplication.verify(() -> SpringApplication.run(ModulithAllocationServiceApplication.class, args));
        }
    }
}
