package com.stockflow.customer.internal.controller;

import com.stockflow.common.api.ApiResponse;
import com.stockflow.common.ratelimit.RateLimit;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionResource;
import com.stockflow.common.security.RequiresPermission;
import com.stockflow.customer.internal.controller.dto.AddressSuggestionPlaceResponse;
import com.stockflow.customer.internal.controller.dto.AddressSuggestionResponse;
import com.stockflow.customer.internal.service.AddressSuggestionService;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Goong address suggestions through our server (kltn-docs 18 BR-13), for every address input: the address book (staff
 * and the customer portal), the order's delivery-address change (via the address book) and an API carrier's pickup
 * points. The Goong key never leaves the server.
 *
 * <p>Never an error for Goong's sake: no key, Goong down or slow, nothing found - all answer an empty list (or 204 for
 * a place), and the input stays a plain text field. The answers are about the text typed and nobody's data.</p>
 *
 * <p>The place is {@code /place?placeId=}, not {@code /{placeId}}: Goong's place ids carry {@code /} and {@code =}, and
 * an encoded slash in a path is refused by the security firewall before any handler runs.</p>
 */
@RestController
@RequestMapping("/api/v1/geo/address-suggestions")
@PermissionResource(code = CustomerResources.ADDRESS_SUGGESTIONS, group = "Customer", label = "Address suggestions",
        apiPath = "/api/v1/geo/address-suggestions", actions = {Action.READ})
class AddressSuggestionController {

    private final AddressSuggestionService suggestions;

    AddressSuggestionController(AddressSuggestionService suggestions) {
        this.suggestions = suggestions;
    }

    /**
     * Fires while the person types (300 ms debounce on the forms), and every miss spends Goong quota: 30 calls per 10
     * seconds per user is far above typing and far below a loop, as the catalog's search box. {@code no-store}: the
     * text is the caller's own.
     */
    @GetMapping
    @Operation(summary = "Up to 5 Goong address suggestions for the typed text (18 BR-13); empty below 3 characters, "
            + "without a Goong key, or when Goong fails - never an error")
    @RequiresPermission(resource = CustomerResources.ADDRESS_SUGGESTIONS, action = Action.READ)
    @RateLimit(limit = 30, perSeconds = 10, key = RateLimit.Key.USER, bucket = "address-suggestions")
    public ResponseEntity<ApiResponse<List<AddressSuggestionResponse>>> suggest(
            @RequestParam(required = false) String q) {
        List<AddressSuggestionResponse> found = suggestions.suggest(q).stream()
                .map(s -> new AddressSuggestionResponse(s.placeId(), s.description())).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(found));
    }

    @GetMapping("/place")
    @Operation(summary = "The address and point of a picked suggestion (18 BR-13); 204 when there is none to give - "
            + "the person types the address by hand")
    @RequiresPermission(resource = CustomerResources.ADDRESS_SUGGESTIONS, action = Action.READ)
    @RateLimit(limit = 30, perSeconds = 10, key = RateLimit.Key.USER, bucket = "address-suggestions")
    public ResponseEntity<ApiResponse<AddressSuggestionPlaceResponse>> place(@RequestParam(required = false) String placeId) {
        return suggestions.place(placeId)
                .map(p -> ResponseEntity.ok().cacheControl(CacheControl.noStore())
                        .body(ApiResponse.ok(new AddressSuggestionPlaceResponse(p.formattedAddress(), p.latitude(),
                                p.longitude(), p.provinceName(), p.wardName()))))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }
}
