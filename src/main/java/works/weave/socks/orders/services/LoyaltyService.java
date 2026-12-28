package works.weave.socks.orders.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.LoyaltyEntry;

import java.util.Date;
import java.util.List;

/**
 * The loyalty programme (rules in {@link works.weave.socks.orders.values.LoyaltyRules}). Every movement of points is a
 * {@link LoyaltyEntry} whose id names its purpose ("earn:{orderId}", "redeem:{paymentReference}", ...). Entries are
 * only inserted, never overwritten, and the database refuses a second entry with the same id: so a reward or a
 * redemption is applied at most once, whatever retries, crashes or concurrent orders instances do. A customer's
 * balance is the sum of their entries.
 * <ul>
 * <li>Earn: when an order is sent for shipping (no longer cancellable by the customer), by {@link ShipmentDispatcher}
 * and, for any it missed, a sweep every minute.</li>
 * <li>Redeem: when an order is placed, before the payment is taken. The entry is written first and the balance checked
 * after; if it went below zero the entry is taken out again and the order refused. Of two orders spending the same
 * points at once, the one that writes second always sees the first, so points are never spent twice.</li>
 * <li>Return / reverse: when an order is cancelled (or fails before payment), points it spent come back and points it
 * earned are taken back.</li>
 * </ul>
 */
