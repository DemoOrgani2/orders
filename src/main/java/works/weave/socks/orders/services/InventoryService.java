package works.weave.socks.orders.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseStatus;
import works.weave.socks.orders.entities.Item;
import works.weave.socks.orders.entities.PendingStockRelease;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Stock for orders. An order takes its stock (one reservation in the catalogue, all items or none) before the
 * customer is charged, and gives it back if the order is not placed or is cancelled.
 *
 * A release that cannot be confirmed is stored and retried every minute, so stock is never lost to an outage.
 */
@Service
public class InventoryService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    /** Wait before releasing a reservation whose outcome was unknown, so a request still in flight has finished. */
    static final long UNCERTAIN_RELEASE_DELAY_MS = 30_000L;

    private final InventoryClient client;
    private final MongoOperations mongo;

    @Autowired
    public InventoryService(InventoryClient client, MongoOperations mongo) {
        this.client = client;
        this.mongo = mongo;
    }

    /**
     * Reserves the stock for these items.
     *
     * @return the reservation reference, to store with the order and pass to {@link #release}
     * @throws OutOfStockException       with a message for the shopper if anything is short (nothing reserved)
     * @throws InventoryUnavailableException if stock could not be checked; no order should be placed
     */
    public String reserve(List<Item> items) {
        return reserve(items, BASKET_ADVICE);
    }

    /** What a shopper is told to do when stock is short at checkout from the basket. */
    public static final String BASKET_ADVICE = "Please update your basket";

    /**
     * As {@link #reserve(List)}, telling the shopper {@code advice} (e.g. "Please choose a smaller quantity") if
     * stock is short.
     */
    public String reserve(List<Item> items, String advice) {
        Map<String, Integer> totals = new LinkedHashMap<>();
        for (Item item : items) {
            totals.merge(item.getItemId(), item.getQuantity(), Integer::sum);
        }
        List<InventoryClient.StockLine> lines = new ArrayList<>();
        for (Map.Entry<String, Integer> e : totals.entrySet()) {
            lines.add(new InventoryClient.StockLine(e.getKey(), e.getValue()));
        }
        String reference = UUID.randomUUID().toString();
        try {
            client.reserve(reference, lines);
            LOG.info("Reserved stock " + reference + " for " + lines.size() + " item(s)");
            return reference;
        } catch (InventoryClient.OutOfStockException e) {
            throw new OutOfStockException(describe(e.getShortages(), advice));
        } catch (InventoryClient.InventoryUnavailableException e) {
            // The catalogue may have taken the stock even though we got no clear answer: give it back later.
            LOG.warn("Stock reservation " + reference + " failed: " + e.getMessage());
            queueRelease(reference, new Date(System.currentTimeMillis() + UNCERTAIN_RELEASE_DELAY_MS), e.getMessage());
            throw new InventoryUnavailableException(
                    "We could not check stock for your order right now, so it was not placed. Please try again shortly.");
        }
    }

    /**
     * As {@link #reserve(List, String)}, under a reference chosen by the caller (letters, digits, '-' and '_', at
     * most 64). Asking again with the same reference returns the same reservation (catalogue takes the stock once),
     * so a caller that got no answer can safely ask again. Nothing is given back on its own if the answer is
     * unclear: the caller retries, or releases the reference itself.
     */
    public String reserveWithReference(List<Item> items, String advice, String reference) {
        Map<String, Integer> totals = new LinkedHashMap<>();
        for (Item item : items) {
            totals.merge(item.getItemId(), item.getQuantity(), Integer::sum);
        }
        List<InventoryClient.StockLine> lines = new ArrayList<>();
        for (Map.Entry<String, Integer> e : totals.entrySet()) {
            lines.add(new InventoryClient.StockLine(e.getKey(), e.getValue()));
        }
        try {
            client.reserve(reference, lines);
            LOG.info("Reserved stock " + reference + " for " + lines.size() + " item(s)");
            return reference;
        } catch (InventoryClient.OutOfStockException e) {
            throw new OutOfStockException(describe(e.getShortages(), advice));
        } catch (InventoryClient.InventoryUnavailableException e) {
            LOG.warn("Stock reservation " + reference + " failed: " + e.getMessage());
            throw new InventoryUnavailableException("Stock could not be checked right now: " + e.getMessage());
        }
    }

    /** Gives back a reservation. Never throws: if the catalogue cannot be reached now, it is retried later. */
    public void release(String reference) {
        if (reference == null) {
            return;
        }
        try {
            client.release(reference);
            LOG.info("Released stock " + reference);
        } catch (RuntimeException e) {
            LOG.warn("Could not release stock " + reference + " now, will retry: " + e.getMessage());
            queueRelease(reference, new Date(), e.getMessage());
        }
    }

    private void queueRelease(String reference, Date notBefore, String error) {
        try {
            mongo.upsert(Query.query(Criteria.where("_id").is(reference)),
                    new Update().setOnInsert("createdAt", new Date()).set("notBefore", notBefore).set("lastError", error),
                    PendingStockRelease.class);
        } catch (RuntimeException e) {
            LOG.error("STOCK NOT RETURNED: could not record pending release of reservation " + reference
                    + " (release it with POST /stock/reservations/" + reference + "/release on catalogue): " + e);
        }
    }

    /** Most releases retried in one run; the rest wait for the next. */
    static final int RETRY_BATCH = 100;

    /** Releases still failing after this many attempts are reported (and still retried), then every as many again. */
    static final int ALERT_EVERY_ATTEMPTS = 30;

    /**
     * Retries releases that could not be confirmed, oldest first, a batch per run. A run stops at the first failure
     * (catalogue is probably down), so it does not wait out a timeout for every pending release.
     */
    @Scheduled(fixedDelayString = "${inventory.release-retry-ms:60000}", initialDelay = 30_000L)
    public void retryPendingReleases() {
        Query dueNow = Query.query(Criteria.where("notBefore").lte(new Date()));
        dueNow.with(new Sort(Sort.Direction.ASC, "notBefore"));
        dueNow.limit(RETRY_BATCH);
        for (PendingStockRelease pending : mongo.find(dueNow, PendingStockRelease.class)) {
            try {
                client.release(pending.getReference());
                mongo.remove(Query.query(Criteria.where("_id").is(pending.getReference())), PendingStockRelease.class);
                LOG.info("Released stock " + pending.getReference() + " after " + (pending.getAttempts() + 1) + " retries");
            } catch (RuntimeException e) {
                int attempts = pending.getAttempts() + 1;
                mongo.updateFirst(Query.query(Criteria.where("_id").is(pending.getReference())),
                        new Update().inc("attempts", 1).set("lastError", e.getMessage()), PendingStockRelease.class);
                if (attempts % ALERT_EVERY_ATTEMPTS == 0) {
                    LOG.error("STOCK NOT RETURNED: reservation " + pending.getReference() + " still not released after "
                            + attempts + " attempts (" + e.getMessage() + "). Check catalogue; retrying.");
                }
                break;
            }
        }
    }

    /** Shopper-facing description of what is short, e.g. "Holy is out of stock. Only 2 of Classic are left." */
    static String describe(List<InventoryClient.Shortage> shortages) {
        return describe(shortages, BASKET_ADVICE);
    }

    static String describe(List<InventoryClient.Shortage> shortages, String advice) {
        StringBuilder message = new StringBuilder();
        for (InventoryClient.Shortage s : shortages) {
            String name = s.name != null && !s.name.isEmpty() ? s.name : "An item in your basket";
            if (message.length() > 0) {
                message.append(' ');
            }
            if (s.available <= 0) {
                message.append(name).append(" is out of stock.");
            } else {
                message.append("Only ").append(s.available).append(" of ").append(name)
                        .append(s.available == 1 ? " is" : " are").append(" left (you asked for ")
                        .append(s.requested).append(").");
            }
        }
        message.append(' ').append(advice).append(": your order was not placed and you have not been charged.");
        return message.toString();
    }

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    public static class OutOfStockException extends IllegalStateException {
        public OutOfStockException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.SERVICE_UNAVAILABLE)
    public static class InventoryUnavailableException extends IllegalStateException {
        public InventoryUnavailableException(String s) {
            super(s);
        }
    }
}
