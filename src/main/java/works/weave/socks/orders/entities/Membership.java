package works.weave.socks.orders.entities;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;

/**
 * A customer's premium membership. Id is the customer id. The customer gets member prices while
 * {@code expiresAt} is in the future. A paid membership renews automatically at {@code expiresAt} unless
 * cancelled ({@code autoRenew} false); cancelling keeps the benefits until then.
 */
@Document
public class Membership {

    @Id
    private String id;

    /** Renew automatically at expiry. False once cancelled, for complimentary memberships and after a failed renewal. */
    private boolean autoRenew;

    /** When the current run of membership started. */
    private Date since;

    /** End of the paid (or granted) period; null for records from before memberships were paid. */
    private Date expiresAt;

    /** When the customer last cancelled; null if renewal is on. */
    private Date cancelledAt;

    /** When the last renewal payment was declined; null otherwise. */
    private Date renewalFailedAt;

    /** Total membership fees charged. */
    private float totalPaid;

    private Date lastPaidAt;

    /** Granted by an admin without payment. */
    private boolean complimentary;

    /** Links to the customer, address and card used for payment, so renewals can be charged. */
    private String customerHref;

    private String addressHref;

    private String cardHref;

    /** Set while a join payment is in progress, so two requests cannot both charge. */
    private Date pendingSince;

    /** Set while a renewal payment is in progress. The membership stays expired (no member prices) until it succeeds. */
    private Date renewPendingSince;

    /**
     * Set when a payment's outcome is unknown (timed out after it was sent). The period was granted so a customer
     * who was charged is not left without it; no further charge is made until an admin confirms what happened.
     */
    private Date paymentUncertainAt;

    public Membership() {
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public boolean isAutoRenew() {
        return autoRenew;
    }

    public void setAutoRenew(boolean autoRenew) {
        this.autoRenew = autoRenew;
    }

    public Date getSince() {
        return since;
    }

    public void setSince(Date since) {
        this.since = since;
    }

    public Date getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Date expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Date getCancelledAt() {
        return cancelledAt;
    }

    public void setCancelledAt(Date cancelledAt) {
        this.cancelledAt = cancelledAt;
    }

    public Date getRenewalFailedAt() {
        return renewalFailedAt;
    }

    public void setRenewalFailedAt(Date renewalFailedAt) {
        this.renewalFailedAt = renewalFailedAt;
    }

    public float getTotalPaid() {
        return totalPaid;
    }

    public void setTotalPaid(float totalPaid) {
        this.totalPaid = totalPaid;
    }

    public Date getLastPaidAt() {
        return lastPaidAt;
    }

    public void setLastPaidAt(Date lastPaidAt) {
        this.lastPaidAt = lastPaidAt;
    }

    public boolean isComplimentary() {
        return complimentary;
    }

    public void setComplimentary(boolean complimentary) {
        this.complimentary = complimentary;
    }

    public String getCustomerHref() {
        return customerHref;
    }

    public void setCustomerHref(String customerHref) {
        this.customerHref = customerHref;
    }

    public String getAddressHref() {
        return addressHref;
    }

    public void setAddressHref(String addressHref) {
        this.addressHref = addressHref;
    }

    public String getCardHref() {
        return cardHref;
    }

    public void setCardHref(String cardHref) {
        this.cardHref = cardHref;
    }

    public Date getPendingSince() {
        return pendingSince;
    }

    public void setPendingSince(Date pendingSince) {
        this.pendingSince = pendingSince;
    }

    public Date getRenewPendingSince() {
        return renewPendingSince;
    }

    public void setRenewPendingSince(Date renewPendingSince) {
        this.renewPendingSince = renewPendingSince;
    }

    public Date getPaymentUncertainAt() {
        return paymentUncertainAt;
    }

    public void setPaymentUncertainAt(Date paymentUncertainAt) {
        this.paymentUncertainAt = paymentUncertainAt;
    }

    /** True if the customer gets member prices at {@code now}. */
    public boolean isCurrent(Date now) {
        return expiresAt != null && now.before(expiresAt);
    }
}