@Service
public class LoyaltyService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    static final int SWEEP_BATCH = 100;

    /** A redemption refused only because of another one in flight is tried again this many times. */
    static final int REDEEM_ATTEMPTS = 3;

    private final MongoOperations mongo;

    @Autowired(required = false)
    private works.weave.socks.orders.config.LoyaltyConfig config;

    void setConfig(works.weave.socks.orders.config.LoyaltyConfig config) {
        this.config = config;
    }

    @Autowired
    public LoyaltyService(MongoOperations mongo) {
        this.mongo = mongo;
    }

    /** The customer's points: the sum of their ledger entries. */
    public int balance(String customerId) {
        return sumOf(customerId);
    }

    /** Summed by MongoDB (an aggregation on the indexed customerId), not by loading every entry here. */
    protected int sumOf(String customerId) {
        org.springframework.data.mongodb.core.aggregation.Aggregation sum =
                org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation(
                        org.springframework.data.mongodb.core.aggregation.Aggregation.match(Criteria.where("customerId").is(customerId)),
                        org.springframework.data.mongodb.core.aggregation.Aggregation.group("customerId").sum("points").as("total"));
        com.mongodb.DBObject row = mongo.aggregate(sum, LoyaltyEntry.class, com.mongodb.DBObject.class).getUniqueMappedResult();
        return row == null || row.get("total") == null ? 0 : ((Number) row.get("total")).intValue();
    }

    /** The customer's latest entries, newest first. */
    public List<LoyaltyEntry> recent(String customerId, int limit) {
        Query q = Query.query(Criteria.where("customerId").is(customerId));
        q.with(new Sort(Sort.Direction.DESC, "at")).limit(limit);
        return mongo.find(q, LoyaltyEntry.class);
    }

    /** Inserts an entry; false if one with that id already exists (already applied). */
    boolean record(LoyaltyEntry entry) {
        try {
            mongo.insert(entry);
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    private boolean exists(String id) {
        return mongo.findById(id, LoyaltyEntry.class) != null;
    }

    /**
     * Spends {@code points} for the order being paid with {@code paymentReference}.
     *
     * @return false if the customer does not have them (nothing is spent)
     */
    public boolean redeem(String customerId, String paymentReference, int points, Date now) {
        if (points <= 0) {
            return true;
        }
        String id = "redeem:" + paymentReference;
        for (int attempt = 1; ; attempt++) {
            if (!record(new LoyaltyEntry(id, customerId, -points, LoyaltyEntry.REDEEM, paymentReference, now))) {
                return true; // this very redemption was already made
            }
            int after = balance(customerId);
            if (after >= 0) {
                LOG.info("Loyalty: " + customerId + " spent " + points + " points (" + paymentReference + ")");
                return true;
            }
            mongo.remove(Query.query(Criteria.where("_id").is(id)), LoyaltyEntry.class);
            // Short, but other redemptions of the last moments would explain it: they may be in flight and about to
            // be taken out (as this one just was). Wait a little (a random while, so the two do not meet again) and
            // try again, rather than refusing both. Never spends what is not there: every try checks again.
            boolean contended = balance(customerId) + recentRedemptions(customerId, id, now) >= points;
            if (!contended || attempt >= REDEEM_ATTEMPTS) {
                LOG.info("Loyalty: " + customerId + " does not have " + points + " points");
                return false;
            }
            try {
                Thread.sleep(10 + java.util.concurrent.ThreadLocalRandom.current().nextInt(60));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** Points spent by the customer's other redemptions of the last two seconds (possibly still in flight). */
    private int recentRedemptions(String customerId, String exceptId, Date now) {
        Date since = new Date(now.getTime() - 2000);
        int total = 0;
        for (LoyaltyEntry e : mongo.find(Query.query(Criteria.where("customerId").is(customerId)
                .and("type").is(LoyaltyEntry.REDEEM).and("at").gte(since)), LoyaltyEntry.class)) {
            if (LoyaltyEntry.REDEEM.equals(e.getType()) && !e.getId().equals(exceptId) && !e.getAt().before(since)) {
                total -= e.getPoints();
            }
        }
        return total;
    }

    /**
     * Administrator: adds (or, with a negative number, takes away) points, e.g. goodwill or a correction. {@code key}
     * makes it apply once (the same key again changes nothing); a random one is used if none is given. Taking away
     * more than the customer has is refused unless {@code force}.
     *
     * @return the balance afterwards
     */
    public int adjust(String customerId, int points, String reason, String key, boolean force, Date now) {
        if (points == 0 || Math.abs((long) points) > 10_000_000L) {
            throw new IllegalArgumentException("Points must be between -10000000 and 10000000, not 0.");
        }
        String id = "adjust:" + (key == null || key.isEmpty() ? java.util.UUID.randomUUID().toString() : key);
        LoyaltyEntry entry = new LoyaltyEntry(id, customerId, points, LoyaltyEntry.ADJUST,
                reason == null ? null : reason.substring(0, Math.min(reason.length(), 200)), now);
        if (!record(entry)) {
            return balance(customerId); // already applied
        }
        if (points < 0 && !force && balance(customerId) < 0) {
            mongo.remove(Query.query(Criteria.where("_id").is(id)), LoyaltyEntry.class);
            throw new IllegalStateException("That takes away more points than the customer has; add force=true to allow it.");
        }
        LOG.info("Loyalty: " + points + " points adjusted for " + customerId + " (" + reason + ")");
        return balance(customerId);
    }

    /** Points the customer's orders will earn once sent for shipping (placed, not yet credited). */
    public int pending(String customerId) {
        Query q = Query.query(Criteria.where("customerId").is(customerId).and("loyaltyEligible").is(true)
                .and("status").is(CustomerOrder.STATUS_PLACED).and("pointsEarnedAt").exists(false));
        int total = 0;
        for (CustomerOrder o : mongo.find(q, CustomerOrder.class)) {
            total += o.getPointsToEarn();
        }
        return total;
    }

    /** Administrators: points by kind of movement, and how many customers hold points and how many in all. */
    public java.util.Map<String, Object> report() {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        java.util.Map<String, Object> byType = new java.util.LinkedHashMap<>();
        org.springframework.data.mongodb.core.aggregation.Aggregation types =
                org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation(
                        org.springframework.data.mongodb.core.aggregation.Aggregation.group("type").sum("points").as("points").count().as("entries"));
        for (com.mongodb.DBObject row : mongo.aggregate(types, LoyaltyEntry.class, com.mongodb.DBObject.class).getMappedResults()) {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("points", row.get("points"));
            m.put("entries", row.get("entries"));
            byType.put(String.valueOf(row.get("_id")), m);
        }
        int holders = 0;
        long outstanding = 0;
        int negative = 0;
        for (CustomerSummary c : summaries()) {
            if (c.balance > 0) {
                holders++;
                outstanding += c.balance;
            } else if (c.balance < 0) {
                negative++;
            }
        }
        out.put("byType", byType);
        out.put("customersWithPoints", holders);
        out.put("pointsOutstanding", outstanding);
        out.put("customersBelowZero", negative);
        return out;
    }

    /** A customer's balance and their last points movement. */
    public static final class CustomerSummary {
        final String customerId;
        final int balance;
        final Date last;

        public CustomerSummary(String customerId, int balance, Date last) {
            this.customerId = customerId;
            this.balance = balance;
            this.last = last;
        }
    }

    /** Every customer's balance and last movement (summed by MongoDB). */
    protected List<CustomerSummary> summaries() {
        org.springframework.data.mongodb.core.aggregation.Aggregation byCustomer =
                org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation(
                        org.springframework.data.mongodb.core.aggregation.Aggregation.group("customerId")
                                .sum("points").as("balance").max("at").as("last"));
        List<CustomerSummary> out = new java.util.ArrayList<>();
        for (com.mongodb.DBObject row : mongo.aggregate(byCustomer, LoyaltyEntry.class, com.mongodb.DBObject.class).getMappedResults()) {
            out.add(new CustomerSummary(String.valueOf(row.get("_id")), ((Number) row.get("balance")).intValue(), (Date) row.get("last")));
        }
        return out;
    }

    /**
     * Expires the points of customers with no points movement for the configured number of months. The entry is
     * named after the last movement ("expire:{customerId}:{time}"), so the same quiet spell never expires twice, and
     * any later movement starts a new one.
     *
     * @return how many balances expired
     */
    public int expireInactive(Date now) {
        int months = config == null ? 0 : config.getExpiryMonths();
        if (months <= 0) {
            return 0;
        }
        java.util.Calendar cutoff = java.util.Calendar.getInstance();
        cutoff.setTime(now);
        cutoff.add(java.util.Calendar.MONTH, -months);
        int expired = 0;
        for (CustomerSummary c : summaries()) {
            if (c.balance > 0 && c.last != null && c.last.before(cutoff.getTime())) {
                String id = "expire:" + c.customerId + ":" + c.last.getTime();
                if (record(new LoyaltyEntry(id, c.customerId, -c.balance, LoyaltyEntry.EXPIRE, null, now))) {
                    expired++;
                    LOG.info("Loyalty: " + c.balance + " points of " + c.customerId + " expired (no activity for "
                            + months + " months)");
                }
            }
        }
        return expired;
    }

    @Scheduled(fixedDelayString = "${loyalty.expiry-check-ms:3600000}", initialDelay = 120_000L)
    public void expiryJob() {
        try {
            expireInactive(new Date());
        } catch (RuntimeException e) {
            LOG.error("Loyalty expiry failed, will retry: " + e);
        }
    }

    /** Gives back points spent with {@code paymentReference} (order failed or cancelled); once. */
    public void returnRedeemed(String customerId, String paymentReference, int points, Date now) {
        if (points <= 0 || paymentReference == null || !exists("redeem:" + paymentReference)) {
            return;
        }
        if (record(new LoyaltyEntry("return:" + paymentReference, customerId, points, LoyaltyEntry.RETURN, paymentReference, now))) {
            LOG.info("Loyalty: " + points + " points given back to " + customerId + " (" + paymentReference + ")");
        }
    }

    /** Credits the points an order earns (it has been sent for shipping); once, whoever calls it. */
    public void awardFor(CustomerOrder order, Date now) {
        if (order == null || !order.isLoyaltyEligible() || order.isCancelled()) {
            return;
        }
        int points = order.getPointsToEarn();
        String id = "earn:" + order.getId();
        boolean credited = points > 0 && record(new LoyaltyEntry(id, order.getCustomerId(), points, LoyaltyEntry.EARN, order.getId(), now));
        // Marked on the order whether this call or an earlier one credited it, so the sweep stops looking at it.
        mongo.updateFirst(Query.query(Criteria.where("_id").is(order.getId()).and("pointsEarnedAt").exists(false)),
                new Update().set("pointsEarnedAt", now).set("pointsEarned", points), CustomerOrder.class);
        if (credited) {
            LOG.info("Loyalty: " + order.getCustomerId() + " earned " + points + " points for order " + order.getId());
            // Cancelled meanwhile (an administrator forcing it)? The cancellation may have looked for these points
            // before they were written: take them back here. (If it looked after, it took them back itself; the
            // reverse entry is written once either way.)
            CustomerOrder now2 = mongo.findById(order.getId(), CustomerOrder.class);
            if (now2 != null && now2.isCancelled()) {
                reverseEarned(order, now);
            }
        }
    }

    /** Takes back points an order earned (it was cancelled after being sent for shipping); once. */
    public void reverseEarned(CustomerOrder order, Date now) {
        LoyaltyEntry earned = mongo.findById("earn:" + order.getId(), LoyaltyEntry.class);
        if (earned == null) {
            return;
        }
        if (record(new LoyaltyEntry("reverse:" + order.getId(), order.getCustomerId(), -earned.getPoints(),
                LoyaltyEntry.REVERSE, order.getId(), now))) {
            LOG.info("Loyalty: " + earned.getPoints() + " points taken back from " + order.getCustomerId()
                    + " (order " + order.getId() + " cancelled)");
        }
    }

    /** Points for a cancelled order: spent ones come back, earned ones are taken back. */
    public void undo(CustomerOrder order, Date now) {
        returnRedeemed(order.getCustomerId(), order.getPaymentReference(), order.getPointsRedeemed(), now);
        reverseEarned(order, now);
    }

    /** Credits orders sent for shipping whose points were not credited (e.g. orders stopped just after shipping). */
    @Scheduled(fixedDelayString = "${loyalty.sweep-ms:60000}", initialDelay = 45_000L)
    public void sweep() {
        try {
            Query q = Query.query(Criteria.where("loyaltyEligible").is(true).and("status").is(CustomerOrder.STATUS_PLACED)
                    .and("shipment").ne(null).and("pointsEarnedAt").exists(false));
            q.limit(SWEEP_BATCH);
            Date now = new Date();
            for (CustomerOrder order : mongo.find(q, CustomerOrder.class)) {
                awardFor(order, now);
            }
        } catch (RuntimeException e) {
            LOG.error("Loyalty sweep failed, will retry: " + e);
        }
    }
}
