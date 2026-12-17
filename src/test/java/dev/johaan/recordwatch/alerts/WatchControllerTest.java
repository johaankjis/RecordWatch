package dev.johaan.recordwatch.alerts;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.johaan.recordwatch.api.ApiException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class WatchControllerTest {
    private final WatchService service = mock(WatchService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new WatchController(service)).build();

    @Test
    void createsWatchWithOptionalFormAndReturnsItsId() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.create("320193", null, "https://webhook.example/")).thenReturn(id);
        mvc.perform(post("/api/v1/watches").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"cik":"320193","webhookUrl":"https://webhook.example/"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(id.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"cik\":\"12345678901\",\"webhookUrl\":\"https://webhook.example/\"}",
            "{\"cik\":\"１２３\",\"webhookUrl\":\"https://webhook.example/\"}",
            "{\"cik\":\"12a\",\"webhookUrl\":\"https://webhook.example/\"}",
            "{\"cik\":\"12\",\"webhookUrl\":\" \"}",
            "{\"cik\":\"12\",\"form\":\" \",\"webhookUrl\":\"https://webhook.example/\"}",
            "{\"cik\":\"12\",\"form\":\"<script>\",\"webhookUrl\":\"https://webhook.example/\"}",
            "{\"cik\":\"12\",\"form\":\"123456789012345678901234567890123\",\"webhookUrl\":\"https://webhook.example/\"}"
    })
    void rejectsInvalidBodiesBeforeCallingService(String body) throws Exception {
        mvc.perform(post("/api/v1/watches").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void readsAlertsAndDeletesWatch() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.alerts(id)).thenReturn(List.of());
        mvc.perform(get("/api/v1/watches/{id}/alerts", id))
                .andExpect(status().isOk()).andExpect(content().json("[]"));
        mvc.perform(delete("/api/v1/watches/{id}", id)).andExpect(status().isNoContent());
        verify(service).delete(id);
    }

    @Test
    void mapsApiExceptionAndRejectsMalformedIds() throws Exception {
        UUID id = UUID.randomUUID();
        when(service.alerts(id)).thenThrow(new ApiException(HttpStatus.NOT_FOUND, "Missing watch"));
        mvc.perform(get("/api/v1/watches/{id}/alerts", id)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/watches/{id}", "invalid")).andExpect(status().isBadRequest());
    }
}
