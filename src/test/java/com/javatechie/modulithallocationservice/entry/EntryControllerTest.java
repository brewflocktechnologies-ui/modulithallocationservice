package com.javatechie.modulithallocationservice.entry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class EntryControllerTest {

    @Mock
    private EntryService entryService;

    @Mock
    private ExitService exitService;

    @InjectMocks
    private EntryController controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void entryEndpointRegistersVehicle() throws Exception {
        mockMvc.perform(post("/parking/entry").param("vehicleNumber", "KA01AB1234"))
                .andExpect(status().isOk())
                .andExpect(content().string("Vehicle entered: KA01AB1234"));

        verify(entryService).vehicleEntry("KA01AB1234");
        verifyNoInteractions(exitService);
    }

    @Test
    void exitEndpointReleasesVehicle() throws Exception {
        mockMvc.perform(post("/parking/exit").param("vehicleNumber", "KA01AB1234"))
                .andExpect(status().isOk())
                .andExpect(content().string("Vehicle exited: KA01AB1234"));

        verify(exitService).vehicleExit("KA01AB1234");
        verifyNoInteractions(entryService);
    }

    @Test
    void entryEndpointRejectsMissingVehicleNumber() throws Exception {
        mockMvc.perform(post("/parking/entry"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(entryService, exitService);
    }
}
