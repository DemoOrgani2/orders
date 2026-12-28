package works.weave.socks.orders.values;

import works.weave.socks.orders.services.CurrencyService;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The loyalty programme's arithmetic, shared with the shop's pages (front-end/public/js/currency.js), which must give
 * the same numbers. With {@code perUsd} points per US dollar and each point worth {@code centsPerPoint} US cents
 * (both set by configuration, default 1 and 1, and recorded on each order):
 * <ul>
 * <li>earning: floor(amount paid for the items / rate x perUsd), the amount after member discount, coupon and points
 * (shipping does not count), at the rate the order was priced at;</li>
 * <li>redeeming: N points are worth N x centsPerPoint US cents, converted like any price (round half up to cents).
 * Points pay for items only, never shipping.</li>
 * </ul>
 */
public final class LoyaltyRules {
    private LoyaltyRules() {
    }

    public static int pointsEarned(BigDecimal itemsPaid, BigDecimal rate) {
        return pointsEarned(itemsPaid, rate, 1);
    }

    /** Points earned for paying {@code itemsPaid} (in the order's currency) for items, at {@code rate} per USD. */
    public static int pointsEarned(BigDecimal itemsPaid, BigDecimal rate, int perUsd) {
        if (itemsPaid.signum() <= 0) {
            return 0;
        }
        return itemsPaid.multiply(BigDecimal.valueOf(perUsd)).divide(rate, 0, RoundingMode.FLOOR).intValueExact();
    }

    public static BigDecimal valueOf(int points, BigDecimal rate) {
        return valueOf(points, rate, 1);
    }

    /** What {@code points} are worth in a currency at {@code rate} per USD. */
    public static BigDecimal valueOf(int points, BigDecimal rate, int centsPerPoint) {
        return CurrencyService.convert(BigDecimal.valueOf((long) points * centsPerPoint).movePointLeft(2), rate);
    }

    public static int maxPointsFor(BigDecimal cap, BigDecimal rate, int balance) {
        return maxPointsFor(cap, rate, balance, 1);
    }

    /** The most points, up to {@code balance}, whose value does not exceed {@code cap} (what is left to pay for items). */
    public static int maxPointsFor(BigDecimal cap, BigDecimal rate, int balance, int centsPerPoint) {
        if (balance <= 0 || cap.signum() <= 0) {
            return 0;
        }
        // Start from the exact quotient, then step to the largest p with valueOf(p) <= cap (rounding moves it by 1).
        long p = cap.movePointRight(2).divide(rate.multiply(BigDecimal.valueOf(centsPerPoint)), 0, RoundingMode.FLOOR).longValue();
        p = Math.min(p, balance);
        while (p > 0 && valueOf((int) p, rate, centsPerPoint).compareTo(cap) > 0) {
            p--;
        }
        while (p < balance && valueOf((int) p + 1, rate, centsPerPoint).compareTo(cap) <= 0) {
            p++;
        }
        return (int) p;
    }
}
