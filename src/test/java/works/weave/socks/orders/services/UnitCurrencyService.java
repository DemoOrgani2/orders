package works.weave.socks.orders.services;

import org.junit.Test;
import works.weave.socks.orders.entities.CustomerOrder;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class UnitCurrencyService {
    private final CurrencyService currencies = new CurrencyService("EUR=0.92,GBP=0.79,INR=83.50");

    /**
     * USD amount, rate, expected amount. The same cases are checked against the shop's page code
     * (front-end/test/currency_test.js): both sides must give the same cents, including exact half-cent ties.
     */
    static final String[][] CASES = {
            {"7.99", "0.92", "7.35"}, {"4.99", "0.92", "4.59"}, {"15.00", "0.79", "11.85"},
            {"12.99", "83.5", "1084.67"}, {"5.00", "83.5", "417.50"}, {"0.01", "0.79", "0.01"},
            {"99.99", "0.925", "92.49"}, {"0.10", "0.85", "0.09"}, {"1.15", "1.5", "1.73"},
            {"0.05", "0.1", "0.01"}, {"0.03", "0.5", "0.02"}, {"20.00", "1", "20.00"}, {"17.15", "83.5", "1432.03"},
    };

    @Test
    public void conversionRoundsHalfUpToCents() {
        for (String[] c : CASES) {
            assertEquals(c[0] + " at " + c[1], new BigDecimal(c[2]), CurrencyService.convert(new BigDecimal(c[0]), new BigDecimal(c[1])));
        }
    }

    @Test
    public void codesAreCheckedAndDefaultToUsd() {
        assertEquals("USD", currencies.code(null));
        assertEquals("USD", currencies.code(" "));
        assertEquals("EUR", currencies.code("eur"));
        assertEquals(new BigDecimal("83.5"), currencies.rate("INR"));
        assertEquals(BigDecimal.ONE, currencies.rate("USD"));
        try {
            currencies.code("JPY");
            fail("expected UnsupportedCurrencyException");
        } catch (CurrencyService.UnsupportedCurrencyException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("USD, EUR, GBP, INR"));
        }
    }

    @Test
    public void ratesAreValidatedAtStartup() {
        for (String bad : new String[]{"EUR", "EUR=0", "EUR=-1", "EUR=abc", "JPY=150", "EUR=0.1234567", "USD=2"}) {
            try {
                new CurrencyService(bad);
                fail("accepted " + bad);
            } catch (IllegalArgumentException expected) {
            }
        }
        // A currency left out is not offered.
        CurrencyService some = new CurrencyService("GBP=0.79");
        try {
            some.code("EUR");
            fail("EUR should not be offered");
        } catch (CurrencyService.UnsupportedCurrencyException expected) {
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void describeListsCurrenciesInDisplayOrderWithExactRates() {
        Map<String, Object> d = new CurrencyService("INR=83.50,EUR=0.920").describe();
        assertEquals("USD", d.get("base"));
        List<Map<String, String>> list = (List<Map<String, String>>) d.get("currencies");
        assertEquals("USD", list.get(0).get("code"));
        assertEquals("1", list.get(0).get("rate"));
        assertEquals("EUR", list.get(1).get("code"));
        assertEquals("0.92", list.get(1).get("rate"));
        assertEquals("INR", list.get(2).get("code"));
        assertEquals("83.5", list.get(2).get("rate"));
    }

    @Test
    public void membershipSavingsAreAddedUpInUsd() {
        CustomerOrder euros = new CustomerOrder("o", "c", null, null, null, null, null, new Date(), 10F);
        euros.setMember(true);
        euros.setMemberDiscount(0.92F);
        euros.setShippingWaived(4.59F);
        euros.setCurrency("EUR");
        euros.setExchangeRate("0.92");
        assertEquals(new BigDecimal("5.99"), MembershipService.savingsInBase(euros)); // 5.51 / 0.92
        CustomerOrder dollars = new CustomerOrder("o", "c", null, null, null, null, null, new Date(), 10F);
        dollars.setMemberDiscount(1F);
        dollars.setShippingWaived(4.99F);
        assertEquals(new BigDecimal("5.99"), MembershipService.savingsInBase(dollars)); // older order: no currency
    }

    @Test
    public void ratesCanBeChangedWithoutARestart() {
        CurrencyService service = new CurrencyService("EUR=0.92,GBP=0.79,INR=83.50");
        Map<String, String> next = new java.util.LinkedHashMap<>();
        next.put("EUR", "0.93");
        next.put("INR", "84");
        next.put("USD", "5"); // ignored: USD is always 1
        service.update(next, false, new Date());
        assertEquals(new BigDecimal("0.93"), service.rate("EUR"));
        assertEquals(BigDecimal.ONE, service.rate("USD"));
        try {
            service.code("GBP"); // left out: no longer offered
            fail("GBP should no longer be offered");
        } catch (CurrencyService.UnsupportedCurrencyException expected) {
        }
        Map<String, String> bad = new java.util.HashMap<>();
        bad.put("EUR", "-1");
        try {
            service.update(bad, false, new Date());
            fail("accepted a negative rate");
        } catch (CurrencyService.UnsupportedCurrencyException e) {
            assertEquals(new BigDecimal("0.93"), service.rate("EUR")); // unchanged
        }
    }

    @Test
    public void storedRatesAreUsedAndKeptInStep() {
        org.springframework.data.mongodb.core.MongoOperations mongo = org.mockito.Mockito.mock(org.springframework.data.mongodb.core.MongoOperations.class);
        org.mockito.Mockito.when(mongo.findById(works.weave.socks.orders.entities.CurrencyRates.ID, works.weave.socks.orders.entities.CurrencyRates.class))
                .thenReturn(new works.weave.socks.orders.entities.CurrencyRates("EUR=0.95", new Date()));
        CurrencyService service = new CurrencyService("EUR=0.92,GBP=0.79", mongo);
        service.init(); // configured rates only seed an empty collection; the stored ones win
        assertEquals(new BigDecimal("0.95"), service.rate("EUR"));
        try {
            service.code("GBP");
            fail("GBP is not in the stored rates");
        } catch (CurrencyService.UnsupportedCurrencyException expected) {
        }
        // Another instance changes them: picked up on reload.
        org.mockito.Mockito.when(mongo.findById(works.weave.socks.orders.entities.CurrencyRates.ID, works.weave.socks.orders.entities.CurrencyRates.class))
                .thenReturn(new works.weave.socks.orders.entities.CurrencyRates("EUR=0.96,INR=84", new Date()));
        service.reload();
        assertEquals(new BigDecimal("0.96"), service.rate("EUR"));
        assertEquals(new BigDecimal("84"), service.rate("INR"));
    }

    @Test
    public void bigRateChangesNeedForceAndDuplicatesAreRefused() {
        CurrencyService service = new CurrencyService("EUR=0.92,GBP=0.79,INR=83.50");
        Map<String, String> typo = new java.util.LinkedHashMap<>();
        typo.put("EUR", "0.92");
        typo.put("GBP", "0.79");
        typo.put("INR", "0.835"); // a hundred times too low
        try {
            service.update(typo, false, new Date());
            fail("accepted a 99% change without force");
        } catch (CurrencyService.UnsupportedCurrencyException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("INR 83.5 -> 0.835"));
            assertEquals(new BigDecimal("83.5"), service.rate("INR"));
        }
        service.update(typo, true, new Date());
        assertEquals(new BigDecimal("0.835"), service.rate("INR"));

        Map<String, String> small = new java.util.LinkedHashMap<>();
        small.put("EUR", "1.10"); // +19.6%: fine
        small.put("GBP", "0.79");
        small.put("INR", "0.835");
        service.update(small, false, new Date());
        assertEquals(new BigDecimal("1.1"), service.rate("EUR"));

        Map<String, String> twice = new java.util.LinkedHashMap<>();
        twice.put("EUR", "1.10");
        twice.put("eur", "0.10");
        try {
            service.update(twice, true, new Date());
            fail("accepted EUR twice");
        } catch (CurrencyService.UnsupportedCurrencyException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("more than once"));
        }
    }
}
