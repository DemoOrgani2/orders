package works.weave.socks.orders.services;

import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseStatus;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.Item;
import works.weave.socks.orders.entities.ReturnRequest;
import works.weave.socks.orders.values.ReturnEvent;
import works.weave.socks.orders.values.ReturnLine;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Returns and replacements of delivered orders.
 * <ol>
 * <li><b>Requested</b> by the customer, for some units of a delivered order's socks, within
 * {@code orders.return-window-days} of delivery. The units are held on the order atomically (returnUnits), so no
 * unit is ever in two requests, and never more than were ordered.</li>
 * <li><b>Approved</b> or <b>rejected</b> by an administrator. The customer can cancel until it is received.
 * Rejected and cancelled requests give their units back.</li>
 * <li><b>Received</b>: the parcel is back. Its socks go back in stock (catalogue) unless they cannot be sold again.
 * <ul>
 * <li>A return is then <b>refunded</b>: what was paid for those units (their share of the order's total after the
 * Premium, coupon and points discounts; shipping is not refunded), through the payment service under its own key,
 * so it is paid once and all of an order's refunds never exceed its charge. Loyalty points spent on the units
 * come back; points they earned are taken back (never below zero).</li>
 * <li>A replacement is <b>replaced</b>: the same socks are sent again as a new order of no charge (stock taken for
 * it; if there is none, an administrator can try again or refund instead), which the dispatcher ships and the
 * customer can track like any other.</li>
 * </ul></li>
 * </ol>
 * Refunds that do not go through now are retried by a job; refused ones go to an administrator (NEEDS_ATTENTION).
 */
