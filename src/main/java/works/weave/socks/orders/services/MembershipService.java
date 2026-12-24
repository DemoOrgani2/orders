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

    /** Member prices right now, without renewing (for previews). */
    public boolean isMember(String customerId, Date now) {
        if (!validId(customerId)) {
            return false;
        }
        Membership membership = mongo.findById(customerId, Membership.class);
        return membership != null && membership.isCurrent(now);
    }

    /** Member prices right now, renewing an expired auto-renewing membership first (for placing orders). */
    public boolean isMemberRenewing(String customerId, Date now) {
        if (!validId(customerId)) {
            return false;
        }
        Membership membership = refresh(customerId, now);
        return membership != null && membership.isCurrent(now);
    }

    /**
     * Renews a membership that has run out and is set to renew: charges the fee again and extends it by
     * {@code months} from now. If the payment fails, the membership ends and renewal is turned off.
     * Only one request can renew a given period (the new expiry is claimed atomically before charging).
     *
     * @return the membership as it is now (null if the customer never joined)
     */
    public Membership refresh(String customerId, Date now) {
        Membership m = find(customerId);
        if (m == null || !m.isAutoRenew() || m.getExpiresAt() == null || m.isCurrent(now) || m.getCardHref() == null) {
            return m;
        }
        Date oldExpiry = m.getExpiresAt();
        Query claim = new Query(Criteria.where("_id").is(customerId).and("expiresAt").is(oldExpiry).and("autoRenew").is(true));
        Membership claimed = mongo.findAndModify(claim, new Update().set("expiresAt", addMonths(now, months)),
                new FindAndModifyOptions().returnNew(true), Membership.class);
        if (claimed == null) {
            return find(customerId); // renewed (or cancelled) by another request
        }
        try {
            charger.charge(m.getCustomerHref(), m.getAddressHref(), m.getCardHref(), fee);
        } catch (MembershipCharger.PaymentFailedException e) {
            LOG.info("Membership renewal declined for " + customerId + ": " + e.getMessage());
            mongo.updateFirst(byId(customerId), new Update().set("expiresAt", oldExpiry).set("autoRenew", false)
                    .set("renewalFailedAt", now), Membership.class);
            return find(customerId);
        }
        mongo.updateFirst(byId(customerId), new Update().inc("totalPaid", fee.doubleValue()).set("lastPaidAt", now)
                .unset("renewalFailedAt"), Membership.class);
        return find(customerId);
    }

    /**
     * Joins Premium, charging the fee to the given card. Joining while still a member after cancelling just
     * turns renewal back on, with no charge; joining while an auto-renewing member does nothing.
     *
     * @throws MissingPaymentDetailsException     if a payment is needed and no address or card was given
     * @throws PaymentInProgressException         if another join for this customer is being paid right now
     * @throws MembershipCharger.PaymentFailedException if the card was declined
     */
    public Membership join(String customerId, String customerHref, String addressHref, String cardHref, Date now) {
        Membership m = refresh(customerId, now);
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
        if (customerHref == null || addressHref == null || cardHref == null) {
            throw new MissingPaymentDetailsException("Add a shipping address and a card before joining Premium.");
        }

        // Claim the payment so a double click or two tabs cannot charge twice.
        Query claim = new Query(Criteria.where("_id").is(customerId).orOperator(
                Criteria.where("pendingSince").is(null),
                Criteria.where("pendingSince").lt(new Date(now.getTime() - PENDING_TIMEOUT_MS))));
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
        try {
            charger.charge(customerHref, addressHref, cardHref, fee);
        } catch (RuntimeException e) {
            mongo.updateFirst(byId(customerId), new Update().unset("pendingSince"), Membership.class);
            throw e;
        }
        mongo.updateFirst(byId(customerId), new Update()
                .set("autoRenew", true).set("since", now).set("expiresAt", addMonths(now, months))
                .set("complimentary", false).unset("cancelledAt").unset("renewalFailedAt")
                .set("customerHref", customerHref).set("addressHref", addressHref).set("cardHref", cardHref)
                .set("lastPaidAt", now).inc("totalPaid", fee.doubleValue()).unset("pendingSince"), Membership.class);
        return find(customerId);
    }

    /** Turns off renewal. Member prices continue until the end of the period already paid for. */
    public Membership cancel(String customerId, Date now) {
        Membership m = find(customerId);
        if (m == null || !m.isCurrent(now) || !m.isAutoRenew()) {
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
        Update update = new Update().set("autoRenew", false).unset("pendingSince");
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
        int current = 0, renewing = 0, cancelled = 0, complimentary = 0, ended = 0, renewalFailed = 0;
        BigDecimal fees = BigDecimal.ZERO.setScale(2);
        for (Membership m : list()) {
            fees = fees.add(CouponService.money(m.getTotalPaid()));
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
            if (order.isMember()) {
                memberOrders++;
                saved = saved.add(CouponService.money(order.getMemberDiscount()))
                        .add(CouponService.money(order.getShippingWaived()));
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("currentMembers", current);
        report.put("renewing", renewing);
        report.put("cancelledEndingLater", cancelled);
        report.put("complimentary", complimentary);
        report.put("ended", ended);
        report.put("endedAfterFailedRenewal", renewalFailed);
        report.put("feesCollected", fees);
        report.put("memberOrders", memberOrders);
        report.put("memberSavings", saved);
        return report;
    }

    /** Total saved through membership (member discount plus shipping waived) over all of a customer's orders. */
    public Savings savings(String customerId) {
        checkId(customerId);
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        int memberOrders = 0;
        List<CustomerOrder> customerOrders = orders.findByCustomerId(customerId);
        if (customerOrders != null) {
            for (CustomerOrder order : customerOrders) {
                if (order.isMember()) {
                    memberOrders++;
                    total = total.add(CouponService.money(order.getMemberDiscount()))
                            .add(CouponService.money(order.getShippingWaived()));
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
