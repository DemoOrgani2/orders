package works.weave.socks.orders.entities;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Calendar;
import java.util.Collection;
import java.util.Date;
import java.util.List;

// curl -XPOST -H 'Content-type: application/json' http://localhost:8082/orders -d '{"customer":
// "http://localhost:8080/customer/1", "address": "http://localhost:8080/address/1", "card":
// "http://localhost:8080/card/1", "items": "http://localhost:8081/carts/1/items"}'

// curl http://localhost:8082/orders/search/customerId\?custId\=1

@JsonIgnoreProperties(ignoreUnknown = true)
@Document
// Indexes for the queries made on every page load or job run (created at startup, as for other entities):
// a customer's orders and those still to credit (pending points, order history), orders due to ship (dispatcher),
// and orders shipped but not yet credited (loyalty sweep).
@org.springframework.data.mongodb.core.index.CompoundIndexes({
        @org.springframework.data.mongodb.core.index.CompoundIndex(name = "customer_date",
                def = "{'customerId': 1, 'date': 1}"),
        @org.springframework.data.mongodb.core.index.CompoundIndex(name = "customer_status_credit",
                def = "{'customerId': 1, 'status': 1, 'pointsEarnedAt': 1}"),
        @org.springframework.data.mongodb.core.index.CompoundIndex(name = "status_shipAfter",
                def = "{'status': 1, 'shipAfter': 1}"),
        @org.springframework.data.mongodb.core.index.CompoundIndex(name = "loyalty_sweep",
                def = "{'loyaltyEligible': 1, 'status': 1, 'pointsEarnedAt': 1}")
})
public class CustomerOrder {
    /** Dates are sent in one ISO form from every endpoint (Spring Data REST and the order controllers). */
    static final String ISO = "yyyy-MM-dd'T'HH:mm:ss.SSSZ";

    @Id
    private String id;

    private String customerId;

    private Customer customer;

    private Address address;

    private Card card;

    private Collection<Item> items;

    private Shipment shipment;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date date = Calendar.getInstance().getTime();

    /**
     * Currency every amount of this order is in (item prices, subtotal, discounts, shipping, total, refundDue): the
     * one it was priced and charged in. Null for orders from before currencies, which are in USD.
     */
    private String currency;

    /** Units of {@link #currency} per US dollar used to price the order ("1" for USD); null for older orders. */
    private String exchangeRate;

    /** Amount charged: subtotal - discount + shipping. */
    private double total;

    /** Sum of item prices at the time of the order. */
    private double subtotal;

    private double shipping;

    /** Amount taken off the subtotal by the coupon; 0 when no coupon was used. */
    private double discount;

    /** Snapshot of the coupon used, so history stays correct if the coupon later changes. Null if none. */
    private String couponCode;

    private String couponType;

    private double couponValue;

    /** True if the customer was a premium member when the order was placed. */
    private boolean member;

    /** Premium member discount taken off the items (before any coupon); 0 for non-members. */
    private double memberDiscount;

    /** Standard shipping that was not charged because of membership; 0 for non-members. */
    private double shippingWaived;

    public static final String STATUS_PLACED = "PLACED";
    public static final String STATUS_CANCELLED = "CANCELLED";
    /** Payment sent but its outcome unknown: on hold (stock kept, not shipped) until an administrator settles it. */
    public static final String STATUS_PAYMENT_UNCONFIRMED = "PAYMENT_UNCONFIRMED";

    /** PLACED, PAYMENT_UNCONFIRMED or CANCELLED. Orders saved before statuses existed have none, and are PLACED. */
    private String status;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date cancelledAt;

    /** Until when the customer may cancel (administrators may at any time). Null for older orders: not by customers. */
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date cancellableUntil;

    /** Amount the customer is owed for a cancelled order. Paid back through the payment service (see RefundService). */
    private double refundDue;

    /** When refundDue was paid back to the customer (by the payment service, or recorded by an administrator). */
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date refundedAt;

