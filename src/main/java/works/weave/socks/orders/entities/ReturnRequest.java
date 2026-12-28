package works.weave.socks.orders.entities;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.mapping.Document;
import works.weave.socks.orders.values.ReturnEvent;
import works.weave.socks.orders.values.ReturnLine;

import java.util.Date;

/**
 * A customer's request to send back items of a delivered order, for a refund (RETURN) or the same items again
 * (REPLACEMENT). See ReturnService for the steps.
 */
@Document
@CompoundIndexes({
        @CompoundIndex(name = "order_created", def = "{'orderId': 1, 'createdAt': 1}"),
        @CompoundIndex(name = "status_created", def = "{'status': 1, 'createdAt': 1}"),
        @CompoundIndex(name = "customer_created", def = "{'customerId': 1, 'createdAt': 1}")
})
public class ReturnRequest {
    static final String ISO = "yyyy-MM-dd'T'HH:mm:ss.SSSZ";

    public static final String RETURN = "RETURN";
    public static final String REPLACEMENT = "REPLACEMENT";

    public static final String REQUESTED = "REQUESTED";
    public static final String APPROVED = "APPROVED";
    /** The customer has sent the parcel (optional step between APPROVED and RECEIVED). */
    public static final String SENT_BACK = "SENT_BACK";
    public static final String REJECTED = "REJECTED";
    public static final String CANCELLED = "CANCELLED";
    public static final String RECEIVED = "RECEIVED";
    public static final String REFUNDED = "REFUNDED";
    public static final String REPLACED = "REPLACED";

    public static final String REFUND_PENDING = "PENDING";
    public static final String REFUND_ISSUED = "ISSUED";
    public static final String REFUND_NEEDS_ATTENTION = "NEEDS_ATTENTION";
    public static final String REFUND_NONE = "NONE";
    @Id
    private String id;
    private String orderId;
    private String customerId;
    /** RETURN (refund) or REPLACEMENT. */
    private String type;
    /** DAMAGED, WRONG_ITEM, NOT_AS_DESCRIBED, DOES_NOT_FIT, CHANGED_MIND or OTHER. */
    private String reason;
    private String comment;
    private java.util.List<ReturnLine> items;
    /** REQUESTED, APPROVED, REJECTED, CANCELLED, RECEIVED, REFUNDED or REPLACED. */
    private String status;
    /** Each status reached, oldest first. */
    private java.util.List<ReturnEvent> events;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date createdAt;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date updatedAt;
    private String rejectReason;
    /** The order's currency: refunds are paid in it. */
    private String currency;
    /** What the request would refund if received as is (shown to the customer). */
    private double estimatedRefund;
    /** The refund and points were worked out (once, when received). */
    private boolean priced;
    private double refundAmount;
    /** Loyalty points spent on these items, given back. */
    private int pointsReturned;
    /** Loyalty points these items had earned, taken back. */
    private int pointsTakenBack;
    /** PENDING, ISSUED, NEEDS_ATTENTION, or NONE (nothing to pay back in money). */
    private String refundState;
    private String refundId;
    private String refundMessage;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date refundedAt;
    /** Received in a state to sell again: put back in stock. */
    private Boolean restock;
    /** DONE, SKIPPED or FAILED. */
    private String restockState;
    private String restockMessage;
    private String replacementOrderId;
    /** SENT or OUT_OF_STOCK. */
    private String replacementState;
    private String replacementMessage;

    /** PENDING (loyalty points still to adjust), DONE, or NEEDS_ATTENTION (refused: see pointsMessage). */
    private String pointsState;

    /** Why the points could not be adjusted. */
    private String pointsMessage;

    /** The carrier the customer sent the parcel with, as they told us. */
    private String returnCarrier;

    /** The parcel's tracking number, as the customer gave it. */
    private String returnTrackingNumber;

    /** When the customer said they sent the parcel. */
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date sentBackAt;

    /** Replacements tried (a cancelled replacement order starts a new attempt): names the stock reservation. */
    private int replacementAttempt;

