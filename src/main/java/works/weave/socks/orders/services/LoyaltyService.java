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

    /** Highest balance an adjustment may lead to (balances are summed as 64-bit numbers; this keeps them sane). */
    static final long MAX_BALANCE = 1_000_000_000L;

    /** The customer's points: the sum of their ledger entries. */
    public long balance(String customerId) {
        return sumOf(customerId);
    }

    /** Summed by MongoDB (an aggregation on the indexed customerId), not by loading every entry here. */
    protected long sumOf(String customerId) {
        org.springframework.data.mongodb.core.aggregation.Aggregation sum =
                org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation(
                        org.springframework.data.mongodb.core.aggregation.Aggregation.match(Criteria.where("customerId").is(customerId)),
                        org.springframework.data.mongodb.core.aggregation.Aggregation.group("customerId").sum("points").as("total"));
        com.mongodb.DBObject row = mongo.aggregate(sum, LoyaltyEntry.class, com.mongodb.DBObject.class).getUniqueMappedResult();
        return row == null || row.get("total") == null ? 0 : ((Number) row.get("total")).longValue();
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
                // This very redemption was already made, unless it was refused and its points given back.
                return !exists("return:" + paymentReference);
            }
            long after = balance(customerId);
            if (after >= 0) {
                LOG.info("Loyalty: " + customerId + " spent " + points + " points (" + paymentReference + ")");
                return true;
            }
            if (!withdraw(id, customerId, paymentReference, points, now)) {
                return false; // compensated (or reported): never retried with this reference
            }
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

    /**
     * Takes a refused redemption out again. If the database will not remove it (tried 3 times), the points are given
     * back with a "return:" entry instead, so the customer never loses them; if even that fails, the entry is reported
     * for an administrator (POST /loyalty/{customerId}/return).
     *
     * @return true if removed (the redemption may be tried again), false if compensated or reported instead
     */
    private boolean withdraw(String id, String customerId, String paymentReference, int points, Date now) {
        for (int i = 0; i < 3; i++) {
            try {
                mongo.remove(Query.query(Criteria.where("_id").is(id)), LoyaltyEntry.class);
                return true;
            } catch (RuntimeException e) {
                LOG.warn("Loyalty: could not take out " + id + ", trying again: " + e);
            }
        }
        try {
            record(new LoyaltyEntry("return:" + paymentReference, customerId, points, LoyaltyEntry.RETURN, paymentReference, now));
            LOG.warn("Loyalty: " + id + " could not be taken out; its " + points + " points were given back instead");
        } catch (RuntimeException e) {
            LOG.error("LOYALTY POINTS NOT GIVEN BACK: refused redemption " + id + " of " + points + " points for "
                    + customerId + " is still in the ledger. Give them back with POST /loyalty/" + customerId
                    + "/return?paymentReference=" + paymentReference + " (applies once).");
        }
        return false;
    }

    /**
     * Administrator: gives back the points spent with {@code paymentReference} (e.g. an order charged but not
     * saved, then refunded by hand). Writes the same "return:" entry a cancellation would, so they come back once
     * however many times either happens.
     *
     * @return true if given back now, false if they already were
     * @throws IllegalArgumentException if no such redemption by that customer exists
     */
    public boolean returnSpent(String customerId, String paymentReference, Date now) {
        LoyaltyEntry spent = mongo.findById("redeem:" + paymentReference, LoyaltyEntry.class);
        if (spent == null || !customerId.equals(spent.getCustomerId())) {
            throw new IllegalArgumentException("No points were spent by this customer with that payment reference.");
        }
        boolean returned = record(new LoyaltyEntry("return:" + paymentReference, customerId, -spent.getPoints(),
                LoyaltyEntry.RETURN, paymentReference, now));
        if (returned) {
            LOG.info("Loyalty: " + (-spent.getPoints()) + " points given back to " + customerId + " by an administrator ("
                    + paymentReference + ")");
        }
        return returned;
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
    public long adjust(String customerId, int points, String reason, String note, String key, boolean force, Date now) {
        if (points == 0 || Math.abs((long) points) > 10_000_000L) {
            throw new IllegalArgumentException("Points must be between -10000000 and 10000000, not 0.");
        }
        if (key == null || key.isEmpty()) {
            // Required, so a retried or repeated request cannot apply twice.
            throw new IllegalArgumentException("A key is required (any id for this adjustment, e.g. a ticket number).");
        }
        String id = "adjust:" + key;
        LoyaltyEntry entry = new LoyaltyEntry(id, customerId, points, LoyaltyEntry.ADJUST,
                reason == null ? null : reason.substring(0, Math.min(reason.length(), 200)), now);
        entry.setNote(note == null ? null : note.substring(0, Math.min(note.length(), 500)));
        if (!record(entry)) {
            return balance(customerId); // already applied
        }
        long after = balance(customerId);
        String problem = points < 0 && !force && after < 0
                ? "That takes away more points than the customer has; add force=true to allow it."
                : points > 0 && after > MAX_BALANCE ? "That would take the balance above " + MAX_BALANCE + " points." : null;
        if (problem != null) {
            mongo.remove(Query.query(Criteria.where("_id").is(id)), LoyaltyEntry.class);
            throw new IllegalStateException(problem);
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
        long[] totals = new long[3]; // holders, outstanding, below zero
        forEachSummary(null, c -> {
            if (c.balance > 0) {
                totals[0]++;
                totals[1] += c.balance;
            } else if (c.balance < 0) {
                totals[2]++;
            }
        });
        out.put("byType", byType);
        out.put("customersWithPoints", totals[0]);
        out.put("pointsOutstanding", totals[1]);
        out.put("customersBelowZero", totals[2]);
        return out;
    }

    /** A customer's balance and their last points movement. */
    public static final class CustomerSummary {
        final String customerId;
        final long balance;
        final Date last;

        public CustomerSummary(String customerId, long balance, Date last) {
            this.customerId = customerId;
            this.balance = balance;
            this.last = last;
        }
    }

    static final int SUMMARY_PAGE = 1000;

    /**
     * A page of customers' balances and last movements, in customerId order after {@code after} (summed by MongoDB,
     * with disk use allowed). With {@code inactiveBefore}, only customers with points whose last movement is older.
     * Paged so no reply comes near MongoDB's 16 MB limit however many customers there are.
     */
    protected List<CustomerSummary> page(String after, int limit, Date inactiveBefore) {
        List<org.springframework.data.mongodb.core.aggregation.AggregationOperation> ops = new java.util.ArrayList<>();
        ops.add(org.springframework.data.mongodb.core.aggregation.Aggregation.group("customerId")
                .sum("points").as("balance").max("at").as("last"));
        Criteria filter = after == null ? new Criteria() : Criteria.where("_id").gt(after);
        if (inactiveBefore != null) {
            filter = filter.and("last").lt(inactiveBefore).and("balance").gt(0);
        }
        ops.add(org.springframework.data.mongodb.core.aggregation.Aggregation.match(filter));
        ops.add(org.springframework.data.mongodb.core.aggregation.Aggregation.sort(Sort.Direction.ASC, "_id"));
        ops.add(org.springframework.data.mongodb.core.aggregation.Aggregation.limit(limit));
        org.springframework.data.mongodb.core.aggregation.Aggregation agg =
                org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation(ops)
                        .withOptions(org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregationOptions()
                                .allowDiskUse(true).build());
        List<CustomerSummary> out = new java.util.ArrayList<>();
        for (com.mongodb.DBObject row : mongo.aggregate(agg, LoyaltyEntry.class, com.mongodb.DBObject.class).getMappedResults()) {
            out.add(new CustomerSummary(String.valueOf(row.get("_id")), ((Number) row.get("balance")).longValue(), (Date) row.get("last")));
        }
        return out;
    }

    /** Every customer's summary (or, with inactiveBefore, the inactive ones with points), a page at a time. */
    void forEachSummary(Date inactiveBefore, java.util.function.Consumer<CustomerSummary> each) {
        String after = null;
        while (true) {
            List<CustomerSummary> batch = page(after, SUMMARY_PAGE, inactiveBefore);
            batch.forEach(each);
            if (batch.size() < SUMMARY_PAGE) {
                return;
            }
            after = batch.get(batch.size() - 1).customerId;
        }
    }

    /**
     * Expires the points of customers with no points movement and no order for the configured number of months. It
     * expires what the customer has at that moment (read again just before), never more; if the balance changed in
     * between and would go below zero, the expiry is taken out and tried at the next run. The entry is named after the
     * last movement ("expire:{customerId}:{time}"), so the same quiet spell never expires twice.
     *
     * @return how many balances expired
     */
    public int expireInactive(Date now) {
        int months = config == null ? 0 : config.getExpiryMonths();
        if (months <= 0) {
            return 0;
        }
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTime(now);
        c.add(java.util.Calendar.MONTH, -months);
        Date cutoff = c.getTime();
        int[] expired = {0};
        forEachSummary(cutoff, s -> {
            if (s.balance <= 0 || s.last == null || !s.last.before(cutoff)) {
                return;
            }
            // Still ordering (even orders that earned nothing yet) counts as activity.
            if (mongo.exists(Query.query(Criteria.where("customerId").is(s.customerId).and("date").gte(cutoff)), CustomerOrder.class)) {
                return;
            }
            long current = balance(s.customerId);
            long amount = Math.min(s.balance, current);
            if (amount <= 0) {
                return;
            }
            String id = "expire:" + s.customerId + ":" + s.last.getTime();
            if (record(new LoyaltyEntry(id, s.customerId, (int) -amount, LoyaltyEntry.EXPIRE, null, now))) {
                if (balance(s.customerId) < 0) { // spent in the meantime: leave it for the next run
                    mongo.remove(Query.query(Criteria.where("_id").is(id)), LoyaltyEntry.class);
                    return;
                }
                expired[0]++;
                LOG.info("Loyalty: " + amount + " points of " + s.customerId + " expired (no activity for " + months + " months)");
            }
        });
        return expired[0];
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
