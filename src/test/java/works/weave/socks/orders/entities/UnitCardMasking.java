package works.weave.socks.orders.entities;

import org.junit.Test;

import static org.junit.Assert.*;

public class UnitCardMasking {
    @Test
    public void onlyTheLastFourDigitsAreKeptAndNeverTheSecurityCode() {
        Card stored = Card.masked(new Card("c1", "5544154011345918", "08/19", "958"));
        assertEquals("************5918", stored.getLongNum());
        assertEquals("08/19", stored.getExpires());
        assertNull(stored.getCcv());
        assertEquals("c1", stored.getId());
        assertEquals("************5918", Card.mask("************5918")); // already masked: unchanged
        assertEquals("*****1111", Card.mask("4111 1111")); // same length as given, digits but the last 4 hidden
        assertEquals("12", Card.mask("12"));
        assertNull(Card.masked(null));
    }

    @Test
    public void aCardNeverPrintsItsNumberOrSecurityCode() {
        String printed = new Card("c1", "5544154011345918", "08/19", "958").toString();
        org.junit.Assert.assertFalse(printed, printed.contains("5544154011345918") || printed.contains("958"));
        org.junit.Assert.assertTrue(printed, printed.contains("************5918"));
    }

    @Test
    public void theMigrationFindsFormattedNumbersButNotMaskedOnes() {
        java.util.regex.Pattern unmasked = java.util.regex.Pattern.compile("([0-9][^0-9]*){5}");
        org.junit.Assert.assertTrue(unmasked.matcher("4111 1111 1111 1111").find());
        org.junit.Assert.assertTrue(unmasked.matcher("4111-1111-1111-1111").find());
        org.junit.Assert.assertTrue(unmasked.matcher("5544154011345918").find());
        org.junit.Assert.assertFalse(unmasked.matcher("************5918").find());
        org.junit.Assert.assertFalse(unmasked.matcher(Card.mask("4111 1111 1111 1111")).find());
    }
}
