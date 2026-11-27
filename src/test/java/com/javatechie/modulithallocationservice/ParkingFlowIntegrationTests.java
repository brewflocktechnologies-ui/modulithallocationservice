package com.javatechie.modulithallocationservice;

import com.javatechie.modulithallocationservice.allocation.Slot;
import com.javatechie.modulithallocationservice.allocation.SlotRepository;
import com.javatechie.modulithallocationservice.billing.BillingRecord;
import com.javatechie.modulithallocationservice.billing.BillingRecordRepository;
import com.javatechie.modulithallocationservice.entry.EntryService;
import com.javatechie.modulithallocationservice.entry.ExitService;
import com.javatechie.modulithallocationservice.entry.ParkingEntry;
import com.javatechie.modulithallocationservice.entry.ParkingEntryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * End-to-end check of the event-driven flow across the entry, allocation,
 * billing and notification modules, against an in-memory H2 database.
 */
@SpringBootTest
@ActiveProfiles("test")
class ParkingFlowIntegrationTests {

    private static final String VEHICLE = "KA01AB1234";

    @Autowired
    private EntryService entryService;

    @Autowired
    private ExitService exitService;

    @Autowired
    private SlotRepository slotRepository;

    @Autowired
    private ParkingEntryRepository parkingEntryRepository;

    @Autowired
    private BillingRecordRepository billingRecordRepository;

    @BeforeEach
    void resetData() {
        billingRecordRepository.deleteAll();
        parkingEntryRepository.deleteAll();
        slotRepository.deleteAll();
        slotRepository.save(new Slot(null, "A1", true, null));
        slotRepository.save(new Slot(null, "A2", true, null));
    }

    @Test
    void entryAllocatesASlotAndRecordsAnActiveEntry() {
        entryService.vehicleEntry(VEHICLE);

        List<ParkingEntry> entries = parkingEntryRepository.findAll();
        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).isActive()).isTrue();

        Slot slot = slotRepository.findByVehicleNumber(VEHICLE).orElseThrow();
        assertThat(slot.isAvailable()).isFalse();
    }

    @Test
    void exitFreesSlotClosesEntryAndCreatesBill() {
        entryService.vehicleEntry(VEHICLE);

        exitService.vehicleExit(VEHICLE);

        assertThat(parkingEntryRepository.findByVehicleNumberAndActiveTrue(VEHICLE)).isEmpty();
        ParkingEntry closed = parkingEntryRepository.findAll().get(0);
        assertThat(closed.isActive()).isFalse();
        assertThat(closed.getExitTime()).isNotNull();

        assertThat(slotRepository.findByVehicleNumber(VEHICLE)).isEmpty();
        assertThat(slotRepository.findFirstByAvailableTrue()).isPresent();

        List<BillingRecord> bills = billingRecordRepository.findAll();
        assertThat(bills).hasSize(1);
        assertThat(bills.get(0).getVehicleNumber()).isEqualTo(VEHICLE);
        // instant stay -> minimum charge of 20
        assertThat(bills.get(0).getAmount()).isCloseTo(20.0, within(0.001));
    }

    @Test
    void entryFailsWhenParkingLotIsFull() {
        entryService.vehicleEntry("KA01AA0001");
        entryService.vehicleEntry("KA01AA0002");

        assertThatThrownBy(() -> entryService.vehicleEntry("KA01AA0003"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("No available slots");
    }

    @Test
    void exitFailsForVehicleThatNeverEntered() {
        assertThatThrownBy(() -> exitService.vehicleExit("NOT-PARKED"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("No active entry found for vehicle NOT-PARKED");
    }
}
