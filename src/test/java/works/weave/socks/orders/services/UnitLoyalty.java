package works.weave.socks.orders.services;

import org.junit.Before;
import org.junit.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.LoyaltyEntry;
import works.weave.socks.orders.values.LoyaltyRules;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitLoyalty {
    private final Date now = new Date(1_800_000_000_000L);

    /** An in-memory ledger that refuses a second entry with the same id, as MongoDB does. */
    private final Map<String, LoyaltyEntry> ledger = new LinkedHashMap<>();
    private final Map<String, CustomerOrder> orders = new LinkedHashMap<>();
    private MongoOperations mongo;
    private LoyaltyService loyalty;
    private final AtomicInteger pagesRead = new AtomicInteger();

    @Before
    public void setUp() {
        mongo = mock(MongoOperations.class);
        doAnswer(i -> {
            LoyaltyEntry e = (LoyaltyEntry) i.getArguments()[0];
            synchronized (ledger) {
                if (ledger.containsKey(e.getId())) {
                    throw new DuplicateKeyException(e.getId());
                }
                ledger.put(e.getId(), e);
            }
            return null;
        }).when(mongo).insert(any(LoyaltyEntry.class));
        when(mongo.find(any(Query.class), eq(LoyaltyEntry.class))).thenAnswer(i -> {
            String customer = (String) ((Query) i.getArguments()[0]).getQueryObject().get("customerId");
            synchronized (ledger) {
                List<LoyaltyEntry> out = new ArrayList<>();
                for (LoyaltyEntry e : ledger.values()) {
                    if (e.getCustomerId().equals(customer)) {
                        out.add(e);
                    }
                }
                return out;
            }
        });
        when(mongo.findById(anyString(), eq(LoyaltyEntry.class))).thenAnswer(i -> {
            synchronized (ledger) {
                return ledger.get((String) i.getArguments()[0]);
            }
        });
        when(mongo.findById(anyString(), eq(CustomerOrder.class))).thenAnswer(i -> orders.get((String) i.getArguments()[0]));
        doAnswer(i -> {
            String id = (String) ((Query) i.getArguments()[0]).getQueryObject().get("_id");
            synchronized (ledger) {
                ledger.remove(id);
            }
            return null;
        }).when(mongo).remove(any(Query.class), eq(LoyaltyEntry.class));
        // Sums done by MongoDB in production (aggregations) are done over the in-memory ledger here.
        loyalty = new LoyaltyService(mongo) {
            @Override
            protected long sumOf(String customerId) {
                synchronized (ledger) {
                    long total = 0;
                    for (LoyaltyEntry e : ledger.values()) {
                        if (e.getCustomerId().equals(customerId)) {
                            total += e.getPoints();
                        }
                    }
                    return total;
                }
            }

            @Override
            protected List<CustomerSummary> page(String after, int limit, Date inactiveBefore) {
                synchronized (ledger) {
                    java.util.TreeMap<String, long[]> sums = new java.util.TreeMap<>();
                    Map<String, Date> last = new LinkedHashMap<>();
                    for (LoyaltyEntry e : ledger.values()) {
                        sums.computeIfAbsent(e.getCustomerId(), k -> new long[1])[0] += e.getPoints();
                        Date l = last.get(e.getCustomerId());
                        if (l == null || e.getAt().after(l)) {
                            last.put(e.getCustomerId(), e.getAt());
                        }
                    }
                    List<CustomerSummary> out = new ArrayList<>();
                    for (String c : sums.keySet()) {
                        if (after != null && c.compareTo(after) <= 0) continue;
                        if (inactiveBefore != null && !(sums.get(c)[0] > 0 && last.get(c).before(inactiveBefore))) continue;
                        if (out.size() == limit) break;
                        out.add(new CustomerSummary(c, sums.get(c)[0], last.get(c)));
                    }
                    pagesRead.incrementAndGet();
                    return out;
                }
            }
        };
        loyalty.setConfig(new works.weave.socks.orders.config.LoyaltyConfig(1, 1, 24));
    }

    private CustomerOrder order(String id, String currency, String rate, double subtotal, double memberDiscount,
                                double discount, double pointsDiscount) {
        CustomerOrder o = new CustomerOrder(id, "cust", null, null, null, null, null, now, 0);
        o.setStatus(CustomerOrder.STATUS_PLACED);
        o.setLoyaltyEligible(true);
        o.setCurrency(currency);
        o.setExchangeRate(rate);
        o.setSubtotal(subtotal);
        o.setMemberDiscount(memberDiscount);
        o.setDiscount(discount);
        o.setPointsDiscount(pointsDiscount);
        o.setPaymentReference("pay-" + id);
        orders.put(id, o);
        return o;
    }

    /**
     * Earning and spending: the same cases are checked against the shop's page code (front-end/test/currency_test.js).
     */
    @Test
    public void rules() {
        assertEquals(19, LoyaltyRules.pointsEarned(new BigDecimal("19.99"), BigDecimal.ONE));
        assertEquals(19, LoyaltyRules.pointsEarned(new BigDecimal("18.39"), new BigDecimal("0.92"))); // 19.989 USD
        assertEquals(20, LoyaltyRules.pointsEarned(new BigDecimal("18.40"), new BigDecimal("0.92"))); // exactly 20 USD
        assertEquals(12, LoyaltyRules.pointsEarned(new BigDecimal("1084.67"), new BigDecimal("83.5")));
        assertEquals(0, LoyaltyRules.pointsEarned(new BigDecimal("0.99"), BigDecimal.ONE));
        assertEquals(new BigDecimal("2.50"), LoyaltyRules.valueOf(250, BigDecimal.ONE));
        assertEquals(new BigDecimal("2.30"), LoyaltyRules.valueOf(250, new BigDecimal("0.92")));
        assertEquals(new BigDecimal("208.75"), LoyaltyRules.valueOf(250, new BigDecimal("83.5")));
        assertEquals(new BigDecimal("0.01"), LoyaltyRules.valueOf(1, new BigDecimal("0.79"))); // 0.0079 rounds up
        // The most points that fit: balance-bound, or capped by what is left to pay.
        assertEquals(250, LoyaltyRules.maxPointsFor(new BigDecimal("10.00"), BigDecimal.ONE, 250));
        assertEquals(1000, LoyaltyRules.maxPointsFor(new BigDecimal("10.00"), BigDecimal.ONE, 5000));
        // At 0.92: 1087 points are 10.0004 EUR, which rounds to 10.00 and fits; 1088 are 10.0096 -> 10.01, too many.
        assertEquals(new BigDecimal("10.00"), LoyaltyRules.valueOf(1087, new BigDecimal("0.92")));
        assertEquals(new BigDecimal("10.01"), LoyaltyRules.valueOf(1088, new BigDecimal("0.92")));
        assertEquals(1087, LoyaltyRules.maxPointsFor(new BigDecimal("10.00"), new BigDecimal("0.92"), 5000));
        assertEquals(1086, LoyaltyRules.maxPointsFor(new BigDecimal("10.00"), new BigDecimal("0.92"), 1086));
        assertEquals(0, LoyaltyRules.maxPointsFor(new BigDecimal("0.00"), BigDecimal.ONE, 100));
    }

    @Test
    public void anOrderEarnsItsPointsOnceHoweverOftenItIsAwarded() {
        CustomerOrder o = order("o1", "USD", "1", 30.00, 3.00, 5.00, 0); // 22.00 paid for items
        assertEquals(22, o.getPointsToEarn());
        loyalty.awardFor(o, now);
        loyalty.awardFor(o, now);  // dispatcher retried
        loyalty.awardFor(o, now);  // and the sweep found it too
        assertEquals((long) (22), loyalty.balance("cust"));
        assertEquals(1, ledger.size());
        verify(mongo, times(3)).updateFirst(any(Query.class), any(Update.class), eq(CustomerOrder.class));
    }

    @Test
    public void ordersFromBeforeTheProgrammeOrCancelledEarnNothing() {
        CustomerOrder legacy = order("old", "USD", null, 50, 0, 0, 0);
        legacy.setLoyaltyEligible(false);
        loyalty.awardFor(legacy, now);
        CustomerOrder cancelled = order("c", "USD", "1", 50, 0, 0, 0);
        cancelled.setStatus(CustomerOrder.STATUS_CANCELLED);
        loyalty.awardFor(cancelled, now);
        assertEquals((long) (0), loyalty.balance("cust"));
    }

    @Test
    public void pointsCanOnlyBeSpentOnceAndNeverBeyondTheBalance() {
        loyalty.awardFor(order("o1", "USD", "1", 300, 0, 0, 0), now); // 300 points
        assertFalse("more than the balance", loyalty.redeem("cust", "a", 301, now));
        assertEquals((long) (300), loyalty.balance("cust"));
        assertTrue(loyalty.redeem("cust", "a", 200, now));
        assertTrue("the same redemption again changes nothing", loyalty.redeem("cust", "a", 200, now));
        assertEquals((long) (100), loyalty.balance("cust"));
        assertFalse("another 200 is more than is left", loyalty.redeem("cust", "b", 200, now));
        assertEquals((long) (100), loyalty.balance("cust"));
    }

    @Test
    public void concurrentOrdersCannotBothSpendTheSamePoints() throws Exception {
        loyalty.awardFor(order("o1", "USD", "1", 100, 0, 0, 0), now); // 100 points
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        List<Thread> all = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            String ref = "order-" + t;
            Thread th = new Thread(() -> {
                try {
                    start.await();
                    if (loyalty.redeem("cust", ref, 100, now)) {
                        succeeded.incrementAndGet();
                    }
                } catch (InterruptedException ignored) {
                }
            });
            th.start();
            all.add(th);
        }
        start.countDown();
        for (Thread th : all) {
            th.join();
        }
        assertTrue("at most one order spends the 100 points", succeeded.get() <= 1);
        assertTrue("never below zero", loyalty.balance("cust") >= 0);
        assertEquals((long) (100 - 100 * succeeded.get()), loyalty.balance("cust"));
    }

    @Test
    public void cancellingGivesSpentPointsBackAndTakesEarnedOnesOnce() {
        loyalty.awardFor(order("o1", "USD", "1", 300, 0, 0, 0), now); // +300
        CustomerOrder o2 = order("o2", "USD", "1", 50, 0, 0, 2.00);
        o2.setPointsRedeemed(200);
        assertTrue(loyalty.redeem("cust", o2.getPaymentReference(), 200, now)); // 100 left
        loyalty.awardFor(o2, now); // 48 paid for items: +48 -> 148
        assertEquals((long) (148), loyalty.balance("cust"));
        o2.setStatus(CustomerOrder.STATUS_CANCELLED);
        loyalty.undo(o2, now);
        loyalty.undo(o2, now); // a second cancellation path changes nothing
        assertEquals((long) (300), loyalty.balance("cust"));
    }

    @Test
    public void earningRacingAForcedCancelIsTakenBack() {
        CustomerOrder o = order("o1", "USD", "1", 40, 0, 0, 0);
        CustomerOrder cancelledMeanwhile = order("o1", "USD", "1", 40, 0, 0, 0);
        cancelledMeanwhile.setStatus(CustomerOrder.STATUS_CANCELLED);
        orders.put("o1", cancelledMeanwhile); // what a re-read finds: cancelled after the snapshot was taken
        loyalty.awardFor(o, now);
        assertEquals((long) (0), loyalty.balance("cust"));
    }

    @Test
    public void spentPointsReturnOnlyIfTheyWereSpent() {
        loyalty.returnRedeemed("cust", "never-spent", 500, now);
        assertEquals((long) (0), loyalty.balance("cust"));
    }

    @Test
    public void rulesCanBeConfiguredAndOrdersKeepTheirs() {
        // 2 points per dollar, each worth 5 cents.
        assertEquals(44, LoyaltyRules.pointsEarned(new BigDecimal("22.00"), BigDecimal.ONE, 2));
        assertEquals(new BigDecimal("5.00"), LoyaltyRules.valueOf(100, BigDecimal.ONE, 5));
        assertEquals(new BigDecimal("4.60"), LoyaltyRules.valueOf(100, new BigDecimal("0.92"), 5));
        assertEquals(200, LoyaltyRules.maxPointsFor(new BigDecimal("10.00"), BigDecimal.ONE, 5000, 5));
        CustomerOrder o = order("o1", "USD", "1", 22, 0, 0, 0);
        o.setLoyaltyPointsPerUsd(2);
        assertEquals(44, o.getPointsToEarn());     // recorded rules, whatever the configuration is now
        o.setLoyaltyPointsPerUsd(0);
        assertEquals(22, o.getPointsToEarn());     // orders from before rules were recorded: 1 per dollar
        try {
            new works.weave.socks.orders.config.LoyaltyConfig(0, 1, 24);
            fail("accepted 0 points per dollar");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void adjustmentsApplyOncePerKeyAndCannotGoBelowZeroUnlessForced() {
        assertEquals((long) (500), loyalty.adjust("cust", 500, "goodwill", null, "ticket-1", false, now));
        assertEquals((long) (500), loyalty.adjust("cust", 500, "goodwill", null, "ticket-1", false, now)); // same key: once
        assertEquals((long) (300), loyalty.adjust("cust", -200, "correction", null, "ticket-2", false, now));
        try {
            loyalty.adjust("cust", -400, "too much", null, "ticket-3", false, now);
            fail("took away more than the balance");
        } catch (IllegalStateException e) {
            assertEquals((long) (300), loyalty.balance("cust"));
        }
        assertEquals((long) (-100), loyalty.adjust("cust", -400, "forced", null, "ticket-4", true, now));
        try {
            loyalty.adjust("cust", 7, null, null, null, false, now);
            fail("an adjustment without a key could apply twice");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void balancesExpireAfterMonthsWithoutActivityOnce() {
        Date longAgo = new Date(now.getTime() - 800L * 24 * 3600 * 1000); // about 26 months
        ledger.put("earn:old", new LoyaltyEntry("earn:old", "quiet", 120, LoyaltyEntry.EARN, "old", longAgo));
        ledger.put("earn:new", new LoyaltyEntry("earn:new", "active", 80, LoyaltyEntry.EARN, "new", now));
        assertEquals(1, loyalty.expireInactive(now));
        assertEquals((long) (0), loyalty.balance("quiet"));
        assertEquals((long) (80), loyalty.balance("active"));
        assertEquals(0, loyalty.expireInactive(now)); // the same quiet spell never expires twice
        loyalty.setConfig(new works.weave.socks.orders.config.LoyaltyConfig(1, 1, 0));
        ledger.put("earn:old2", new LoyaltyEntry("earn:old2", "quiet2", 50, LoyaltyEntry.EARN, "x", longAgo));
        assertEquals("0: never", 0, loyalty.expireInactive(now));
    }

    @Test
    public void aRedemptionThatOnlyMetAnotherInFlightOneIsTriedAgain() throws Exception {
        loyalty.adjust("cust", 100, "start", null, "k", false, now);
        // Another order's redemption of the same points is in the ledger for a moment, then taken out (it lost).
        synchronized (ledger) {
            ledger.put("redeem:other", new LoyaltyEntry("redeem:other", "cust", -100, LoyaltyEntry.REDEEM, "other", now));
        }
        Thread other = new Thread(() -> {
            try {
                Thread.sleep(15); // withdrawn while this redemption is being tried (the 3rd try is >= 20 ms in)
            } catch (InterruptedException ignored) {
            }
            synchronized (ledger) {
                ledger.remove("redeem:other");
            }
        });
        other.start();
        assertTrue("spent after the other one was withdrawn", loyalty.redeem("cust", "mine", 100, now));
        other.join();
        assertEquals((long) (0), loyalty.balance("cust"));
    }

    @Test
    public void pendingPointsComeFromPlacedOrdersNotYetCredited() {
        CustomerOrder a = order("a", "USD", "1", 30, 0, 0, 0);
        CustomerOrder b = order("b", "USD", "1", 12, 0, 0, 0);
        when(mongo.find(any(Query.class), eq(CustomerOrder.class))).thenReturn(java.util.Arrays.asList(a, b));
        assertEquals(42, loyalty.pending("cust"));
    }

    @Test
    public void aRedemptionShortOfPointsIsRefusedAfterItsRetries() {
        loyalty.adjust("cust", 100, "start", null, "k", false, now);
        synchronized (ledger) { // another order spent 60 a moment ago, for good
            ledger.put("redeem:done", new LoyaltyEntry("redeem:done", "cust", -60, LoyaltyEntry.REDEEM, "done", now));
        }
        long started = System.currentTimeMillis();
        assertFalse(loyalty.redeem("cust", "mine", 100, now));
        assertTrue("gives up after a few short waits", System.currentTimeMillis() - started < 1000);
        assertEquals((long) (40), loyalty.balance("cust"));
        assertFalse("never more than the balance", loyalty.redeem("cust", "mine2", 41, new Date(now.getTime() + 60000)));
        assertTrue(loyalty.redeem("cust", "mine3", 40, new Date(now.getTime() + 60000)));
    }

    @Test
    public void expiryNeverTakesMoreThanIsLeftNorFromCustomersStillOrdering() {
        Date longAgo = new Date(now.getTime() - 800L * 24 * 3600 * 1000);
        ledger.put("earn:q1", new LoyaltyEntry("earn:q1", "quiet", 500, LoyaltyEntry.EARN, "q1", longAgo));
        ledger.put("earn:q2", new LoyaltyEntry("earn:q2", "ordering", 300, LoyaltyEntry.EARN, "q2", longAgo));
        // "ordering" placed an order recently (earning nothing yet): still active.
        when(mongo.exists(any(Query.class), eq(CustomerOrder.class))).thenAnswer(i ->
                ((Query) i.getArguments()[0]).getQueryObject().get("customerId").equals("ordering"));
        // "quiet" spends 450 between the summary being read and the expiry: only what is left (50) expires.
        LoyaltyService racing = new LoyaltyService(mongo) {
            @Override
            protected long sumOf(String customerId) {
                synchronized (ledger) {
                    if (customerId.equals("quiet") && !ledger.containsKey("redeem:late")) {
                        ledger.put("redeem:late", new LoyaltyEntry("redeem:late", "quiet", -450, LoyaltyEntry.REDEEM, "late", longAgo));
                    }
                    long t = 0;
                    for (LoyaltyEntry e : ledger.values()) {
                        if (e.getCustomerId().equals(customerId)) t += e.getPoints();
                    }
                    return t;
                }
            }

            @Override
            protected List<CustomerSummary> page(String after, int limit, Date inactiveBefore) {
                return after != null ? new ArrayList<>() : java.util.Arrays.asList(
                        new CustomerSummary("ordering", 300, longAgo), new CustomerSummary("quiet", 500, longAgo));
            }
        };
        racing.setConfig(new works.weave.socks.orders.config.LoyaltyConfig(1, 1, 24));
        assertEquals(1, racing.expireInactive(now));
        assertEquals(0L, racing.balance("quiet"));          // 500 - 450 - 50: never below zero
        assertEquals(300L, racing.balance("ordering"));     // still ordering: kept
    }

    @Test
    public void summariesAreReadAPageAtATime() {
        for (int i = 0; i < LoyaltyService.SUMMARY_PAGE + 5; i++) {
            String c = String.format("c%05d", i);
            ledger.put("earn:" + c, new LoyaltyEntry("earn:" + c, c, 1, LoyaltyEntry.EARN, c, now));
        }
        pagesRead.set(0);
        when(mongo.aggregate(any(org.springframework.data.mongodb.core.aggregation.Aggregation.class), eq(LoyaltyEntry.class),
                eq(com.mongodb.DBObject.class))).thenReturn(new org.springframework.data.mongodb.core.aggregation.AggregationResults<>(
                new ArrayList<com.mongodb.DBObject>(), new com.mongodb.BasicDBObject())); // by-type totals: not needed here
        java.util.Map<String, Object> report = loyalty.report();
        assertEquals((long) (LoyaltyService.SUMMARY_PAGE + 5), report.get("customersWithPoints"));
        assertEquals(2, pagesRead.get());
    }

    @Test
    public void aRefusedRedemptionThatCannotBeRemovedIsGivenBackNotLost() {
        loyalty.adjust("cust", 50, "start", null, "k", false, now);
        doThrow(new RuntimeException("db hiccup")).when(mongo).remove(any(Query.class), eq(LoyaltyEntry.class));
        assertFalse(loyalty.redeem("cust", "ref", 100, now));  // short: refused, entry stuck, points given back
        assertEquals(50L, loyalty.balance("cust"));
        assertTrue(ledger.containsKey("return:ref"));
        assertFalse("not retried with the stuck reference", loyalty.redeem("cust", "ref", 100, now));
    }

    @Test
    public void administratorsGiveBackSpentPointsOnce() {
        loyalty.adjust("cust", 200, "start", null, "k", false, now);
        assertTrue(loyalty.redeem("cust", "pay-x", 150, now));
        assertTrue(loyalty.returnSpent("cust", "pay-x", now));
        assertFalse(loyalty.returnSpent("cust", "pay-x", now));            // once
        CustomerOrder later = order("ox", "USD", "1", 10, 0, 0, 1.50);
        later.setPaymentReference("pay-x");
        later.setPointsRedeemed(150);
        loyalty.undo(later, now);                                         // a later cancellation adds nothing
        assertEquals(200L, loyalty.balance("cust"));
        try {
            loyalty.returnSpent("someone-else", "pay-x", now);
            fail("returned another customer's points");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void adjustmentsCannotPushTheBalanceBeyondTheCap() {
        loyalty.adjust("cust", 10_000_000, "big", null, "k0", false, now);
        try {
            for (int i = 1; i <= 200; i++) {
                loyalty.adjust("cust", 10_000_000, "big", null, "k" + i, false, now);
            }
            fail("went past the cap");
        } catch (IllegalStateException e) {
            assertTrue(loyalty.balance("cust") <= LoyaltyService.MAX_BALANCE);
        }
    }

    @Test
    public void internalNotesAreKeptApartFromTheReasonTheCustomerSees() {
        loyalty.adjust("cust", 10, "Sorry for the delay", "ticket 123, courier lost it", "k", false, now);
        LoyaltyEntry e = ledger.get("adjust:k");
        assertEquals("Sorry for the delay", e.getReference());
        assertEquals("ticket 123, courier lost it", e.getNote());
    }
}