    /**
     * Reference of the stock reservation held in the catalogue for this order's items; null for orders placed
     * before stock was tracked (cancelling those puts nothing back, as they never took any).
     */
    private String stockReservation;

    /**
     * When the order may be sent for shipping: the end of the customer's cancellation window, so an order cancelled
     * in time is never shipped. Null for orders shipped at placement (before shipments were held).
     */
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date shipAfter;

    /**
     * When the order was handed to the shipping service. Set atomically by the dispatcher; from then on the customer
     * can no longer cancel it. Null while the shipment is held.
     */
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date shipmentRequestedAt;

    /** The shipment request was sent but not answered: an administrator must check with shipping and settle it. */
    private boolean shipmentUnconfirmed;

    /** True for orders placed with the loyalty programme: they earn points when sent for shipping. */
    private boolean loyaltyEligible;

    /** The loyalty rules the order was placed under (0: from before they were recorded, meaning 1). */
    private int loyaltyPointsPerUsd;
    private int loyaltyPointCents;

    /** Loyalty points spent on this order, and what they took off (in the order's currency). */
    private int pointsRedeemed;
    private double pointsDiscount;

    /** Points this order earned, once credited (when it was sent for shipping); 0 until then. */
    private int pointsEarned;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date pointsEarnedAt;

    /** The payment service's reference for this order's charge; null for orders charged before references existed. */
    private String paymentReference;

    /**
     * Refund to be paid through the payment service, not before this time (moved on after a failed attempt). Set when
     * the order is cancelled; null for refunds that are paid by hand (orders cancelled before automatic refunds).
     */
    private Date refundAfter;

    /** The payment service's id for the refund, once paid. */
    private String refundId;

    /** When the payment service refused the refund for good: an administrator must sort it out. */
    private Date refundFailedAt;

    /** Why the last refund attempt failed (for administrators; not sent to customers). */
    private String refundMessage;

    public static final String REFUND_ISSUED = "ISSUED";
    public static final String REFUND_PENDING = "PENDING";
    public static final String REFUND_NEEDS_ATTENTION = "NEEDS_ATTENTION";

    public CustomerOrder() {
    }

    public CustomerOrder(String id, String customerId, Customer customer, Address address, Card card,
                         Collection<Item> items, Shipment shipment, Date date, double total) {
        this.id = id;
        this.customerId = customerId;
        this.customer = customer;
        this.address = address;
        this.card = card;
        this.items = items;
        this.shipment = shipment;
        this.date = date;
        this.total = total;
    }