    /** A replacement order that was cancelled (the return can then be replaced again or refunded). */
    private String cancelledReplacementOrderId;

    /** Shipping paid back with this return (the whole order returned for the shop's mistake). */
    private double shippingRefunded;

    /** The order's coupon, given back with this return (the whole order returned). */
    private String couponReturned;

    /** The Premium discount that was on these units (no longer counted as saved). */
    private double memberDiscountShare;

    public String getPointsState() {
        return pointsState;
    }

    public void setPointsState(String pointsState) {
        this.pointsState = pointsState;
    }

    public String getPointsMessage() {
        return pointsMessage;
    }

    public void setPointsMessage(String pointsMessage) {
        this.pointsMessage = pointsMessage;
    }

    public String getReturnCarrier() {
        return returnCarrier;
    }

    public void setReturnCarrier(String returnCarrier) {
        this.returnCarrier = returnCarrier;
    }

    public String getReturnTrackingNumber() {
        return returnTrackingNumber;
    }

    public void setReturnTrackingNumber(String returnTrackingNumber) {
        this.returnTrackingNumber = returnTrackingNumber;
    }

    public Date getSentBackAt() {
        return sentBackAt;
    }

    public void setSentBackAt(Date sentBackAt) {
        this.sentBackAt = sentBackAt;
    }

    public int getReplacementAttempt() {
        return replacementAttempt;
    }

    public void setReplacementAttempt(int replacementAttempt) {
        this.replacementAttempt = replacementAttempt;
    }

    public String getCancelledReplacementOrderId() {
        return cancelledReplacementOrderId;
    }

    public void setCancelledReplacementOrderId(String cancelledReplacementOrderId) {
        this.cancelledReplacementOrderId = cancelledReplacementOrderId;
    }

    public double getShippingRefunded() {
        return shippingRefunded;
    }

    public void setShippingRefunded(double shippingRefunded) {
        this.shippingRefunded = shippingRefunded;
    }

    public String getCouponReturned() {
        return couponReturned;
    }

    public void setCouponReturned(String couponReturned) {
        this.couponReturned = couponReturned;
    }

    public double getMemberDiscountShare() {
        return memberDiscountShare;
    }

    public void setMemberDiscountShare(double memberDiscountShare) {
        this.memberDiscountShare = memberDiscountShare;
    }

    /** The returns desk confirmed the shop's mistake (damaged, wrong or not as described) when it received the parcel. */
    private Boolean shopFault;

    /** Taken off the refund: the value of points the units earned that the customer had already spent. */
    private double pointsShortfallDeducted;

    public Boolean getShopFault() {
        return shopFault;
    }

    public void setShopFault(Boolean shopFault) {
        this.shopFault = shopFault;
    }

    public double getPointsShortfallDeducted() {
        return pointsShortfallDeducted;
    }

    public void setPointsShortfallDeducted(double pointsShortfallDeducted) {
        this.pointsShortfallDeducted = pointsShortfallDeducted;
    }

    /** IN_PROGRESS while one run works out the refund (claimed), DONE once recorded. */
    private String pricingState;

