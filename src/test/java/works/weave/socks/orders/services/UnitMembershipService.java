package works.weave.socks.orders.services;

import com.mongodb.DBObject;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.Membership;
import works.weave.socks.orders.repositories.CustomerOrderRepository;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyString;
import static org.mockito.Mockito.*;

public class UnitMembershipService {
    private static final String CUSTOMER = "57a98d98e4b00679b4a830af";
    private static final String C = "http://user/customers/" + CUSTOMER;
    private static final String A = "http://user/addresses/1";
    private static final String K = "http://user/cards/1";
    private static final long DAY = 86_400_000L;
    private final Date now = new Date(1_800_000_000_000L);
    private final BigDecimal fee = new BigDecimal("9.99");

    private MongoOperations mongo;
    private CustomerOrderRepository orders;
    private MembershipCharger charger;
    private MembershipService service;

    @Before
    public void setUp() {
        mongo = mock(MongoOperations.class);
        orders = mock(CustomerOrderRepository.class);
        charger = mock(MembershipCharger.class);
        service = new MembershipService(mongo, orders, charger, fee, 12);
    }

    private static BigDecimal d(String s) {
        return new BigDecimal(s);
    }

    private Membership membership(Date expiresAt, boolean autoRenew) {
        Membership m = new Membership();
        m.setId(CUSTOMER);
        m.setExpiresAt(expiresAt);
        m.setAutoRenew(autoRenew);
        m.setSince(new Date(now.getTime() - 30 * DAY));
        m.setCustomerHref(C);
        m.setAddressHref(A);
        m.setCardHref(K);
        return m;
    }

    private void stored(Membership m) {
        when(mongo.findById(CUSTOMER, Membership.class)).thenReturn(m);
    }

