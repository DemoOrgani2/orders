package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.entities.Coupon;
import works.weave.socks.orders.repositories.CouponRepository;
import works.weave.socks.orders.services.CouponService;
import works.weave.socks.orders.services.CurrencyService;
import works.weave.socks.orders.services.MembershipService;
import works.weave.socks.orders.values.AppliedDiscount;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Coupon management and validation. Listing and creating coupons require the admin token
 * (header X-Admin-Token or X-Coupon-Admin-Token, configured with coupons.admin-token / COUPONS_ADMIN_TOKEN); with no token
 * configured they are disabled. Validation is open to other services: the front-end calls it for previews.
 */
@RestController
@RequestMapping("/coupons")
public class CouponsController {

    @Autowired
    private CouponService couponService;

    @Autowired
    private CouponRepository couponRepository;

    @Autowired
    private MembershipService membershipService;

    @Autowired
    private ApiTokens tokens;

    @Autowired
    private CurrencyService currencies;

    @RequestMapping(method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Coupon> list(@RequestHeader(value = ApiTokens.LEGACY_ADMIN_HEADER, required = false) String token,
                             @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(token, adminToken);
        return couponRepository.findAll();
    }

    @ResponseStatus(HttpStatus.CREATED)
    @RequestMapping(method = RequestMethod.POST, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Coupon create(@RequestHeader(value = ApiTokens.LEGACY_ADMIN_HEADER, required = false) String token,
                         @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken,
                         @RequestBody Coupon coupon) {
        tokens.requireAdmin(token, adminToken);
        return couponService.create(coupon);
    }

    /**
     * Previews a coupon against an item subtotal, for the given customer's membership status. Always 200 for a well-formed request: the body's
     * "valid" flag and "message" say whether the coupon applies.
     */
    @RequestMapping(path = "/{code}/validate", method = RequestMethod.GET,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> validate(@PathVariable("code") String code,
                                        @RequestParam("subtotal") BigDecimal subtotal,
                                        @RequestParam(value = "customerId", required = false) String customerId,
                                        @RequestParam(value = "currency", required = false) String currency) {
        // subtotal is in this currency: the item prices converted one by one, as checkout does.
        String ccy = currencies.code(currency);
        if (subtotal.signum() < 0) {
            throw new CouponService.InvalidCouponDefinitionException("Subtotal cannot be negative.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        String shown = CouponService.normalise(code);
        body.put("code", shown.length() > 32 ? shown.substring(0, 32) : shown);
        // Same order as checkout: the member discount first, then the coupon on what is left.
        BigDecimal itemsSubtotal = subtotal.setScale(2, RoundingMode.HALF_UP);
        BigDecimal memberDiscount = membershipService.isMemberForPreview(customerId, new Date())
                ? MembershipService.memberDiscount(itemsSubtotal) : BigDecimal.ZERO.setScale(2);
        body.put("memberDiscount", memberDiscount);
        body.put("currency", ccy);
        try {
            AppliedDiscount applied = couponService.apply(code, itemsSubtotal, itemsSubtotal.subtract(memberDiscount),
                    customerId, new Date(), base -> currencies.convert(base, ccy));
            body.put("valid", true);
            body.put("type", applied.getType());
            body.put("value", applied.getValue());
            body.put("subtotal", applied.getSubtotal());
            body.put("discount", applied.getDiscount());
            body.put("message", "Coupon " + applied.getCode() + " applied.");
        } catch (CouponService.InvalidCouponException e) {
            body.put("valid", false);
            body.put("discount", BigDecimal.ZERO.setScale(2));
            body.put("message", e.getMessage());
        }
        return body;
    }
}
