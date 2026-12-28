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

import java.util.Date;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitShipmentDispatcher {
    private final Date now = new Date(1_800_000_000_000L);

    private MongoOperations mongo;
    private ShippingService shipping;
    private ShipmentDispatcher dispatcher;

    @Before
    public void setUp() {
        mongo = mock(MongoOperations.class);
        shipping = mock(ShippingService.class);
        dispatcher = new ShipmentDispatcher(mongo, shipping);
    }

    private static CustomerOrder order(String id) {
        CustomerOrder o = new CustomerOrder(id, "cust-" + id, null, null, null, null, null, new Date(0), 10F);
        o.setStatus(CustomerOrder.STATUS_PLACED);
        return o;
    }

    private void claims(CustomerOrder first, CustomerOrder... rest) {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(first, rest);
    }

    @Test
    public void claimsOnlyPlacedOrdersWhoseWindowHasClosedAndNotYetClaimed() {
        claims(null);
        assertEquals(0, dispatcher.dispatchDue(now));
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(q.capture(), u.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        String query = q.getValue().getQueryObject().toString();
        assertTrue(query, query.contains("\"status\" : \"PLACED\""));
        assertTrue(query, query.contains("shipAfter") && query.contains("$lte"));
        assertTrue(query, query.contains("shipmentRequestedAt") && query.contains("$exists\" : false"));
        com.mongodb.DBObject set = (com.mongodb.DBObject) u.getValue().getUpdateObject().get("$set");
        assertTrue(set.containsField("shipmentRequestedAt"));
        // Flagged unconfirmed by the claim itself, so a dispatch that never finishes still reaches the admin list.
        assertEquals(true, set.get("shipmentUnconfirmed"));
    }

    @Test
    public void shipsEachDueOrderAndRecordsItsShipment() throws Exception {
        java.util.Iterator<CustomerOrder> due = java.util.Arrays.asList(order("a"), order("b")).iterator();
        java.util.List<Update> recorded = new java.util.ArrayList<>();
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenAnswer(i -> {
            Update u = (Update) i.getArguments()[1];
            com.mongodb.DBObject set = (com.mongodb.DBObject) u.getUpdateObject().get("$set");
            if (set.containsField("shipmentRequestedAt")) {
                return due.hasNext() ? due.next() : null; // a claim
            }
            recorded.add(u);
            return order("x");
        });
        when(shipping.ship(anyString())).thenReturn(new Shipment("s1", "x"), new Shipment("s2", "y"));

        assertEquals(2, dispatcher.dispatchDue(now));

        verify(shipping).ship("cust-a");
        verify(shipping).ship("cust-b");
        assertEquals(2, recorded.size());
        assertTrue(((com.mongodb.DBObject) recorded.get(0).getUpdateObject().get("$set")).containsField("shipment"));
        assertTrue(((com.mongodb.DBObject) recorded.get(0).getUpdateObject().get("$unset")).containsField("shipmentUnconfirmed"));
    }

    @Test
    public void unreachableShippingReleasesTheClaimForALaterRetry() throws Exception {
        claims(order("a"), order("b"));
        when(shipping.ship(anyString())).thenThrow(new ShippingService.NotSentException("refused"));

        assertEquals(0, dispatcher.dispatchDue(now));

        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), u.capture(), eq(CustomerOrder.class));
        String update = u.getValue().getUpdateObject().toString();
        assertTrue(update, update.contains("$unset") && update.contains("shipmentRequestedAt") && update.contains("shipmentUnconfirmed"));
        assertTrue(update, update.contains("shipAfter"));
        // Stops the run rather than trying every order against a shipping service that is down.
        verify(shipping, times(1)).ship(anyString());
    }

    @Test
    public void unansweredRequestIsNotSentAgain() throws Exception {
        claims(order("a"), (CustomerOrder) null);
        when(shipping.ship(anyString())).thenReturn(null);

        assertEquals(0, dispatcher.dispatchDue(now));

        // The claim stays, flagged unconfirmed since it was made: the order is neither re-sent nor cancellable by the
        // customer, and is on the administrators' list.
        verify(mongo, never()).updateFirst(any(Query.class), any(Update.class), eq(CustomerOrder.class));
        verify(mongo, times(2)).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class));
    }

    @Test
    public void claimsStillInProgressAreNeitherListedNorSettled() {
        when(mongo.find(any(Query.class), eq(CustomerOrder.class))).thenReturn(java.util.Collections.<CustomerOrder>emptyList());
        dispatcher.unconfirmed(now);
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        verify(mongo).find(q.capture(), eq(CustomerOrder.class));
        com.mongodb.DBObject requestedAt = (com.mongodb.DBObject) q.getValue().getQueryObject().get("shipmentRequestedAt");
        assertEquals(new Date(now.getTime() - ShipmentDispatcher.SETTLE_AFTER_MS), requestedAt.get("$lte"));
    }

    @Test
    public void shippingAnOrderCancelledMeanwhileIsReported() throws Exception {
        CustomerOrder cancelled = order("a");
        cancelled.setStatus(CustomerOrder.STATUS_CANCELLED);
        claims(order("a"), cancelled, null);
        when(shipping.ship(anyString())).thenReturn(new Shipment("s1", "x"));
        assertEquals(1, dispatcher.dispatchDue(now)); // recorded as shipped, and logged for the parcel to be stopped
    }

    private CustomerOrder unconfirmed() {
        CustomerOrder o = order("a");
        o.setShipmentRequestedAt(now);
        o.setShipmentUnconfirmed(true);
        return o;
    }

    @Test
    public void settlingAsSentRecordsTheShipment() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(unconfirmed());
        claims(order("a"));
        dispatcher.settle("a", true, "ship-9", now);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), u.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        Shipment s = (Shipment) ((com.mongodb.DBObject) u.getValue().getUpdateObject().get("$set")).get("shipment");
        assertEquals("ship-9", s.getId());
        assertTrue(((com.mongodb.DBObject) u.getValue().getUpdateObject().get("$unset")).containsField("shipmentUnconfirmed"));
    }

    @Test
    public void settlingAsNotSentQueuesItAgain() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(unconfirmed());
        claims(order("a"));
        dispatcher.settle("a", false, null, now);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), u.capture(), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        com.mongodb.DBObject unset = (com.mongodb.DBObject) u.getValue().getUpdateObject().get("$unset");
        assertTrue(unset.containsField("shipmentRequestedAt") && unset.containsField("shipmentUnconfirmed"));
        assertEquals(now, ((com.mongodb.DBObject) u.getValue().getUpdateObject().get("$set")).get("shipAfter"));
    }

    @Test
    public void settlingAShipmentNotAwaitingConfirmationIsRefused() {
        when(mongo.findOne(any(Query.class), eq(CustomerOrder.class))).thenReturn(null).thenReturn(order("a"));
        try {
            dispatcher.settle("a", true, null, now);
            fail("expected OrderNotCancellableException");
        } catch (OrderCancellationService.OrderNotCancellableException expected) {
        }
    }

    @Test
    public void aRunSendsAtMostOneBatch() throws Exception {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenAnswer(i -> order("x"));
        when(shipping.ship(anyString())).thenReturn(new Shipment("s", "x"));
        assertEquals(ShipmentDispatcher.BATCH, dispatcher.dispatchDue(now));
    }

    private static <T> T argThat(java.util.function.Predicate<T> p) {
        return org.mockito.Matchers.argThat(new org.hamcrest.BaseMatcher<T>() {
            @SuppressWarnings("unchecked")
            @Override
            public boolean matches(Object item) {
                return item != null && p.test((T) item);
            }

            @Override
            public void describeTo(org.hamcrest.Description description) {
            }
        });
    }
}
