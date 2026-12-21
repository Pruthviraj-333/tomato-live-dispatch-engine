package com.tomato.live.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.context.annotation.Configuration;

@Configuration
@OpenAPIDefinition(
        info = @Info(
                title = "Tomato Live API",
                version = "0.1.0",
                description = "High-concurrency order dispatch, rider location ingestion, live SSE tracking, "
                        + "signed payment webhooks, and grounded AI support backend."
        )
)
@SecurityScheme(
        name = "bearerAuth",
        type = SecuritySchemeType.HTTP,
        scheme = "bearer",
        bearerFormat = "JWT",
        description = "Paste a JWT from /api/auth/login, /api/auth/register, or /api/eval/actors"
)
public class OpenApiConfig {}
