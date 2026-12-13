package com.lectometro.readingwrapped.analytics;

import com.lectometro.readingwrapped.shared.UserContextResolver;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/wrapped")
@ConditionalOnProperty(name = "app.api.enabled", havingValue = "true", matchIfMissing = true)
public class WrappedController {

    private static final int MIN_WRAPPED_YEAR = 1900;
    private static final int MAX_WRAPPED_YEAR = 2100;

    private final AnalyticsService analyticsService;
    private final UserContextResolver userContextResolver;

    public WrappedController(AnalyticsService analyticsService, UserContextResolver userContextResolver) {
        this.analyticsService = analyticsService;
        this.userContextResolver = userContextResolver;
    }

    @GetMapping("/{year}")
    public WrappedPayload getWrappedByYear(
            @PathVariable int year,
            @RequestHeader(value = "X-User-Id", required = false) String xUserId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        validateYear(year);
        UUID userId = userContextResolver.resolveUserId(xUserId, authorization);
        return analyticsService.getWrappedForUserAndYear(userId, year);
    }

    @PostMapping("/{year}/share")
    public AnalyticsService.ShareLinkResponse shareWrapped(
            @PathVariable int year,
            @RequestHeader(value = "X-User-Id", required = false) String xUserId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        validateYear(year);
        UUID userId = userContextResolver.resolveUserId(xUserId, authorization);
        return analyticsService.createOrGetShareLink(userId, year);
    }

    @GetMapping("/shared/{shareToken}")
    public WrappedPayload getSharedWrapped(@PathVariable String shareToken) {
        return analyticsService.getWrappedByShareToken(shareToken);
    }

    private static void validateYear(int year) {
        if (year < MIN_WRAPPED_YEAR || year > MAX_WRAPPED_YEAR) {
            throw new IllegalArgumentException(
                    "El año debe estar comprendido entre " + MIN_WRAPPED_YEAR + " y " + MAX_WRAPPED_YEAR);
        }
    }
}
