package works.weave.socks.orders.entities;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import works.weave.socks.orders.values.DiscountType;

import java.util.Date;

/**
 * A discount code. Codes are stored upper-case and matched case-insensitively.
 * Discounts apply to the item subtotal only, never to shipping.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Document
public class Coupon {

    @Id
    private String id;

    @Indexed(unique = true)
    private String code;

    private DiscountType type;

    /** Amount off (FIXED) or percent off (PERCENTAGE). */
    private float value;

    /** Item subtotal the order must reach before the coupon applies. 0 means no minimum. */
    private float minOrderValue;

    /** Last moment the coupon can be used. Null means it never expires. */
    private Date expiresAt;

    private boolean active = true;

    /** Total number of orders that may use the coupon. 0 means unlimited. */
    private int maxRedemptions;

    /** Number of orders each customer may place with the coupon. 0 means unlimited. */
    private int perCustomerLimit;

    /** Orders placed with the coupon so far. Maintained by CouponService; ignored on create. */
    private int redemptions;

    private String description;

    /**
     * Currency of value (for FIXED coupons) and minOrderValue: always USD, the catalogue's currency. An order in
     * another currency converts them at its rate.
     */
    private String currency = "USD";

    public Coupon() {
    }

    public Coupon(String code, DiscountType type, float value, float minOrderValue, Date expiresAt,
                  String description) {
        this(code, type, value, minOrderValue, expiresAt, description, 0, 0);
    }

    public Coupon(String code, DiscountType type, float value, float minOrderValue, Date expiresAt,
                  String description, int maxRedemptions, int perCustomerLimit) {
        this.code = code;
        this.type = type;
        this.value = value;
        this.minOrderValue = minOrderValue;
        this.expiresAt = expiresAt;
        this.description = description;
        this.maxRedemptions = maxRedemptions;
        this.perCustomerLimit = perCustomerLimit;
    }

    @Override
    public String toString() {
        return "Coupon{" +
                "code='" + code + '\'' +
                ", type=" + type +
                ", value=" + value +
                ", minOrderValue=" + minOrderValue +
                ", expiresAt=" + expiresAt +
                ", active=" + active +
                ", maxRedemptions=" + maxRedemptions +
                ", perCustomerLimit=" + perCustomerLimit +
                ", redemptions=" + redemptions +
                '}';
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public DiscountType getType() {
        return type;
    }

    public void setType(DiscountType type) {
        this.type = type;
    }

    public float getValue() {
        return value;
    }

    public void setValue(float value) {
        this.value = value;
    }

    public float getMinOrderValue() {
        return minOrderValue;
    }

    public void setMinOrderValue(float minOrderValue) {
        this.minOrderValue = minOrderValue;
    }

    public Date getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Date expiresAt) {
        this.expiresAt = expiresAt;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public int getMaxRedemptions() {
        return maxRedemptions;
    }

    public void setMaxRedemptions(int maxRedemptions) {
        this.maxRedemptions = maxRedemptions;
    }

    public int getPerCustomerLimit() {
        return perCustomerLimit;
    }

    public void setPerCustomerLimit(int perCustomerLimit) {
        this.perCustomerLimit = perCustomerLimit;
    }

    public int getRedemptions() {
        return redemptions;
    }

    public void setRedemptions(int redemptions) {
        this.redemptions = redemptions;
    }

    public String getCurrency() {
        return currency == null ? "USD" : currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }
}