@Service
public class ReturnService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    public static final List<String> TYPES = Arrays.asList(ReturnRequest.RETURN, ReturnRequest.REPLACEMENT);
    public static final List<String> REASONS = Arrays.asList("DAMAGED", "WRONG_ITEM", "NOT_AS_DESCRIBED", "DOES_NOT_FIT",
            "CHANGED_MIND", "OTHER");
    static final Pattern SOCK_ID = Pattern.compile("^[A-Za-z0-9-]{1,40}$");
    static final int MAX_COMMENT = 500;
    static final int MAX_LINES = 50;

    private final MongoOperations mongo;
    private final RefundClient payment;
    private final InventoryService inventory;
    private final CatalogueInventoryClient catalogue;
    private final LoyaltyService loyalty;
    private final CouponService coupons;

    @Value("${orders.return-window-days:30}")
    long windowDays = 30;

    /** Return requests a customer may make in {@link #LIMIT_WINDOW_MS} (kept in the database: survives restarts). */
    @Value("${orders.return-requests-per-window:10}")
    int requestLimit = 10;
    static final long LIMIT_WINDOW_MS = 10 * 60_000L;

    /** A step claimed this long ago and not finished was interrupted (orders stopped part way). */
    static final long STALE_MS = 5 * 60_000L;

    /** Reasons that are the shop's mistake: an order returned in full for one of them gets its shipping back too. */
    public static final List<String> SHOP_FAULT = Arrays.asList("DAMAGED", "WRONG_ITEM", "NOT_AS_DESCRIBED");

    static final Pattern TRACKING = Pattern.compile("^[A-Za-z0-9 -]{3,40}$");
    static final Pattern CARRIER = Pattern.compile("^[A-Za-z0-9 .&'-]{1,40}$");

    @Autowired
    public ReturnService(MongoOperations mongo, RefundClient payment, InventoryService inventory,
                         CatalogueInventoryClient catalogue, LoyaltyService loyalty, CouponService coupons) {
        this.mongo = mongo;
        this.payment = payment;
        this.inventory = inventory;
        this.catalogue = catalogue;
        this.loyalty = loyalty;
        this.coupons = coupons;
    }

    // ---- What the customer may return -------------------------------------------------------------------------

    /** Units ordered of each sock, by id (lines of one sock added up). */
    static Map<String, Integer> ordered(CustomerOrder order) {
        Map<String, Integer> units = new LinkedHashMap<>();
        if (order.getItems() != null) {
            for (Item i : order.getItems()) {
                units.merge(i.getItemId(), i.getQuantity(), Integer::sum);
            }
        }
        return units;
    }

    private static int held(CustomerOrder order, String itemId) {
        Integer n = order.getReturnUnits() == null ? null : order.getReturnUnits().get(itemId);
        return n == null ? 0 : n;
    }

    /** Last moment a return can be requested, or null if the order was not delivered. */
    public Date returnableUntil(CustomerOrder order) {
        return order.getDeliveredAt() == null ? null : new Date(order.getDeliveredAt().getTime() + windowDays * 86_400_000L);
    }

    /** Why the order cannot be returned now, or null if it can. */
    String whyNotReturnable(CustomerOrder order, Date now) {
        if (order.isCancelled()) {
            return "This order was cancelled.";
        }
        if (!CustomerOrder.TRACKING_DELIVERED.equals(order.getTrackingStatus())) {
            return "Items can be returned once the order has been delivered.";
        }
        if (now.after(returnableUntil(order))) {
            return "The " + windowDays + "-day return period for this order has ended.";
        }
        return null;
    }

    /** For the order page: whether items can be returned, how many of each, until when, and the requests so far. */
    public Map<String, Object> overview(String orderId, String customerId, Date now) {
        CustomerOrder order = customersOrder(orderId, customerId);
        Map<String, Object> out = new LinkedHashMap<>();
        String why = whyNotReturnable(order, now);
        Map<String, Integer> returnable = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : ordered(order).entrySet()) {
            returnable.put(e.getKey(), Math.max(0, e.getValue() - held(order, e.getKey())));
        }
        boolean any = returnable.values().stream().anyMatch(n -> n > 0);
        out.put("eligible", why == null && any);
        out.put("reason", why != null ? why : any ? null : "All items of this order are already being returned.");
        out.put("returnableUntil", returnableUntil(order));
        out.put("returnable", returnable);
        out.put("types", order.getReplacementFor() != null ? Collections.singletonList(ReturnRequest.REPLACEMENT) : TYPES);
        out.put("returns", forOrder(orderId));
        return out;
    }

    public List<ReturnRequest> forOrder(String orderId) {
        Query q = Query.query(Criteria.where("orderId").is(orderId));
        q.with(new Sort(Sort.Direction.ASC, "createdAt"));
        return mongo.find(q, ReturnRequest.class);
    }

    private CustomerOrder customersOrder(String orderId, String customerId) {
        CustomerOrder order = mongo.findOne(Query.query(Criteria.where("_id").is(orderId).and("customerId").is(customerId)),
                CustomerOrder.class);
        if (order == null) {
            throw new OrderCancellationService.OrderNotFoundException("Order not found.");
        }
        return order;
    }

    // ---- Requests -------------------------------------------------------------------------------------------

    /** A requested line, as the customer sent it. */
    public static class Wanted {
        public String itemId;
        public Integer quantity;

        public Wanted() {
        }

        public Wanted(String itemId, Integer quantity) {
            this.itemId = itemId;
            this.quantity = quantity;
        }
    }

    public ReturnRequest request(String orderId, String customerId, String type, String reason, String comment,
                                 List<Wanted> wanted, Date now) {
        if (type == null || !TYPES.contains(type)) {
            throw new InvalidReturnException("Choose a refund (RETURN) or a replacement (REPLACEMENT).");
        }
        if (reason == null || !REASONS.contains(reason)) {
            throw new InvalidReturnException("Choose a reason for the return.");
        }
        String note = comment == null ? null : comment.trim();
        if (note != null && note.length() > MAX_COMMENT) {
            throw new InvalidReturnException("Please keep the comment under " + MAX_COMMENT + " characters.");
        }
        if ("OTHER".equals(reason) && (note == null || note.isEmpty())) {
            throw new InvalidReturnException("Please tell us why you are returning the items.");
        }
        if (wanted == null || wanted.isEmpty() || wanted.size() > MAX_LINES) {
            throw new InvalidReturnException("Choose at least one item to return.");
        }
        Map<String, Integer> units = new LinkedHashMap<>();
        for (Wanted w : wanted) {
            if (w == null || w.itemId == null || !SOCK_ID.matcher(w.itemId).matches() || w.quantity == null
                    || w.quantity < 0 || w.quantity > 1000) {
                throw new InvalidReturnException("Invalid item or quantity.");
            }
            if (w.quantity > 0) {
                units.merge(w.itemId, w.quantity, Integer::sum);
            }
        }
        if (units.isEmpty()) {
            throw new InvalidReturnException("Choose at least one item to return.");
        }
        CustomerOrder order = customersOrder(orderId, customerId);
        String why = whyNotReturnable(order, now);
        if (why != null) {
            throw new OrderCancellationService.OrderNotCancellableException(why);
        }
        long recent = mongo.count(Query.query(Criteria.where("customerId").is(customerId)
                .and("createdAt").gte(new Date(now.getTime() - LIMIT_WINDOW_MS))), ReturnRequest.class);
        if (recent >= requestLimit) {
            throw new TooManyReturnsException();
        }
        if (order.getReplacementFor() != null && !ReturnRequest.REPLACEMENT.equals(type)) {
            throw new OrderCancellationService.OrderNotCancellableException(
                    "This order was itself a free replacement, so it can be replaced but not refunded.");
        }
        Map<String, Integer> ordered = ordered(order);
        Map<String, Double> unitPrice = new LinkedHashMap<>();
        for (Item i : order.getItems()) {
            unitPrice.putIfAbsent(i.getItemId(), i.getUnitPrice());
        }
        List<Criteria> room = new ArrayList<>();
        Update hold = new Update();
        for (Map.Entry<String, Integer> e : units.entrySet()) {
            Integer of = ordered.get(e.getKey());
            if (of == null) {
                throw new InvalidReturnException("That item is not in this order.");
            }
            int left = of - held(order, e.getKey());
            if (e.getValue() > left) {
                throw new OrderCancellationService.OrderNotCancellableException(left <= 0
                        ? "Those items are already being returned."
                        : "You can return at most " + left + " of that item.");
            }
            String field = "returnUnits." + e.getKey(); // a sock id (checked above): safe as a field name
            room.add(new Criteria().orOperator(Criteria.where(field).exists(false), Criteria.where(field).lte(of - e.getValue())));
            hold.inc(field, e.getValue());
        }
        // Hold the units atomically: if anything else took them meanwhile, nothing is held.
        room.add(Criteria.where("_id").is(orderId));
        room.add(Criteria.where("customerId").is(customerId));
        room.add(Criteria.where("deliveredAt").exists(true));
        room.add(Criteria.where("status").ne(CustomerOrder.STATUS_CANCELLED));
        hold.inc("activeReturns", 1).set("returnsUpdatedAt", now).set("returnStatus", ReturnRequest.REQUESTED);
        CustomerOrder heldOrder = mongo.findAndModify(Query.query(new Criteria().andOperator(room.toArray(new Criteria[0]))),
                hold, FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
        if (heldOrder == null) {
            throw new OrderCancellationService.OrderNotCancellableException(
                    "Some of these items are already being returned. Please refresh the page and try again.");
        }
        ReturnRequest r = new ReturnRequest();
        r.setId(new ObjectId().toHexString());
        r.setOrderId(orderId);
        r.setCustomerId(customerId);
        r.setType(type);
        r.setReason(reason);
        r.setComment(note == null || note.isEmpty() ? null : note);
        List<ReturnLine> lines = new ArrayList<>();
        for (Map.Entry<String, Integer> e : units.entrySet()) {
            lines.add(new ReturnLine(e.getKey(), e.getValue(), unitPrice.get(e.getKey())));
        }
        r.setItems(lines);
        r.setStatus(ReturnRequest.REQUESTED);
        r.setEvents(new ArrayList<>(Collections.singletonList(new ReturnEvent(ReturnRequest.REQUESTED, now))));
        r.setCreatedAt(now);
        r.setUpdatedAt(now);
        r.setCurrency(order.getCurrency());
        r.setEstimatedRefund(ReturnRequest.RETURN.equals(type) ? price(heldOrder, lines, false).cash.doubleValue() : 0);
        try {
            mongo.insert(r);
        } catch (RuntimeException e) {
            release(orderId, lines, now, null);
            throw e;
        }
        LOG.info("Return " + r.getId() + " (" + type + ") requested for order " + orderId + ": " + units);
        return r;
    }

    /** The customer withdraws a request not yet received. */
    public ReturnRequest cancel(String returnId, String customerId, Date now) {
        return close(returnId, customerId, ReturnRequest.CANCELLED, null, now,
                Arrays.asList(ReturnRequest.REQUESTED, ReturnRequest.APPROVED));
    }

    /**
     * The customer has sent the parcel back (after approval), optionally saying with whom and its tracking number,
     * so the returns desk can follow it.
     */
    public ReturnRequest sentBack(String returnId, String customerId, String carrier, String trackingNumber, Date now) {
        String c = carrier == null ? null : carrier.trim();
        String t = trackingNumber == null ? null : trackingNumber.trim();
        if (c != null && !c.isEmpty() && !CARRIER.matcher(c).matches()) {
            throw new InvalidReturnException("Please give the carrier's name (letters and digits, at most 40).");
        }
        if (t != null && !t.isEmpty() && !TRACKING.matcher(t).matches()) {
            throw new InvalidReturnException("Please give the tracking number as printed (3 to 40 letters and digits).");
        }
        Update u = new Update().set("sentBackAt", now);
        if (c != null && !c.isEmpty()) {
            u.set("returnCarrier", c);
        }
        if (t != null && !t.isEmpty()) {
            u.set("returnTrackingNumber", t);
        }
        u.set("status", ReturnRequest.SENT_BACK).set("updatedAt", now).push("events", new ReturnEvent(ReturnRequest.SENT_BACK, now));
        ReturnRequest r = mongo.findAndModify(Query.query(Criteria.where("_id").is(returnId).and("customerId").is(customerId)
                        .and("status").is(ReturnRequest.APPROVED)), u, FindAndModifyOptions.options().returnNew(true),
                ReturnRequest.class);
        if (r == null) {
            ReturnRequest current = mongo.findOne(Query.query(Criteria.where("_id").is(returnId).and("customerId").is(customerId)),
                    ReturnRequest.class);
            if (current == null) {
                throw new OrderCancellationService.OrderNotFoundException("Return request not found.");
            }
            throw new OrderCancellationService.OrderNotCancellableException(ReturnRequest.REQUESTED.equals(current.getStatus())
                    ? "Please wait until your return is approved before sending the items."
                    : "This return is " + current.getStatus().toLowerCase().replace('_', ' ') + ".");
        }
        touchOrder(r.getOrderId(), ReturnRequest.SENT_BACK, now);
        LOG.info("Return " + returnId + " sent back by the customer" + (t == null || t.isEmpty() ? "" : " (" + t + ")"));
        return r;
    }

    public ReturnRequest approve(String returnId, Date now) {
        ReturnRequest r = move(returnId, Collections.singletonList(ReturnRequest.REQUESTED), ReturnRequest.APPROVED,
                new Update(), now);
        touchOrder(r.getOrderId(), ReturnRequest.APPROVED, now);
        return r;
    }

    public ReturnRequest reject(String returnId, String reason, Date now) {
        String why = reason == null ? null : reason.trim();
        if (why != null && why.length() > MAX_COMMENT) {
            throw new InvalidReturnException("Please keep the reason under " + MAX_COMMENT + " characters.");
        }
        return close(returnId, null, ReturnRequest.REJECTED, why == null || why.isEmpty() ? null : why, now,
                Arrays.asList(ReturnRequest.REQUESTED, ReturnRequest.APPROVED, ReturnRequest.SENT_BACK));
    }

    private ReturnRequest close(String returnId, String customerId, String to, String rejectReason, Date now,
                                List<String> from) {
        Criteria c = Criteria.where("_id").is(returnId).and("status").in(from);
        if (customerId != null) {
            c = c.and("customerId").is(customerId);
        }
        Update u = new Update().set("status", to).set("updatedAt", now).push("events", new ReturnEvent(to, now));
        if (rejectReason != null) {
            u.set("rejectReason", rejectReason);
        }
        ReturnRequest r = mongo.findAndModify(Query.query(c), u, FindAndModifyOptions.options().returnNew(true),
                ReturnRequest.class);
        if (r == null) {
            throw notMovable(returnId, customerId, to);
        }
        release(r.getOrderId(), r.getItems(), now, to);
        LOG.info("Return " + returnId + " " + to.toLowerCase());
        return r;
    }

    /** Gives a closed request's units back to the order. */
    private void release(String orderId, List<ReturnLine> lines, Date now, String status) {
        Update u = new Update().inc("activeReturns", -1).set("returnsUpdatedAt", now);
        for (ReturnLine l : lines) {
            u.inc("returnUnits." + l.getItemId(), -l.getQuantity());
        }
        if (status != null) {
            u.set("returnStatus", status);
        }
        mongo.updateFirst(Query.query(Criteria.where("_id").is(orderId)), u, CustomerOrder.class);
    }

    private void touchOrder(String orderId, String status, Date now) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(orderId)),
                new Update().set("returnStatus", status).set("returnsUpdatedAt", now), CustomerOrder.class);
    }

    private ReturnRequest move(String returnId, List<String> from, String to, Update extra, Date now) {
        extra.set("status", to).set("updatedAt", now).push("events", new ReturnEvent(to, now));
        ReturnRequest r = mongo.findAndModify(Query.query(Criteria.where("_id").is(returnId).and("status").in(from)),
                extra, FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (r == null) {
            throw notMovable(returnId, null, to);
        }
        return r;
    }

    private RuntimeException notMovable(String returnId, String customerId, String to) {
        Criteria c = Criteria.where("_id").is(returnId);
        if (customerId != null) {
            c = c.and("customerId").is(customerId);
        }
        ReturnRequest r = mongo.findOne(Query.query(c), ReturnRequest.class);
        if (r == null) {
            return new OrderCancellationService.OrderNotFoundException("Return request not found.");
        }
        if (ReturnRequest.CANCELLED.equals(to) && !r.isActive()) {
            return new OrderCancellationService.OrderNotCancellableException("This return request is already closed.");
        }
        if (ReturnRequest.CANCELLED.equals(to) && ReturnRequest.SENT_BACK.equals(r.getStatus())) {
            return new OrderCancellationService.OrderNotCancellableException(
                    "You have already sent these items back, so the request can no longer be cancelled. Please contact us.");
        }
        if (ReturnRequest.CANCELLED.equals(to)) {
            return new OrderCancellationService.OrderNotCancellableException(
                    "We have already received these items, so the request can no longer be cancelled.");
        }
        return new OrderCancellationService.OrderNotCancellableException(
                "This return request is " + r.getStatus().toLowerCase() + ", so it cannot be " + to.toLowerCase() + ".");
    }

    // ---- Received: stock, refund or replacement -------------------------------------------------------------

    /**
     * The parcel is back. {@code restock}: its socks can be sold again (put back in stock); false if damaged.
     */
    public ReturnRequest receive(String returnId, boolean restock, Date now) {
        return receive(returnId, restock, null, now);
    }

    /**
     * As {@link #receive(String, boolean, Date)}; {@code shopFault}: the desk confirms (true) that the items came back
     * for the shop's mistake; false or null: not.
     */
    public ReturnRequest receive(String returnId, boolean restock, Boolean shopFault, Date now) {
        // Only the desk says it was our mistake; without its word, it was not (the customer's reason is not enough).
        boolean fault = Boolean.TRUE.equals(shopFault);
        ReturnRequest r = move(returnId, Arrays.asList(ReturnRequest.APPROVED, ReturnRequest.SENT_BACK), ReturnRequest.RECEIVED,
                new Update().set("restock", restock).set("shopFault", fault), now);
        touchOrder(r.getOrderId(), ReturnRequest.RECEIVED, now);
        return process(r, now);
    }

    /** Next steps of a received request; safe to call again (each step is done once). */
    ReturnRequest process(ReturnRequest r, Date now) {
        if (r.getRestockState() == null) {
            r = restock(r, now);
        }
        if (ReturnRequest.RETURN.equals(r.getType())) {
            if (!r.isPriced()) {
                r = settlePricing(r, now);
            }
            if (ReturnRequest.REFUND_PENDING.equals(r.getPointsState())) {
                r = applyPoints(r, now);
            }
            if (!r.isPriced() || ReturnRequest.REFUND_PENDING.equals(r.getPointsState())
                    || ReturnRequest.REFUND_NEEDS_ATTENTION.equals(r.getPointsState())) {
                return r; // the refund waits until its points are settled (or for the next run)
            }
            return refund(r, now);
        }
        return replace(r, now);
    }

    /** Puts received socks back in stock (or notes that they were not resellable). */
    ReturnRequest restock(ReturnRequest r, Date now) {
        // Claimed first, so two runs (the job and a request) never both add the stock.
        ReturnRequest claimed = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId()).and("restockState").exists(false)),
                new Update().set("restockState", "IN_PROGRESS").set("updatedAt", now), FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (claimed == null) {
            return mongo.findById(r.getId(), ReturnRequest.class);
        }
        r = claimed;
        String state;
        String message = null;
        if (!Boolean.TRUE.equals(r.getRestock())) {
            state = "SKIPPED";
        } else {
            state = "DONE";
            for (ReturnLine l : r.getItems()) {
                if (r.getRestockedItems() != null && r.getRestockedItems().contains(l.getItemId())) {
                    continue; // put back by an earlier attempt
                }
                try {
                    ResponseEntity<String> res = catalogue.admin(HttpMethod.POST, "/stock/" + l.getItemId() + "/adjust",
                            Collections.singletonMap("delta", l.getQuantity()));
                    if (!res.getStatusCode().is2xxSuccessful()) {
                        state = "FAILED";
                        message = "Catalogue answered " + res.getStatusCode() + " for " + l.getItemId();
                        break;
                    }
                    // Recorded at once, so a retry never adds this sock again.
                    mongo.updateFirst(Query.query(Criteria.where("_id").is(r.getId())),
                            new Update().addToSet("restockedItems", l.getItemId()), ReturnRequest.class);
                } catch (RuntimeException e) {
                    // Possibly applied (no answer): not retried automatically, so stock is never added twice.
                    state = "FAILED";
                    message = "Catalogue not reachable for " + l.getItemId() + ": " + e.getMessage();
                    break;
                }
            }
        }
        if ("FAILED".equals(state)) {
            LOG.error("RESTOCK FAILED for return " + r.getId() + ": " + message + ". Check catalogue stock, then adjust "
                    + "it by hand (POST /stock/{id}/adjust) or retry the rest (POST /returns/" + r.getId() + "/restock).");
        }
        Update u = new Update().set("restockState", state).set("updatedAt", now);
        if (message != null) {
            u.set("restockMessage", message);
        }
        ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId()).and("restockState").is("IN_PROGRESS")),
                u, FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        return after != null ? after : mongo.findById(r.getId(), ReturnRequest.class);
    }

    /** Administrator: tries again the restock of a return whose restock failed (after checking catalogue). */
    public ReturnRequest retryRestock(String returnId, boolean done, Date now) {
        // FAILED, or IN_PROGRESS for longer than any restock takes (interrupted): both may have been partly applied,
        // so the desk checks catalogue stock first, then retries or (done) records it as fixed by hand.
        Criteria stuck = new Criteria().orOperator(Criteria.where("restockState").is("FAILED"),
                new Criteria().andOperator(Criteria.where("restockState").is("IN_PROGRESS"),
                        Criteria.where("updatedAt").lte(new Date(now.getTime() - STALE_MS))));
        Query q = Query.query(new Criteria().andOperator(Criteria.where("_id").is(returnId), stuck));
        ReturnRequest r = mongo.findAndModify(q, done ? new Update().set("restockState", "DONE").unset("restockMessage").set("updatedAt", now)
                        : new Update().unset("restockState"), FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (r == null) {
            if (mongo.findById(returnId, ReturnRequest.class) == null) {
                throw new OrderCancellationService.OrderNotFoundException("Return request not found.");
            }
            throw new OrderCancellationService.OrderNotCancellableException("This return's restock did not fail (or is still in progress).");
        }
        return done ? r : restock(r, now);
    }

    /** The money, spent points and earned points a set of returned units account for. */
    static class Pricing {
        BigDecimal cash = BigDecimal.ZERO.setScale(2);
        int pointsSpent;
        int pointsEarned;
        BigDecimal memberDiscount = BigDecimal.ZERO.setScale(2);
    }

    /** True if every unit of the order has been counted as refunded. */
    static boolean allRefunded(CustomerOrder order) {
        Map<String, Integer> ordered = ordered(order);
        for (Map.Entry<String, Integer> e : ordered.entrySet()) {
            Integer n = order.getRefundedUnits() == null ? null : order.getRefundedUnits().get(e.getKey());
            if (n == null || n < e.getValue()) {
                return false;
            }
        }
        return !ordered.isEmpty();
    }

    /**
     * Prices units of {@code order}. With {@code counted}, the order's refundedUnits already include these units
     * (each line's share is worked out from the units refunded before them); otherwise (an estimate) they would be
     * the next ones.
     */
    static Pricing price(CustomerOrder order, List<ReturnLine> lines, boolean counted) {
        Map<String, Integer> ordered = ordered(order);
        List<String> ids = new ArrayList<>(ordered.keySet());
        long[] weights = new long[ids.size()];
        Map<String, Long> lineCents = new LinkedHashMap<>();
        for (Item i : order.getItems()) {
            lineCents.merge(i.getItemId(), i.getQuantity() * Math.round(i.getUnitPrice() * 100), Long::sum);
        }
        for (int i = 0; i < ids.size(); i++) {
            weights[i] = lineCents.get(ids.get(i));
        }
        long paidForItems = Math.max(0, Math.round(order.getTotal() * 100) - Math.round(order.getShipping() * 100));
        long[] cash = allocate(paidForItems, weights);
        long[] spent = allocate(order.getPointsRedeemed(), weights);
        long[] earned = allocate(order.getPointsEarned(), weights);
        long[] member = allocate(Math.round(order.getMemberDiscount() * 100), weights);
        Pricing p = new Pricing();
        long cents = 0;
        long memberCents = 0;
        for (ReturnLine l : lines) {
            int i = ids.indexOf(l.getItemId());
            if (i < 0) {
                continue;
            }
            int of = ordered.get(l.getItemId());
            Integer refunded = order.getRefundedUnits() == null ? null : order.getRefundedUnits().get(l.getItemId());
            int before = (refunded == null ? 0 : refunded) - (counted ? l.getQuantity() : 0);
            cents += share(cash[i], of, before, l.getQuantity());
            p.pointsSpent += share(spent[i], of, before, l.getQuantity());
            p.pointsEarned += share(earned[i], of, before, l.getQuantity());
            memberCents += share(member[i], of, before, l.getQuantity());
        }
        p.cash = BigDecimal.valueOf(cents, 2);
        p.memberDiscount = BigDecimal.valueOf(memberCents, 2);
        return p;
    }

    /**
     * {@code k} of a line's {@code of} units, after {@code before} were already refunded, out of the line's
     * {@code total}: each unit gets the same whole share and the last unit the remainder, so a line refunded in any
     * number of parts adds up to exactly its total, never more.
     */
    static long share(long total, int of, int before, int k) {
        if (of <= 0 || k <= 0 || before < 0 || before + k > of) {
            return 0;
        }
        long unit = total / of;
        return k * unit + (before + k == of ? total - of * unit : 0);
    }

    /** Splits {@code total} in proportion to {@code weights} (largest remainder), adding up exactly to it. */
    static long[] allocate(long total, long[] weights) {
        long sum = 0;
        for (long w : weights) {
            sum += Math.max(0, w);
        }
        long[] out = new long[weights.length];
        if (sum <= 0 || total <= 0) {
            return out;
        }
        long given = 0;
        double[] rest = new double[weights.length];
        for (int i = 0; i < weights.length; i++) {
            double exact = (double) total * Math.max(0, weights[i]) / sum;
            out[i] = (long) Math.floor(exact);
            rest[i] = exact - out[i];
            given += out[i];
        }
        while (given < total) {
            int best = 0;
            for (int i = 1; i < rest.length; i++) {
                if (rest[i] > rest[best]) {
                    best = i;
                }
            }
            out[best]++;
            rest[best] = -1;
            given++;
        }
        return out;
    }

    /**
     * Works out what a received return accounts for (the refund, the loyalty points given back and taken back, and
     * for a whole order back its shipping and coupon) and counts its units as refunded on the order, once.
     * <ol>
     * <li>The step is claimed on the request, so two runs (the job and a desk action) never price it together.</li>
     * <li>The amounts are worked out from the order as it stands and stored on the request first.</li>
     * <li>Then the units are counted on the order in one atomic update, together with the shipping and coupon
     * claims, on the condition that nothing was counted meanwhile; otherwise it starts again.</li>
     * </ol>
     * A run that stops part way is taken over after {@link #STALE_MS}: if it had counted the units, its stored
     * amounts are the ones counted.
     */
    ReturnRequest settlePricing(ReturnRequest r, Date now) {
        ReturnRequest claimed = mongo.findAndModify(Query.query(new Criteria().andOperator(Criteria.where("_id").is(r.getId()),
                Criteria.where("priced").ne(true), new Criteria().orOperator(Criteria.where("pricingState").exists(false),
                        new Criteria().andOperator(Criteria.where("pricingState").is("IN_PROGRESS"),
                                Criteria.where("pricingAt").lte(new Date(now.getTime() - STALE_MS)))))),
                new Update().set("pricingState", "IN_PROGRESS").set("pricingAt", now),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (claimed == null) {
            return mongo.findById(r.getId(), ReturnRequest.class); // priced, or being priced by another run
        }
        r = claimed;
        for (int attempt = 0; attempt < 5; attempt++) {
            CustomerOrder order = mongo.findById(r.getOrderId(), CustomerOrder.class);
            if (order == null) {
                break;
            }
            if (order.getPricedReturns() != null && order.getPricedReturns().contains(r.getId())) {
                // Counted by an earlier run that stopped before finishing: it stored the amounts it counted.
                if (r.isAmountsStored()) {
                    return finishPricing(r, now);
                }
                return markPricingUnknown(r, now);
            }
            Map<String, Integer> before = new LinkedHashMap<>();
            for (ReturnLine l : r.getItems()) {
                Integer n = order.getRefundedUnits() == null ? null : order.getRefundedUnits().get(l.getItemId());
                before.put(l.getItemId(), n == null ? 0 : n);
            }
            Pricing p = price(order, r.getItems(), false);
            // Points: the spent ones come back with this return, so the earned ones can be taken back from them too.
            long balance = loyalty.balance(r.getCustomerId());
            int takeBack = (int) Math.max(0, Math.min(p.pointsEarned, balance + p.pointsSpent));
            BigDecimal cash = p.cash;
            BigDecimal deducted = BigDecimal.ZERO.setScale(2);
            int shortfall = p.pointsEarned - takeBack;
            if (shortfall > 0) {
                // Earned points already spent cannot be taken back: their value comes off the refund (never below 0).
                BigDecimal rate = order.getExchangeRate() == null ? BigDecimal.ONE : new BigDecimal(order.getExchangeRate());
                deducted = works.weave.socks.orders.values.LoyaltyRules.valueOf(shortfall, rate,
                        Math.max(1, order.getLoyaltyPointCents())).setScale(2, java.math.RoundingMode.HALF_UP).min(cash);
                cash = cash.subtract(deducted);
            }
            boolean whole = allRefundedAfter(order, r.getItems());
            boolean shipping = whole && order.getShipping() > 0 && !order.isShippingRefundedByReturns() && allShopFault(r);
            BigDecimal shippingAmount = shipping ? BigDecimal.valueOf(Math.round(order.getShipping() * 100), 2) : BigDecimal.ZERO.setScale(2);
            cash = cash.add(shippingAmount);
            boolean coupon = whole && order.getCouponCode() != null && !order.isCouponReturned();
            // 2. Stored first.
            Update amounts = new Update().set("amountsStored", true).set("refundAmount", cash.doubleValue())
                    .set("pointsReturned", p.pointsSpent).set("pointsTakenBack", takeBack)
                    .set("pointsShortfallDeducted", deducted.doubleValue()).set("memberDiscountShare", p.memberDiscount.doubleValue())
                    .set("shippingRefunded", shippingAmount.doubleValue()).set("updatedAt", now);
            if (coupon) {
                amounts.set("couponReturned", order.getCouponCode());
            } else {
                amounts.unset("couponReturned");
            }
            ReturnRequest stored = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId()).and("pricingState").is("IN_PROGRESS")
                    .and("pricingAt").is(r.getPricingAt())), amounts, FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
            if (stored == null) {
                return mongo.findById(r.getId(), ReturnRequest.class); // taken over by another run
            }
            r = stored;
            // 3. Counted on the order, only if nothing was counted since the order was read.
            List<Criteria> unchanged = new ArrayList<>();
            unchanged.add(Criteria.where("_id").is(order.getId()));
            unchanged.add(Criteria.where("pricedReturns").ne(r.getId()));
            Update count = new Update().push("pricedReturns", r.getId()).inc("returnedMemberDiscount", p.memberDiscount.doubleValue());
            for (Map.Entry<String, Integer> e : before.entrySet()) {
                String field = "refundedUnits." + e.getKey();
                unchanged.add(e.getValue() == 0 ? new Criteria().orOperator(Criteria.where(field).exists(false), Criteria.where(field).is(0))
                        : Criteria.where(field).is(e.getValue()));
            }
            for (ReturnLine l : r.getItems()) {
                count.inc("refundedUnits." + l.getItemId(), l.getQuantity());
            }
            if (whole) {
                count.set("fullyReturned", true);
            }
            if (shipping) {
                unchanged.add(Criteria.where("shippingRefundedByReturns").ne(true));
                count.set("shippingRefundedByReturns", true);
            }
            if (coupon) {
                unchanged.add(Criteria.where("couponReturned").ne(true));
                count.set("couponReturned", true);
            }
            CustomerOrder counted = mongo.findAndModify(Query.query(new Criteria().andOperator(unchanged.toArray(new Criteria[0]))),
                    count, FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
            if (counted != null) {
                return finishPricing(r, now);
            }
            // Another return of the order was counted meanwhile: work it out again.
        }
        // Not done now: give the step back for the job to try again.
        mongo.updateFirst(Query.query(Criteria.where("_id").is(r.getId()).and("pricingState").is("IN_PROGRESS")),
                new Update().unset("pricingState").unset("pricingAt"), ReturnRequest.class);
        LOG.warn("Return " + r.getId() + " not priced now (the order kept changing), will retry.");
        return mongo.findById(r.getId(), ReturnRequest.class);
    }

    /** True if, with these units, every unit of the order will have been counted as refunded. */
    static boolean allRefundedAfter(CustomerOrder order, List<ReturnLine> lines) {
        Map<String, Integer> adding = new LinkedHashMap<>();
        for (ReturnLine l : lines) {
            adding.merge(l.getItemId(), l.getQuantity(), Integer::sum);
        }
        Map<String, Integer> ordered = ordered(order);
        for (Map.Entry<String, Integer> e : ordered.entrySet()) {
            Integer n = order.getRefundedUnits() == null ? null : order.getRefundedUnits().get(e.getKey());
            if ((n == null ? 0 : n) + adding.getOrDefault(e.getKey(), 0) < e.getValue()) {
                return false;
            }
        }
        return !ordered.isEmpty();
    }

    /** The units are counted with the stored amounts: release the coupon (once) and mark the request priced. */
    private ReturnRequest finishPricing(ReturnRequest r, Date now) {
        if (r.getCouponReturned() != null && mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId())
                .and("couponReleased").ne(true)), new Update().set("couponReleased", true), ReturnRequest.class) != null) {
            coupons.release(r.getCouponReturned(), r.getCustomerId());
        }
        int net = r.getPointsReturned() - r.getPointsTakenBack();
        ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId()).and("priced").ne(true)),
                new Update().set("priced", true).set("pricingState", "DONE").set("updatedAt", now)
                        .set("pointsState", net != 0 ? ReturnRequest.REFUND_PENDING : "DONE")
                        .set("refundState", r.getRefundAmount() > 0 ? ReturnRequest.REFUND_PENDING : ReturnRequest.REFUND_NONE),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        return after != null ? after : mongo.findById(r.getId(), ReturnRequest.class);
    }

    private ReturnRequest markPricingUnknown(ReturnRequest r, Date now) {
        LOG.error("RETURN NOT PRICED: return " + r.getId() + " was counted on order " + r.getOrderId()
                + " but its amounts were not recorded.");
        ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId()).and("priced").ne(true)),
                new Update().set("priced", true).set("pricingState", "DONE").set("refundState", ReturnRequest.REFUND_NEEDS_ATTENTION)
                        .set("refundMessage", "The units were counted as refunded but the amount was not recorded: work it out by "
                                + "hand, pay it, then POST /returns/" + r.getId() + "/refunded.").set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        return after != null ? after : mongo.findById(r.getId(), ReturnRequest.class);
    }

    /**
     * Every refund of the order (this request and the others not rejected or cancelled) came back for the shop's
     * mistake, as the returns desk confirmed on receipt: only then is shipping paid back.
     */
    private boolean allShopFault(ReturnRequest r) {
        if (!Boolean.TRUE.equals(r.getShopFault())) {
            return false;
        }
        return mongo.count(Query.query(Criteria.where("orderId").is(r.getOrderId()).and("type").is(ReturnRequest.RETURN)
                .and("status").nin(ReturnRequest.REJECTED, ReturnRequest.CANCELLED).and("_id").ne(r.getId())
                .and("shopFault").ne(true)), ReturnRequest.class) == 0;
    }

    /** Sets a flag on the order if it is not set yet: true for the one caller that set it. */
    private boolean claim(String orderId, String flag) {
        return mongo.findAndModify(Query.query(Criteria.where("_id").is(orderId).and(flag).ne(true)),
                new Update().set(flag, true), CustomerOrder.class) != null;
    }

    /**
     * Gives back the points spent on the units and takes back those they earned. Each adjustment is keyed by the
     * request, so it applies once however often this runs. Not done now (e.g. the database): the job tries again.
     * Refused (e.g. the customer has since spent the points): the returns desk takes over (pointsState
     * NEEDS_ATTENTION; POST /returns/{id}/points to try again, or ?done=true once settled by hand).
     */
    ReturnRequest applyPoints(ReturnRequest r, Date now) {
        String state = "DONE";
        String message = null;
        try {
            // One adjustment: the points spent on the units come back, less those they earned (keyed: applied once).
            int net = r.getPointsReturned() - r.getPointsTakenBack();
            if (net != 0) {
                loyalty.adjust(r.getCustomerId(), net, "Return", "Returned items of order " + r.getOrderId() + ": "
                        + r.getPointsReturned() + " spent points back, " + r.getPointsTakenBack() + " earned points taken back",
                        "return-points-" + r.getId(), false, now);
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            state = ReturnRequest.REFUND_NEEDS_ATTENTION;
            message = e.getMessage();
            LOG.error("RETURN POINTS REFUSED for return " + r.getId() + ": " + message);
        } catch (RuntimeException e) {
            LOG.warn("Points for return " + r.getId() + " not adjusted now, will retry: " + e);
            return r;
        }
        Update u = new Update().set("pointsState", state).set("updatedAt", now);
        if (message != null) {
            u.set("pointsMessage", message);
        }
        ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId())
                .and("pointsState").is(ReturnRequest.REFUND_PENDING)), u, FindAndModifyOptions.options().returnNew(true),
                ReturnRequest.class);
        return after != null ? after : mongo.findById(r.getId(), ReturnRequest.class);
    }

    /** Administrator: tries refused points again, or (done) records them as settled by hand. */
    public ReturnRequest retryPoints(String returnId, boolean done, Date now) {
        ReturnRequest r = mongo.findAndModify(Query.query(Criteria.where("_id").is(returnId)
                        .and("pointsState").is(ReturnRequest.REFUND_NEEDS_ATTENTION)),
                done ? new Update().set("pointsState", "DONE").unset("pointsMessage").set("updatedAt", now)
                        : new Update().set("pointsState", ReturnRequest.REFUND_PENDING).unset("pointsMessage"),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (r == null) {
            if (mongo.findById(returnId, ReturnRequest.class) == null) {
                throw new OrderCancellationService.OrderNotFoundException("Return request not found.");
            }
            throw new OrderCancellationService.OrderNotCancellableException("This return's points are not awaiting attention.");
        }
        // Then the refund, which waited for the points, goes ahead.
        return process(done ? r : applyPoints(r, now), now);
    }

    /** Pays the refund (or notes there is none in money). Never throws for a payment problem. */
    ReturnRequest refund(ReturnRequest r, Date now) {
        if (ReturnRequest.REFUND_NONE.equals(r.getRefundState())) {
            return refunded(r, null, now); // all paid with points: given back above
        }
        if (!ReturnRequest.REFUND_PENDING.equals(r.getRefundState())) {
            return r;
        }
        CustomerOrder order = mongo.findById(r.getOrderId(), CustomerOrder.class);
        if (order == null || order.getPaymentReference() == null) {
            return needsAttention(r, "The order has no payment reference: pay the refund by hand, then POST /returns/"
                    + r.getId() + "/refunded.", now);
        }
        RefundClient.Outcome outcome;
        try {
            outcome = payment.refund(order.getPaymentReference(), "return-" + r.getId(),
                    BigDecimal.valueOf(r.getRefundAmount()).setScale(2, java.math.RoundingMode.HALF_UP),
                    r.getCurrency() == null ? "USD" : r.getCurrency());
        } catch (RuntimeException e) {
            outcome = RefundClient.Outcome.retry(String.valueOf(e.getMessage()));
        }
        switch (outcome.kind) {
            case REFUNDED:
                return refunded(r, outcome.refundId, now);
            case DECLINED:
                return needsAttention(r, outcome.message, now);
            default:
                LOG.warn("Refund of return " + r.getId() + " not done now, will retry: " + outcome.message);
                return r;
        }
    }

    private ReturnRequest refunded(ReturnRequest r, String refundId, Date now) {
        Update u = new Update().set("status", ReturnRequest.REFUNDED).set("updatedAt", now)
                .push("events", new ReturnEvent(ReturnRequest.REFUNDED, now));
        if (refundId != null) {
            u.set("refundState", ReturnRequest.REFUND_ISSUED).set("refundId", refundId).set("refundedAt", now);
        }
        ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId())
                        .and("status").is(ReturnRequest.RECEIVED)), u, FindAndModifyOptions.options().returnNew(true),
                ReturnRequest.class);
        if (after == null) {
            return mongo.findById(r.getId(), ReturnRequest.class); // already recorded
        }
        mongo.updateFirst(Query.query(Criteria.where("_id").is(r.getOrderId())),
                new Update().inc("returnRefunded", refundId != null ? r.getRefundAmount() : 0)
                        .set("returnStatus", ReturnRequest.REFUNDED).set("returnsUpdatedAt", now), CustomerOrder.class);
        LOG.info("Return " + r.getId() + " refunded: " + r.getRefundAmount() + " " + r.getCurrency()
                + (refundId != null ? " (" + refundId + ")" : " (nothing to pay in money)"));
        return after;
    }

    private ReturnRequest needsAttention(ReturnRequest r, String message, Date now) {
        LOG.error("RETURN REFUND REFUSED for return " + r.getId() + " (" + r.getRefundAmount() + "): " + message
                + ". Check it, then POST /returns/" + r.getId() + "/refund to retry or pay by hand and POST .../refunded.");
        ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId())
                        .and("refundState").is(ReturnRequest.REFUND_PENDING)),
                new Update().set("refundState", ReturnRequest.REFUND_NEEDS_ATTENTION).set("refundMessage", message)
                        .set("updatedAt", now), FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        return after != null ? after : mongo.findById(r.getId(), ReturnRequest.class);
    }

    /** Administrator: hands a refused refund back to the payment service. */
    public ReturnRequest retryRefund(String returnId, Date now) {
        ReturnRequest r = mongo.findAndModify(Query.query(Criteria.where("_id").is(returnId)
                        .and("status").is(ReturnRequest.RECEIVED).and("refundState").is(ReturnRequest.REFUND_NEEDS_ATTENTION)
                        .and("refundAmount").gt(0)),
                new Update().set("refundState", ReturnRequest.REFUND_PENDING).unset("refundMessage"),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (r == null) {
            throw refundNotWaiting(returnId);
        }
        return refund(r, now);
    }

    /** Administrator: the refund was paid by hand. */
    public ReturnRequest refundedByHand(String returnId, Date now) {
        ReturnRequest r = mongo.findAndModify(Query.query(Criteria.where("_id").is(returnId)
                        .and("status").is(ReturnRequest.RECEIVED).and("refundState").is(ReturnRequest.REFUND_NEEDS_ATTENTION)),
                new Update().set("refundState", ReturnRequest.REFUND_PENDING), FindAndModifyOptions.options().returnNew(true),
                ReturnRequest.class);
        if (r == null) {
            throw refundNotWaiting(returnId);
        }
        return refunded(r, "manual", now);
    }

    private RuntimeException refundNotWaiting(String returnId) {
        if (mongo.findById(returnId, ReturnRequest.class) == null) {
            return new OrderCancellationService.OrderNotFoundException("Return request not found.");
        }
        return new OrderCancellationService.OrderNotCancellableException("This return's refund is not awaiting attention.");
    }

    /** Sends the same socks again, as a new order of no charge. */
    ReturnRequest replace(ReturnRequest r, Date now) {
        if (r.getReplacementOrderId() != null || !ReturnRequest.RECEIVED.equals(r.getStatus())) {
            return r;
        }
        CustomerOrder existing = mongo.findOne(Query.query(Criteria.where("replacementForReturn").is(r.getId())
                .and("status").ne(CustomerOrder.STATUS_CANCELLED)), CustomerOrder.class);
        if (existing != null) {
            return replaced(r, existing.getId(), now); // created by an earlier attempt
        }
        // Claimed first, so two runs never send two replacements.
        ReturnRequest claimed = mongo.findAndModify(Query.query(new Criteria().andOperator(Criteria.where("_id").is(r.getId()),
                Criteria.where("type").is(ReturnRequest.REPLACEMENT),
                Criteria.where("status").is(ReturnRequest.RECEIVED), Criteria.where("replacementOrderId").exists(false),
                sendable(now))),
                new Update().set("replacementState", "SENDING").set("updatedAt", now)
                        .set("replacementClaim", java.util.UUID.randomUUID().toString()),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (claimed == null) {
            return mongo.findById(r.getId(), ReturnRequest.class);
        }
        r = claimed;
        final String claim = claimed.getReplacementClaim(); // this run's, as claimed
        CustomerOrder order = mongo.findById(r.getOrderId(), CustomerOrder.class);
        List<Item> items = new ArrayList<>();
        for (ReturnLine l : r.getItems()) {
            items.add(new Item(null, l.getItemId(), l.getQuantity(), 0d));
        }
        String reservation;
        try {
            // Named by the request and attempt: asking again (after an interruption) takes the stock only once.
            reservation = inventory.reserveWithReference(items, "We will send it as soon as it is back in stock",
                    replacementReservation(r));
        } catch (InventoryService.OutOfStockException | InventoryService.InventoryUnavailableException e) {
            LOG.warn("Replacement for return " + r.getId() + " not sent yet: " + e.getMessage());
            ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId())),
                    new Update().set("replacementState", "OUT_OF_STOCK").set("replacementMessage", e.getMessage())
                            .set("updatedAt", now), FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
            return after != null ? after : r;
        }
        CustomerOrder replacement = new CustomerOrder(null, order.getCustomerId(), order.getCustomer(), order.getAddress(),
                order.getCard(), items, null, now, 0d);
        replacement.setStatus(CustomerOrder.STATUS_PLACED);
        replacement.setConfirmedAt(now);
        replacement.setShipAfter(now); // nothing to cancel: shipped by the next dispatcher run
        replacement.setCancellableUntil(now);
        replacement.setCurrency(order.getCurrency());
        replacement.setExchangeRate(order.getExchangeRate());
        replacement.setStockReservation(reservation);
        replacement.setReplacementFor(order.getId());
        replacement.setReplacementForReturn(r.getId());
        replacement.setReplacementKey(replacementReservation(r));
        // Still ours? (Taken over after an interruption, or refunded instead, meanwhile: then not sent from here.)
        if (mongo.findOne(Query.query(Criteria.where("_id").is(r.getId()).and("replacementState").is("SENDING")
                .and("replacementClaim").is(claim)), ReturnRequest.class) == null) {
            LOG.warn("Replacement for return " + r.getId() + " was taken over meanwhile: not sent from this run.");
            return mongo.findById(r.getId(), ReturnRequest.class);
        }
        try {
            mongo.insert(replacement);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // Created for this attempt by another run: record that one.
            CustomerOrder existing2 = mongo.findOne(Query.query(Criteria.where("replacementKey").is(replacementReservation(r))),
                    CustomerOrder.class);
            return existing2 == null ? mongo.findById(r.getId(), ReturnRequest.class) : replaced(r, existing2.getId(), now);
        }
        LOG.info("Replacement order " + replacement.getId() + " created for return " + r.getId());
        return replaced(r, replacement.getId(), now);
    }

    static String replacementReservation(ReturnRequest r) {
        return "rp-" + r.getId() + "-" + r.getReplacementAttempt();
    }

    /** A replacement that can be (re)tried: never tried, out of stock, cancelled, or interrupted while being sent. */
    private static Criteria sendable(Date now) {
        return new Criteria().orOperator(Criteria.where("replacementState").exists(false),
                Criteria.where("replacementState").is("OUT_OF_STOCK"), Criteria.where("replacementState").is("REPLACEMENT_CANCELLED"),
                new Criteria().andOperator(Criteria.where("replacementState").is("SENDING"),
                        Criteria.where("updatedAt").lte(new Date(now.getTime() - STALE_MS))));
    }

    /**
     * A replacement order was cancelled (by an administrator): its return is open again, to be replaced again or
     * refunded instead. Its stock was given back with the order.
     */
    public void replacementCancelled(CustomerOrder cancelled, Date now) {
        if (cancelled == null || cancelled.getReplacementForReturn() == null) {
            return;
        }
        if (cancelled.getShipment() != null || cancelled.getShipmentRequestedAt() != null || cancelled.getDeliveredAt() != null) {
            // The customer has (or will get) that replacement: the return stays done.
            LOG.warn("Replacement order " + cancelled.getId() + " was cancelled after it was sent: return "
                    + cancelled.getReplacementForReturn() + " is not reopened.");
            return;
        }
        ReturnRequest r = mongo.findAndModify(Query.query(Criteria.where("_id").is(cancelled.getReplacementForReturn())
                        .and("status").is(ReturnRequest.REPLACED).and("replacementOrderId").is(cancelled.getId())),
                new Update().set("status", ReturnRequest.RECEIVED).set("replacementState", "REPLACEMENT_CANCELLED")
                        .set("cancelledReplacementOrderId", cancelled.getId()).unset("replacementOrderId")
                        .inc("replacementAttempt", 1).set("updatedAt", now)
                        .push("events", new ReturnEvent(ReturnRequest.RECEIVED, now)),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (r != null) {
            touchOrder(r.getOrderId(), ReturnRequest.RECEIVED, now);
            LOG.warn("Replacement order " + cancelled.getId() + " was cancelled: return " + r.getId()
                    + " is open again (POST /returns/" + r.getId() + "/replace or /refund-instead).");
        }
    }

    private ReturnRequest replaced(ReturnRequest r, String replacementOrderId, Date now) {
        ReturnRequest after = mongo.findAndModify(Query.query(Criteria.where("_id").is(r.getId())
                        .and("status").is(ReturnRequest.RECEIVED).and("type").is(ReturnRequest.REPLACEMENT)),
                new Update().set("status", ReturnRequest.REPLACED).set("replacementOrderId", replacementOrderId)
                        .set("replacementState", "SENT").unset("replacementMessage").set("updatedAt", now)
                        .push("events", new ReturnEvent(ReturnRequest.REPLACED, now)),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (after == null) {
            return mongo.findById(r.getId(), ReturnRequest.class);
        }
        touchOrder(r.getOrderId(), ReturnRequest.REPLACED, now);
        return after;
    }

    /** Administrator: tries a replacement again (e.g. back in stock). */
    public ReturnRequest retryReplacement(String returnId, Date now) {
        ReturnRequest r = waitingReplacement(returnId);
        return replace(r, now);
    }

    /** Administrator: a replacement that cannot be sent is refunded instead. */
    public ReturnRequest refundInstead(String returnId, Date now) {
        ReturnRequest waiting = waitingReplacement(returnId);
        // Everything that rules a refund out is checked before anything changes.
        CustomerOrder order = mongo.findById(waiting.getOrderId(), CustomerOrder.class);
        if (order != null && order.getReplacementFor() != null) {
            throw new OrderCancellationService.OrderNotCancellableException(
                    "This order was itself a free replacement: there is nothing to refund.");
        }
        refuseIfReplacementSent(waiting);
        // Claimed first (a state no replacement attempt takes), so a replacement can no longer start meanwhile.
        ReturnRequest r = mongo.findAndModify(Query.query(new Criteria().andOperator(Criteria.where("_id").is(returnId),
                Criteria.where("type").is(ReturnRequest.REPLACEMENT), Criteria.where("status").is(ReturnRequest.RECEIVED),
                Criteria.where("replacementOrderId").exists(false), waitingToSend(now))),
                new Update().set("replacementState", "REFUNDING_INSTEAD").set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (r == null) {
            throw new OrderCancellationService.OrderNotCancellableException("This replacement changed meanwhile: reload and check it.");
        }
        CustomerOrder sent = liveReplacementOrder(r);
        if (sent != null) {
            // An interrupted attempt had created it after all: record it as sent, and refund nothing.
            replaced(r, sent.getId(), now);
            throw new OrderCancellationService.OrderNotCancellableException("A replacement order (" + sent.getId()
                    + ") exists for this return: it is recorded as sent. Cancel that order first to refund instead.");
        }
        inventory.release(replacementReservation(r)); // stock an interrupted attempt may have taken
        ReturnRequest refund = mongo.findAndModify(Query.query(Criteria.where("_id").is(returnId)
                        .and("replacementState").is("REFUNDING_INSTEAD")),
                new Update().set("type", ReturnRequest.RETURN).set("replacementState", "REFUNDED_INSTEAD").set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(true), ReturnRequest.class);
        if (refund == null) {
            throw new OrderCancellationService.OrderNotCancellableException("This replacement changed meanwhile: reload and check it.");
        }
        return process(refund, now);
    }

    private CustomerOrder liveReplacementOrder(ReturnRequest r) {
        return mongo.findOne(Query.query(Criteria.where("replacementForReturn").is(r.getId())
                .and("status").ne(CustomerOrder.STATUS_CANCELLED)), CustomerOrder.class);
    }

    private void refuseIfReplacementSent(ReturnRequest r) {
        CustomerOrder sent = liveReplacementOrder(r);
        if (sent != null) {
            throw new OrderCancellationService.OrderNotCancellableException("A replacement order (" + sent.getId()
                    + ") exists for this return: cancel it first.");
        }
    }

    /** Waiting for a replacement: out of stock, its replacement order cancelled, or interrupted while being sent. */
    private static Criteria waitingToSend(Date now) {
        return new Criteria().orOperator(Criteria.where("replacementState").is("OUT_OF_STOCK"),
                Criteria.where("replacementState").is("REPLACEMENT_CANCELLED"),
                new Criteria().andOperator(Criteria.where("replacementState").is("SENDING"),
                        Criteria.where("updatedAt").lte(new Date(now.getTime() - STALE_MS))));
    }

    private ReturnRequest waitingReplacement(String returnId) {
        ReturnRequest r = mongo.findById(returnId, ReturnRequest.class);
        if (r == null) {
            throw new OrderCancellationService.OrderNotFoundException("Return request not found.");
        }
        boolean waiting = "OUT_OF_STOCK".equals(r.getReplacementState()) || "REPLACEMENT_CANCELLED".equals(r.getReplacementState())
                || ("SENDING".equals(r.getReplacementState()) && r.getUpdatedAt() != null
                && r.getUpdatedAt().getTime() <= System.currentTimeMillis() - STALE_MS);
        if (!ReturnRequest.REPLACEMENT.equals(r.getType()) || !ReturnRequest.RECEIVED.equals(r.getStatus())
                || r.getReplacementOrderId() != null || !waiting) {
            throw new OrderCancellationService.OrderNotCancellableException("This return is not a replacement waiting to be sent.");
        }
        return r;
    }

    // ---- Administrators' list, and the job ------------------------------------------------------------------

    public List<ReturnRequest> list(String status) {
        Query q = status == null ? new Query() : Query.query(Criteria.where("status").is(status));
        q.with(new Sort(Sort.Direction.ASC, "createdAt"));
        q.limit(500);
        return mongo.find(q, ReturnRequest.class);
    }

    /** Retries refunds not done yet, and finishes received requests whose processing stopped part way. */
    @Scheduled(fixedDelayString = "${orders.return-dispatch-ms:30000}", initialDelay = 35_000L)
    public void run() {
        try {
            Date now = new Date();
            Query due = Query.query(new Criteria().andOperator(Criteria.where("status").is(ReturnRequest.RECEIVED),
                    new Criteria().orOperator(Criteria.where("refundState").is(ReturnRequest.REFUND_PENDING),
                            Criteria.where("refundState").is(ReturnRequest.REFUND_NONE),
                            Criteria.where("restockState").exists(false),
                            new Criteria().andOperator(Criteria.where("type").is(ReturnRequest.RETURN),
                                    Criteria.where("priced").ne(true)),
                            new Criteria().andOperator(Criteria.where("type").is(ReturnRequest.RETURN),
                                    Criteria.where("pointsState").is(ReturnRequest.REFUND_PENDING)),
                            new Criteria().andOperator(Criteria.where("type").is(ReturnRequest.REPLACEMENT),
                                    new Criteria().orOperator(Criteria.where("replacementState").exists(false),
                                            new Criteria().andOperator(Criteria.where("replacementState").is("SENDING"),
                                                    Criteria.where("updatedAt").lte(new Date(now.getTime() - STALE_MS))))))));
            due.limit(100);
            for (ReturnRequest r : mongo.find(due, ReturnRequest.class)) {
                try {
                    process(r, now);
                } catch (RuntimeException e) {
                    LOG.warn("Return " + r.getId() + " not processed now, will retry: " + e);
                }
            }
        } catch (RuntimeException e) {
            LOG.error("Return processing failed, will retry: " + e);
        }
    }

    @ResponseStatus(value = HttpStatus.TOO_MANY_REQUESTS)
    public static class TooManyReturnsException extends IllegalStateException {
        public TooManyReturnsException() {
            super("Too many return requests. Please wait a few minutes.");
        }
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidReturnException extends IllegalArgumentException {
        public InvalidReturnException(String s) {
            super(s);
        }
    }

    // Used only to check request ids without exposing other types.
    static final Set<String> STATUSES = new HashSet<>(Arrays.asList(ReturnRequest.REQUESTED, ReturnRequest.APPROVED,
            ReturnRequest.REJECTED, ReturnRequest.CANCELLED, ReturnRequest.RECEIVED, ReturnRequest.REFUNDED,
            ReturnRequest.REPLACED));
}
