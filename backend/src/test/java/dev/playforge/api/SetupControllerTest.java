package dev.playforge.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Test profile: local provider and demo engines, no web build — so only workspace (ok) and web (missing). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SetupControllerTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    dev.playforge.config.PlayforgeProperties props;

    @Test
    void reportsApplicableChecks() throws Exception {
        mvc.perform(get("/api/setup"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ready").value(false))
                .andExpect(jsonPath("$.checks", hasSize(2)))
                .andExpect(jsonPath("$.checks[0].id").value("workspace"))
                .andExpect(jsonPath("$.checks[0].label").value("工作区"))
                .andExpect(jsonPath("$.checks[0].ok").value(true))
                .andExpect(jsonPath("$.checks[0].detail", notNullValue()))
                .andExpect(jsonPath("$.checks[0].fix").value(nullValue()))
                .andExpect(jsonPath("$.checks[1].id").value("web"))
                .andExpect(jsonPath("$.checks[1].ok").value(false))
                .andExpect(jsonPath("$.checks[1].fix", notNullValue()));
    }

    @Test
    void onlyPassingReportsAreCachedAndFreshBypassesTheCache() throws Exception {
        mvc.perform(get("/api/setup").param("fresh", "1")).andExpect(jsonPath("$.checks[1].ok").value(false));
        java.nio.file.Path web = props.webDir();
        java.nio.file.Files.createDirectories(web);
        java.nio.file.Path index = web.resolve("index.html");
        java.nio.file.Files.writeString(index, "<html></html>");
        try {
            // The failure was not cached: the fix shows at once, and this passing report is cached.
            mvc.perform(get("/api/setup")).andExpect(jsonPath("$.checks[1].ok").value(true));
            java.nio.file.Files.delete(index);
            mvc.perform(get("/api/setup")).andExpect(jsonPath("$.checks[1].ok").value(true)); // cached pass
            mvc.perform(get("/api/setup").param("fresh", "1")).andExpect(jsonPath("$.checks[1].ok").value(false));
        } finally {
            java.nio.file.Files.deleteIfExists(index);
        }
    }
}
