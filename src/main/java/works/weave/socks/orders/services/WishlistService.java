package works.weave.socks.orders.services;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseStatus;
import works.weave.socks.orders.entities.WishlistItem;

import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Customers' wishlists: products saved for later, at most {@link #MAX_ITEMS} per customer. Saving a product already
 * on the list changes nothing (one entry per customer and product, by id). Items are only ever added or removed.
 * The limit is exact: an entry is written first and the list counted after; one that took it over the limit is
 * taken out again (so of two saves racing for the last place, at most one keeps it).
 * Wishlists of customers whose account no longer exists (the user service answers 404) are deleted by a daily job.
 */
@Service
public class WishlistService {
    public static final int MAX_ITEMS = 100;
    private static final Pattern CUSTOMER_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern ITEM_ID = Pattern.compile("^[A-Za-z0-9-]{1,40}$");

    private final MongoOperations mongo;

    @Autowired
    public WishlistService(MongoOperations mongo) {
        this.mongo = mongo;
    }

    public static void check(String customerId, String itemId) {
        if (customerId == null || !CUSTOMER_ID.matcher(customerId).matches()
                || (itemId != null && !ITEM_ID.matcher(itemId).matches())) {
            throw new InvalidWishlistException("Invalid customer or product.");
        }
    }

    /** The customer's wishlist, most recently saved first. */
    public List<WishlistItem> list(String customerId) {
        check(customerId, null);
        Query q = Query.query(Criteria.where("customerId").is(customerId));
        q.with(new Sort(Sort.Direction.DESC, "addedAt")).limit(MAX_ITEMS);
        return mongo.find(q, WishlistItem.class);
    }

    /**
     * Saves a product to the customer's wishlist.
     *
     * @return true if added now, false if it was already there
     * @throws WishlistFullException if the customer already has {@link #MAX_ITEMS} products saved
     */
    public boolean add(String customerId, String itemId, double priceWhenAdded, Date now) {
        check(customerId, itemId);
        if (mongo.exists(Query.query(Criteria.where("_id").is(WishlistItem.key(customerId, itemId))), WishlistItem.class)) {
            return false;
        }
        try {
            mongo.insert(new WishlistItem(customerId, itemId, priceWhenAdded, now));
        } catch (DuplicateKeyException e) {
            return false; // saved at the same moment by another request
        }
        if (mongo.count(Query.query(Criteria.where("customerId").is(customerId)), WishlistItem.class) > MAX_ITEMS) {
            mongo.remove(Query.query(Criteria.where("_id").is(WishlistItem.key(customerId, itemId))), WishlistItem.class);
            throw new WishlistFullException("Your wishlist is full (" + MAX_ITEMS + " products). Remove some to save more.");
        }
        return true;
    }

    /**
     * Takes a product off the wishlist and returns it, or null if it was not there. Atomic: of two requests moving
     * the same product to the basket at once, only one gets it (and adds it to the basket).
     */
    public WishlistItem take(String customerId, String itemId) {
        check(customerId, itemId);
        return mongo.findAndRemove(Query.query(Criteria.where("_id").is(WishlistItem.key(customerId, itemId))), WishlistItem.class);
    }

    /**
     * Puts back a product taken with {@link #take} (the basket refused it), as it was saved, within the limit.
     *
     * @return false if the wishlist filled up meanwhile (then it is not put back)
     */
    public boolean putBack(WishlistItem item) {
        try {
            mongo.insert(item);
        } catch (DuplicateKeyException e) {
            return true; // saved again meanwhile
        }
        if (mongo.count(Query.query(Criteria.where("customerId").is(item.getCustomerId())), WishlistItem.class) > MAX_ITEMS) {
            mongo.remove(Query.query(Criteria.where("_id").is(item.getId())), WishlistItem.class);
            return false;
        }
        return true;
    }

    // ---- Accounts that no longer exist ----

    @Autowired(required = false)
    private works.weave.socks.orders.config.OrdersConfigurationProperties config;