    @Override
    public String toString() {
        return "CustomerOrder{" +
                "id='" + id + '\'' +
                ", customerId='" + customerId + '\'' +
                ", customer=" + customer +
                ", address=" + address +
                ", card=" + card +
                ", items=" + items +
                ", date=" + date +
                ", subtotal=" + subtotal +
                ", member=" + member +
                ", memberDiscount=" + memberDiscount +
                ", discount=" + discount +
                ", couponCode='" + couponCode + '\'' +
                ", shipping=" + shipping +
                ", total=" + total +
                ", status=" + getStatus() +
                '}';
    }

// Crappy getter setters for Jackson

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getCustomerId() {
        return this.customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public Customer getCustomer() {
        return customer;
    }

    public void setCustomer(Customer customer) {
        this.customer = customer;
    }

    public Address getAddress() {
        return address;
    }

    public void setAddress(Address address) {
        this.address = address;
    }

    public Card getCard() {
        return card;
    }

    public void setCard(Card card) {
        this.card = card;
    }

    public Collection<Item> getItems() {
        return items;
    }

    public void setItems(Collection<Item> items) {
        this.items = items;
    }

    public void setItems(List<Item> items) {
        this.items = items;
    }

    public Date getDate() {
        return date;
    }

    public void setDate(Date date) {
        this.date = date;
    }

    public Shipment getShipment() {
        return shipment;
    }

    public void setShipment(Shipment shipment) {
        this.shipment = shipment;
    }

    public double getTotal() {
        return total;
    }

    public void setTotal(double total) {
        this.total = total;
    }

    public double getSubtotal() {
        return subtotal;
    }

    public void setSubtotal(double subtotal) {
        this.subtotal = subtotal;
    }

    public double getShipping() {
        return shipping;
    }

    public void setShipping(double shipping) {
        this.shipping = shipping;
    }

    public double getDiscount() {
        return discount;
    }

    public void setDiscount(double discount) {
        this.discount = discount;
    }

    public String getCouponCode() {
        return couponCode;
    }

    public void setCouponCode(String couponCode) {
        this.couponCode = couponCode;
    }

    public String getCouponType() {
        return couponType;
    }

    public void setCouponType(String couponType) {
        this.couponType = couponType;
    }

    public double getCouponValue() {
        return couponValue;
    }

    public void setCouponValue(double couponValue) {
        this.couponValue = couponValue;
    }

    public boolean isMember() {
        return member;
    }

    public void setMember(boolean member) {
        this.member = member;
    }

    public double getMemberDiscount() {
        return memberDiscount;
    }

    public void setMemberDiscount(double memberDiscount) {
        this.memberDiscount = memberDiscount;
    }

    public double getShippingWaived() {
        return shippingWaived;
    }

    public void setShippingWaived(double shippingWaived) {
        this.shippingWaived = shippingWaived;
    }

    public String getStatus() {
        return status == null ? STATUS_PLACED : status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    @JsonIgnore
    public boolean isCancelled() {
        return STATUS_CANCELLED.equals(status);
    }

    public Date getCancelledAt() {
        return cancelledAt;
    }

    public void setCancelledAt(Date cancelledAt) {
        this.cancelledAt = cancelledAt;
    }

    public double getRefundDue() {
        return refundDue;
    }

    public void setRefundDue(double refundDue) {
        this.refundDue = refundDue;
    }

    /** Internal: not sent to clients. */
    @JsonIgnore
    public String getStockReservation() {
        return stockReservation;
    }

    @JsonIgnore
    public void setStockReservation(String stockReservation) {
        this.stockReservation = stockReservation;
    }

    public Date getRefundedAt() {
        return refundedAt;
    }

    public void setRefundedAt(Date refundedAt) {
        this.refundedAt = refundedAt;
    }

    public Date getCancellableUntil() {
        return cancellableUntil;
    }

    public void setCancellableUntil(Date cancellableUntil) {
        this.cancellableUntil = cancellableUntil;
    }

    public Date getShipAfter() {
        return shipAfter;
    }

    public void setShipAfter(Date shipAfter) {
        this.shipAfter = shipAfter;
    }

    public Date getShipmentRequestedAt() {
        return shipmentRequestedAt;
    }

    public void setShipmentRequestedAt(Date shipmentRequestedAt) {
        this.shipmentRequestedAt = shipmentRequestedAt;
    }

    /**
     * Where the refund stands: ISSUED (paid back), PENDING (being paid through the payment service),
     * NEEDS_ATTENTION (refused by the payment service, or from before automatic refunds: to be paid by hand); null
     * if nothing is owed.
     */
    public String getRefundState() {
        if (!(refundDue > 0)) {
            return null;
        }
        if (refundedAt != null) {
            return REFUND_ISSUED;
        }
        return refundFailedAt != null || refundAfter == null || paymentReference == null
                ? REFUND_NEEDS_ATTENTION : REFUND_PENDING;
    }

    public void setRefundState(String ignored) {
        // Computed; accepted and ignored when read back from JSON.
    }

    @JsonIgnore
    public Date getRefundAfter() {
        return refundAfter;
    }

    @JsonIgnore
    public void setRefundAfter(Date refundAfter) {
        this.refundAfter = refundAfter;
    }

    public String getRefundId() {
        return refundId;
    }

    public void setRefundId(String refundId) {
        this.refundId = refundId;
    }

    @JsonIgnore
    public Date getRefundFailedAt() {
        return refundFailedAt;
    }

    @JsonIgnore
    public void setRefundFailedAt(Date refundFailedAt) {
        this.refundFailedAt = refundFailedAt;
    }

    @JsonIgnore
    public String getRefundMessage() {
        return refundMessage;
    }

    @JsonIgnore
    public void setRefundMessage(String refundMessage) {
        this.refundMessage = refundMessage;
    }

    public boolean isShipmentUnconfirmed() {
        return shipmentUnconfirmed;
    }

    public void setShipmentUnconfirmed(boolean shipmentUnconfirmed) {
        this.shipmentUnconfirmed = shipmentUnconfirmed;
    }

    /** Internal: not sent to clients. */
    @JsonIgnore
    public String getPaymentReference() {
        return paymentReference;
    }

    @JsonIgnore
    public void setPaymentReference(String paymentReference) {
        this.paymentReference = paymentReference;
    }

    public String getCurrency() {
        return currency == null ? "USD" : currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getExchangeRate() {
        return exchangeRate;
    }

    public void setExchangeRate(String exchangeRate) {
        this.exchangeRate = exchangeRate;
    }

    public boolean isLoyaltyEligible() {
        return loyaltyEligible;
    }

    public void setLoyaltyEligible(boolean loyaltyEligible) {
        this.loyaltyEligible = loyaltyEligible;
    }

    public int getPointsRedeemed() {
        return pointsRedeemed;
    }

    public void setPointsRedeemed(int pointsRedeemed) {
        this.pointsRedeemed = pointsRedeemed;
    }

    public double getPointsDiscount() {
        return pointsDiscount;
    }

    public void setPointsDiscount(double pointsDiscount) {
        this.pointsDiscount = pointsDiscount;
    }

    public int getPointsEarned() {
        return pointsEarned;
    }

    public void setPointsEarned(int pointsEarned) {
        this.pointsEarned = pointsEarned;
    }

    public Date getPointsEarnedAt() {
        return pointsEarnedAt;
    }

    public void setPointsEarnedAt(Date pointsEarnedAt) {
        this.pointsEarnedAt = pointsEarnedAt;
    }

    /** What the items were paid, in the order's currency: subtotal less member discount, coupon and points. */
    @JsonIgnore
    public java.math.BigDecimal getItemsPaid() {
        return works.weave.socks.orders.services.CouponService.money(subtotal)
                .subtract(works.weave.socks.orders.services.CouponService.money(memberDiscount))
                .subtract(works.weave.socks.orders.services.CouponService.money(discount))
                .subtract(works.weave.socks.orders.services.CouponService.money(pointsDiscount));
    }

    /**
     * Points this order earns when it is sent for shipping (0 for orders from before the programme, and once
     * cancelled).
     */
    public int getPointsToEarn() {
        if (!loyaltyEligible || isCancelled()) {
            return 0;
        }
        java.math.BigDecimal rate = exchangeRate == null ? java.math.BigDecimal.ONE : new java.math.BigDecimal(exchangeRate);
        return works.weave.socks.orders.values.LoyaltyRules.pointsEarned(getItemsPaid(), rate,
                loyaltyPointsPerUsd > 0 ? loyaltyPointsPerUsd : 1);
    }

    public int getLoyaltyPointsPerUsd() {
        return loyaltyPointsPerUsd;
    }

    public void setLoyaltyPointsPerUsd(int loyaltyPointsPerUsd) {
        this.loyaltyPointsPerUsd = loyaltyPointsPerUsd;
    }

    public int getLoyaltyPointCents() {
        return loyaltyPointCents;
    }

    public void setLoyaltyPointCents(int loyaltyPointCents) {
        this.loyaltyPointCents = loyaltyPointCents;
    }

    public void setPointsToEarn(int ignored) {
        // Computed; accepted and ignored when read back from JSON.
    }
}
