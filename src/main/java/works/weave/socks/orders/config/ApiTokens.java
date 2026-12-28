package works.weave.socks.orders.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Shared secrets for endpoints that must not be open to everything on the network:
 * <ul>
 * <li>admin token (coupons.admin-token / COUPONS_ADMIN_TOKEN): coupon and membership management;</li>
 * <li>internal token (internal.api-token / INTERNAL_API_TOKEN): the front-end acting for a logged-in customer.</li>
 * </ul>
 * An endpoint whose token is not configured is disabled (fails closed).
 */
@Component
public class ApiTokens {
    public static final String ADMIN_HEADER = "X-Admin-Token";
    public static final String LEGACY_ADMIN_HEADER = "X-Coupon-Admin-Token";
    public static final String INTERNAL_HEADER = "X-Internal-Token";

    @Value("${coupons.admin-token:}")
    private String adminToken;

    @Value("${internal.api-token:}")
    private String internalToken;

    public ApiTokens() {
    }

    public ApiTokens(String adminToken, String internalToken) {
        this.adminToken = adminToken;
        this.internalToken = internalToken;
    }

    private static boolean matches(String expected, String given) {
        return given != null && MessageDigest.isEqual(
                given.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    /** @param tokens the values of the admin headers sent (either header name is accepted) */
    /** True if token is the configured admin or internal token (false when none is configured). */
    public boolean isAdminOrInternal(String admin, String internal) {
        return (adminToken != null && !adminToken.isEmpty() && matches(adminToken, admin))
                || (internalToken != null && !internalToken.isEmpty() && matches(internalToken, internal));
    }

    public void requireAdmin(String... tokens) {
        if (adminToken == null || adminToken.isEmpty()) {
            throw new ForbiddenException("Management is disabled: no admin token is configured.");
        }
        for (String token : tokens) {
            if (matches(adminToken, token)) {
                return;
            }
        }
        throw new ForbiddenException("Missing or wrong " + ADMIN_HEADER + ".");
    }

    public void requireInternal(String token) {
        if (internalToken == null || internalToken.isEmpty()) {
            throw new NotConfiguredException("Membership is disabled: no internal API token is configured.");
        }
        if (!matches(internalToken, token)) {
            throw new ForbiddenException("Missing or wrong " + INTERNAL_HEADER + ".");
        }
    }

    @ResponseStatus(value = HttpStatus.FORBIDDEN)
    public static class ForbiddenException extends RuntimeException {
        public ForbiddenException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.SERVICE_UNAVAILABLE)
    public static class NotConfiguredException extends RuntimeException {
        public NotConfiguredException(String s) {
            super(s);
        }
    }
}