    /** The $set part of the last updateFirst call. */
    private DBObject lastSet() {
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo, atLeastOnce()).updateFirst(any(Query.class), update.capture(), eq(Membership.class));
        return (DBObject) update.getValue().getUpdateObject().get("$set");
    }

    private void claimSucceeds(Membership claimed) {
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(Membership.class))).thenReturn(claimed);
    }

    @Test
    public void memberDiscountIsTenPercentRoundedHalfUp() {
        assertEquals(d("10.50"), MembershipService.memberDiscount(d("104.98")));
        assertEquals(d("0.10"), MembershipService.memberDiscount(d("0.99")));
        assertEquals(d("0.05"), MembershipService.memberDiscount(d("0.45")));
        assertEquals(d("0.00"), MembershipService.memberDiscount(d("0.00")));
    }

    @Test
    public void membersShipFree() {
        assertEquals(d("0.00"), MembershipService.shippingFor(true));
        assertEquals(d("4.99"), MembershipService.shippingFor(false));
    }

    @Test
    public void memberOnlyUntilExpiry() {
        assertFalse(service.isMember(CUSTOMER, now));
        stored(membership(new Date(now.getTime() + 1), false));
        assertTrue(service.isMember(CUSTOMER, now));
        stored(membership(now, true));
        assertFalse("expires at that instant", service.isMember(CUSTOMER, now));
        stored(membership(null, true));
        assertFalse("record from before memberships were paid", service.isMember(CUSTOMER, now));
    }

    @Test
    public void malformedIdsAreNeverMembers() {
        assertFalse(service.isMember(null, now));
        assertFalse(service.isMember("../x", now));
        assertFalse(service.isMember("{\"$ne\":null}", now));
        verify(mongo, never()).findById(any(), eq(Membership.class));
    }

    @Test
    public void joiningChargesTheFeeForTwelveMonths() {
        claimSucceeds(new Membership());
        service.join(CUSTOMER, C, A, K, now);
        verify(charger).charge(C, A, K, fee);
        DBObject set = lastSet();
        assertEquals(MembershipService.addMonths(now, 12), set.get("expiresAt"));
        assertEquals(true, set.get("autoRenew"));
        assertEquals(now, set.get("since"));
        assertEquals(K, set.get("cardHref"));
    }

    @Test(expected = MembershipService.MissingPaymentDetailsException.class)
    public void joiningWithoutCardIsRefused() {
        try {
            service.join(CUSTOMER, C, A, null, now);
        } finally {
            verifyZeroInteractions(charger);
        }
    }

    @Test
    public void concurrentJoinIsRefusedWithoutCharging() {
        claimSucceeds(null);
        try {
            service.join(CUSTOMER, C, A, K, now);
            fail("expected PaymentInProgressException");
        } catch (MembershipService.PaymentInProgressException expected) {
        }
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(Membership.class))).thenThrow(new DuplicateKeyException("dup"));
        try {
            service.join(CUSTOMER, C, A, K, now);
            fail("expected PaymentInProgressException");
        } catch (MembershipService.PaymentInProgressException expected) {
        }
        verifyZeroInteractions(charger);
    }

    @Test
    public void declinedJoinReleasesTheClaimAndGrantsNothing() {
        claimSucceeds(new Membership());
        doThrow(new MembershipCharger.PaymentFailedException("declined"))
                .when(charger).charge(anyString(), anyString(), anyString(), any(BigDecimal.class));
        try {
            service.join(CUSTOMER, C, A, K, now);
            fail("expected PaymentFailedException");
        } catch (MembershipCharger.PaymentFailedException expected) {
        }
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), update.capture(), eq(Membership.class));
        DBObject obj = update.getValue().getUpdateObject();
        assertNull("no membership granted", obj.get("$set"));
        assertTrue(((DBObject) obj.get("$unset")).containsField("pendingSince"));
    }

    @Test
    public void rejoiningBeforeExpiryAfterCancellingResumesWithoutCharge() {
        Membership cancelled = membership(new Date(now.getTime() + 10 * DAY), false);
        cancelled.setCancelledAt(new Date(now.getTime() - DAY));
        stored(cancelled);
        service.join(CUSTOMER, C, A, K, now);
        verifyZeroInteractions(charger);
        assertEquals(true, lastSet().get("autoRenew"));
    }

    @Test
    public void joiningWhileRenewingMemberDoesNothing() {
        stored(membership(new Date(now.getTime() + 10 * DAY), true));
        service.join(CUSTOMER, C, A, K, now);
        verifyZeroInteractions(charger);
        verify(mongo, never()).updateFirst(any(Query.class), any(Update.class), eq(Membership.class));
    }

    @Test
    public void cancellingStopsRenewalButKeepsBenefits() {
        Membership m = membership(new Date(now.getTime() + 10 * DAY), true);
        stored(m);
        service.cancel(CUSTOMER, now);
        DBObject set = lastSet();
        assertEquals(false, set.get("autoRenew"));
        assertEquals(now, set.get("cancelledAt"));
        assertFalse("expiry unchanged", set.containsField("expiresAt"));
    }

    @Test
    public void cancellingADueRenewalStopsIt() {
        stored(membership(new Date(now.getTime() - DAY), true));
        service.cancel(CUSTOMER, now);
        assertEquals(false, lastSet().get("autoRenew"));
    }

    @Test
    public void cancelWithoutMembershipDoesNothing() {
        assertNull(service.cancel(CUSTOMER, now));
        verify(mongo, never()).updateFirst(any(Query.class), any(Update.class), eq(Membership.class));
    }

    @Test
    public void expiredRenewingMembershipIsChargedAndExtended() {
        stored(membership(new Date(now.getTime() - DAY), true));
        claimSucceeds(new Membership());
        service.refresh(CUSTOMER, now);
        verify(charger).charge(C, A, K, fee);
        ArgumentCaptor<Update> claim = ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), claim.capture(), any(FindAndModifyOptions.class), eq(Membership.class));
        DBObject claimSet = (DBObject) claim.getValue().getUpdateObject().get("$set");
        assertEquals("claim marks the renewal pending", now, claimSet.get("renewPendingSince"));
        assertFalse("no member prices until paid", claimSet.containsField("expiresAt"));
        ArgumentCaptor<Update> paid = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), paid.capture(), eq(Membership.class));
        DBObject obj = paid.getValue().getUpdateObject();
        assertEquals(MembershipService.addMonths(now, 12), ((DBObject) obj.get("$set")).get("expiresAt"));
        assertEquals(9.99, ((DBObject) obj.get("$inc")).get("totalPaid"));
    }

    @Test
    public void renewalAlreadyClaimedIsNotChargedTwice() {
        stored(membership(new Date(now.getTime() - DAY), true));
        claimSucceeds(null);
        service.refresh(CUSTOMER, now);
        verifyZeroInteractions(charger);
    }

    @Test
    public void renewalInProgressGivesNoMemberPrices() {
        Membership m = membership(new Date(now.getTime() - DAY), true);
        m.setRenewPendingSince(new Date(now.getTime() - 1000));
        stored(m);
        assertFalse(service.isMemberRenewing(CUSTOMER, now));
        verifyZeroInteractions(charger);
    }

    @Test
    public void declinedRenewalEndsMembership() {
        stored(membership(new Date(now.getTime() - DAY), true));
        claimSucceeds(new Membership());
        doThrow(new MembershipCharger.PaymentFailedException("declined"))
                .when(charger).charge(anyString(), anyString(), anyString(), any(BigDecimal.class));
        service.refresh(CUSTOMER, now);
        DBObject set = lastSet();
        assertFalse("expiry not extended", set.containsField("expiresAt"));
        assertEquals(false, set.get("autoRenew"));
        assertEquals(now, set.get("renewalFailedAt"));
    }

    @Test
    public void unknownRenewalOutcomeGrantsPeriodAndStopsCharging() {
        stored(membership(new Date(now.getTime() - DAY), true));
        claimSucceeds(new Membership());
        doThrow(new MembershipCharger.PaymentUncertainException("timeout"))
                .when(charger).charge(anyString(), anyString(), anyString(), any(BigDecimal.class));
        service.refresh(CUSTOMER, now);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), update.capture(), eq(Membership.class));
        DBObject obj = update.getValue().getUpdateObject();
        DBObject set = (DBObject) obj.get("$set");
        assertEquals(MembershipService.addMonths(now, 12), set.get("expiresAt"));
        assertEquals(now, set.get("paymentUncertainAt"));
        assertNull("fee not recorded as paid", obj.get("$inc"));

        Membership flagged = membership(new Date(now.getTime() - DAY), true);
        flagged.setPaymentUncertainAt(now);
        assertFalse("no renewal while a payment is unconfirmed", MembershipService.isRenewalDue(flagged, now));
    }

    @Test
    public void renewalThatNeverFinishedIsFlaggedNotRetried() {
        Membership m = membership(new Date(now.getTime() - DAY), true);
        Date started = new Date(now.getTime() - MembershipService.PENDING_TIMEOUT_MS - 1);
        m.setRenewPendingSince(started);
        stored(m);
        service.refresh(CUSTOMER, now);
        verifyZeroInteractions(charger);
        assertEquals(started, lastSet().get("paymentUncertainAt"));
    }

    @Test
    public void previewTreatsDueRenewalAsMember() {
        stored(membership(new Date(now.getTime() - DAY), true));
        assertTrue(service.isMemberForPreview(CUSTOMER, now));
        assertFalse(service.isMember(CUSTOMER, now));
        stored(membership(new Date(now.getTime() - DAY), false));
        assertFalse("cancelled and expired", service.isMemberForPreview(CUSTOMER, now));
    }

    @Test
    public void joinIsRefusedWhileAPaymentIsUnconfirmed() {
        Membership m = membership(new Date(now.getTime() - DAY), true);
        m.setPaymentUncertainAt(new Date(now.getTime() - DAY));
        stored(m);
        try {
            service.join(CUSTOMER, C, A, K, now);
            fail("expected PaymentInProgressException");
        } catch (MembershipService.PaymentInProgressException expected) {
        }
        verifyZeroInteractions(charger);
    }

    @Test
    public void joinWithUnknownPaymentOutcomeGrantsYearAndFlagsIt() {
        claimSucceeds(new Membership());
        doThrow(new MembershipCharger.PaymentUncertainException("timeout"))
                .when(charger).charge(anyString(), anyString(), anyString(), any(BigDecimal.class));
        service.join(CUSTOMER, C, A, K, now);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), update.capture(), eq(Membership.class));
        DBObject obj = update.getValue().getUpdateObject();
        assertEquals(now, ((DBObject) obj.get("$set")).get("paymentUncertainAt"));
        assertEquals(MembershipService.addMonths(now, 12), ((DBObject) obj.get("$set")).get("expiresAt"));
        assertNull("fee not recorded as paid", obj.get("$inc"));
    }

    @Test
    public void confirmingPaymentRecordsFeeOrEndsPeriod() {
        Membership m = membership(new Date(now.getTime() + DAY), true);
        m.setPaymentUncertainAt(now);
        stored(m);
        service.confirmPayment(CUSTOMER, true, now);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).updateFirst(any(Query.class), update.capture(), eq(Membership.class));
        assertEquals(9.99, ((DBObject) update.getValue().getUpdateObject().get("$inc")).get("totalPaid"));

        reset(mongo);
        stored(m);
        service.confirmPayment(CUSTOMER, false, now);
        DBObject set = lastSet();
        assertEquals(now, set.get("expiresAt"));
        assertEquals(false, set.get("autoRenew"));
    }

    @Test(expected = MembershipService.InvalidRequestException.class)
    public void confirmingWithoutUnconfirmedPaymentIsRefused() {
        stored(membership(new Date(now.getTime() + DAY), true));
        service.confirmPayment(CUSTOMER, true, now);
    }

    @Test
    public void cancelledOrCurrentMembershipsAreNotRenewed() {
        stored(membership(new Date(now.getTime() - DAY), false));
        service.refresh(CUSTOMER, now);
        stored(membership(new Date(now.getTime() + DAY), true));
        service.refresh(CUSTOMER, now);
        verifyZeroInteractions(charger);
        verify(mongo, never()).findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Membership.class));
    }

    @Test
    public void grantGivesComplimentaryMonthsWithoutCharge() {
        service.grant(CUSTOMER, 3, now);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).upsert(any(Query.class), update.capture(), eq(Membership.class));
        DBObject set = (DBObject) update.getValue().getUpdateObject().get("$set");
        assertEquals(MembershipService.addMonths(now, 3), set.get("expiresAt"));
        assertEquals(true, set.get("complimentary"));
        assertEquals(false, set.get("autoRenew"));
        verifyZeroInteractions(charger);
    }

    @Test
    public void grantExtendsCurrentMembership() {
        Date expiry = new Date(now.getTime() + 10 * DAY);
        stored(membership(expiry, true));
        service.grant(CUSTOMER, 1, now);
        ArgumentCaptor<Update> update = ArgumentCaptor.forClass(Update.class);
        verify(mongo).upsert(any(Query.class), update.capture(), eq(Membership.class));
        DBObject set = (DBObject) update.getValue().getUpdateObject().get("$set");
        assertEquals(MembershipService.addMonths(expiry, 1), set.get("expiresAt"));
        assertFalse("paid membership stays paid", set.containsField("complimentary"));
    }

    @Test(expected = MembershipService.InvalidRequestException.class)
    public void grantRejectsSillyMonths() {
        service.grant(CUSTOMER, 0, now);
    }

    @Test
    public void revokeEndsMembershipNow() {
        stored(membership(new Date(now.getTime() + 10 * DAY), true));
        service.revoke(CUSTOMER, now);
        DBObject set = lastSet();
        assertEquals(now, set.get("expiresAt"));
        assertEquals(false, set.get("autoRenew"));
    }

    @Test(expected = MembershipService.InvalidCustomerException.class)
    public void joinRejectsMalformedId() {
        service.join("a/b", C, A, K, now);
    }

    @Test
    public void savingsAddUpMemberOrdersOnly() {
        CustomerOrder memberOrder = new CustomerOrder();
        memberOrder.setMember(true);
        memberOrder.setMemberDiscount(10.5f);
        memberOrder.setShippingWaived(4.99f);
        CustomerOrder memberOrder2 = new CustomerOrder();
        memberOrder2.setMember(true);
        memberOrder2.setMemberDiscount(1.8f);
        memberOrder2.setShippingWaived(4.99f);
        CustomerOrder regularOrder = new CustomerOrder();
        regularOrder.setDiscount(5f);
        when(orders.findByCustomerIdOrderByDateAsc(CUSTOMER)).thenReturn(Arrays.asList(memberOrder, regularOrder, memberOrder2));

        MembershipService.Savings savings = service.savings(CUSTOMER);
        assertEquals(d("22.28"), savings.getTotal());
        assertEquals(2, savings.getMemberOrders());
    }

    @Test
    public void reportCountsMembersAndFees() {
        Membership renewing = membership(new Date(now.getTime() + DAY), true);
        renewing.setTotalPaid(9.99f);
        Membership cancelled = membership(new Date(now.getTime() + DAY), false);
        cancelled.setTotalPaid(19.98f);
        Membership gift = membership(new Date(now.getTime() + DAY), false);
        gift.setComplimentary(true);
        Membership lapsed = membership(new Date(now.getTime() - DAY), false);
        lapsed.setRenewalFailedAt(now);
        lapsed.setTotalPaid(9.99f);
        when(mongo.findAll(Membership.class)).thenReturn(Arrays.asList(renewing, cancelled, gift, lapsed));
        CustomerOrder order = new CustomerOrder();
        order.setMember(true);
        order.setMemberDiscount(3.53f);
        order.setShippingWaived(4.99f);
        when(orders.findAll()).thenReturn(Collections.singletonList(order));

        Map<String, Object> report = service.report(now);
        assertEquals(3, report.get("currentMembers"));
        assertEquals(1, report.get("renewing"));
        assertEquals(1, report.get("cancelledEndingLater"));
        assertEquals(1, report.get("complimentary"));
        assertEquals(1, report.get("ended"));
        assertEquals(1, report.get("endedAfterFailedRenewal"));
        assertEquals(d("39.96"), report.get("feesCollected"));
        assertEquals(d("8.52"), report.get("memberSavings"));
    }
}
