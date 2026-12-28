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
    private float total;

    /** Sum of item prices at the time of the order. */
    private float subtotal;

    private float shipping;

    /** Amount taken off the subtotal by the coupon; 0 when no coupon was used. */
    private float discount;

    /** Snapshot of the coupon used, so history stays correct if the coupon later changes. Null if none. */
    private String couponCode;

    private String couponType;

    private float couponValue;

    /** True if the customer was a premium member when the order was placed. */
    private boolean member;

    /** Premium member discount taken off the items (before any coupon); 0 for non-members. */
    private float memberDiscount;

    /** Standard shipping that was not charged because of membership; 0 for non-members. */
    private float shippingWaived;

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
    private float refundDue;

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
                         Collection<Item> items, Shipment shipment, Date date, float total) {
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

    public float getTotal() {
        return total;
    }

    public void setTotal(float total) {
        this.total = total;
    }

    public float getSubtotal() {
        return subtotal;
    }

    public void setSubtotal(float subtotal) {
        this.subtotal = subtotal;
    }

    public float getShipping() {
        return shipping;
    }

    public void setShipping(float shipping) {
        this.shipping = shipping;
    }

    public float getDiscount() {
        return discount;
    }

    public void setDiscount(float discount) {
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

    public float getCouponValue() {
        return couponValue;
    }

    public void setCouponValue(float couponValue) {
        this.couponValue = couponValue;
    }

    public boolean isMember() {
        return member;
    }

    public void setMember(boolean member) {
        this.member = member;
    }

    public float getMemberDiscount() {
        return memberDiscount;
    }

    public void setMemberDiscount(float memberDiscount) {
        this.memberDiscount = memberDiscount;
    }

    public float getShippingWaived() {
        return shippingWaived;
    }

    public void setShippingWaived(float shippingWaived) {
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

    public float getRefundDue() {
        return refundDue;
    }

    public void setRefundDue(float refundDue) {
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
}
