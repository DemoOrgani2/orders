package works.weave.socks.orders.services;

import com.mongodb.WriteResult;
import org.junit.Before;
import org.junit.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import works.weave.socks.orders.entities.WishlistItem;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitWishlistService {
    private final Date now = new Date(1_800_000_000_000L);
    /** In-memory wishlist that refuses a second entry with the same id, as MongoDB does. */
    private final Map<String, WishlistItem> store = new LinkedHashMap<>();
    private WishlistService wishlists;

    @Before
    public void setUp() {
        MongoOperations mongo = mock(MongoOperations.class);
        doAnswer(i -> {
            WishlistItem w = (WishlistItem) i.getArguments()[0];
            if (store.containsKey(w.getId())) {
                throw new DuplicateKeyException(w.getId());
            }
            store.put(w.getId(), w);
            return null;
        }).when(mongo).insert(any(WishlistItem.class));
        when(mongo.exists(any(Query.class), eq(WishlistItem.class))).thenAnswer(i ->
                store.containsKey((String) ((Query) i.getArguments()[0]).getQueryObject().get("_id")));
        when(mongo.count(any(Query.class), eq(WishlistItem.class))).thenAnswer(i -> {
            String c = (String) ((Query) i.getArguments()[0]).getQueryObject().get("customerId");
            return store.values().stream().filter(w -> w.getCustomerId().equals(c)).count();
        });
        when(mongo.find(any(Query.class), eq(WishlistItem.class))).thenAnswer(i -> {
            String c = (String) ((Query) i.getArguments()[0]).getQueryObject().get("customerId");
            List<WishlistItem> out = new ArrayList<>();
            store.values().stream().filter(w -> w.getCustomerId().equals(c)).forEach(out::add);
            return out;
        });
        when(mongo.remove(any(Query.class), eq(WishlistItem.class))).thenAnswer(i -> {
            String id = (String) ((Query) i.getArguments()[0]).getQueryObject().get("_id");
            WriteResult r = mock(WriteResult.class);
            when(r.getN()).thenReturn(store.remove(id) != null ? 1 : 0);
            return r;
        });
        when(mongo.findAndRemove(any(Query.class), eq(WishlistItem.class))).thenAnswer(i ->
                store.remove((String) ((Query) i.getArguments()[0]).getQueryObject().get("_id")));
        this.mongo = mongo;
        wishlists = new WishlistService(mongo) {
            @Override
            protected Boolean customerExists(String customerId) {
                return accounts.get(customerId);
            }

            @Override
            protected boolean userServiceHasCustomers() {
                return userServiceUp;
            }

            @Override
            protected Date notFoundSince(String customerId) {
                return marks.get(customerId);
            }

            @Override
            protected void markNotFound(String customerId, Date at) {
                marks.putIfAbsent(customerId, at);
            }

            @Override
            protected void unmark(String customerId) {
                marks.remove(customerId);
            }

            @Override
            protected List<String> customersWithWishlists(String after, int limit) {
                java.util.TreeSet<String> ids = new java.util.TreeSet<>();
                store.values().forEach(w -> ids.add(w.getCustomerId()));
                List<String> out = new ArrayList<>();
                for (String id : ids) {
                    if ((after == null || id.compareTo(after) > 0) && out.size() < limit) out.add(id);
                }
                return out;
            }
        };
    }

    private MongoOperations mongo;
    private boolean userServiceUp = true;
    private final Map<String, Date> marks = new java.util.HashMap<>();
    /** What the user service would say: true exists, false 404, null could not tell. */
    private final Map<String, Boolean> accounts = new LinkedHashMap<>();

    @Test
    public void aProductIsSavedOnceAndOnlyToItsCustomersList() {
        assertTrue(wishlists.add("alice", "sock-1", 7.99, now));
        assertFalse("saving it again changes nothing", wishlists.add("alice", "sock-1", 7.99, now));
        assertTrue(wishlists.add("bob", "sock-1", 7.99, now));
        assertEquals(1, wishlists.list("alice").size());
        assertEquals(1, wishlists.list("bob").size());
        assertEquals(7.99, wishlists.list("alice").get(0).getPriceWhenAdded(), 0);
    }

    @Test
    public void removingTakesItOffThatCustomersListOnly() {
        wishlists.add("alice", "sock-1", 7.99, now);
        wishlists.add("bob", "sock-1", 7.99, now);
        assertTrue(wishlists.remove("alice", "sock-1"));
        assertFalse("already gone", wishlists.remove("alice", "sock-1"));
        assertTrue(wishlists.list("alice").isEmpty());
        assertEquals(1, wishlists.list("bob").size());
    }

    @Test
    public void aWishlistHoldsAtMostAHundredProducts() {
        for (int i = 0; i < WishlistService.MAX_ITEMS; i++) {
            wishlists.add("alice", "sock-" + i, 1, now);
        }
        try {
            wishlists.add("alice", "one-more", 1, now);
            fail("expected WishlistFullException");
        } catch (WishlistService.WishlistFullException expected) {
        }
        assertFalse("an item already saved is still fine", wishlists.add("alice", "sock-5", 1, now));
    }

    @Test
    public void idsAreChecked() {
        for (String[] bad : new String[][]{{"", "sock"}, {"alice", "a/b"}, {"alice", "x:y"}, {"$where", "sock"}, {null, "sock"}}) {
            try {
                wishlists.add(bad[0], bad[1], 1, now);
                fail("accepted " + bad[0] + " / " + bad[1]);
            } catch (WishlistService.InvalidWishlistException expected) {
            }
        }
    }

    @Test
    public void theLimitIsExactEvenForTheLastPlace() {
        for (int i = 0; i < WishlistService.MAX_ITEMS - 1; i++) {
            wishlists.add("alice", "sock-" + i, 1, now);
        }
        assertTrue(wishlists.add("alice", "last", 1, now));
        try {
            wishlists.add("alice", "over", 1, now);
            fail("expected WishlistFullException");
        } catch (WishlistService.WishlistFullException expected) {
        }
        assertEquals(WishlistService.MAX_ITEMS, wishlists.list("alice").size());
        assertFalse("the refused one was taken out again", store.containsKey("alice:over"));
    }

    @Test
    public void onlyOneRequestCanTakeAProductAndItCanBePutBack() {
        wishlists.add("alice", "sock-1", 7.99, now);
        WishlistItem taken = wishlists.take("alice", "sock-1");
        assertNotNull(taken);
        assertNull("a second, simultaneous move gets nothing", wishlists.take("alice", "sock-1"));
        wishlists.putBack(taken); // the basket refused it
        assertEquals(7.99, wishlists.list("alice").get(0).getPriceWhenAdded(), 0);
        assertEquals(now, wishlists.list("alice").get(0).getAddedAt());
        wishlists.putBack(taken); // twice: still once
        assertEquals(1, wishlists.list("alice").size());
    }

    @Test
    public void wishlistsOfDeletedAccountsAreRemovedButOnlyOnADefiniteNo() {
        wishlists.add("alice", "sock-1", 1, now);
        wishlists.add("gone", "sock-1", 1, now);
        wishlists.add("gone", "sock-2", 1, now);
        wishlists.add("unknown", "sock-1", 1, now);
        accounts.put("alice", true);
        accounts.put("gone", false);     // the user service answered 404
        accounts.put("unknown", null);   // the user service could not be asked
        assertEquals("first run only notes it", 0, wishlists.pruneDeletedCustomers(now));
        verify(mongo, never()).remove(argThatCustomer("gone"), eq(WishlistItem.class));
        assertEquals("too soon", 0, wishlists.pruneDeletedCustomers(new Date(now.getTime() + 3600_000L)));
        assertEquals(1, wishlists.pruneDeletedCustomers(new Date(now.getTime() + WishlistService.CONFIRM_AFTER_MS)));
        verify(mongo).remove(argThatCustomer("gone"), eq(WishlistItem.class));
        verify(mongo, never()).remove(argThatCustomer("alice"), eq(WishlistItem.class));
        verify(mongo, never()).remove(argThatCustomer("unknown"), eq(WishlistItem.class));
    }

    private static Query argThatCustomer(String customerId) {
        return org.mockito.Matchers.argThat(new org.hamcrest.BaseMatcher<Query>() {
            @Override
            public boolean matches(Object q) {
                return q instanceof Query && customerId.equals(((Query) q).getQueryObject().get("customerId"));
            }

            @Override
            public void describeTo(org.hamcrest.Description d) {
                d.appendText("query for customer " + customerId);
            }
        });
    }

    @Test
    public void onlyTheUserServicesNotFoundAnswerCountsAsADeletedAccount() {
        assertTrue(WishlistService.isNotFound(404, ""));
        assertTrue(WishlistService.isNotFound(500, "{\"error\":\"Do: not found\",\"status_code\":500,\"status_text\":\"Internal Server Error\"}"));
        assertTrue(WishlistService.isNotFound(500, "{\"error\": \"not found\"}"));
        assertFalse(WishlistService.isNotFound(500, "{\"error\":\"Invalid Id Hex\"}"));
        assertFalse(WishlistService.isNotFound(500, "{\"error\":\"no reachable servers\"}"));
        assertFalse(WishlistService.isNotFound(500, "{\"error\":\"user not found in cache, retry\"}"));
        assertFalse(WishlistService.isNotFound(503, "{\"error\":\"not found\"}"));
        assertFalse(WishlistService.isNotFound(500, null));
    }

    @Test
    public void anAccountThatComesBackIsForgiven() {
        wishlists.add("bob", "sock-1", 1, now);
        accounts.put("bob", false);
        wishlists.pruneDeletedCustomers(now);
        accounts.put("bob", true); // the user database was being restored
        wishlists.pruneDeletedCustomers(new Date(now.getTime() + 1000));
        accounts.put("bob", false);
        assertEquals(0, wishlists.pruneDeletedCustomers(new Date(now.getTime() + WishlistService.CONFIRM_AFTER_MS + 1000)));
        assertTrue(store.containsKey("bob:sock-1"));
    }

    @Test
    public void anEmptyOrWrongUserDatabaseDeletesNothing() {
        for (int i = 0; i < 10; i++) {
            wishlists.add("c" + i, "sock-1", 1, now);
            accounts.put("c" + i, false);
        }
        assertEquals(-1, wishlists.pruneDeletedCustomers(now));
        assertEquals(-1, wishlists.pruneDeletedCustomers(new Date(now.getTime() + 2 * WishlistService.CONFIRM_AFTER_MS)));
        assertTrue("nothing even marked", marks.isEmpty());
        userServiceUp = false;
        accounts.clear();
        accounts.put("c0", false);
        assertEquals(-1, wishlists.pruneDeletedCustomers(now));
        assertEquals(10, store.size());
    }

    @Test
    public void puttingBackRespectsTheLimit() {
        wishlists.add("alice", "moving", 1, now);
        WishlistItem taken = wishlists.take("alice", "moving");
        for (int i = 0; i < WishlistService.MAX_ITEMS; i++) {
            wishlists.add("alice", "sock-" + i, 1, now); // filled up while the move was in progress
        }
        assertFalse(wishlists.putBack(taken));
        assertEquals(WishlistService.MAX_ITEMS, wishlists.list("alice").size());
    }
}
