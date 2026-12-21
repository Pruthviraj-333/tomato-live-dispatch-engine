package com.tomato.live.eval;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.live.auth.JwtService;
import com.tomato.live.common.GlobalExceptionHandler;
import com.tomato.live.config.AppProperties;
import com.tomato.live.config.SecurityConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = EvalController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
@TestPropertySource(properties = "app.eval.enabled=false")
class EvalControllerDisabledTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private EvalService evalService;

    @Test
    void createActors_returns404WhenDisabled() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("EVAL_DISABLED"))
                .andExpect(jsonPath("$.error.request_id").exists());
    }
}
