package works.weave.socks.orders.services;

import org.junit.Before;
import org.junit.Test;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import works.weave.socks.orders.entities.CustomerOrder;

import java.util.Date;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitOrderCancellationService {
    private static final String ID = "5a0000000000000000000001";
    private final Date now = new Date(1_800_000_000_000L);

    private MongoOperations mongo;
    private InventoryService inventory;
    private CouponService coupons;
    private RefundService refunds;
    private LoyaltyService loyalty;
    private OrderCancellationService service;

    @Before
    public void setUp() {
        mongo = mock(MongoOperations.class);
        inventory = mock(InventoryService.class);
        coupons = mock(CouponService.class);
        refunds = mock(RefundService.class);
        when(refunds.refundNow(any(CustomerOrder.class), any(Date.class)))
                .thenAnswer(i -> i.getArguments()[0]);
        loyalty = mock(LoyaltyService.class);
        service = new OrderCancellationService(mongo, inventory, coupons, refunds, loyalty);
    }

    private CustomerOrder order(String status, String reservation, String coupon) {
        CustomerOrder o = new CustomerOrder(ID, "cust", null, null, null, null, null, now, 25.5F);
        o.setStatus(status);
        o.setStockReservation(reservation);
        o.setCouponCode(coupon);
        o.setCancellableUntil(new Date(now.getTime() + 3_600_000L));
        return o;
    }

    private void stubPlaced(CustomerOrder before, CustomerOrder after) {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(before);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(after);
    }

    @Test
    public void cancellingPutsStockAndCouponBack() {
        stubPlaced(order("PLACED", "ref", "SAVE5"), order("CANCELLED", "ref", "SAVE5"));

        CustomerOrder result = service.cancel(ID, "cust", now);

        assertEquals("CANCELLED", result.getStatus());
        verify(inventory).release("ref");
        verify(coupons).release("SAVE5", "cust");
    }

    @Test
    public void cancellingStartsTheRefundThroughThePaymentService() {
        CustomerOrder after = order("CANCELLED", "ref", null);
        CustomerOrder before = order("PLACED", "ref", null);
        before.setPaymentReference("pay-1");
        stubPlaced(before, after);

        service.cancel(ID, "cust", now);

        org.mockito.ArgumentCaptor<Update> u = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), u.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        com.mongodb.DBObject set = (com.mongodb.DBObject) u.getValue().getUpdateObject().get("$set");
        assertEquals(25.5D, set.get("refundDue"));
        assertEquals(now, set.get("refundAfter"));
        verify(refunds).refundNow(after, now);
    }

    @Test
    public void refundBeingPaidAutomaticallyCannotBeRecordedByHand() {
        CustomerOrder pending = order("CANCELLED", "ref", null);
        pending.setRefundDue(25.5F);
        pending.setRefundAfter(now);
        pending.setPaymentReference("pay-1");
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(null);
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(pending);
        try {
            service.markRefunded(ID, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertEquals("This refund is being paid through the payment service.", e.getMessage());
        }
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo).findAndModify(q.capture(), any(Update.class), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        String query = q.getValue().getQueryObject().toString();
        assertTrue(query, query.contains("refundFailedAt") && query.contains("refundAfter"));
    }

    @Test
    public void refusedRefundCanBeHandedBackToThePaymentService() {
        CustomerOrder retrying = order("CANCELLED", "ref", null);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(retrying);

        service.retryRefund(ID, now);

        org.mockito.ArgumentCaptor<Update> u = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), u.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        String update = u.getValue().getUpdateObject().toString();
        assertTrue(update, update.contains("$unset") && update.contains("refundFailedAt") && update.contains("refundAfter"));
        verify(refunds).refundNow(retrying, now);
    }

    @Test
    public void orderPlacedBeforeStockTrackingPutsNothingBack() {
        stubPlaced(order(null, null, null), order("CANCELLED", null, null));
        service.cancel(ID, "cust", now);
        verify(inventory).release(null); // a no-op in InventoryService
        verify(coupons, never()).release(anyString(), anyString());
    }

    @Test
    public void secondCancellationIsRefusedAndPutsNothingBack() {
        // The "not yet cancelled" lookup finds nothing; the order exists.
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class)))
                .thenReturn(null)
                .thenReturn(order("CANCELLED", "ref", null));
        try {
            service.cancel(ID, "cust", now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertEquals("This order has already been cancelled.", e.getMessage());
        }
        verifyZeroInteractions(inventory, coupons);
    }

    @Test
    public void losingARaceToCancelPutsNothingBack() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class)))
                .thenReturn(order("PLACED", "ref", null))
                .thenReturn(order("CANCELLED", "ref", null));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(null);
        try {
            service.cancel(ID, "cust", now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException expected) {
        }
        verifyZeroInteractions(inventory, coupons);
    }

    @Test
    public void afterTheWindowCustomersCannotCancel() {
        CustomerOrder old = order("PLACED", "ref", null);
        old.setCancellableUntil(new Date(now.getTime() - 1));
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(old);
        try {
            service.cancel(ID, "cust", now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertTrue(e.getMessage().contains("no longer be cancelled online"));
        }
        verifyZeroInteractions(inventory, coupons);
    }

    @Test
    public void customerQueryIsLimitedToTheWindowButAdminQueryIsNot() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(order("PLACED", "r", null));
        try {
            service.cancel(ID, "cust", now);
        } catch (OrderCancellationService.OrderNotCancellableException expected) {
        }
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo, atLeastOnce()).findOne(q.capture(), eq(CustomerOrder.class));
        assertTrue(q.getAllValues().get(0).toString().contains("cancellableUntil"));

        reset(mongo);
        stubPlaced(order("PLACED", "r", null), order("CANCELLED", "r", null));
        service.cancel(ID, null, now);
        verify(mongo).findOne(q.capture(), eq(CustomerOrder.class));
        assertFalse(q.getValue().toString().contains("cancellableUntil"));
    }

    @Test
    public void unconfirmedPaymentCannotBeCancelledByTheCustomer() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class)))
                .thenReturn(null).thenReturn(order(CustomerOrder.STATUS_PAYMENT_UNCONFIRMED, "ref", null));
        try {
            service.cancel(ID, "cust", now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertTrue(e.getMessage().contains("still being checked"));
        }
    }

    @Test
    public void paidSettlementPlacesTheOrderForTheDispatcherToShip() {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(order("PLACED", "ref", null));
        service.settlePayment(ID, true, now);
        org.mockito.ArgumentCaptor<Update> u = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), u.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        // Placed, with a ship-after time no earlier than now (kept if the cancellation window is still open).
        assertEquals("PLACED", ((com.mongodb.DBObject) u.getValue().getUpdateObject().get("$set")).get("status"));
        assertEquals(now, ((com.mongodb.DBObject) u.getValue().getUpdateObject().get("$max")).get("shipAfter"));
        // Tracking: confirmed now (it was Pending until the payment was confirmed).
        assertEquals(now, ((com.mongodb.DBObject) u.getValue().getUpdateObject().get("$set")).get("confirmedAt"));
        verifyZeroInteractions(inventory, coupons);
    }

    @Test
    public void customerCannotCancelOnceSentForShipping() {
        CustomerOrder dispatched = order("PLACED", "ref", null);
        dispatched.setShipmentRequestedAt(new Date(now.getTime() - 1));
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(dispatched);
        try {
            service.cancel(ID, "cust", now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertTrue(e.getMessage().contains("already been sent for shipping"));
        }
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo, atLeastOnce()).findOne(q.capture(), eq(CustomerOrder.class));
        // The cancellation itself only matches orders not yet claimed for shipping.
        assertTrue(q.getAllValues().get(0).toString().contains("shipmentRequestedAt"));
        verifyZeroInteractions(inventory, coupons);
    }

    @Test
    public void adminCanCancelAnOrderSentForShippingOnlyByForcingIt() {
        CustomerOrder dispatched = order("PLACED", "ref", null);
        dispatched.setShipmentRequestedAt(now);
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(dispatched);
        try {
            service.cancel(ID, null, false, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("force=true"));
        }
        verifyZeroInteractions(inventory, coupons);

        reset(mongo);
        CustomerOrder after = order("CANCELLED", "ref", null);
        after.setShipmentRequestedAt(now);
        stubPlaced(dispatched, after);
        service.cancel(ID, null, true, now);
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo).findOne(q.capture(), eq(CustomerOrder.class));
        assertFalse(q.getValue().toString().contains("shipmentRequestedAt"));
        verify(inventory).release("ref");
    }

    @Test
    public void aDeliveredOrderIsCancelledOnlyWithAfterDelivery() {
        CustomerOrder delivered = order("PLACED", "ref", null);
        delivered.setShipment(new works.weave.socks.orders.entities.Shipment("s1", "cust"));
        delivered.setShipmentRequestedAt(now);
        delivered.setDeliveredAt(now);
        // force alone: the match excludes delivered orders, and the refusal says how to do it on purpose
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(delivered);
        try {
            service.cancel(ID, null, true, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("afterDelivery=true"));
        }
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo, atLeastOnce()).findOne(q.capture(), eq(CustomerOrder.class));
        assertTrue(q.getAllValues().get(0).toString().contains("deliveredAt"));
        verifyZeroInteractions(inventory, coupons);

        // force and afterDelivery: cancelled and refunded, stock back
        reset(mongo);
        CustomerOrder after = order("CANCELLED", "ref", null);
        after.setDeliveredAt(now);
        stubPlaced(delivered, after);
        service.cancel(ID, null, true, true, now);
        verify(mongo).findOne(q.capture(), eq(CustomerOrder.class));
        assertFalse(q.getValue().toString().contains("deliveredAt"));
        verify(inventory).release("ref");

        // a customer is told plainly
        reset(mongo);
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(delivered);
        try {
            service.cancel(ID, "cust", false, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("has been delivered"));
        }
    }

    @Test
    public void aDeliveredOrderWithReturnsIsNotCancelledAsAWhole() {
        CustomerOrder delivered = order("PLACED", "ref", null);
        delivered.setShipment(new works.weave.socks.orders.entities.Shipment("s1", "cust"));
        delivered.setDeliveredAt(now);
        delivered.setActiveReturns(1);
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(delivered);
        try {
            service.cancel(ID, null, true, true, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("return requests"));
        }
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo, atLeastOnce()).findOne(q.capture(), eq(CustomerOrder.class));
        assertTrue(q.getAllValues().get(0).toString().contains("activeReturns"));
        verifyZeroInteractions(inventory, coupons);
    }

    @Test(expected = IllegalArgumentException.class)
    public void afterDeliveryNeedsForce() {
        service.cancel(ID, null, false, true, now);
    }

    @Test
    public void adminCancelWithoutForceOnlyMatchesUnshippedOrders() {
        stubPlaced(order("PLACED", "ref", null), order("CANCELLED", "ref", null));
        service.cancel(ID, null, now);
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo).findOne(q.capture(), eq(CustomerOrder.class));
        assertTrue(q.getValue().toString().contains("shipmentRequestedAt"));
    }

    @Test
    public void orderChargedWithoutAReferenceIsLeftForAPerson() {
        stubPlaced(order("PLACED", "ref", null), order("CANCELLED", "ref", null));
        service.cancel(ID, "cust", now);
        org.mockito.ArgumentCaptor<Update> u = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), u.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        assertFalse(((com.mongodb.DBObject) u.getValue().getUpdateObject().get("$set")).containsField("refundAfter"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void customersCannotForceACancellation() {
        service.cancel(ID, "cust", true, now);
    }

    @Test
    public void unpaidSettlementGivesStockAndCouponBack() {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(order("CANCELLED", "ref", "SAVE5"));
        service.settlePayment(ID, false, now);
        verify(inventory).release("ref");
        verify(coupons).release("SAVE5", "cust");
    }

    @Test
    public void settlingAnOrderNotOnHoldIsRefused() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(order("PLACED", "ref", null));
        try {
            service.settlePayment(ID, true, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException expected) {
        }
        verifyZeroInteractions(inventory, coupons);
    }

    @Test
    public void refundCanBeRecordedOnce() {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(order("CANCELLED", "ref", null)).thenReturn(null);
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(order("CANCELLED", "ref", null));
        service.markRefunded(ID, now);
        try {
            service.markRefunded(ID, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            assertEquals("This order has no refund outstanding.", e.getMessage());
        }
    }

    @Test
    public void someoneElsesOrderIsNotFound() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null);
        try {
            service.cancel(ID, "intruder", now);
            fail("expected OrderNotFoundException");
        } catch (OrderCancellationService.OrderNotFoundException expected) {
        }
        verifyZeroInteractions(inventory, coupons);
    }

    @Test
    public void cancellingUndoesTheOrdersPoints() {
        CustomerOrder after = order("CANCELLED", "ref", null);
        stubPlaced(order("PLACED", "ref", null), after);
        service.cancel(ID, "cust", now);
        verify(loyalty).undo(eq(after), any(Date.class));
    }
}
