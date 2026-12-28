package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.entities.Membership;
import works.weave.socks.orders.services.MembershipService;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Premium membership.
 * <ul>
 * <li>Plan: GET /memberships/plan (open: fee and benefits).</li>
 * <li>One customer, for the front-end acting for that logged-in customer (header X-Internal-Token):
 * GET status and savings (read-only: never charges), PUT to join (body: customer, address and card links to
 * charge), DELETE to cancel. Renewals are charged only when an order is placed.</li>
 * <li>Management (header X-Admin-Token): GET /memberships, GET /memberships/report,
 * POST /memberships/{id}/grant?months=N, POST /memberships/{id}/revoke,
 * POST /memberships/{id}/payment?paid=true|false (settle a payment whose outcome was unknown).</li>
 * </ul>
 */
@RestController
@RequestMapping("/memberships")
public class MembershipController {

    @Autowired
    private MembershipService membershipService;

    @Autowired
    private ApiTokens tokens;

    /** Links the front-end sends when a customer joins: what to charge the fee to. */
    public static class JoinRequest {
        public String customer;
        public String address;
        public String card;
    }

    @RequestMapping(path = "/plan", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> plan() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fee", membershipService.getFee());
        body.put("months", membershipService.getMonths());
        body.put("discountPercent", MembershipService.DISCOUNT_PERCENT);
        body.put("freeShipping", true);
        body.put("standardShipping", MembershipService.STANDARD_SHIPPING);
        // The fee, fees paid, savings and standard shipping are in US dollars (shipping is converted for each order).
        body.put("currency", "USD");
        return body;
    }

    @RequestMapping(path = "/{customerId}", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> get(@RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token,
                                   @PathVariable("customerId") String customerId) {
        tokens.requireInternal(token);
        Date now = new Date();
        return describe(customerId, membershipService.find(customerId), now);
    }

    @RequestMapping(path = "/{customerId}", method = RequestMethod.PUT, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> join(@RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token,
                                    @PathVariable("customerId") String customerId,
                                    @RequestBody(required = false) JoinRequest request) {
        tokens.requireInternal(token);
        Date now = new Date();
        JoinRequest links = request != null ? request : new JoinRequest();
        return describe(customerId, membershipService.join(customerId, links.customer, links.address, links.card, now), now);
    }

    @RequestMapping(path = "/{customerId}", method = RequestMethod.DELETE, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> cancel(@RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token,
                                      @PathVariable("customerId") String customerId) {
        tokens.requireInternal(token);
        Date now = new Date();
        return describe(customerId, membershipService.cancel(customerId, now), now);
    }

    @RequestMapping(method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> list(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String token) {
        tokens.requireAdmin(token);
        Date now = new Date();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Membership m : membershipService.list()) {
            result.add(status(m.getId(), m, now));
        }
        return result;
    }

    @RequestMapping(path = "/report", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> report(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String token) {
        tokens.requireAdmin(token);
        return membershipService.report(new Date());
    }

    @RequestMapping(path = "/{customerId}/grant", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> grant(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String token,
                                     @PathVariable("customerId") String customerId,
                                     @RequestParam(value = "months", defaultValue = "1") int months) {
        tokens.requireAdmin(token);
        Date now = new Date();
        return describe(customerId, membershipService.grant(customerId, months, now), now);
    }

    @RequestMapping(path = "/{customerId}/revoke", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> revoke(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String token,
                                      @PathVariable("customerId") String customerId) {
        tokens.requireAdmin(token);
        Date now = new Date();
        Membership revoked = membershipService.revoke(customerId, now);
        if (revoked == null) {
            throw new NotFoundException("No membership for customer " + customerId + ".");
        }
        return describe(customerId, revoked, now);
    }

    @RequestMapping(path = "/{customerId}/payment", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> confirmPayment(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String token,
                                              @PathVariable("customerId") String customerId,
                                              @RequestParam("paid") boolean paid) {
        tokens.requireAdmin(token);
        Date now = new Date();
        return describe(customerId, membershipService.confirmPayment(customerId, paid, now), now);
    }

    @ResponseStatus(value = org.springframework.http.HttpStatus.NOT_FOUND)
    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String s) {
            super(s);
        }
    }

    /** Status without savings (no order lookups), for lists. Payment links are never returned. */
    private Map<String, Object> status(String customerId, Membership m, Date now) {
        boolean member = m != null && m.isCurrent(now);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("customerId", customerId);
        body.put("member", member);
        body.put("since", member ? m.getSince() : null);
        body.put("expiresAt", m != null ? m.getExpiresAt() : null);
        body.put("autoRenew", member && m.isAutoRenew());
        body.put("cancelledAt", m != null ? m.getCancelledAt() : null);
        body.put("renewalFailedAt", m != null ? m.getRenewalFailedAt() : null);
        body.put("complimentary", m != null && m.isComplimentary());
        body.put("renewalDue", MembershipService.isRenewalDue(m, now));
        body.put("paymentUncertainAt", m != null ? m.getPaymentUncertainAt() : null);
        body.put("totalPaid", m != null ? works.weave.socks.orders.services.CouponService.money(m.getTotalPaid()) : null);
        return body;
    }

    private Map<String, Object> describe(String customerId, Membership m, Date now) {
        MembershipService.Savings savings = membershipService.savings(customerId);
        Map<String, Object> body = status(customerId, m, now);
        if (body.get("totalPaid") == null) {
            body.put("totalPaid", java.math.BigDecimal.ZERO.setScale(2));
        }
        body.putAll(plan());
        body.put("savings", savings.getTotal());
        body.put("memberOrders", savings.getMemberOrders());
        return body;
    }
}