    /** When the pricing step was claimed. */
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = ISO, timezone = "UTC")
    private Date pricingAt;

    /** The amounts below were worked out (and stored) before the units were counted on the order. */
    private boolean amountsStored;

    /** Socks already put back in stock (a retried restock adds only the rest). */
    private java.util.List<String> restockedItems;

    /** Names the run sending the replacement (checked before the replacement order is created). */
    private String replacementClaim;

    /** The order's coupon was given back (couponReturned) and released. */
    private boolean couponReleased;

    public String getPricingState() {
        return pricingState;
    }

    public void setPricingState(String pricingState) {
        this.pricingState = pricingState;
    }

    public Date getPricingAt() {
        return pricingAt;
    }

    public void setPricingAt(Date pricingAt) {
        this.pricingAt = pricingAt;
    }

    public boolean isAmountsStored() {
        return amountsStored;
    }

    public void setAmountsStored(boolean amountsStored) {
        this.amountsStored = amountsStored;
    }

    public java.util.List<String> getRestockedItems() {
        return restockedItems;
    }

    public void setRestockedItems(java.util.List<String> restockedItems) {
        this.restockedItems = restockedItems;
    }

    public String getReplacementClaim() {
        return replacementClaim;
    }

    public void setReplacementClaim(String replacementClaim) {
        this.replacementClaim = replacementClaim;
    }

    public boolean isCouponReleased() {
        return couponReleased;
    }

    public void setCouponReleased(boolean couponReleased) {
        this.couponReleased = couponReleased;
    }

    /** Still holding the order's units (not rejected or cancelled). */
    public boolean isActive() {
        return !REJECTED.equals(status) && !CANCELLED.equals(status);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOrderId() {
        return orderId;
    }

    public void setOrderId(String orderId) {
        this.orderId = orderId;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getComment() {
        return comment;
    }

    public void setComment(String comment) {
        this.comment = comment;
    }

    public java.util.List<ReturnLine> getItems() {
        return items;
    }

    public void setItems(java.util.List<ReturnLine> items) {
        this.items = items;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public java.util.List<ReturnEvent> getEvents() {
        return events;
    }

    public void setEvents(java.util.List<ReturnEvent> events) {
        this.events = events;
    }

    public Date getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Date createdAt) {
        this.createdAt = createdAt;
    }

    public Date getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Date updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getRejectReason() {
        return rejectReason;
    }

    public void setRejectReason(String rejectReason) {
        this.rejectReason = rejectReason;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public double getEstimatedRefund() {
        return estimatedRefund;
    }

    public void setEstimatedRefund(double estimatedRefund) {
        this.estimatedRefund = estimatedRefund;
    }

    public boolean isPriced() {
        return priced;
    }

    public void setPriced(boolean priced) {
        this.priced = priced;
    }

    public double getRefundAmount() {
        return refundAmount;
    }

    public void setRefundAmount(double refundAmount) {
        this.refundAmount = refundAmount;
    }

    public int getPointsReturned() {
        return pointsReturned;
    }

    public void setPointsReturned(int pointsReturned) {
        this.pointsReturned = pointsReturned;
    }

    public int getPointsTakenBack() {
        return pointsTakenBack;
    }

    public void setPointsTakenBack(int pointsTakenBack) {
        this.pointsTakenBack = pointsTakenBack;
    }

    public String getRefundState() {
        return refundState;
    }

    public void setRefundState(String refundState) {
        this.refundState = refundState;
    }

    public String getRefundId() {
        return refundId;
    }

    public void setRefundId(String refundId) {
        this.refundId = refundId;
    }

    public String getRefundMessage() {
        return refundMessage;
    }

    public void setRefundMessage(String refundMessage) {
        this.refundMessage = refundMessage;
    }

    public Date getRefundedAt() {
        return refundedAt;
    }

    public void setRefundedAt(Date refundedAt) {
        this.refundedAt = refundedAt;
    }

    public Boolean getRestock() {
        return restock;
    }

    public void setRestock(Boolean restock) {
        this.restock = restock;
    }

    public String getRestockState() {
        return restockState;
    }

    public void setRestockState(String restockState) {
        this.restockState = restockState;
    }

    public String getRestockMessage() {
        return restockMessage;
    }

    public void setRestockMessage(String restockMessage) {
        this.restockMessage = restockMessage;
    }

    public String getReplacementOrderId() {
        return replacementOrderId;
    }

    public void setReplacementOrderId(String replacementOrderId) {
        this.replacementOrderId = replacementOrderId;
    }

    public String getReplacementState() {
        return replacementState;
    }

    public void setReplacementState(String replacementState) {
        this.replacementState = replacementState;
    }

    public String getReplacementMessage() {
        return replacementMessage;
    }

    public void setReplacementMessage(String replacementMessage) {
        this.replacementMessage = replacementMessage;
    }
}
