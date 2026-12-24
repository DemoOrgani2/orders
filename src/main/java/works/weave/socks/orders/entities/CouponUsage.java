package works.weave.socks.orders.entities;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

/** How many orders one customer has placed with one coupon. Id is "<code>:<customerId>". */
@Document
public class CouponUsage {

    @Id
    private String id;

    private String couponCode;

    private String customerId;

    private int count;

    public CouponUsage() {
    }

    public static String key(String couponCode, String customerId) {
        return couponCode + ":" + customerId;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getCouponCode() {
        return couponCode;
    }

    public void setCouponCode(String couponCode) {
        this.couponCode = couponCode;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public int getCount() {
        return count;
    }

    public void setCount(int count) {
        this.count = count;
    }
}
