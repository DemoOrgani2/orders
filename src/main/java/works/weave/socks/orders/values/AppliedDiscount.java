package works.weave.socks.orders.values;

import java.math.BigDecimal;

/**
 * The outcome of applying a valid coupon. {@code subtotal} is the amount the coupon was applied to: the item
 * subtotal, less any member discount. All amounts are rounded to cents.
 */
public class AppliedDiscount {
    private final String code;
    private final DiscountType type;
    private final BigDecimal value;
    private final BigDecimal subtotal;
    private final BigDecimal discount;

    public AppliedDiscount(String code, DiscountType type, BigDecimal value, BigDecimal subtotal,
                           BigDecimal discount) {
        this.code = code;
        this.type = type;
        this.value = value;
        this.subtotal = subtotal;
        this.discount = discount;
    }

    public String getCode() {
        return code;
    }

    public DiscountType getType() {
        return type;
    }

    public BigDecimal getValue() {
        return value;
    }

    public BigDecimal getSubtotal() {
        return subtotal;
    }

    public BigDecimal getDiscount() {
        return discount;
    }

    public BigDecimal getDiscountedSubtotal() {
        return subtotal.subtract(discount);
    }
}
