package works.weave.socks.orders.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import works.weave.socks.orders.entities.CustomerOrder;

import java.util.Date;
import java.util.List;

/**
 * Delivery, the last step of an order's tracking (Pending, Confirmed, Shipped, Delivered). The shipping service does
 * not report deliveries, so the carrier's confirmation is recorded here by an administrator (or the carrier's
 * integration, with the admin token): POST /orders/{id}/delivered. Only an order that is placed and whose shipment
 * shipping has accepted can be delivered, once; never a cancelled one.
 */
@Service
public class OrderTrackingService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    private final MongoOperations mongo;

    @Autowired
    public OrderTrackingService(MongoOperations mongo) {
        this.mongo = mongo;
    }

    /** Placed (or from before statuses), shipped and accepted by shipping, not yet delivered. */
    private static Criteria inTransit() {
        return new Criteria().andOperator(
                new Criteria().orOperator(Criteria.where("status").is(CustomerOrder.STATUS_PLACED),
                        Criteria.where("status").exists(false)),
                Criteria.where("shipment").exists(true).ne(null),
                Criteria.where("shipmentUnconfirmed").ne(true),
                Criteria.where("deliveredAt").exists(false));
    }

    /**
     * Records that the order was delivered at {@code at}.
     *
     * @throws OrderCancellationService.OrderNotFoundException      if there is no such order
     * @throws OrderCancellationService.OrderNotCancellableException (409) if it is cancelled, not shipped yet, or
     *                                                               already delivered
     */
    public CustomerOrder markDelivered(String orderId, Date at) {
        return markDelivered(orderId, at, BY_ADMIN);
    }

    /** Who reported a delivery. */
    public static final String BY_ADMIN = "admin";
    public static final String BY_SIMULATED_CARRIER = "simulated-carrier";

    public CustomerOrder markDelivered(String orderId, Date at, String by) {
        Query query = Query.query(new Criteria().andOperator(Criteria.where("_id").is(orderId), inTransit()));
        CustomerOrder delivered = mongo.findAndModify(query, new Update().set("deliveredAt", at).set("deliveredBy", by),
                FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
        if (delivered != null) {
            LOG.info("Order " + orderId + " delivered at " + at);
            return delivered;
        }
        CustomerOrder order = mongo.findOne(Query.query(Criteria.where("_id").is(orderId)), CustomerOrder.class);
        if (order == null) {
            throw new OrderCancellationService.OrderNotFoundException("Order not found.");
        }
        throw new OrderCancellationService.OrderNotCancellableException(whyNot(order));
    }

    static String whyNot(CustomerOrder order) {
        if (order.isCancelled()) {
            return "This order has been cancelled, so it cannot be delivered.";
        }
        if (order.getDeliveredAt() != null) {
            return "This order was already delivered.";
        }
        if (CustomerOrder.STATUS_PAYMENT_UNCONFIRMED.equals(order.getStatus())) {
            return "This order's payment is still being checked: it has not been shipped.";
        }
        if (order.isShipmentUnconfirmed()) {
            return "This order's shipment is awaiting confirmation: settle it first.";
        }
        return "This order has not been shipped yet.";
    }

    /**
     * The simulated carrier (no real carrier reports deliveries here): every order shipped at least
     * {@code transitMs} ago is marked delivered, at its shipping time plus the transit time. Atomic per order, so it
     * never delivers an order cancelled meanwhile, and never twice.
     *
     * @return how many orders were delivered
     */
    public int deliverArrived(Date now, long transitMs) {
        Date shippedBy = new Date(now.getTime() - transitMs);
        Query arrived = Query.query(new Criteria().andOperator(inTransit(), new Criteria().orOperator(
                Criteria.where("shipmentRequestedAt").lte(shippedBy),
                // shipped as they were placed, before shipments were held
                new Criteria().andOperator(Criteria.where("shipmentRequestedAt").exists(false), Criteria.where("date").lte(shippedBy)))));
        arrived.limit(100);
        int delivered = 0;
        for (CustomerOrder order : mongo.find(arrived, CustomerOrder.class)) {
            Date shippedAt = order.getShipmentRequestedAt() != null ? order.getShipmentRequestedAt() : order.getDate();
            Date at = new Date(Math.min(shippedAt.getTime() + transitMs, now.getTime()));
            try {
                markDelivered(order.getId(), at, BY_SIMULATED_CARRIER);
                delivered++;
            } catch (OrderCancellationService.OrderNotCancellableException | OrderCancellationService.OrderNotFoundException e) {
                // Cancelled, delivered or gone meanwhile: nothing to do.
            }
        }
        return delivered;
    }

    /** Orders on their way (shipped, not delivered), oldest shipment first. */
    public List<CustomerOrder> inTransitOrders() {
        Query query = Query.query(inTransit());
        query.with(new Sort(Sort.Direction.ASC, "shipmentRequestedAt"));
        query.limit(500);
        return mongo.find(query, CustomerOrder.class);
    }
}
