package works.weave.socks.orders.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseStatus;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.Membership;
import works.weave.socks.orders.repositories.CustomerOrderRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Premium membership: members get {@link #DISCOUNT_PERCENT}% off their items and free shipping.
 * <p>
 * Joining charges the membership fee to the customer's saved card and gives {@code months} of membership,
 * renewed automatically (charged again) when it runs out, unless cancelled. Cancelling stops renewal; the
 * benefits last until the end of the period already paid for. Prices are always computed on the server.
 */
@Service
public class MembershipService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    public static final BigDecimal DISCOUNT_PERCENT = BigDecimal.valueOf(10);
    public static final BigDecimal STANDARD_SHIPPING = new BigDecimal("4.99");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Pattern CUSTOMER_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    /** A payment claim older than this is considered abandoned (e.g. the service restarted mid-payment). */
    static final long PENDING_TIMEOUT_MS = 60_000L;
    static final int MAX_GRANT_MONTHS = 36;

    private final MongoOperations mongo;
    private final CustomerOrderRepository orders;
    private final MembershipCharger charger;
    private final BigDecimal fee;
    private final int months;

    @Autowired
    public MembershipService(MongoOperations mongo, CustomerOrderRepository orders, MembershipCharger charger,
                             @Value("${membership.fee:9.99}") BigDecimal fee,
                             @Value("${membership.months:12}") int months) {
        this.mongo = mongo;
        this.orders = orders;
        this.charger = charger;
        this.fee = fee.setScale(2, RoundingMode.HALF_UP);
        this.months = months;
    }

    public BigDecimal getFee() {
        return fee;
    }

    public int getMonths() {
        return months;
    }

    /** The member discount on an item subtotal, rounded half-up to cents. */
    public static BigDecimal memberDiscount(BigDecimal subtotal) {
        return subtotal.multiply(DISCOUNT_PERCENT).divide(HUNDRED, 2, RoundingMode.HALF_UP);
    }

    /** Shipping charged on an order: free for members. */
    public static BigDecimal shippingFor(boolean member) {
        return member ? BigDecimal.ZERO.setScale(2) : STANDARD_SHIPPING;
    }

    private static boolean validId(String customerId) {
        return customerId != null && CUSTOMER_ID.matcher(customerId).matches();
    }

    private static void checkId(String customerId) {
        if (!validId(customerId)) {
            throw new InvalidCustomerException("Invalid customer id.");
        }
    }

    static Date addMonths(Date from, int n) {
        Calendar c = Calendar.getInstance();
        c.setTime(from);
        c.add(Calendar.MONTH, n);
        return c.getTime();
    }

    private static Query byId(String customerId) {
        return new Query(Criteria.where("_id").is(customerId));
    }

    public Membership find(String customerId) {
        checkId(customerId);
        return mongo.findById(customerId, Membership.class);
    }

    /** Member prices right now, without renewing. */
    public boolean isMember(String customerId, Date now) {
        if (!validId(customerId)) {
            return false;
        }
        Membership membership = mongo.findById(customerId, Membership.class);
        return membership != null && membership.isCurrent(now);
    }

    /**
     * True if the membership has run out and will be renewed (charged) when the customer next places an order:
     * renewal on, a card on file, and no earlier payment still to be confirmed.
     */
    public static boolean isRenewalDue(Membership m, Date now) {
        return m != null && !m.isCurrent(now) && m.isAutoRenew() && m.getExpiresAt() != null
                && m.getCardHref() != null && m.getPaymentUncertainAt() == null;
    }

    /** For price previews: a member now, or one whose renewal will be charged with the next order. */
    public boolean isMemberForPreview(String customerId, Date now) {
        if (!validId(customerId)) {
            return false;
        }
        Membership m = mongo.findById(customerId, Membership.class);
        return m != null && (m.isCurrent(now) || isRenewalDue(m, now));
    }

    /** Placing an order: renews a membership that is due (charging the fee) and says whether member prices apply. */
    public boolean isMemberRenewing(String customerId, Date now) {
        if (!validId(customerId)) {
            return false;
        }
        Membership membership = refresh(customerId, now);
        return membership != null && membership.isCurrent(now);
    }

    /**
     * Renews a membership that is due ({@link #isRenewalDue}): charges the fee and extends it by {@code months}
     * from now. Only called when an order is placed, never by a page view. The membership stays expired while the
     * payment is in progress, so no order gets member prices on a renewal that has not been paid. If the card is
     * declined, renewal is turned off. If the outcome is unknown, the period is granted and flagged for an admin to
     * confirm; nothing is charged again until then.
     *
     * @return the membership as it is now (null if the customer never joined)
     */
    public Membership refresh(String customerId, Date now) {
        Membership m = find(customerId);
        if (!isRenewalDue(m, now)) {
            return m;
        }
        if (m.getRenewPendingSince() != null) {
            if (now.getTime() - m.getRenewPendingSince().getTime() > PENDING_TIMEOUT_MS) {
                // A renewal started and never finished (e.g. the service stopped while charging): it may have been paid.
                markUncertain(customerId, m.getRenewPendingSince());
                LOG.warn("Membership renewal for " + customerId + " never finished; flagged for confirmation.");
            }
            return find(customerId); // another request is renewing it right now
        }
        Query claim = new Query(Criteria.where("_id").is(customerId).and("expiresAt").is(m.getExpiresAt())
                .and("autoRenew").is(true).and("renewPendingSince").is(null).and("paymentUncertainAt").is(null));
        Membership claimed = mongo.findAndModify(claim, new Update().set("renewPendingSince", now),
                new FindAndModifyOptions().returnNew(true), Membership.class);
        if (claimed == null) {
            return find(customerId); // renewed, cancelled or being renewed by another request
        }
        try {
            charger.charge(m.getCustomerHref(), m.getAddressHref(), m.getCardHref(), fee);
        } catch (MembershipCharger.PaymentFailedException e) {
            LOG.info("Membership renewal declined for " + customerId + ": " + e.getMessage());
            mongo.updateFirst(byId(customerId), new Update().set("autoRenew", false).set("renewalFailedAt", now)
                    .unset("renewPendingSince"), Membership.class);
            return find(customerId);
        } catch (MembershipCharger.PaymentUncertainException e) {
            markUncertain(customerId, now);
            return find(customerId);
        }
        mongo.updateFirst(byId(customerId), new Update().set("expiresAt", addMonths(now, months))
                .inc("totalPaid", fee.doubleValue()).set("lastPaidAt", now)
                .unset("renewalFailedAt").unset("renewPendingSince"), Membership.class);
        return find(customerId);
    }

    /** Grants the period a payment started at {@code startedAt} would have bought, and flags it for confirmation. */
    private void markUncertain(String customerId, Date startedAt) {
        mongo.updateFirst(byId(customerId), new Update().set("expiresAt", addMonths(startedAt, months))
                .set("paymentUncertainAt", startedAt).unset("renewPendingSince").unset("pendingSince"), Membership.class);
    }

    /**
     * Joins Premium, charging the fee to the given card. Joining while still a member after cancelling just
     * turns renewal back on, with no charge; joining while an auto-renewing member does nothing.
     *
     * @throws MissingPaymentDetailsException     if a payment is needed and no address or card was given
     * @throws PaymentInProgressException         if a payment for this customer is in progress or not yet confirmed
     * @throws MembershipCharger.PaymentFailedException if the card was declined
     */
    public Membership join(String customerId, String customerHref, String addressHref, String cardHref, Date now) {
        Membership m = find(customerId);
        if (m != null && m.isCurrent(now)) {
            if (!m.isAutoRenew() && !m.isComplimentary()) {
                Update resume = new Update().set("autoRenew", true).unset("cancelledAt");
                if (cardHref != null && addressHref != null && customerHref != null) {
                    resume.set("customerHref", customerHref).set("addressHref", addressHref).set("cardHref", cardHref);
                }
                mongo.updateFirst(byId(customerId), resume, Membership.class);
            }
            return find(customerId);
        }
        if (m != null && m.getPaymentUncertainAt() != null) {
            throw new PaymentInProgressException("We could not confirm your last membership payment, so we will not "
                    + "charge you again until it has been checked. Please contact us.");
        }
        if (m != null && (m.getPendingSince() != null || m.getRenewPendingSince() != null)) {
            Date started = m.getPendingSince() != null ? m.getPendingSince() : m.getRenewPendingSince();
            if (now.getTime() - started.getTime() > PENDING_TIMEOUT_MS) {
                markUncertain(customerId, started); // a payment started and never finished: it may have been paid
                LOG.warn("Membership payment for " + customerId + " never finished; flagged for confirmation.");
                return find(customerId);
            }
            throw new PaymentInProgressException("Your membership payment is already being processed.");
        }
        if (customerHref == null || addressHref == null || cardHref == null) {
            throw new MissingPaymentDetailsException("Add a shipping address and a card before joining Premium.");
        }

        // Claim the payment so a double click or two tabs cannot charge twice.
        Query claim = new Query(Criteria.where("_id").is(customerId).and("pendingSince").is(null)
                .and("renewPendingSince").is(null).and("paymentUncertainAt").is(null));
        Membership claimed;
        try {
            claimed = mongo.findAndModify(claim, new Update().set("pendingSince", now),
                    new FindAndModifyOptions().upsert(true).returnNew(true), Membership.class);
        } catch (DuplicateKeyException e) {
            claimed = null;
        }
        if (claimed == null) {
            throw new PaymentInProgressException("Your membership payment is already being processed.");
        }
        if (claimed.isCurrent(now)) { // a concurrent join completed just before the claim
            mongo.updateFirst(byId(customerId), new Update().unset("pendingSince"), Membership.class);
            return find(customerId);
        }
        Update joined = new Update()
                .set("autoRenew", true).set("since", now).set("expiresAt", addMonths(now, months))
                .set("complimentary", false).unset("cancelledAt").unset("renewalFailedAt")
                .set("customerHref", customerHref).set("addressHref", addressHref).set("cardHref", cardHref)
                .unset("pendingSince");
        try {
            charger.charge(customerHref, addressHref, cardHref, fee);
        } catch (MembershipCharger.PaymentUncertainException e) {
            // Maybe charged: grant the year, and charge nothing more until an admin confirms the payment.
            LOG.warn("Membership join payment for " + customerId + " not confirmed; flagged for confirmation.");
            mongo.updateFirst(byId(customerId), joined.set("paymentUncertainAt", now), Membership.class);
            return find(customerId);
        } catch (RuntimeException e) {
            mongo.updateFirst(byId(customerId), new Update().unset("pendingSince"), Membership.class);
            throw e;
        }
        mongo.updateFirst(byId(customerId), joined.set("lastPaidAt", now).inc("totalPaid", fee.doubleValue()),
                Membership.class);
        return find(customerId);
    }

    /**
     * Admin: settles a payment whose outcome was unknown, after checking with the payment provider. Paid: the fee is
     * recorded and renewal carries on. Not paid: the period granted for it ends now.
     */
    public Membership confirmPayment(String customerId, boolean paid, Date now) {
        Membership m = find(customerId);
        if (m == null || m.getPaymentUncertainAt() == null) {
            throw new InvalidRequestException("This membership has no payment waiting for confirmation.");
        }
        Update update = new Update().unset("paymentUncertainAt");
        if (paid) {
            update.inc("totalPaid", fee.doubleValue()).set("lastPaidAt", m.getPaymentUncertainAt());
        } else {
            update.set("expiresAt", now).set("autoRenew", false);
        }
        mongo.updateFirst(byId(customerId), update, Membership.class);
        return find(customerId);
    }

    /**
     * Turns off renewal. Member prices continue until the end of the period already paid for; a membership whose
     * renewal is due simply does not renew.
     */
    public Membership cancel(String customerId, Date now) {
        Membership m = find(customerId);
        if (m == null || !m.isAutoRenew()) {
            return m;
        }
        mongo.updateFirst(byId(customerId), new Update().set("autoRenew", false).set("cancelledAt", now), Membership.class);
        return find(customerId);
    }

    /** Admin: gives months of membership free of charge (added to the current period if there is one). */
    public Membership grant(String customerId, int grantMonths, Date now) {
        checkId(customerId);
        if (grantMonths < 1 || grantMonths > MAX_GRANT_MONTHS) {
            throw new InvalidRequestException("months must be from 1 to " + MAX_GRANT_MONTHS + ".");
        }
        Membership m = find(customerId);
        boolean current = m != null && m.isCurrent(now);
        Update update = new Update().set("expiresAt", addMonths(current ? m.getExpiresAt() : now, grantMonths));
        if (!current) {
            update.set("since", now).set("complimentary", true).set("autoRenew", false).unset("cancelledAt")
                    .unset("renewalFailedAt");
        }
        mongo.upsert(byId(customerId), update, Membership.class);
        return find(customerId);
    }

    /** Admin: ends a membership now, with no renewal. Fees already paid are not refunded here. */
    public Membership revoke(String customerId, Date now) {
        Membership m = find(customerId);
        if (m == null) {
            return null;
        }
        Update update = new Update().set("autoRenew", false).unset("pendingSince").unset("renewPendingSince");
        if (m.isCurrent(now)) {
            update.set("expiresAt", now).set("cancelledAt", now);
        }
        mongo.updateFirst(byId(customerId), update, Membership.class);
        return find(customerId);
    }

    public List<Membership> list() {
        return mongo.findAll(Membership.class);
    }

    /** Admin: how many members there are, fees collected and what members saved. */
    public Map<String, Object> report(Date now) {
        int current = 0, renewing = 0, cancelled = 0, complimentary = 0, ended = 0, renewalFailed = 0, uncertain = 0;
        BigDecimal fees = BigDecimal.ZERO.setScale(2);
        for (Membership m : list()) {
            fees = fees.add(CouponService.money(m.getTotalPaid()));
            if (m.getPaymentUncertainAt() != null) {
                uncertain++;
            }
            if (m.getRenewalFailedAt() != null && !m.isCurrent(now)) {
                renewalFailed++;
            }
            if (!m.isCurrent(now)) {
                ended++;
            } else {
                current++;
                if (m.isComplimentary()) {
                    complimentary++;
                } else if (m.isAutoRenew()) {
                    renewing++;
                } else {
                    cancelled++;
                }
            }
        }
        BigDecimal saved = BigDecimal.ZERO.setScale(2);
        int memberOrders = 0;
        for (CustomerOrder order : orders.findAll()) {
            if (order.isMember() && !order.isCancelled()) {
                memberOrders++;
                saved = saved.add(savingsInBase(order));
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("currentMembers", current);
        report.put("renewing", renewing);
        report.put("cancelledEndingLater", cancelled);
        report.put("complimentary", complimentary);
        report.put("ended", ended);
        report.put("endedAfterFailedRenewal", renewalFailed);
        report.put("paymentsToConfirm", uncertain);
        report.put("currency", "USD"); // fees and savings: savings in other currencies converted at each order's rate
        report.put("feesCollected", fees);
        report.put("memberOrders", memberOrders);
        report.put("memberSavings", saved);
        return report;
    }

    /**
     * What an order saved through membership (member discount plus shipping waived), in USD: orders in another
     * currency are converted back at the rate they were priced at. Fees and savings are kept in USD, the currency
     * the fee is charged in, so they can be added up across orders in different currencies.
     */
    static BigDecimal savingsInBase(CustomerOrder order) {
        // Returned items no longer count as saved; an order returned in full saved nothing.
        if (order.isFullyReturned()) {
            return BigDecimal.ZERO.setScale(2);
        }
        BigDecimal saved = CouponService.money(order.getMemberDiscount()).subtract(CouponService.money(order.getReturnedMemberDiscount()))
                .max(BigDecimal.ZERO).add(CouponService.money(order.getShippingWaived()));
        return CurrencyService.BASE.equals(order.getCurrency()) ? saved : CurrencyService.toBase(saved, order.getExchangeRate());
    }

    /** Total saved through membership (member discount plus shipping waived) over all of a customer's orders, in USD. */
    public Savings savings(String customerId) {
        checkId(customerId);
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        int memberOrders = 0;
        List<CustomerOrder> customerOrders = orders.findByCustomerIdOrderByDateAsc(customerId);
        if (customerOrders != null) {
            for (CustomerOrder order : customerOrders) {
                if (order.isMember() && !order.isCancelled()) {
                    memberOrders++;
                    total = total.add(savingsInBase(order));
                }
            }
        }
        return new Savings(total, memberOrders);
    }

    public static class Savings {
        private final BigDecimal total;
        private final int memberOrders;

        public Savings(BigDecimal total, int memberOrders) {
            this.total = total;
            this.memberOrders = memberOrders;
        }

        public BigDecimal getTotal() {
            return total;
        }

        public int getMemberOrders() {
            return memberOrders;
        }
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidCustomerException extends IllegalArgumentException {
        public InvalidCustomerException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidRequestException extends IllegalArgumentException {
        public InvalidRequestException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    public static class MissingPaymentDetailsException extends IllegalStateException {
        public MissingPaymentDetailsException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.CONFLICT)
    public static class PaymentInProgressException extends IllegalStateException {
        public PaymentInProgressException(String s) {
            super(s);
        }
    }
}
