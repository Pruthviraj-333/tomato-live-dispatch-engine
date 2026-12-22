package com.tomato.live.support;

import com.tomato.live.auth.AuthenticatedUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "AI Support & Ops", description = "Grounded Groq tool-calling support assistant and ops delay classification")
public class SupportController {

    private final SupportAgentService supportAgentService;

    public SupportController(SupportAgentService supportAgentService) {
        this.supportAgentService = supportAgentService;
    }

    @PostMapping("/api/support/ask")
    @Operation(summary = "Answer order status and delay questions strictly from live tool calls (Groq + grounded fallback)")
    public SupportDtos.AskResponse ask(
            @Valid @RequestBody SupportDtos.AskRequest request,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return supportAgentService.ask(request, user);
    }

    @GetMapping("/api/ops/delays")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Classify delay reasons across recent orders for operations (admin)")
    public SupportDtos.OpsDelaysResponse getOpsDelays(
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit
    ) {
        return supportAgentService.getOpsDelays(limit);
    }
}
