package dev.johaan.recordwatch.alerts;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(WatchController.class)
class WatchControllerValidationTest {
    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private WatchService service;

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"cik\":\"320193\",\"webhookUrl\":\"https://webhook.example/\",\"formTypes\":[\"10-K\"]}",
            "{\"cik\":\"320193\",\"webhookUrl\":\"https://webhook.example/\",\"unexpected\":true}"
    })
    void rejectsUnsupportedWatchFieldsAsProblemDetails(String body) throws Exception {
        mvc.perform(post("/api/v1/watches").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.title").value("Bad Request"));
        verifyNoInteractions(service);
    }
}
