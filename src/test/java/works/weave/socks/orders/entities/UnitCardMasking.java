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
}
