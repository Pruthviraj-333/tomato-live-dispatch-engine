package com.tomato.live.eval;

import com.tomato.live.common.AppException;
import com.tomato.live.config.AppProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval Hooks", description = "Automated test harness provisioning (enabled via ENABLE_EVAL_HOOKS=true)")
public class EvalController {

    private final AppProperties properties;
    private final EvalService evalService;

    public EvalController(AppProperties properties, EvalService evalService) {
        this.properties = properties;
        this.evalService = evalService;
    }

    @PostMapping("/actors")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Provision test riders, restaurants, and customers near a coordinate")
    public EvalDtos.CreateActorsResponse createActors(@Valid @RequestBody EvalDtos.CreateActorsRequest request) {
        if (!properties.eval().enabled()) {
            throw AppException.notFound("EVAL_DISABLED", "Eval hooks are disabled on this environment");
        }
        return evalService.createActors(request);
    }
}
