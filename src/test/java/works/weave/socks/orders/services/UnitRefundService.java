package works.weave.socks.orders.services;

import com.mongodb.DBObject;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import works.weave.socks.orders.entities.CustomerOrder;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitRefundService {
    private final Date now = new Date(1_800_000_000_000L);

    private MongoOperations mongo;
    private RefundClient payment;
    private RefundService service;

    @Before
    public void setUp() {
        mongo = mock(MongoOperations.class);
        payment = mock(RefundClient.class);
        service = new RefundService(mongo, payment);
    }

    private CustomerOrder owed(String id) {
        CustomerOrder o = new CustomerOrder(id, "cust", null, null, null, null, null, now, 12.5F);
        o.setStatus(CustomerOrder.STATUS_CANCELLED);
        o.setRefundDue(12.5F);
        o.setRefundAfter(now);
        o.setPaymentReference("pay-" + id);
        return o;
    }

    private Update lastUpdate() {
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        verify(mongo, atLeastOnce()).findAndModify(any(Query.class), u.capture(), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class));
        return u.getValue();
    }

    private static DBObject set(Update u) {
        return (DBObject) u.getUpdateObject().get("$set");
    }

    @Test
    public void refundNamesTheOrdersChargeAndIsRecorded() {
        CustomerOrder done = owed("o1");
        done.setRefundedAt(now);
        when(payment.refund("pay-o1", new BigDecimal("12.50"), "USD")).thenReturn(RefundClient.Outcome.refunded("rf-1"));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(done);

        CustomerOrder result = service.refundNow(owed("o1"), now);

        assertEquals(CustomerOrder.REFUND_ISSUED, result.getRefundState());
        assertEquals(now, set(lastUpdate()).get("refundedAt"));
        assertEquals("rf-1", set(lastUpdate()).get("refundId"));
    }

    @Test
    public void recordingOnlyMatchesARefundStillOwed() {
        when(payment.refund(anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf-1"));
        service.refundNow(owed("o1"), now);
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        verify(mongo).findAndModify(q.capture(), any(Update.class), any(FindAndModifyOptions.class), eq(CustomerOrder.class));
        String query = q.getValue().getQueryObject().toString();
        assertTrue(query, query.contains("refundedAt") && query.contains("refundFailedAt") && query.contains("CANCELLED"));
    }

    @Test
    public void refusedRefundIsHandedToAnAdministrator() {
        when(payment.refund(anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.declined("Refund declined"));
        service.refundNow(owed("o1"), now);
        assertEquals(now, set(lastUpdate()).get("refundFailedAt"));
        assertEquals("Refund declined", set(lastUpdate()).get("refundMessage"));
    }

    @Test
    public void unavailablePaymentServiceMeansTryAgainLater() {
        when(payment.refund(anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.retry("down"));
        service.refundNow(owed("o1"), now);
        assertEquals(new Date(now.getTime() + service.retryMs), set(lastUpdate()).get("refundAfter"));
        assertNull(set(lastUpdate()).get("refundFailedAt"));
    }

    @Test
    public void refundNowNeverThrows() {
        when(payment.refund(anyString(), any(BigDecimal.class), anyString())).thenThrow(new RuntimeException("boom"));
        CustomerOrder order = owed("o1");
        assertSame(order, service.refundNow(order, now));
    }

    @Test
    public void nothingIsSentForAnOrderNotRefundedAutomatically() {
        CustomerOrder legacy = owed("o1");
        legacy.setRefundAfter(null); // cancelled before automatic refunds: paid by hand
        service.refundNow(legacy, now);
        CustomerOrder nothingOwed = owed("o2");
        nothingOwed.setRefundDue(0);
        service.refundNow(nothingOwed, now);
        CustomerOrder noCharge = owed("o3");
        noCharge.setPaymentReference(null); // charged before references existed: payment cannot refund it
        assertEquals(CustomerOrder.REFUND_NEEDS_ATTENTION, noCharge.getRefundState());
        service.refundNow(noCharge, now);
        verifyZeroInteractions(payment);
    }

    @Test
    public void jobPicksOnlyAutomaticRefundsThatAreDue() {
        when(mongo.find(any(Query.class), eq(CustomerOrder.class))).thenReturn(Collections.<CustomerOrder>emptyList());
        service.refundDue(now);
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        verify(mongo).find(q.capture(), eq(CustomerOrder.class));
        String query = q.getValue().getQueryObject().toString();
        assertTrue(query, query.contains("refundAfter") && query.contains("$exists\" : true") && query.contains("$lte"));
        assertTrue(query, query.contains("paymentReference"));
    }

    @Test
    public void jobStopsWhenThePaymentServiceIsDown() {
        when(mongo.find(any(Query.class), eq(CustomerOrder.class))).thenReturn(Arrays.asList(owed("a"), owed("b")));
        when(payment.refund(anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.retry("down"));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(owed("a"));
        assertEquals(0, service.refundDue(now));
        verify(payment, times(1)).refund(anyString(), any(BigDecimal.class), anyString());
    }

    @Test
    public void jobCountsRefundsThatWentThrough() {
        CustomerOrder done = owed("x");
        done.setRefundedAt(now);
        when(mongo.find(any(Query.class), eq(CustomerOrder.class))).thenReturn(Arrays.asList(owed("a"), owed("b")));
        when(payment.refund(anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.refunded("rf"));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(CustomerOrder.class))).thenReturn(done);
        assertEquals(2, service.refundDue(now));
    }

    @Test
    public void refundIsInTheCurrencyTheOrderWasCharged() {
        CustomerOrder euros = owed("o1");
        euros.setCurrency("EUR");
        euros.setExchangeRate("0.92");
        when(payment.refund(anyString(), any(BigDecimal.class), anyString())).thenReturn(RefundClient.Outcome.retry("down"));
        service.refundNow(euros, now);
        verify(payment).refund("pay-o1", new BigDecimal("12.50"), "EUR");
    }
}
