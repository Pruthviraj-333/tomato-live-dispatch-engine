package com.tomato.live.eval;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.live.auth.JwtService;
import com.tomato.live.common.GlobalExceptionHandler;
import com.tomato.live.config.AppProperties;
import com.tomato.live.config.SecurityConfig;
import java.util.List;
import java.util.UUID;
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
@TestPropertySource(properties = "app.eval.enabled=true")
class EvalControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private EvalService evalService;

    @Test
    void createActors_returnsExactContractWhenEnabled() throws Exception {
        UUID riderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();
        when(evalService.createActors(any())).thenReturn(new EvalDtos.CreateActorsResponse(
                List.of(new EvalDtos.RiderActor(riderId, "r-tok", 2)),
                List.of(new EvalDtos.RestaurantActor(restId, "m-tok")),
                List.of(new EvalDtos.CustomerActor(custId, "c-tok"))
        ));

        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.riders[0].id").value(riderId.toString()))
                .andExpect(jsonPath("$.riders[0].token").value("r-tok"))
                .andExpect(jsonPath("$.riders[0].capacity").value(2))
                .andExpect(jsonPath("$.restaurants[0].id").value(restId.toString()))
                .andExpect(jsonPath("$.restaurants[0].token").value("m-tok"))
                .andExpect(jsonPath("$.customers[0].id").value(custId.toString()))
                .andExpect(jsonPath("$.customers[0].token").value("c-tok"));
    }

    @Test
    void createActors_rejectsInvalidCoordinatesWithUnifiedErrorFormat() throws Exception {
        mockMvc.perform(post("/api/eval/actors")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"riders":1,"near":{"lat":150.0,"lng":77.59}}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.error.request_id").exists());
    }
}
