package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.entities.LoyaltyEntry;
import works.weave.socks.orders.services.LoyaltyService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * GET /loyalty/{customerId}: a customer's loyalty points, the points their placed orders will earn once shipped
 * (pending), the programme's rules and their latest movements. For the front-end (header X-Internal-Token, for the
 * logged-in customer; 20 movements) or an administrator (header X-Admin-Token; ?limit= up to 200).
 * Administrators (X-Admin-Token): POST /loyalty/{customerId}/adjust {"points": 500, "reason": "...", "key": "..."}
 * adds or (negative) takes away points, once per key (?force=true to go below zero); GET /loyalty/report.
 */
@RestController
public class LoyaltyController {
    private static final Pattern CUSTOMER_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    @Autowired
    private LoyaltyService loyalty;

    @Autowired
    private ApiTokens tokens;

    @Autowired
    private works.weave.socks.orders.config.LoyaltyConfig rules;

    @RequestMapping(path = "/loyalty/{customerId}", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> get(@PathVariable("customerId") String customerId,
                                   @RequestParam(value = "limit", defaultValue = "20") int limit,
                                   @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String internalToken,
                                   @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        boolean admin = adminToken != null && !adminToken.isEmpty(); // an empty header is no admin token
        if (admin) {
            tokens.requireAdmin(adminToken);
        } else {
            tokens.requireInternal(internalToken);
        }
        limit = admin ? Math.max(1, Math.min(limit, 200)) : 20;
        if (!CUSTOMER_ID.matcher(customerId).matches()) {
            throw new InvalidCustomerException("Invalid customer id.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("balance", loyalty.balance(customerId));
        body.put("pending", loyalty.pending(customerId)); // to come from placed orders once they ship
        body.put("pointsPerUsd", rules.getPointsPerUsd());   // earned per whole US dollar paid for items
        body.put("pointValueCents", rules.getPointCents());  // what a point is worth when spent, in US cents
        body.put("pointValueUsd", java.math.BigDecimal.valueOf(rules.getPointCents()).movePointLeft(2).toPlainString());
        body.put("expiryMonths", rules.getExpiryMonths());   // a balance expires after this long without activity (0: never)
        List<Map<String, Object>> recent = new ArrayList<>();
        for (LoyaltyEntry e : loyalty.recent(customerId, limit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", e.getType());
            m.put("points", e.getPoints());
            m.put("at", e.getAt() == null ? null : iso().format(e.getAt())); // ISO, like every date orders sends
            if (LoyaltyEntry.EARN.equals(e.getType()) || LoyaltyEntry.REVERSE.equals(e.getType())) {
                m.put("orderId", e.getReference()); // payment references stay internal
            }
            if (LoyaltyEntry.ADJUST.equals(e.getType())) {
                m.put("reason", e.getReference());
            }
            recent.add(m);
        }
        body.put("recent", recent);
        return body;
    }

    @RequestMapping(path = "/loyalty/{customerId}/adjust", method = RequestMethod.POST,
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> adjust(@PathVariable("customerId") String customerId,
                                      @RequestBody Map<String, Object> body,
                                      @RequestParam(value = "force", defaultValue = "false") boolean force,
                                      @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        if (!CUSTOMER_ID.matcher(customerId).matches()) {
            throw new InvalidCustomerException("Invalid customer id.");
        }
        Object points = body == null ? null : body.get("points");
        if (!(points instanceof Integer)) {
            throw new InvalidCustomerException("points must be a whole number.");
        }
        String key = body.get("key") instanceof String ? (String) body.get("key") : null;
        if (key != null && !key.matches("^[A-Za-z0-9:_-]{1,100}$")) {
            throw new InvalidCustomerException("key must be 1-100 letters, digits, ':', '_' or '-'.");
        }
        String reason = body.get("reason") instanceof String ? (String) body.get("reason") : null;
        int balance;
        try {
            balance = loyalty.adjust(customerId, (Integer) points, reason, key, force, new java.util.Date());
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new InvalidCustomerException(e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("balance", balance);
        return out;
    }

    @RequestMapping(path = "/loyalty/report", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> report(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return loyalty.report();
    }

    private static java.text.SimpleDateFormat iso() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ");
        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        return f;
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidCustomerException extends IllegalArgumentException {
        public InvalidCustomerException(String s) {
            super(s);
        }
    }
}
