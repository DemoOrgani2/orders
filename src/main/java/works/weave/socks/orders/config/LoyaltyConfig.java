package works.weave.socks.orders.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The loyalty programme's rules: points earned per US dollar paid for items (LOYALTY_POINTS_PER_USD, default 1),
 * what a point is worth when spent, in US cents (LOYALTY_POINT_VALUE_CENTS, default 1: 100 points = $1), and after how
 * many months without any points activity a balance expires (LOYALTY_EXPIRY_MONTHS, default 24; 0: never). Each order
 * records the rules it was placed under, so a change never alters what an order already placed earns.
 */
@Component
public class LoyaltyConfig {
    private final int pointsPerUsd;
    private final int pointCents;
    private final int expiryMonths;

    public LoyaltyConfig(@Value("${loyalty.points-per-usd:1}") int pointsPerUsd,
                         @Value("${loyalty.point-value-cents:1}") int pointCents,
                         @Value("${loyalty.expiry-months:24}") int expiryMonths) {
        if (pointsPerUsd < 1 || pointsPerUsd > 100 || pointCents < 1 || pointCents > 100 || expiryMonths < 0 || expiryMonths > 120) {
            throw new IllegalArgumentException("loyalty: points-per-usd and point-value-cents must be 1-100, expiry-months 0-120");
        }
        this.pointsPerUsd = pointsPerUsd;
        this.pointCents = pointCents;
        this.expiryMonths = expiryMonths;
    }

    public int getPointsPerUsd() {
        return pointsPerUsd;
    }

    public int getPointCents() {
        return pointCents;
    }

    public int getExpiryMonths() {
        return expiryMonths;
    }
}
