package works.weave.socks.orders.resources;

import org.hibernate.validator.constraints.URL;

import java.net.URI;

public class NewOrderResource {
    @URL
    public URI customer;
    @URL
    public URI address;
    @URL
    public URI card;
    @URL
    public URI items;
    /** Optional coupon code. */
    public String coupon;
    /** Currency to price and charge the order in (USD, EUR, GBP, INR); USD if absent. */
    public String currency;
    /**
     * Optional: the total the shopper was shown, in that currency. If given and the order would cost anything else,
     * it is refused before stock is taken or anything is charged, so the amount charged is the amount shown.
     */
    public java.math.BigDecimal expectedTotal;
    /** Loyalty points to spend on the items (each worth 1 US cent, converted); 0 or absent for none. */
    public Integer points;
}
