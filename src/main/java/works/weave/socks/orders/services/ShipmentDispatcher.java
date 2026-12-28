package works.weave.socks.orders.services;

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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.entities.Shipment;

import java.util.Date;
import java.util.List;

/**
 * Sends placed orders to the shipping service once their shipment may go: when the customer's cancellation window
 * has closed (the order's shipAfter). Until then the order is not shipped at all, so a cancelled order never is.
 * <p>
 * Each order is claimed atomically by setting shipmentRequestedAt, on the condition that it is still PLACED and not
 * yet claimed. A customer's cancellation requires the same order to be unclaimed, so of a cancellation and a dispatch
 * racing for one order only one happens. Safe to run in several orders instances.
 * <ul>
 * <li>Shipping unreachable, or refusing the request: the claim is released and the order is tried again later.</li>
 * <li>Request sent but no answer: it may have been queued, so it is not sent again. The claim is kept (no customer
 * cancellation) and "SHIPMENT OUTCOME UNKNOWN" is logged. An administrator checks with shipping and settles it with
 * {@link #settle}: listed by GET /unconfirmed-shipments.</li>
 * </ul>
 * The claim itself sets shipmentUnconfirmed, cleared when shipping answers, so an order whose dispatch never finished
 * (orders stopped mid-request) is also listed for an administrator rather than stuck unseen. Claims younger than
 * {@link #SETTLE_AFTER_MS} may still be in progress and are neither listed nor settled.
 * <ul>
 * </ul>
 * Orders shipped at placement, before shipments were held, have no shipAfter and are left alone.
 */
@Service
public class ShipmentDispatcher {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    /** Most orders sent in one run; the rest go in the next. */
    static final int BATCH = 100;

    /** A claim this old has certainly finished or been abandoned (well past the shipping request's timeout). */
    static final long SETTLE_AFTER_MS = 2 * 60_000L;

    private final MongoOperations mongo;
    private final ShippingService shipping;

    @Autowired(required = false)
    private LoyaltyService loyalty;

    @Value("${orders.ship-retry-ms:60000}")
    long retryMs = 60_000L;

    @Autowired
    public ShipmentDispatcher(MongoOperations mongo, ShippingService shipping) {
        this.mongo = mongo;
        this.shipping = shipping;
    }

    @Scheduled(fixedDelayString = "${orders.ship-dispatch-ms:30000}", initialDelay = 20_000L)
    public void run() {
        try {
            dispatchDue(new Date());
        } catch (RuntimeException e) {
            LOG.error("Shipment dispatch failed, will retry: " + e);
        }
    }

    /** @return how many orders were handed to shipping */
    public int dispatchDue(Date now) {
        int sent = 0;
        for (int i = 0; i < BATCH; i++) {
            Query due = Query.query(Criteria.where("status").is(CustomerOrder.STATUS_PLACED)
                    .and("shipAfter").lte(now).and("shipmentRequestedAt").exists(false));
            due.with(new Sort(Sort.Direction.ASC, "shipAfter"));
            CustomerOrder order = mongo.findAndModify(due,
                    new Update().set("shipmentRequestedAt", now).set("shipmentUnconfirmed", true),
                    FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
            if (order == null) {
                break;
            }
            Query thisOrder = Query.query(Criteria.where("_id").is(order.getId()));
            Shipment shipment;
            try {
                shipment = shipping.ship(order.getCustomerId());
            } catch (ShippingService.NotSentException e) {
                // Shipping did not take it: hand the order back and try again later (the rest of this run too).
                mongo.updateFirst(thisOrder, new Update().unset("shipmentRequestedAt").unset("shipmentUnconfirmed")
                        .set("shipAfter", new Date(now.getTime() + retryMs)), CustomerOrder.class);
                LOG.warn("Shipment of order " + order.getId() + " not accepted, retrying later: " + e.getMessage());
                break;
            }
            if (shipment == null) {
                // The claim already flagged it shipmentUnconfirmed: it stays on the administrators' list.
                LOG.error("SHIPMENT OUTCOME UNKNOWN for order " + order.getId() + " (customer " + order.getCustomerId()
                        + "): the request was sent but not answered. Check shipping, then settle it "
                        + "(POST /orders/" + order.getId() + "/shipment?sent=true|false).");
                continue;
            }
            CustomerOrder shipped = mongo.findAndModify(thisOrder,
                    new Update().set("shipment", shipment).unset("shipmentUnconfirmed"),
                    FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
            if (shipped != null && CustomerOrder.STATUS_PLACED.equals(shipped.getStatus()) && loyalty != null) {
                loyalty.awardFor(shipped, now); // on its way, no longer cancellable by the customer: points earned
            }
            if (shipped != null && !CustomerOrder.STATUS_PLACED.equals(shipped.getStatus())) {
                // Only a forced administrator cancellation can get here.
                LOG.error("Order " + order.getId() + " was shipped as " + shipment.getId() + " but is " + shipped.getStatus()
                        + ": stop or recover the parcel by hand.");
            }
            LOG.info("Order " + order.getId() + " sent for shipping as " + shipment.getId());
            sent++;
        }
        return sent;
    }

    private static Criteria unconfirmedAt(Date now) {
        return Criteria.where("shipmentUnconfirmed").is(true)
                .and("shipmentRequestedAt").lte(new Date(now.getTime() - SETTLE_AFTER_MS));
    }

    /** Orders whose shipment request was not answered (or never finished), oldest first. */
    public List<CustomerOrder> unconfirmed(Date now) {
        Query query = Query.query(unconfirmedAt(now));
        query.with(new Sort(Sort.Direction.ASC, "shipmentRequestedAt"));
        return mongo.find(query, CustomerOrder.class);
    }

    /**
     * Settles an unanswered shipment request, after checking with shipping.
     *
     * @param sent       true if shipping did get it: it is recorded as the order's shipment; false: the request is
     *                   sent again by the next run (unless the order has been cancelled meanwhile)
     * @param shipmentId shipping's id for it, if known (sent=true only)
     */
    public CustomerOrder settle(String orderId, boolean sent, String shipmentId, Date now) {
        Query query = Query.query(new Criteria().andOperator(Criteria.where("_id").is(orderId), unconfirmedAt(now)));
        CustomerOrder order = mongo.findOne(query, CustomerOrder.class);
        if (order == null) {
            if (mongo.findOne(Query.query(Criteria.where("_id").is(orderId)), CustomerOrder.class) == null) {
                throw new OrderCancellationService.OrderNotFoundException("Order not found.");
            }
            throw new OrderCancellationService.OrderNotCancellableException(
                    "This order's shipment is not awaiting confirmation (a request in progress can be settled "
                            + SETTLE_AFTER_MS / 60_000 + " minutes after it was sent).");
        }
        Update update = sent
                ? new Update().unset("shipmentUnconfirmed").set("shipment", shipmentId == null
                        ? new Shipment(order.getCustomerId()) : new Shipment(shipmentId, order.getCustomerId()))
                : new Update().unset("shipmentUnconfirmed").unset("shipmentRequestedAt").set("shipAfter", now);
        CustomerOrder settled = mongo.findAndModify(query, update, FindAndModifyOptions.options().returnNew(true),
                CustomerOrder.class);
        if (settled == null) {
            throw new OrderCancellationService.OrderNotCancellableException(
                    "This order's shipment is not awaiting confirmation.");
        }
        LOG.info("Settled shipment of order " + orderId + ": " + (sent ? "sent" : "to be sent again"));
        return settled;
    }
}
