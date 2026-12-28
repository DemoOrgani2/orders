package works.weave.socks.orders.services;

import com.mongodb.DBObject;
import org.junit.Before;
import org.junit.Test;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.Item;
import works.weave.socks.orders.entities.ReturnRequest;
import works.weave.socks.orders.entities.Shipment;
import works.weave.socks.orders.values.ReturnLine;

import java.math.BigDecimal;
import java.util.*;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyBoolean;
import static org.mockito.Matchers.anyInt;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.anyListOf;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitReturnService {
    private static final String ORDER = "5a00000000000000000000aa";
    private static final String A = "sock-a";
    private static final String B = "sock-b";
    private final Date delivered = new Date(1_800_000_000_000L);
    private final Date now = new Date(delivered.getTime() + 86_400_000L);

    private MongoOperations mongo;
    private RefundClient payment;
    private InventoryService inventory;
    private CatalogueInventoryClient catalogue;
    private LoyaltyService loyalty;
    private CouponService coupons;
    private ReturnService returns;

    /** The single order and the return requests, updated the way MongoDB would apply the service's updates. */
    private CustomerOrder order;
    private final Map<String, ReturnRequest> requests = new LinkedHashMap<>();
    private final List<CustomerOrder> inserted = new ArrayList<>();
    /** A replacement order "already created" (an interrupted attempt), returned for replacementForReturn lookups. */
    private CustomerOrder liveReplacement;

    @SuppressWarnings("unchecked")
    private static void apply(Object target, Update update) {
        DBObject u = update.getUpdateObject();
        BeanWrapperImpl bean = new BeanWrapperImpl(target);
        DBObject set = (DBObject) u.get("$set");
        if (set != null) {
            for (String k : set.keySet()) bean.setPropertyValue(k, set.get(k));
        }
        DBObject unset = (DBObject) u.get("$unset");
        if (unset != null) {
            for (String k : unset.keySet()) bean.setPropertyValue(k, null);
        }
        DBObject inc = (DBObject) u.get("$inc");
        if (inc != null) {
            for (String k : inc.keySet()) {
                Number by = (Number) inc.get(k);
                if (k.contains(".")) {
                    String[] p = k.split("\\.", 2);
                    Map<String, Integer> m = (Map<String, Integer>) bean.getPropertyValue(p[0]);
                    if (m == null) {
                        m = new LinkedHashMap<>();
                        bean.setPropertyValue(p[0], m);
                    }
                    m.merge(p[1], by.intValue(), Integer::sum);
                } else if (bean.getPropertyType(k) == double.class) {
                    bean.setPropertyValue(k, (Double) bean.getPropertyValue(k) + by.doubleValue());
                } else {
                    bean.setPropertyValue(k, (Integer) bean.getPropertyValue(k) + by.intValue());
                }
            }
        }
        DBObject addToSet = (DBObject) u.get("$addToSet");
        if (addToSet != null) {
            for (String k : addToSet.keySet()) {
                List<Object> l = (List<Object>) bean.getPropertyValue(k);
                if (l == null) {
                    l = new ArrayList<>();
                    bean.setPropertyValue(k, l);
                }
                if (!l.contains(addToSet.get(k))) l.add(addToSet.get(k));
            }
        }
        DBObject push = (DBObject) u.get("$push");
        if (push != null) {
            for (String k : push.keySet()) {
                List<Object> l = (List<Object>) bean.getPropertyValue(k);
                if (l == null) {
                    l = new ArrayList<>();
                    bean.setPropertyValue(k, l);
                }
                l.add(push.get(k));
            }
        }
    }

    private static String q(Query query) {
        return query.getQueryObject().toString();
    }

    @Before
    public void setUp() {
        mongo = mock(MongoOperations.class);
        payment = mock(RefundClient.class);
        inventory = mock(InventoryService.class);
        catalogue = mock(CatalogueInventoryClient.class);
        loyalty = mock(LoyaltyService.class);
        coupons = mock(CouponService.class);
        returns = new ReturnService(mongo, payment, inventory, catalogue, loyalty, coupons);

        // Two of A at 10.00 and one of B at 10.00: subtotal 30.00, 10% Premium (3.00), coupon 2.00, 500 points
        // (5.00): 20.00 paid for the items, plus 4.99 shipping.
        order = new CustomerOrder(ORDER, "cust", null, null, null,
                Arrays.asList(new Item("i1", A, 2, 10d), new Item("i2", B, 1, 10d)), new Shipment("s1", "cust"), delivered, 24.99);
        order.setStatus(CustomerOrder.STATUS_PLACED);
        order.setShipping(4.99);
        order.setPointsRedeemed(500);
        order.setPointsEarned(20);
        order.setDeliveredAt(delivered);
        order.setCurrency("USD");
        order.setPaymentReference("pay-1");

        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenAnswer(i -> {
            String query = q(i.getArgumentAt(0, Query.class));
            return query.contains("replacementForReturn") || query.contains("replacementKey") ? liveReplacement : order;
        });
        when(mongo.findById(anyString(), eq(CustomerOrder.class))).thenAnswer(i -> order);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(CustomerOrder.class)))
                .thenAnswer(i -> {
                    String query = q(i.getArgumentAt(0, Query.class));
                    // pricedReturns: counted once per request
                    for (String id : requests.keySet()) {
                        if (query.contains("pricedReturns") && order.getPricedReturns() != null && order.getPricedReturns().contains(id)
                                && query.contains(id)) {
                            return null;
                        }
                    }
                    apply(order, i.getArgumentAt(1, Update.class));
                    return order;
                });
        // claim(): set a flag once
        when(mongo.findAndModify(any(Query.class), any(Update.class), eq(CustomerOrder.class))).thenAnswer(i -> {
            String flag = ((DBObject) i.getArgumentAt(1, Update.class).getUpdateObject().get("$set")).keySet().iterator().next();
            BeanWrapperImpl bean = new BeanWrapperImpl(order);
            if (Boolean.TRUE.equals(bean.getPropertyValue(flag))) return null;
            bean.setPropertyValue(flag, true);
            return order;
        });
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(CustomerOrder.class))).thenAnswer(i -> {
            apply(order, i.getArgumentAt(1, Update.class));
            return null;
        });
        doAnswer(i -> {
            Object o = i.getArgumentAt(0, Object.class);
            if (o instanceof ReturnRequest) {
                requests.put(((ReturnRequest) o).getId(), (ReturnRequest) o);
            } else {
                CustomerOrder c = (CustomerOrder) o;
                c.setId("5a00000000000000000000bb");
                inserted.add(c);
            }
            return null;
        }).when(mongo).insert(any());
        when(mongo.findById(anyString(), eq(ReturnRequest.class))).thenAnswer(i -> requests.get(i.getArgumentAt(0, String.class)));
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(ReturnRequest.class))).thenAnswer(i -> {
            String query = q(i.getArgumentAt(0, Query.class));
            requests.values().stream().filter(r -> query.contains(r.getId())).findFirst()
                    .ifPresent(r -> apply(r, i.getArgumentAt(1, Update.class)));
            return null;
        });
        // claim on a request (couponReleased): set once
        when(mongo.findAndModify(any(Query.class), any(Update.class), eq(ReturnRequest.class))).thenAnswer(i -> {
            String query = q(i.getArgumentAt(0, Query.class));
            for (ReturnRequest r : requests.values()) {
                if (!query.contains(r.getId())) continue;
                if (query.contains("couponReleased") && r.isCouponReleased()) return null;
                apply(r, i.getArgumentAt(1, Update.class));
                return r;
            }
            return null;
        });
        when(mongo.findOne(any(Query.class), eq(ReturnRequest.class))).thenAnswer(i -> {
            String query = q(i.getArgumentAt(0, Query.class));
            return requests.values().stream().filter(r -> query.contains(r.getId()))
                    .filter(r -> !query.contains("replacementClaim") || query.contains("\"" + r.getReplacementClaim() + "\""))
                    .findFirst().orElse(null);
        });
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(ReturnRequest.class)))
                .thenAnswer(i -> {
                    String query = q(i.getArgumentAt(0, Query.class));
                    for (ReturnRequest r : requests.values()) {
                        if (!query.contains(r.getId())) continue;
                        // the few conditions the flow depends on
                        if (query.contains("\"restockState\" : { \"$exists\" : false}") && r.getRestockState() != null) return null;
                        if (query.contains("\"restockState\" : \"IN_PROGRESS\"") && !query.contains("$or")
                                && !"IN_PROGRESS".equals(r.getRestockState())) return null;
                        if (query.contains("\"restockState\" : \"FAILED\"") && query.contains("$or")
                                && !"FAILED".equals(r.getRestockState()) && !"IN_PROGRESS".equals(r.getRestockState())) return null;
                        // sendable() / waitingToSend(): only these replacement states can be claimed
                        if (query.contains("\"replacementState\" : \"OUT_OF_STOCK\"") && query.contains("$or")
                                && r.getReplacementState() != null && !Arrays.asList("OUT_OF_STOCK", "REPLACEMENT_CANCELLED", "SENDING")
                                .contains(r.getReplacementState())) return null;
                        java.util.regex.Matcher plain = java.util.regex.Pattern.compile("\"status\" : \"([A-Z_]+)\"").matcher(query);
                        if (plain.find() && !plain.group(1).equals(r.getStatus())) return null;
                        if (query.contains("\"priced\" : { \"$ne\" : true}") && r.isPriced()) return null;
                        // the pricing claim: not while another run holds it (claimed less than 5 minutes ago)
                        if (query.contains("pricingAt") && query.contains("$lte") && "IN_PROGRESS".equals(r.getPricingState())
                                && r.getPricingAt() != null && r.getPricingAt().getTime() > now.getTime() - ReturnService.STALE_MS) return null;
                        if (query.contains("\"pricingState\" : \"IN_PROGRESS\"") && !query.contains("$lte")
                                && !"IN_PROGRESS".equals(r.getPricingState())) return null;
                        if (query.contains("\"status\" : { \"$in\"") && !query.contains("\"" + r.getStatus() + "\"")) return null;
                        if (query.contains("\"status\" : \"RECEIVED\"") && !ReturnRequest.RECEIVED.equals(r.getStatus())) return null;
                        if (query.contains("\"refundState\" : \"PENDING\"") && !ReturnRequest.REFUND_PENDING.equals(r.getRefundState())) return null;
                        if (query.contains("\"pointsState\" : \"PENDING\"") && !ReturnRequest.REFUND_PENDING.equals(r.getPointsState())) return null;
                        if (query.contains("\"pointsState\" : \"NEEDS_ATTENTION\"") && !"NEEDS_ATTENTION".equals(r.getPointsState())) return null;
                        if (query.contains("\"replacementOrderId\" : \"") && !query.contains("\"replacementOrderId\" : \"" + r.getReplacementOrderId() + "\"")) return null;
                        apply(r, i.getArgumentAt(1, Update.class));
                        return r;
                    }
                    return null;
                });
        when(catalogue.admin(eq(HttpMethod.POST), anyString(), any())).thenReturn(ResponseEntity.ok("{}"));
        when(inventory.reserveWithReference(anyListOf(Item.class), anyString(), anyString())).thenAnswer(i -> i.getArgumentAt(2, String.class));
        when(loyalty.balance("cust")).thenReturn(1000L);
    }

    private ReturnRequest request(String type, String reason, String comment, ReturnService.Wanted... items) {
        return returns.request(ORDER, "cust", type, reason, comment, Arrays.asList(items), now);
    }

    private static ReturnService.Wanted w(String id, int n) {
        return new ReturnService.Wanted(id, n);
    }

    @Test
    public void sharesAddUpExactlyWhateverTheParts() {
        long[] parts = ReturnService.allocate(2000, new long[]{2000, 1000});
        assertEquals(1333 + 667, parts[0] + parts[1]);
        assertEquals(1333, parts[0]);
        // A 3-unit line of 1000 cents returned 1, then 2: 333 + 667; or all at once: 1000.
        assertEquals(333, ReturnService.share(1000, 3, 0, 1));
        assertEquals(667, ReturnService.share(1000, 3, 1, 2));
        assertEquals(1000, ReturnService.share(1000, 3, 0, 3));
        assertEquals(0, ReturnService.share(1000, 3, 2, 2)); // more than ordered: nothing
    }

    @Test
    public void aReturnIsPricedAtWhatWasPaidForTheUnitsNotShipping() {
        ReturnRequest r = request(ReturnRequest.RETURN, "DOES_NOT_FIT", null, w(A, 1));
        // 20.00 paid for items: A's line 13.33, so one of its two units 6.66 (the last one gets the extra cent).
        assertEquals(6.66, r.getEstimatedRefund(), 0);
        assertEquals(Integer.valueOf(1), order.getReturnUnits().get(A));
        assertEquals(1, order.getActiveReturns());
        assertEquals("REQUESTED", order.getReturnStatus());
    }

    @Test
    public void onlyDeliveredOrdersWithinTheWindowAndOnlyWhatWasOrdered() {
        order.setDeliveredAt(null);
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1)), "once the order has been delivered");
        order.setDeliveredAt(new Date(now.getTime() - 31L * 86_400_000L));
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1)), "return period");
        order.setDeliveredAt(delivered);
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 3)), "at most 2");
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w("sock-z", 1)), "not in this order");
        assertRefused(() -> request(ReturnRequest.RETURN, "OTHER", " ", w(A, 1)), "tell us why");
        assertRefused(() -> request("SWAP", "DAMAGED", null, w(A, 1)), "refund");
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w("../x", 1)), "Invalid item");
        request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 2));
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1)), "already being returned");
        order.setStatus(CustomerOrder.STATUS_CANCELLED);
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1)), "cancelled");
    }

    @Test
    public void aFreeReplacementCanOnlyBeReplacedAgain() {
        order.setReplacementFor("5a00000000000000000000cc");
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1)), "replaced but not refunded");
        assertEquals(ReturnRequest.REPLACEMENT, request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1)).getType());
    }

    private static void assertRefused(Runnable r, String message) {
        try {
            r.run();
            fail("accepted; expected: " + message);
        } catch (RuntimeException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(message));
        }
    }

    @Test
    public void cancellingOrRejectingGivesTheUnitsBack() {
        ReturnRequest r = request(ReturnRequest.RETURN, "CHANGED_MIND", null, w(A, 2));
        returns.cancel(r.getId(), "cust", now);
        assertEquals("CANCELLED", requests.get(r.getId()).getStatus());
        assertEquals(Integer.valueOf(0), order.getReturnUnits().get(A));
        assertEquals(0, order.getActiveReturns());
        assertRefused(() -> returns.cancel(r.getId(), "cust", now), "already closed");

        ReturnRequest r2 = request(ReturnRequest.RETURN, "CHANGED_MIND", null, w(A, 1));
        returns.approve(r2.getId(), now);
        returns.reject(r2.getId(), "Worn", now);
        assertEquals("REJECTED", requests.get(r2.getId()).getStatus());
        assertEquals("Worn", requests.get(r2.getId()).getRejectReason());
        assertEquals(Integer.valueOf(0), order.getReturnUnits().get(A));
    }

    @Test
    public void aReceivedReturnIsRestockedRefundedOnceAndItsPointsSettled() {
        when(payment.refund(eq("pay-1"), anyString(), any(BigDecimal.class), eq("USD")))
                .thenReturn(RefundClient.Outcome.refunded("rf-1"));
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 2), w(B, 1));
        returns.approve(r.getId(), now);
        ReturnRequest done = returns.receive(r.getId(), true, true, now); // the desk confirms our mistake

        verify(catalogue).admin(HttpMethod.POST, "/stock/" + A + "/adjust", Collections.singletonMap("delta", 2));
        verify(catalogue).admin(HttpMethod.POST, "/stock/" + B + "/adjust", Collections.singletonMap("delta", 1));
        // Everything returned, for the shop's mistake (damaged): the 20.00 paid for the items plus the 4.99 shipping,
        // under the request's key.
        verify(payment).refund("pay-1", "return-" + r.getId(), new BigDecimal("24.99"), "USD");
        assertEquals(4.99, done.getShippingRefunded(), 0);
        assertTrue(order.isFullyReturned());
        assertEquals("REFUNDED", done.getStatus());
        assertEquals("ISSUED", done.getRefundState());
        assertEquals(24.99, order.getReturnRefunded(), 0);
        assertEquals("REFUNDED", order.getReturnStatus());
        // All 500 points spent come back; the 20 earned are taken back.
        assertEquals(500, done.getPointsReturned());
        assertEquals(20, done.getPointsTakenBack());
        // One keyed adjustment: 500 back, 20 taken back.
        verify(loyalty).adjust(eq("cust"), eq(480), eq("Return"), anyString(), eq("return-points-" + r.getId()), eq(false), eq(now));
        assertEquals("DONE", done.getRestockState());

        // Processing again (the job) changes nothing: not restocked, priced or paid twice.
        returns.process(requests.get(r.getId()), now);
        verify(catalogue, times(2)).admin(eq(HttpMethod.POST), anyString(), any());
        verify(payment, times(1)).refund(anyString(), anyString(), any(BigDecimal.class), anyString());
        assertEquals(24.99, order.getReturnRefunded(), 0);
    }

    @Test
    public void returnsInPartsNeverRefundMoreThanTheLine() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString()))
                .thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest first = request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1));
        ReturnRequest second = request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1));
        for (ReturnRequest r : Arrays.asList(first, second)) {
            returns.approve(r.getId(), now);
            returns.receive(r.getId(), false, now);
        }
        assertEquals(6.66, requests.get(first.getId()).getRefundAmount(), 0);
        assertEquals(6.67, requests.get(second.getId()).getRefundAmount(), 0); // 13.33 for the line, exactly
        assertEquals("SKIPPED", requests.get(first.getId()).getRestockState()); // damaged: not put back in stock
        verify(catalogue, never()).admin(any(), anyString(), any());
    }

    @Test
    public void aDeclinedRefundGoesToAnAdministratorAndCanBeRetried() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString()))
                .thenReturn(RefundClient.Outcome.declined("Refund exceeds the amount charged"))
                .thenReturn(RefundClient.Outcome.refunded("rf-2"));
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1));
        returns.approve(r.getId(), now);
        ReturnRequest after = returns.receive(r.getId(), true, now);
        assertEquals("RECEIVED", after.getStatus());
        assertEquals("NEEDS_ATTENTION", after.getRefundState());
        assertEquals(0.0, order.getReturnRefunded(), 0);
        ReturnRequest retried = returns.retryRefund(r.getId(), now);
        assertEquals("REFUNDED", retried.getStatus());
        assertEquals(6.67, order.getReturnRefunded(), 0);
    }

    @Test
    public void aRefundThatGetsNoAnswerIsLeftForTheJob() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString()))
                .thenReturn(RefundClient.Outcome.retry("timeout"));
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1));
        returns.approve(r.getId(), now);
        ReturnRequest after = returns.receive(r.getId(), true, now);
        assertEquals("RECEIVED", after.getStatus());
        assertEquals("PENDING", after.getRefundState());
    }

    @Test
    public void aReplacementIsSentAsAFreeOrderWithItsOwnStock() {
        
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        assertEquals(0.0, r.getEstimatedRefund(), 0);
        returns.approve(r.getId(), now);
        ReturnRequest done = returns.receive(r.getId(), false, now);

        assertEquals("REPLACED", done.getStatus());
        assertEquals(1, inserted.size());
        CustomerOrder replacement = inserted.get(0);
        assertEquals(replacement.getId(), done.getReplacementOrderId());
        assertEquals(0.0, replacement.getTotal(), 0);
        assertEquals(ORDER, replacement.getReplacementFor());
        assertEquals("rp-" + r.getId() + "-0", replacement.getStockReservation()); // named by request and attempt
        assertEquals("CONFIRMED", replacement.getTrackingStatus());
        assertFalse(replacement.isLoyaltyEligible());
        assertEquals(1, replacement.getItems().size());
        assertEquals(A, replacement.getItems().iterator().next().getItemId());
        verifyZeroInteractions(payment);
        verify(loyalty, never()).adjust(anyString(), anyInt(), anyString(), anyString(), anyString(), anyBoolean(), any(Date.class));
    }

    @Test
    public void anOutOfStockReplacementWaitsAndCanBeRefundedInstead() {
        when(inventory.reserveWithReference(anyListOf(Item.class), anyString(), anyString())).thenThrow(new InventoryService.OutOfStockException("A is out of stock."));
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf-3"));
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        ReturnRequest waiting = returns.receive(r.getId(), true, now);
        assertEquals("RECEIVED", waiting.getStatus());
        assertEquals("OUT_OF_STOCK", waiting.getReplacementState());
        assertTrue(inserted.isEmpty());
        ReturnRequest refunded = returns.refundInstead(r.getId(), now);
        assertEquals("REFUNDED", refunded.getStatus());
        assertEquals(ReturnRequest.RETURN, refunded.getType());
        verify(payment).refund("pay-1", "return-" + r.getId(), new BigDecimal("6.66"), "USD");
    }

    @Test
    public void aFailedRestockIsNotRetriedOnItsOwn() {
        when(catalogue.admin(eq(HttpMethod.POST), anyString(), any())).thenThrow(new RuntimeException("timeout"));
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1));
        returns.approve(r.getId(), now);
        ReturnRequest after = returns.receive(r.getId(), true, now);
        assertEquals("FAILED", after.getRestockState());
        assertEquals("REFUNDED", after.getStatus()); // the refund does not wait for the stock
        returns.process(after, now);
        verify(catalogue, times(1)).admin(eq(HttpMethod.POST), anyString(), any());
    }

    @Test
    public void onlyApprovedRequestsAreReceived() {
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1));
        assertRefused(() -> returns.receive(r.getId(), true, now), "requested");
    }

    @Test
    public void theOverviewSaysWhatCanStillBeReturned() {
        request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1));
        when(mongo.find(any(Query.class), eq(ReturnRequest.class))).thenReturn(new ArrayList<>(requests.values()));
        Map<String, Object> o = returns.overview(ORDER, "cust", now);
        assertEquals(true, o.get("eligible"));
        assertEquals(1, ((Map<?, ?>) o.get("returnable")).get(A));
        assertEquals(1, ((Map<?, ?>) o.get("returnable")).get(B));
        assertEquals(new Date(delivered.getTime() + 30L * 86_400_000L), o.get("returnableUntil"));
        assertEquals(1, ((List<?>) o.get("returns")).size());
    }

    @Test
    public void returnLinesKeepTheOrderedUnitPrice() {
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1), w(B, 0));
        assertEquals(1, r.getItems().size());
        ReturnLine l = r.getItems().get(0);
        assertEquals(B, l.getItemId());
        assertEquals(10.0, l.getUnitPrice(), 0);
    }

    private ReturnRequest receive(ReturnRequest r) {
        returns.approve(r.getId(), now);
        return returns.receive(r.getId(), true, now); // no shopFault: not our mistake
    }

    @Test
    public void aFullReturnForChangingYourMindKeepsShippingButGivesTheCouponBack() {
        order.setCouponCode("SAVE2");
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest first = receive(request(ReturnRequest.RETURN, "CHANGED_MIND", null, w(A, 1)));
        assertNull(first.getCouponReturned()); // not the whole order yet
        verifyZeroInteractions(coupons);
        ReturnRequest last = receive(request(ReturnRequest.RETURN, "CHANGED_MIND", null, w(A, 1), w(B, 1)));
        assertEquals("SAVE2", last.getCouponReturned());
        verify(coupons, times(1)).release("SAVE2", "cust");
        assertEquals(0.0, last.getShippingRefunded(), 0);
        assertEquals(20.0, order.getReturnRefunded(), 0); // items only, in two refunds
        assertTrue(order.isFullyReturned());
    }

    @Test
    public void shippingIsRefundedOnceEvenIfClaimedAgain() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        order.setShippingRefundedByReturns(true); // e.g. claimed by an earlier attempt
        ReturnRequest r = request(ReturnRequest.RETURN, "WRONG_ITEM", null, w(A, 2), w(B, 1));
        returns.approve(r.getId(), now);
        r = returns.receive(r.getId(), true, true, now);
        assertEquals(0.0, r.getShippingRefunded(), 0);
        assertEquals(20.0, r.getRefundAmount(), 0);
    }

    @Test
    public void thePremiumDiscountOnReturnedUnitsIsNoLongerCountedAsSaved() {
        order.setMember(true);
        order.setMemberDiscount(3.0);
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest r = receive(request(ReturnRequest.RETURN, "DOES_NOT_FIT", null, w(B, 1)));
        assertEquals(1.0, r.getMemberDiscountShare(), 0); // B's share of the 3.00 (one line of three equal units)
        assertEquals(1.0, order.getReturnedMemberDiscount(), 0);
        assertEquals(new BigDecimal("2.00"), MembershipService.savingsInBase(order));
        order.setFullyReturned(true);
        assertEquals(new BigDecimal("0.00"), MembershipService.savingsInBase(order));
    }

    @Test
    public void refusedPointsGoToTheDeskAndCanBeRetried() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        when(loyalty.adjust(anyString(), anyInt(), anyString(), anyString(), anyString(), anyBoolean(), any(Date.class)))
                .thenThrow(new IllegalStateException("That takes away more points than the customer has"))
                .thenReturn(100L);
        ReturnRequest r = receive(request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1)));
        assertEquals("NEEDS_ATTENTION", r.getPointsState());
        assertTrue(r.getPointsMessage().contains("more points"));
        assertEquals("RECEIVED", r.getStatus()); // the refund waits for the points
        verifyZeroInteractions(payment);
        ReturnRequest retried = returns.retryPoints(r.getId(), false, now);
        assertEquals("DONE", retried.getPointsState());
        assertEquals("REFUNDED", retried.getStatus()); // then goes ahead
        assertRefused(() -> returns.retryPoints(r.getId(), false, now), "not awaiting attention");
    }

    @Test
    public void pointsNotAdjustedNowAreLeftForTheJob() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        when(loyalty.adjust(anyString(), anyInt(), anyString(), anyString(), anyString(), anyBoolean(), any(Date.class)))
                .thenThrow(new RuntimeException("database unavailable")).thenReturn(100L);
        ReturnRequest r = receive(request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1)));
        assertEquals("PENDING", r.getPointsState());
        assertEquals("RECEIVED", r.getStatus());
        returns.process(requests.get(r.getId()), now);
        assertEquals("DONE", requests.get(r.getId()).getPointsState());
        assertEquals("REFUNDED", requests.get(r.getId()).getStatus());
    }

    @Test
    public void theCustomerCanSayTheParcelIsOnItsWay() {
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1));
        assertRefused(() -> returns.sentBack(r.getId(), "cust", "Royal Mail", "AB123456789GB", now), "wait until your return is approved");
        returns.approve(r.getId(), now);
        assertRefused(() -> returns.sentBack(r.getId(), "cust", "Royal Mail", "<script>", now), "tracking number");
        ReturnRequest sent = returns.sentBack(r.getId(), "cust", "Royal Mail", "AB123456789GB", now);
        assertEquals("SENT_BACK", sent.getStatus());
        assertEquals("AB123456789GB", sent.getReturnTrackingNumber());
        assertEquals("SENT_BACK", order.getReturnStatus());
        assertRefused(() -> returns.cancel(r.getId(), "cust", now), "already sent these items back");
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        assertEquals("REFUNDED", returns.receive(r.getId(), true, now).getStatus());
    }

    @Test
    public void tooManyRequestsAreRefusedFromTheDatabaseCount() {
        when(mongo.count(any(Query.class), eq(ReturnRequest.class))).thenReturn(10L);
        assertRefused(() -> request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1)), "Too many return requests");
    }

    @Test
    public void anInterruptedReplacementIsRecoveredWithoutTakingStockTwice() {
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        returns.receive(r.getId(), false, now);
        ReturnRequest done = requests.get(r.getId());
        assertEquals("REPLACED", done.getStatus());
        // Same request again (as after an interruption): the reservation is asked for under the same name.
        verify(inventory).reserveWithReference(anyListOf(Item.class), anyString(), eq("rp-" + r.getId() + "-0"));
        assertEquals("rp-" + r.getId() + "-0", ReturnService.replacementReservation(done));
    }

    @Test
    public void aCancelledReplacementOrderReopensItsReturn() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        ReturnRequest replaced = returns.receive(r.getId(), false, now);
        CustomerOrder replacement = inserted.get(0);
        replacement.setStatus(CustomerOrder.STATUS_CANCELLED);
        returns.replacementCancelled(replacement, now);
        ReturnRequest reopened = requests.get(r.getId());
        assertEquals("RECEIVED", reopened.getStatus());
        assertEquals("REPLACEMENT_CANCELLED", reopened.getReplacementState());
        assertEquals(replacement.getId(), reopened.getCancelledReplacementOrderId());
        assertNull(reopened.getReplacementOrderId());
        assertEquals(1, reopened.getReplacementAttempt()); // the next replacement reserves under a new name
        ReturnRequest refunded = returns.refundInstead(r.getId(), now);
        assertEquals("REFUNDED", refunded.getStatus());
        verify(inventory).release("rp-" + r.getId() + "-1");
    }

    @Test
    public void aFailedRestockCanBeRecordedAsFixedByHand() {
        when(catalogue.admin(eq(HttpMethod.POST), anyString(), any())).thenThrow(new RuntimeException("timeout"));
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest r = receive(request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1)));
        assertEquals("FAILED", r.getRestockState());
        // (the fake store does not check restockState conditions for this call)
        ReturnRequest fixed = returns.retryRestock(r.getId(), true, now);
        assertEquals("DONE", fixed.getRestockState());
    }

    @Test
    public void refundInsteadOfAReplacementThatWasSentAfterAllRefundsNothing() {
        when(inventory.reserveWithReference(anyListOf(Item.class), anyString(), anyString()))
                .thenThrow(new InventoryService.OutOfStockException("A is out of stock."));
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        returns.receive(r.getId(), false, now);
        assertEquals("OUT_OF_STOCK", requests.get(r.getId()).getReplacementState());
        // An attempt created the replacement order after all (e.g. interrupted before recording it).
        liveReplacement = new CustomerOrder("5a00000000000000000000dd", "cust", null, null, null, null, null, now, 0d);
        assertRefused(() -> returns.refundInstead(r.getId(), now), "exists for this return");
        ReturnRequest after = requests.get(r.getId());
        assertEquals(ReturnRequest.REPLACEMENT, after.getType()); // never turned into a refund
        verifyZeroInteractions(payment);
    }

    @Test
    public void aReturnBeingRefundedInsteadCannotBeReplacedMeanwhile() {
        when(inventory.reserveWithReference(anyListOf(Item.class), anyString(), anyString()))
                .thenThrow(new InventoryService.OutOfStockException("A is out of stock."));
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        returns.receive(r.getId(), false, now);
        requests.get(r.getId()).setReplacementState("REFUNDING_INSTEAD");
        returns.replace(requests.get(r.getId()), now); // the job, meanwhile
        assertTrue(inserted.isEmpty());
        verify(inventory, times(1)).reserveWithReference(anyListOf(Item.class), anyString(), anyString());
    }

    @Test
    public void aReplacementCancelledAfterItWasSentDoesNotReopenTheReturn() {
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        returns.receive(r.getId(), false, now);
        CustomerOrder replacement = inserted.get(0);
        replacement.setShipment(new Shipment("s9", "cust"));
        replacement.setDeliveredAt(now);
        replacement.setStatus(CustomerOrder.STATUS_CANCELLED);
        returns.replacementCancelled(replacement, now);
        assertEquals("REPLACED", requests.get(r.getId()).getStatus());
    }

    @Test
    public void theDeskDecidesWhetherItWasTheShopsMistake() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 2), w(B, 1));
        returns.approve(r.getId(), now);
        ReturnRequest done = returns.receive(r.getId(), true, now); // no word from the desk: not our mistake
        assertEquals(Boolean.FALSE, done.getShopFault());
        assertEquals(0.0, done.getShippingRefunded(), 0);
        assertEquals(20.0, done.getRefundAmount(), 0);
    }

    @Test
    public void shippingComesBackOnlyIfEveryReturnWasTheShopsMistake() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        when(mongo.count(any(Query.class), eq(ReturnRequest.class))).thenAnswer(i ->
                q(i.getArgumentAt(0, Query.class)).contains("shopFault") ? 1L : 0L); // an earlier "changed my mind" return
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 2), w(B, 1));
        returns.approve(r.getId(), now);
        ReturnRequest done = returns.receive(r.getId(), true, true, now);
        assertEquals(Boolean.TRUE, done.getShopFault());
        assertEquals(0.0, done.getShippingRefunded(), 0);
    }

    @Test
    public void spentEarnedPointsComeOffTheRefund() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        when(loyalty.balance("cust")).thenReturn(5L); // the order earned 20; the customer has spent all but 5
        order.setPointsRedeemed(0); // (no spent points coming back to cover it)
        order.setLoyaltyPointCents(1);
        order.setExchangeRate("1");
        ReturnRequest r = receive(request(ReturnRequest.RETURN, "CHANGED_MIND", null, w(A, 2), w(B, 1)));
        assertEquals(5, r.getPointsTakenBack());
        assertEquals(0.15, r.getPointsShortfallDeducted(), 0); // 15 points at 1 cent
        assertEquals(19.85, r.getRefundAmount(), 0);
        verify(payment).refund("pay-1", "return-" + r.getId(), new BigDecimal("19.85"), "USD");
    }

    @Test
    public void spentPointsComingBackCoverTheTakeBack() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        when(loyalty.balance("cust")).thenReturn(0L); // nothing left, but the 500 spent points come back with the return
        ReturnRequest r = receive(request(ReturnRequest.RETURN, "CHANGED_MIND", null, w(A, 2), w(B, 1)));
        assertEquals(20, r.getPointsTakenBack());
        assertEquals(0.0, r.getPointsShortfallDeducted(), 0);
        assertEquals(20.0, r.getRefundAmount(), 0);
    }

    @Test
    public void aRunThatFindsPricingClaimedStopsWithoutCounting() {
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1));
        returns.approve(r.getId(), now);
        requests.get(r.getId()).setStatus("RECEIVED");
        requests.get(r.getId()).setPricingState("IN_PROGRESS");
        requests.get(r.getId()).setPricingAt(now); // another run, just now
        ReturnRequest after = returns.settlePricing(requests.get(r.getId()), now);
        assertFalse(after.isPriced());
        assertNull(order.getPricedReturns());
        assertNull(order.getRefundedUnits());
    }

    @Test
    public void aRunInterruptedAfterCountingFinishesWithTheAmountsItStored() {
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest r = request(ReturnRequest.RETURN, "DAMAGED", null, w(B, 1));
        returns.approve(r.getId(), now);
        ReturnRequest stuck = requests.get(r.getId());
        stuck.setStatus("RECEIVED");
        stuck.setRestockState("DONE");
        stuck.setPricingState("IN_PROGRESS");
        stuck.setPricingAt(new Date(now.getTime() - 10 * 60_000L)); // interrupted 10 minutes ago
        stuck.setAmountsStored(true);
        stuck.setRefundAmount(6.67);
        order.setPricedReturns(new ArrayList<>(Collections.singletonList(r.getId()))); // it had counted the units
        ReturnRequest done = returns.process(stuck, now);
        assertEquals("REFUNDED", done.getStatus());
        verify(payment).refund("pay-1", "return-" + r.getId(), new BigDecimal("6.67"), "USD");
    }

    @Test
    public void aRetriedRestockAddsOnlyTheSocksNotYetBack() {
        when(catalogue.admin(eq(HttpMethod.POST), eq("/stock/" + B + "/adjust"), any())).thenThrow(new RuntimeException("timeout"))
                .thenReturn(ResponseEntity.ok("{}"));
        when(payment.refund(anyString(), anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        ReturnRequest r = receive(request(ReturnRequest.RETURN, "DAMAGED", null, w(A, 1), w(B, 1)));
        assertEquals("FAILED", r.getRestockState());
        assertEquals(Collections.singletonList(A), r.getRestockedItems());
        returns.retryRestock(r.getId(), false, now);
        verify(catalogue, times(1)).admin(HttpMethod.POST, "/stock/" + A + "/adjust", Collections.singletonMap("delta", 1));
        verify(catalogue, times(2)).admin(eq(HttpMethod.POST), eq("/stock/" + B + "/adjust"), any());
        assertEquals("DONE", requests.get(r.getId()).getRestockState());
    }

    @Test
    public void aReplacementTakenOverMeanwhileIsNotSentTwice() {
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        when(inventory.reserveWithReference(anyListOf(Item.class), anyString(), anyString())).thenAnswer(i -> {
            requests.get(r.getId()).setReplacementClaim("another-run"); // taken over while this run waited
            return i.getArgumentAt(2, String.class);
        });
        returns.receive(r.getId(), false, now);
        assertTrue(inserted.isEmpty());
    }

    @Test
    public void aSecondReplacementOrderForTheSameAttemptIsRefusedByTheDatabase() {
        ReturnRequest r = request(ReturnRequest.REPLACEMENT, "DAMAGED", null, w(A, 1));
        returns.approve(r.getId(), now);
        doThrow(new org.springframework.dao.DuplicateKeyException("replacementKey")).when(mongo).insert(any(CustomerOrder.class));
        // (looked up by replacementForReturn first: not there yet; then by replacementKey after the insert is refused)
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenAnswer(i -> {
            String query = q(i.getArgumentAt(0, Query.class));
            if (query.contains("replacementKey")) return new CustomerOrder("5a00000000000000000000ee", "cust", null, null, null, null, null, now, 0d);
            return query.contains("replacementForReturn") ? null : order;
        });
        ReturnRequest done = returns.receive(r.getId(), false, now);
        assertEquals("REPLACED", done.getStatus());
        assertEquals("5a00000000000000000000ee", done.getReplacementOrderId());
    }
}