    /** Asks the user service whether a customer exists: true/false, or null if it could not tell (any error). */
    protected Boolean customerExists(String customerId) {
        try {
            org.springframework.http.client.SimpleClientHttpRequestFactory f = new org.springframework.http.client.SimpleClientHttpRequestFactory();
            f.setConnectTimeout(3000);
            f.setReadTimeout(3000);
            new org.springframework.web.client.RestTemplate(f).getForEntity(
                    java.net.URI.create("http://user" + domainSuffix() + "/customers/" + customerId), String.class);
            return true;
        } catch (org.springframework.web.client.HttpStatusCodeException e) {
            return isNotFound(e.getStatusCode().value(), e.getResponseBodyAsString()) ? Boolean.FALSE : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static final Pattern NOT_FOUND_ERROR = Pattern.compile("\\\"error\\\"\\s*:\\s*\\\"(?:[^\\\"]*: )?not found\\\"");

    /**
     * True only for the user service's answer that the customer does not exist: 404, or (as it answers today) 500 with
     * {"error": "...not found"}, MongoDB's not-found error passed through. Any other error is not taken as an answer.
     */
    static boolean isNotFound(int status, String body) {
        return status == 404 || (status == 500 && body != null && NOT_FOUND_ERROR.matcher(body).find());
    }

    @org.springframework.beans.factory.annotation.Value("${domain:}")
    private String domain = "";

    private String domainSuffix() {
        return domain == null || domain.isEmpty() ? "" : "." + domain;
    }

    /** The customers that have a wishlist, a page at a time in id order. */
    protected List<String> customersWithWishlists(String after, int limit) {
        org.springframework.data.mongodb.core.aggregation.Aggregation agg =
                org.springframework.data.mongodb.core.aggregation.Aggregation.newAggregation(
                        org.springframework.data.mongodb.core.aggregation.Aggregation.group("customerId"),
                        org.springframework.data.mongodb.core.aggregation.Aggregation.match(after == null ? new Criteria() : Criteria.where("_id").gt(after)),
                        org.springframework.data.mongodb.core.aggregation.Aggregation.sort(Sort.Direction.ASC, "_id"),
                        org.springframework.data.mongodb.core.aggregation.Aggregation.limit(limit));
        List<String> out = new java.util.ArrayList<>();
        for (com.mongodb.DBObject row : mongo.aggregate(agg, WishlistItem.class, com.mongodb.DBObject.class).getMappedResults()) {
            out.add(String.valueOf(row.get("_id")));
        }
        return out;
    }

    /** A customer is only deleted after "not found" answers this far apart (two runs of the daily job). */
    static final long CONFIRM_AFTER_MS = 20L * 60 * 60 * 1000;

    /** True if the user service lists at least one customer (an empty or wrong user database is not trusted). */
    protected boolean userServiceHasCustomers() {
        try {
            org.springframework.http.client.SimpleClientHttpRequestFactory f = new org.springframework.http.client.SimpleClientHttpRequestFactory();
            f.setConnectTimeout(3000);
            f.setReadTimeout(10000);
            String body = new org.springframework.web.client.RestTemplate(f).getForObject(
                    java.net.URI.create("http://user" + domainSuffix() + "/customers"), String.class);
            return body != null && body.contains("\"id\"");
        } catch (RuntimeException e) {
            return false;
        }
    }

    // When each customer was first answered "not found" (collection wishlistPruneMarks).
    protected Date notFoundSince(String customerId) {
        com.mongodb.DBObject mark = mongo.getCollection("wishlistPruneMarks").findOne(new com.mongodb.BasicDBObject("_id", customerId));
        return mark == null ? null : (Date) mark.get("since");
    }

    protected void markNotFound(String customerId, Date now) {
        mongo.getCollection("wishlistPruneMarks").update(new com.mongodb.BasicDBObject("_id", customerId),
                new com.mongodb.BasicDBObject("$setOnInsert", new com.mongodb.BasicDBObject("since", now)), true, false);
    }

    protected void unmark(String customerId) {
        mongo.getCollection("wishlistPruneMarks").remove(new com.mongodb.BasicDBObject("_id", customerId));
    }

    /**
     * Deletes the wishlists of customers whose account no longer exists. Only on the user service's own answer that
     * the customer does not exist ({@link #isNotFound}), given on two runs at least {@link #CONFIRM_AFTER_MS} apart;
     * never when it cannot be asked or answers anything else. A run is abandoned, deleting and marking nothing, if
     * the user service lists no customers or says "not found" for more than a tenth of them (more than 5): that
     * looks like an empty or wrong user database, not deleted accounts.
     *
     * @return how many customers' wishlists were deleted, or -1 if the run was abandoned
     */
    public int pruneDeletedCustomers(Date now) {
        if (!userServiceHasCustomers()) {
            return -1;
        }
        List<String> notFound = new java.util.ArrayList<>();
        List<String> found = new java.util.ArrayList<>();
        int checked = 0;
        String after = null;
        while (true) {
            List<String> page = customersWithWishlists(after, 500);
            for (String customerId : page) {
                Boolean exists = customerExists(customerId);
                if (exists != null) {
                    checked++;
                    (exists ? found : notFound).add(customerId);
                }
            }
            if (page.size() < 500) {
                break;
            }
            after = page.get(page.size() - 1);
        }
        if (notFound.size() > 5 && notFound.size() * 10 > checked) {
            return -1;
        }
        for (String customerId : found) {
            if (notFoundSince(customerId) != null) {
                unmark(customerId);
            }
        }
        int pruned = 0;
        for (String customerId : notFound) {
            Date since = notFoundSince(customerId);
            if (since == null) {
                markNotFound(customerId, now);
            } else if (now.getTime() - since.getTime() >= CONFIRM_AFTER_MS) {
                mongo.remove(Query.query(Criteria.where("customerId").is(customerId)), WishlistItem.class);
                unmark(customerId);
                pruned++;
            }
        }
        return pruned;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${wishlist.prune-ms:86400000}", initialDelay = 300_000L)
    public void pruneJob() {
        try {
            int n = pruneDeletedCustomers(new Date());
            if (n < 0) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Wishlist clean-up skipped: the user service lists no customers or says too many do not exist");
            } else if (n > 0) {
                org.slf4j.LoggerFactory.getLogger(getClass()).info("Wishlist: deleted the wishlists of " + n + " customers whose account no longer exists");
            }
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(getClass()).error("Wishlist clean-up failed, will retry: " + e);
        }
    }

    /** @return true if it was on the wishlist */
    public boolean remove(String customerId, String itemId) {
        check(customerId, itemId);
        return mongo.remove(Query.query(Criteria.where("_id").is(WishlistItem.key(customerId, itemId))), WishlistItem.class).getN() > 0;
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidWishlistException extends IllegalArgumentException {
        public InvalidWishlistException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.CONFLICT)
    public static class WishlistFullException extends IllegalStateException {
        public WishlistFullException(String s) {
            super(s);
        }
    }
}
