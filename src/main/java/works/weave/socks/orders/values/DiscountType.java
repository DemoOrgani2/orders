package works.weave.socks.orders.values;

/**
 * How a coupon's value is interpreted.
 * FIXED      - value is a currency amount taken off the item subtotal (capped at the subtotal).
 * PERCENTAGE - value is a percentage (0 < value <= 100) of the item subtotal.
 */
public enum DiscountType {
    FIXED,
    PERCENTAGE
}
