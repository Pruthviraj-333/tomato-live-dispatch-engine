package com.tomato.live.dispatch;

import com.tomato.live.auth.AuthenticatedUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Dispatch Offers", description = "Rider dispatch offer inbox, atomic accept, and reject endpoints")
public class DispatchController {

    private final DispatchService dispatchService;

    public DispatchController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List active non-expired dispatch offers for a rider")
    public DispatchDtos.RiderOffersResponse getOffers(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return dispatchService.getRiderOffers(id, user);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Atomically accept a dispatch offer before its 30s timeout")
    public DispatchDtos.AcceptOfferResponse acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return dispatchService.acceptOffer(id, offerId, user);
    }

    @PostMapping("/{id}/offers/{offerId}/reject")
    @Operation(summary = "Reject an active dispatch offer and trigger immediate re-dispatch")
    public DispatchDtos.RejectOfferResponse rejectOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return dispatchService.rejectOffer(id, offerId, user);
    }
}
