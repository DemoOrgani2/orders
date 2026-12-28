package works.weave.socks.orders.services;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseStatus;
import works.weave.socks.orders.entities.Coupon;
import works.weave.socks.orders.entities.CouponUsage;
import works.weave.socks.orders.repositories.CouponRepository;
import works.weave.socks.orders.values.AppliedDiscount;
import works.weave.socks.orders.values.DiscountType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class CouponService {
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Z0-9_-]{3,32}$");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final CouponRepository couponRepository;
    private final MongoOperations mongo;

    @Autowired
    public CouponService(CouponRepository couponRepository, MongoOperations mongo) {
        this.couponRepository = couponRepository;
        this.mongo = mongo;
    }

    public static String normalise(String code) {
        return code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
    }

    /** Converts a float price to an exact cent amount (avoids 0.99f becoming 0.9900000095...). */
    public static BigDecimal money(float amount) {
        return new BigDecimal(Float.toString(amount)).setScale(2, RoundingMode.HALF_UP);
    }

    /** An order amount (stored as a double, exact to the cent) as cents. */
    public static BigDecimal money(double amount) {
        return BigDecimal.valueOf(amount).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * One message for every code that cannot be used (unknown, inactive, expired, fully redeemed, below its
     * minimum order), so the answers do not reveal which codes exist. Only "already used" differs, and only a
     * customer who has used the code sees it.
     */
    private static InvalidCouponException notValid(String code) {
        return new InvalidCouponException("Coupon " + code + " is not valid.");
    }

    /**
     * Looks up a coupon and applies it to the item subtotal. Read-only: it does not use up the coupon
     * (see {@link #reserve}).
     *
     * @param customerId the customer, to check the per-customer limit; null skips that check (preview without login)
     * @throws InvalidCouponException if the coupon cannot be used for this order
     */
    public AppliedDiscount apply(String rawCode, BigDecimal subtotal, String customerId, Date now) {
        return apply(rawCode, subtotal, subtotal, customerId, now);
    }

    /**
     * Applies a coupon on top of other discounts (premium membership). The minimum order is checked against
     * the item subtotal; the coupon itself is applied to {@code discountBase}, the amount left after the
     * other discounts, and never takes off more than that.
     */
    public AppliedDiscount apply(String rawCode, BigDecimal subtotal, BigDecimal discountBase, String customerId,
                                 Date now) {
        return apply(rawCode, subtotal, discountBase, customerId, now, java.util.function.UnaryOperator.identity());
    }

    /**
     * As {@link #apply(String, BigDecimal, BigDecimal, String, Date)} for an order in another currency: subtotal and
     * discountBase are in that currency, and {@code fromBase} converts the coupon's amounts (its minimum order and a
     * fixed discount, defined in the base currency) into it. The result's value is then the converted fixed amount.
     */
    public AppliedDiscount apply(String rawCode, BigDecimal subtotal, BigDecimal discountBase, String customerId,
                                 Date now, java.util.function.UnaryOperator<BigDecimal> fromBase) {
        String code = normalise(rawCode);
        if (code.isEmpty()) {
            throw new InvalidCouponException("Coupon code is empty.");
        }
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw notValid(code.length() > 32 ? code.substring(0, 32) : code);
        }
        Coupon coupon = couponRepository.findByCode(code);
        if (coupon == null || !coupon.isActive()) {
            throw notValid(code);
        }
        if (coupon.getExpiresAt() != null && now.after(coupon.getExpiresAt())) {
            throw notValid(code);
        }
        if (coupon.getMaxRedemptions() > 0 && coupon.getRedemptions() >= coupon.getMaxRedemptions()) {
            throw notValid(code);
        }
        if (customerId != null && coupon.getPerCustomerLimit() > 0) {
            CouponUsage usage = mongo.findById(CouponUsage.key(code, customerId), CouponUsage.class);
            if (usage != null && usage.getCount() >= coupon.getPerCustomerLimit()) {
                throw new InvalidCouponException("You have already used coupon " + code + ".");
            }
        }
        BigDecimal minimum = fromBase.apply(money(coupon.getMinOrderValue()));
        if (subtotal.compareTo(minimum) < 0) {
            // Same answer as an unknown code: a specific message here would confirm that the code exists.
            throw notValid(code);
        }

        BigDecimal base = discountBase.setScale(2, RoundingMode.HALF_UP);
        BigDecimal value = money(coupon.getValue());
        BigDecimal discount;
        if (coupon.getType() == DiscountType.PERCENTAGE) {
            discount = base.multiply(value).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        } else {
            value = fromBase.apply(value);
            discount = value;
        }
        // Never discount more than the items are still worth; shipping is not discounted by coupons.
        if (discount.compareTo(base) > 0) {
            discount = base;
        }
        if (discount.signum() < 0) {
            discount = BigDecimal.ZERO;
        }
        return new AppliedDiscount(code, coupon.getType(), value, base, discount.setScale(2, RoundingMode.HALF_UP));
    }

    /**
     * Uses up one redemption of the coupon for this customer. Atomic, so concurrent orders cannot exceed the
     * total or per-customer limit. Call {@link #release} if the order then fails.
     *
     * @throws InvalidCouponException if a limit has been reached in the meantime
     */
    public void reserve(String code, String customerId) {
        // MongoDB 3.4 cannot compare two fields in a query ($expr is 3.6+), so read the limit first and guard
        // the increment with it: the update only matches while the count is still below the limit.
        Coupon coupon = couponRepository.findByCode(code);
        if (coupon == null) {
            throw notValid(code);
        }
        Criteria total = Criteria.where("code").is(code).and("active").is(true);
        if (coupon.getMaxRedemptions() > 0) {
            total = total.and("redemptions").lt(coupon.getMaxRedemptions());
        }
        Coupon updated = mongo.findAndModify(Query.query(total), new Update().inc("redemptions", 1),
                FindAndModifyOptions.options().returnNew(true), Coupon.class);
        if (updated == null) {
            throw notValid(code);
        }

        if (coupon.getPerCustomerLimit() > 0 && customerId != null) {
            String key = CouponUsage.key(code, customerId);
            try {
                CouponUsage usage = mongo.findAndModify(
                        Query.query(Criteria.where("_id").is(key).and("count").lt(coupon.getPerCustomerLimit())),
                        new Update().inc("count", 1).setOnInsert("couponCode", code).setOnInsert("customerId", customerId),
                        FindAndModifyOptions.options().upsert(true).returnNew(true), CouponUsage.class);
                if (usage == null) {
                    throw new DuplicateKeyException("limit reached");
                }
            } catch (DuplicateKeyException e) {
                // The usage document exists and is at the limit, so the upsert collided with it.
                mongo.updateFirst(Query.query(Criteria.where("code").is(code)), new Update().inc("redemptions", -1),
                        Coupon.class);
                throw new InvalidCouponException("You have already used coupon " + code + ".");
            }
        }
    }

    /** Gives back a redemption taken by {@link #reserve}, when the order could not be completed. */
    public void release(String code, String customerId) {
        mongo.updateFirst(Query.query(Criteria.where("code").is(code).and("redemptions").gt(0)),
                new Update().inc("redemptions", -1), Coupon.class);
        if (customerId != null) {
            mongo.updateFirst(Query.query(Criteria.where("_id").is(CouponUsage.key(code, customerId)).and("count").gt(0)),
                    new Update().inc("count", -1), CouponUsage.class);
        }
    }

    /** Validates and stores a new coupon. */
    public Coupon create(Coupon coupon) {
        String code = normalise(coupon.getCode());
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw new InvalidCouponDefinitionException(
                    "Coupon code must be 3-32 characters: letters, digits, '-' or '_'.");
        }
        if (coupon.getType() == null) {
            throw new InvalidCouponDefinitionException("Coupon type must be FIXED or PERCENTAGE.");
        }
        // Amounts are defined in USD, like catalogue prices; orders in other currencies convert them.
        if (coupon.getCurrency() != null && !"USD".equalsIgnoreCase(coupon.getCurrency().trim())) {
            throw new InvalidCouponDefinitionException("Coupon amounts are in USD (orders in other currencies convert "
                    + "them at their rate): leave currency out or set it to USD.");
        }
        coupon.setCurrency("USD");
        if (!(coupon.getValue() > 0)) {
            throw new InvalidCouponDefinitionException("Coupon value must be greater than 0.");
        }
        if (coupon.getType() == DiscountType.PERCENTAGE && coupon.getValue() > 100) {
            throw new InvalidCouponDefinitionException("A percentage coupon cannot exceed 100.");
        }
        if (coupon.getMinOrderValue() < 0) {
            throw new InvalidCouponDefinitionException("Minimum order value cannot be negative.");
        }
        if (coupon.getMaxRedemptions() < 0 || coupon.getPerCustomerLimit() < 0) {
            throw new InvalidCouponDefinitionException("Usage limits cannot be negative (0 means unlimited).");
        }
        if (couponRepository.findByCode(code) != null) {
            throw new DuplicateCouponException("Coupon " + code + " already exists.");
        }
        coupon.setId(null);
        coupon.setCode(code);
        coupon.setRedemptions(0);
        return couponRepository.save(coupon);
    }

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    public static class InvalidCouponException extends IllegalStateException {
        public InvalidCouponException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidCouponDefinitionException extends IllegalArgumentException {
        public InvalidCouponDefinitionException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.CONFLICT)
    public static class DuplicateCouponException extends IllegalStateException {
        public DuplicateCouponException(String s) {
            super(s);
        }
    }
}
