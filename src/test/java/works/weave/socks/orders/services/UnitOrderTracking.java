package works.weave.socks.orders.services;

import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.Shipment;
import works.weave.socks.orders.values.TrackingEvent;

import java.util.Date;
import java.util.stream.Collectors;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitOrderTracking {
    private static final String ID = "5a0000000000000000000001";
    private final Date placed = new Date(1_800_000_000_000L);
    private final Date later = new Date(placed.getTime() + 3_600_000L);
    private final Date muchLater = new Date(placed.getTime() + 86_400_000L);
    private MongoOperations mongo;
    private OrderTrackingService tracking;

    @Before
    public void setUp() {
        mongo = mock(MongoOperations.class);
        tracking = new OrderTrackingService(mongo);
    }

    private CustomerOrder order(String status) {
        CustomerOrder o = new CustomerOrder(ID, "cust", null, null, null, null, null, placed, 25.5F);
        o.setStatus(status);
        return o;
    }

    private static String steps(CustomerOrder o) {
        return o.getTracking().stream().map(TrackingEvent::getStatus).collect(Collectors.joining(">"));
    }

    @Test
    public void aPaidOrderIsConfirmedWhenPlaced() {
        CustomerOrder o = order(CustomerOrder.STATUS_PLACED);
        o.setConfirmedAt(placed);
        assertEquals("CONFIRMED", o.getTrackingStatus());
        assertEquals("PENDING>CONFIRMED", steps(o));
        assertEquals(placed, o.getTracking().get(1).getAt());
    }

    @Test
    public void anOrderOnHoldIsPending() {
        CustomerOrder o = order(CustomerOrder.STATUS_PAYMENT_UNCONFIRMED);
        assertEquals("PENDING", o.getTrackingStatus());
        assertEquals("PENDING", steps(o));
    }

    @Test
    public void shippedOnlyOnceShippingAcceptedIt() {
        CustomerOrder o = order(CustomerOrder.STATUS_PLACED);
        o.setConfirmedAt(placed);
        o.setShipmentRequestedAt(later);
        o.setShipmentUnconfirmed(true); // sent, no answer yet: not shipped as far as the customer is told
        assertEquals("CONFIRMED", o.getTrackingStatus());
        o.setShipmentUnconfirmed(false);
        o.setShipment(new Shipment("s1", "cust"));
        assertEquals("SHIPPED", o.getTrackingStatus());
        assertEquals("PENDING>CONFIRMED>SHIPPED", steps(o));
        assertEquals(later, o.getTracking().get(2).getAt());
        o.setDeliveredAt(muchLater);
        assertEquals("DELIVERED", o.getTrackingStatus());
        assertEquals("PENDING>CONFIRMED>SHIPPED>DELIVERED", steps(o));
        assertEquals(muchLater, o.getTracking().get(3).getAt());
    }

    @Test
    public void cancelledOrdersShowWhatTheyReachedThenCancelled() {
        CustomerOrder paid = order(CustomerOrder.STATUS_CANCELLED);
        paid.setConfirmedAt(placed);
        paid.setCancelledAt(later);
        assertEquals("CANCELLED", paid.getTrackingStatus());
        assertEquals("PENDING>CONFIRMED>CANCELLED", steps(paid));
        assertEquals(later, paid.getTracking().get(2).getAt());

        CustomerOrder neverPaid = order(CustomerOrder.STATUS_CANCELLED); // payment settled as not paid
        neverPaid.setCancelledAt(later);
        neverPaid.setRefundDue(0);
        assertEquals("PENDING>CANCELLED", steps(neverPaid));
    }

    @Test
    public void olderOrdersAreTrackedFromTheirOwnFields() {
        CustomerOrder legacy = order(null); // no status: placed
        legacy.setShipment(new Shipment("s0", "cust")); // shipped as it was placed
        assertEquals("SHIPPED", legacy.getTrackingStatus());
        assertEquals("PENDING>CONFIRMED>SHIPPED", steps(legacy));
        assertEquals(placed, legacy.getTracking().get(2).getAt());

        CustomerOrder refunded = order(CustomerOrder.STATUS_CANCELLED); // paid, then cancelled, before confirmedAt
        refunded.setRefundDue(25.5);
        refunded.setCancelledAt(later);
        assertEquals("PENDING>CONFIRMED>CANCELLED", steps(refunded));
    }

    @Test
    public void deliveringAShippedOrderRecordsTheTimeOnce() {
        CustomerOrder delivered = order(CustomerOrder.STATUS_PLACED);
        delivered.setShipment(new Shipment("s1", "cust"));
        delivered.setDeliveredAt(muchLater);
        ArgumentCaptor<Query> query = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        when(mongo.findAndModify(query.capture(), update.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class)))
                .thenReturn(delivered);
        assertSame(delivered, tracking.markDelivered(ID, muchLater));
        String q = query.getValue().getQueryObject().toString();
        assertTrue(q, q.contains(ID) && q.contains("deliveredAt") && q.contains("shipment") && q.contains("PLACED")
                && q.contains("shipmentUnconfirmed"));
        assertTrue(update.getValue().getUpdateObject().toString().contains("deliveredAt"));
    }

    private String refusal(CustomerOrder current) {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(CustomerOrder.class)))
                .thenReturn(null);
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(current);
        try {
            tracking.markDelivered(ID, muchLater);
            fail("delivered " + current);
            return null;
        } catch (OrderCancellationService.OrderNotCancellableException e) {
            return e.getMessage();
        }
    }

    @Test
    public void onlyShippedOrdersCanBeDelivered() {
        assertEquals("This order has not been shipped yet.", refusal(order(CustomerOrder.STATUS_PLACED)));
        assertEquals("This order has been cancelled, so it cannot be delivered.", refusal(order(CustomerOrder.STATUS_CANCELLED)));
        assertTrue(refusal(order(CustomerOrder.STATUS_PAYMENT_UNCONFIRMED)).contains("payment is still being checked"));
        CustomerOrder unconfirmed = order(CustomerOrder.STATUS_PLACED);
        unconfirmed.setShipmentUnconfirmed(true);
        assertTrue(refusal(unconfirmed).contains("awaiting confirmation"));
        CustomerOrder twice = order(CustomerOrder.STATUS_PLACED);
        twice.setShipment(new Shipment("s1", "cust"));
        twice.setDeliveredAt(later);
        assertEquals("This order was already delivered.", refusal(twice));
    }

    @Test
    public void anOlderCancelledOrderPaidWithPointsWasConfirmed() {
        CustomerOrder points = new CustomerOrder(ID, "cust", null, null, null, null, null, placed, 0F); // nothing to pay
        points.setStatus(CustomerOrder.STATUS_CANCELLED);
        points.setRefundDue(0);
        points.setCancelledAt(later);
        assertEquals("PENDING>CONFIRMED>CANCELLED", steps(points));
    }

    @Test
    public void adminDeliveriesAreRecordedAsSuch() {
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        when(mongo.findAndModify(any(Query.class), update.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class)))
                .thenReturn(order(CustomerOrder.STATUS_PLACED));
        tracking.markDelivered(ID, muchLater);
        assertTrue(update.getValue().getUpdateObject().toString().contains("\"deliveredBy\" : \"admin\""));
    }

    @Test
    public void theSimulatedCarrierDeliversAtShippingTimePlusTransit() {
        long transit = 30 * 60_000L;
        CustomerOrder held = order(CustomerOrder.STATUS_PLACED);
        held.setShipment(new Shipment("s1", "cust"));
        held.setShipmentRequestedAt(later);
        CustomerOrder legacy = new CustomerOrder("5a0000000000000000000002", "cust", null, null, null, null,
                new Shipment("s0", "cust"), placed, 10F); // shipped as placed
        ArgumentCaptor<Query> found = ArgumentCaptor.forClass(Query.class);
        when(mongo.find(found.capture(), eq(CustomerOrder.class))).thenReturn(java.util.Arrays.asList(held, legacy));
        ArgumentCaptor<Update> updates = ArgumentCaptor.forClass(Update.class);
        when(mongo.findAndModify(any(Query.class), updates.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class)))
                .thenReturn(held).thenReturn(legacy);

        assertEquals(2, tracking.deliverArrived(muchLater, transit));
        String q = found.getValue().getQueryObject().toString();
        assertTrue(q, q.contains("shipmentRequestedAt") && q.contains("deliveredAt") && q.contains("PLACED"));
        assertEquals(new Date(later.getTime() + transit), updates.getAllValues().get(0).getUpdateObject().get("$set") == null ? null
                : ((com.mongodb.DBObject) updates.getAllValues().get(0).getUpdateObject().get("$set")).get("deliveredAt"));
        assertEquals(new Date(placed.getTime() + transit),
                ((com.mongodb.DBObject) updates.getAllValues().get(1).getUpdateObject().get("$set")).get("deliveredAt"));
        assertEquals("simulated-carrier",
                ((com.mongodb.DBObject) updates.getAllValues().get(0).getUpdateObject().get("$set")).get("deliveredBy"));
    }

    @Test
    public void theSimulatedCarrierSkipsOrdersCancelledMeanwhile() {
        CustomerOrder o = order(CustomerOrder.STATUS_PLACED);
        o.setShipment(new Shipment("s1", "cust"));
        o.setShipmentRequestedAt(placed);
        when(mongo.find(any(Query.class), eq(CustomerOrder.class))).thenReturn(java.util.Collections.singletonList(o));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(CustomerOrder.class)))
                .thenReturn(null); // no longer in transit
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(order(CustomerOrder.STATUS_CANCELLED));
        assertEquals(0, tracking.deliverArrived(muchLater, 60_000L));
    }

    @Test
    public void theSimulatorIsOffByDefault() {
        OrderTrackingService t = mock(OrderTrackingService.class);
        DeliverySimulator off = new DeliverySimulator(t);
        off.run();
        verifyZeroInteractions(t);
        off.minutes = 30;
        off.run();
        verify(t).deliverArrived(any(Date.class), eq(30 * 60_000L));
    }

    @Test(expected = OrderCancellationService.OrderNotFoundException.class)
    public void anUnknownOrderIsNotFound() {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(CustomerOrder.class)))
                .thenReturn(null);
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null);
        tracking.markDelivered(ID, muchLater);
    }
}
