package works.weave.socks.orders.services;

import org.junit.Before;
import org.junit.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import works.weave.socks.orders.entities.Coupon;
import works.weave.socks.orders.entities.CouponUsage;
import works.weave.socks.orders.repositories.CouponRepository;
import works.weave.socks.orders.values.AppliedDiscount;
import works.weave.socks.orders.values.DiscountType;

import java.math.BigDecimal;
import java.util.Date;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitCouponService {
    private static final long DAY = 24L * 60 * 60 * 1000;
    private final Date now = new Date(1_800_000_000_000L);

    private CouponRepository repo;
    private MongoOperations mongo;
    private CouponService service;

    @Before
    public void setUp() {
        repo = mock(CouponRepository.class);
        mongo = mock(MongoOperations.class);
        service = new CouponService(repo, mongo);
        when(repo.save(any(Coupon.class))).thenAnswer(inv -> inv.getArguments()[0]);
    }

    private void stub(String code, DiscountType type, float value, float min, Date expires) {
        when(repo.findByCode(code)).thenReturn(new Coupon(code, type, value, min, expires, null));
    }

    private static BigDecimal d(String s) {
        return new BigDecimal(s);
    }

    @Test
    public void percentageDiscountIsRoundedToCents() {
        stub("TEN", DiscountType.PERCENTAGE, 10F, 0F, null);
        AppliedDiscount a = service.apply("ten", d("33.33"), null, now);
        assertEquals("TEN", a.getCode());
        assertEquals(d("3.33"), a.getDiscount());
        assertEquals(d("30.00"), a.getDiscountedSubtotal());
    }

    @Test
    public void fixedDiscountIsTakenOffSubtotal() {
        stub("SAVE5", DiscountType.FIXED, 5F, 20F, null);
        assertEquals(d("5.00"), service.apply(" save5 ", d("24.98"), null, now).getDiscount());
    }

    @Test
    public void fixedDiscountIsCappedAtSubtotal() {
        stub("BIG", DiscountType.FIXED, 50F, 0F, null);
        AppliedDiscount a = service.apply("BIG", d("12.00"), null, now);
        assertEquals(d("12.00"), a.getDiscount());
        assertEquals(d("0.00"), a.getDiscountedSubtotal());
    }

    @Test
    public void percentageCouponStacksOnMemberPrice() {
        // $50.00 items, member price $45.00: 20% of $45.00 is $9.00.
        stub("SOCKS20", DiscountType.PERCENTAGE, 20F, 50F, null);
        AppliedDiscount a = service.apply("SOCKS20", d("50.00"), d("45.00"), null, now);
        assertEquals(d("9.00"), a.getDiscount());
        assertEquals(d("36.00"), a.getDiscountedSubtotal());
    }

    @Test
    public void minimumIsCheckedAgainstItemSubtotalNotMemberPrice() {
        // A member's $45.00 price must not make a $50.00 basket miss a $50 minimum.
        stub("SOCKS20", DiscountType.PERCENTAGE, 20F, 50F, null);
        assertEquals(d("9.00"), service.apply("SOCKS20", d("50.00"), d("45.00"), null, now).getDiscount());
        assertEquals("Coupon SOCKS20 is not valid.",
                messageOf(() -> service.apply("SOCKS20", d("49.99"), d("44.99"), null, now)));
    }

    @Test
    public void fixedCouponIsCappedAtMemberPrice() {
        stub("BIG", DiscountType.FIXED, 50F, 0F, null);
        assertEquals(d("10.80"), service.apply("BIG", d("12.00"), d("10.80"), null, now).getDiscount());
    }

    @Test
    public void minimumOrderValueIsInclusive() {
        stub("SAVE5", DiscountType.FIXED, 5F, 20F, null);
        assertEquals(d("5.00"), service.apply("SAVE5", d("20.00"), null, now).getDiscount());
    }

    @Test(expected = CouponService.InvalidCouponException.class)
    public void belowMinimumOrderValueIsRejected() {
        stub("SAVE5", DiscountType.FIXED, 5F, 20F, null);
        service.apply("SAVE5", d("19.99"), null, now);
    }

    @Test(expected = CouponService.InvalidCouponException.class)
    public void expiredCouponIsRejected() {
        stub("OLD", DiscountType.PERCENTAGE, 10F, 0F, new Date(now.getTime() - 1));
        service.apply("OLD", d("50.00"), null, now);
    }

    @Test
    public void couponIsUsableUntilItsExpiryMoment() {
        stub("EDGE", DiscountType.PERCENTAGE, 10F, 0F, now);
        assertEquals(d("5.00"), service.apply("EDGE", d("50.00"), null, now).getDiscount());
        stub("SOON", DiscountType.PERCENTAGE, 10F, 0F, new Date(now.getTime() + DAY));
        assertEquals(d("5.00"), service.apply("SOON", d("50.00"), null, now).getDiscount());
    }

    @Test(expected = CouponService.InvalidCouponException.class)
    public void unknownCouponIsRejected() {
        service.apply("NOPE", d("50.00"), null, now);
    }

    @Test(expected = CouponService.InvalidCouponException.class)
    public void inactiveCouponIsRejected() {
        Coupon c = new Coupon("OFF", DiscountType.FIXED, 1F, 0F, null, null);
        c.setActive(false);
        when(repo.findByCode("OFF")).thenReturn(c);
        service.apply("OFF", d("50.00"), null, now);
    }

    @Test
    public void createNormalisesCode() {
        Coupon saved = service.create(new Coupon(" spring-25 ", DiscountType.PERCENTAGE, 25F, 0F, null, null));
        assertEquals("SPRING-25", saved.getCode());
    }

    @Test(expected = CouponService.InvalidCouponDefinitionException.class)
    public void createRejectsPercentageOver100() {
        service.create(new Coupon("TOOMUCH", DiscountType.PERCENTAGE, 101F, 0F, null, null));
    }

    @Test(expected = CouponService.InvalidCouponDefinitionException.class)
    public void createRejectsZeroValue() {
        service.create(new Coupon("ZERO", DiscountType.FIXED, 0F, 0F, null, null));
    }

    @Test(expected = CouponService.InvalidCouponDefinitionException.class)
    public void createRejectsNegativeMinimum() {
        service.create(new Coupon("NEG", DiscountType.FIXED, 1F, -1F, null, null));
    }

    @Test(expected = CouponService.DuplicateCouponException.class)
    public void createRejectsDuplicateCode() {
        stub("DUPE", DiscountType.FIXED, 1F, 0F, null);
        service.create(new Coupon("dupe", DiscountType.FIXED, 1F, 0F, null, null));
    }

    @Test
    public void moneyAvoidsFloatArtifacts() {
        assertEquals(d("0.99"), CouponService.money(0.99F));
        assertEquals(d("17.32"), CouponService.money(17.32F));
    }

    @Test
    public void expiredUnknownAndInactiveShareOneMessage() {
        stub("OLD", DiscountType.PERCENTAGE, 10F, 0F, new Date(now.getTime() - 1));
        assertEquals("Coupon OLD is not valid.", messageOf(() -> service.apply("OLD", d("50.00"), null, now)));
        assertEquals("Coupon NOPE is not valid.", messageOf(() -> service.apply("NOPE", d("50.00"), null, now)));
    }

    @Test
    public void fullyRedeemedCouponIsRejected() {
        Coupon c = new Coupon("LTD", DiscountType.FIXED, 1F, 0F, null, null, 2, 0);
        c.setRedemptions(2);
        when(repo.findByCode("LTD")).thenReturn(c);
        assertEquals("Coupon LTD is not valid.", messageOf(() -> service.apply("LTD", d("50.00"), "C1", now)));
    }

    @Test
    public void perCustomerLimitIsChecked() {
        when(repo.findByCode("ONCE")).thenReturn(new Coupon("ONCE", DiscountType.FIXED, 1F, 0F, null, null, 0, 1));
        CouponUsage used = new CouponUsage();
        used.setCount(1);
        when(mongo.findById(CouponUsage.key("ONCE", "C1"), CouponUsage.class)).thenReturn(used);
        assertEquals("You have already used coupon ONCE.", messageOf(() -> service.apply("ONCE", d("50.00"), "C1", now)));
        // another customer, and an anonymous preview, may still use it
        assertEquals(d("1.00"), service.apply("ONCE", d("50.00"), "C2", now).getDiscount());
        assertEquals(d("1.00"), service.apply("ONCE", d("50.00"), null, now).getDiscount());
    }

    @Test
    public void reserveFailsWhenTotalLimitReachedConcurrently() {
        when(repo.findByCode("LTD")).thenReturn(new Coupon("LTD", DiscountType.FIXED, 1F, 0F, null, null, 1, 0));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Coupon.class)))
                .thenReturn(null); // guarded update matched nothing: someone else took the last one
        assertEquals("Coupon LTD is not valid.", messageOf(() -> service.reserve("LTD", "C1")));
    }

    @Test
    public void reserveGivesBackTotalWhenCustomerLimitReached() {
        Coupon c = new Coupon("ONCE", DiscountType.FIXED, 1F, 0F, null, null, 0, 1);
        when(repo.findByCode("ONCE")).thenReturn(c);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(Coupon.class)))
                .thenReturn(c);
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(CouponUsage.class)))
                .thenThrow(new DuplicateKeyException("dup"));
        assertEquals("You have already used coupon ONCE.", messageOf(() -> service.reserve("ONCE", "C1")));
        verify(mongo).updateFirst(any(Query.class), any(Update.class), eq(Coupon.class));
    }

    @Test(expected = CouponService.InvalidCouponDefinitionException.class)
    public void createRejectsNegativeLimits() {
        service.create(new Coupon("NEGLIM", DiscountType.FIXED, 1F, 0F, null, null, -1, 0));
    }

    @Test
    public void createIgnoresClientSuppliedRedemptionCount() {
        Coupon c = new Coupon("FRESH", DiscountType.FIXED, 1F, 0F, null, null, 5, 1);
        c.setRedemptions(99);
        assertEquals(0, service.create(c).getRedemptions());
    }

    private static String messageOf(Runnable r) {
        try {
            r.run();
        } catch (CouponService.InvalidCouponException e) {
            return e.getMessage();
        }
        fail("expected InvalidCouponException");
        return null;
    }

    @Test
    public void fixedCouponAndItsMinimumAreConvertedToTheOrderCurrency() {
        stub("SAVE5", DiscountType.FIXED, 5F, 20F, null);
        java.util.function.UnaryOperator<BigDecimal> toInr = base -> CurrencyService.convert(base, d("83.5"));
        // Minimum $20 is 1670.00 INR: 1669.99 is short, 1670.00 qualifies; $5 off is 417.50 INR.
        try {
            service.apply("SAVE5", d("1669.99"), d("1669.99"), null, now, toInr);
            fail("expected InvalidCouponException");
        } catch (CouponService.InvalidCouponException expected) {
        }
        AppliedDiscount a = service.apply("SAVE5", d("1670.00"), d("1670.00"), null, now, toInr);
        assertEquals(d("417.50"), a.getDiscount());
        assertEquals(d("417.50"), a.getValue());
    }

    @Test
    public void percentageCouponIsTheSameInAnyCurrency() {
        stub("TEN", DiscountType.PERCENTAGE, 10F, 0F, null);
        AppliedDiscount a = service.apply("TEN", d("30.65"), d("30.65"), null, now, base -> CurrencyService.convert(base, d("0.79")));
        assertEquals(d("3.07"), a.getDiscount());
        assertEquals(d("10.00"), a.getValue());
    }

    @Test
    public void couponAmountsAreDefinedInUsd() {
        Coupon euros = new Coupon("EURO5", DiscountType.FIXED, 5F, 0F, null, null);
        euros.setCurrency("EUR");
        try {
            service.create(euros);
            fail("expected InvalidCouponDefinitionException");
        } catch (CouponService.InvalidCouponDefinitionException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("USD"));
        }
        Coupon unspecified = new Coupon("USD5", DiscountType.FIXED, 5F, 0F, null, null);
        unspecified.setCurrency(null);
        assertEquals("USD", service.create(unspecified).getCurrency());
    }
}
