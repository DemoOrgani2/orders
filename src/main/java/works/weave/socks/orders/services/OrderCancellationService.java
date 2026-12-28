package works.weave.socks.orders.services;

import com.mongodb.BasicDBObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.BasicUpdate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseStatus;
import works.weave.socks.orders.entities.CustomerOrder;

import java.util.Date;
import java.util.List;

/**
 * Changes to placed orders, each one atomic on the order's status so it happens once:
 * <ul>
 * <li>cancel (customer or administrator): stock goes back to the catalogue, the coupon redemption is given back,
 * and the amount paid is recorded as refundDue. A cancelled order is no longer PLACED, so {@link ShipmentDispatcher}
 * never ships it. Customers can cancel only within the window and before the order has been sent for shipping. The
 * amount is paid back through the payment service by {@link RefundService}, straight away and retried until it goes
 * through; a refund the payment service refuses is retried with {@link #retryRefund} or paid by hand and recorded
 * with {@link #markRefunded};</li>
 * <li>settle a payment whose outcome was unknown (administrator): paid → the order is placed, and shipped by the
 * dispatcher once its cancellation window has closed; not paid → it is cancelled with nothing to refund.</li>
 * </ul>
 */
@Service
public class OrderCancellationService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    private final MongoOperations mongo;
    private final InventoryService inventory;
    private final CouponService coupons;
    private final RefundService refunds;
    private final LoyaltyService loyalty;

    @Autowired
    public OrderCancellationService(MongoOperations mongo, InventoryService inventory, CouponService coupons,
                                    RefundService refunds, LoyaltyService loyalty) {
        this.mongo = mongo;
        this.inventory = inventory;
        this.coupons = coupons;
        this.refunds = refunds;
        this.loyalty = loyalty;
    }

    private static Criteria order(String orderId, String customerId) {
        Criteria match = Criteria.where("_id").is(orderId);
        return customerId == null ? match : match.and("customerId").is(customerId);
    }

    /** A placed order: PLACED, or saved before statuses existed (no status field). */
    private static Criteria placed() {
        return new Criteria().orOperator(Criteria.where("status").is(CustomerOrder.STATUS_PLACED),
                Criteria.where("status").exists(false));
    }

    /** Not yet sent for shipping (by the dispatcher, or at placement for orders from before shipments were held). */
    private static Criteria notShipped() {
        return new Criteria().andOperator(Criteria.where("shipmentRequestedAt").exists(false),
                Criteria.where("shipment").is(null));
    }

    /**
     * @param customerId the customer cancelling, who must have placed the order; null for an administrator
     * @throws OrderNotFoundException       if there is no such order (or it is someone else's)
     * @throws OrderNotCancellableException if it is already cancelled or its payment is still being checked
     */
    public CustomerOrder cancel(String orderId, String customerId, Date now) {
        return cancel(orderId, customerId, false, now);
    }

    /**
     * @param force administrators only: also cancel an order already sent for shipping (shipping cannot recall it, so
     *              the parcel must be stopped by hand). Without it an administrator, like a customer, can only cancel
     *              an order not yet sent, atomically with respect to the shipment dispatcher.
     */
    public CustomerOrder cancel(String orderId, String customerId, boolean force, Date now) {
        return cancel(orderId, customerId, force, false, now);
    }

    /**
     * @param afterDelivery administrators only, with force: also cancel (and fully refund) an order already delivered,
     *                      e.g. once its goods were returned; its stock comes back. Without it a delivered order is
     *                      refused, so a forced cancellation never refunds goods the customer still has by mistake.
     */
    public CustomerOrder cancel(String orderId, String customerId, boolean force, boolean afterDelivery, Date now) {
        if (force && customerId != null) {
            throw new IllegalArgumentException("Only administrators can force a cancellation.");
        }
        if (afterDelivery && !force) {
            throw new IllegalArgumentException("afterDelivery is only for forced cancellations.");
        }
        // A delivered order with return requests is refunded through them, never as a whole as well.
        Criteria noReturns = new Criteria().orOperator(Criteria.where("activeReturns").exists(false),
                Criteria.where("activeReturns").lte(0));
        Criteria match = force ? (afterDelivery ? new Criteria().andOperator(order(orderId, null), placed(), noReturns)
                        : new Criteria().andOperator(order(orderId, null), placed(), Criteria.where("deliveredAt").exists(false)))
                : new Criteria().andOperator(order(orderId, customerId), placed(), notShipped());
        if (customerId != null) {
            // Customers only within the cancellation window, before the order is on its way. The dispatcher claims
            // an order by setting shipmentRequestedAt, so a cancellation and a dispatch cannot both happen.
            match = new Criteria().andOperator(order(orderId, customerId), placed(),
                    Criteria.where("cancellableUntil").gt(now), notShipped());
        }
        Query query = Query.query(match);
        CustomerOrder before = mongo.findOne(query, CustomerOrder.class);
        if (before == null) {
            throw notChangeable(orderId, customerId, now);
        }
        // Of two concurrent cancellations only one matches, so stock and coupon are given back once.
        Update update = new Update().set("status", CustomerOrder.STATUS_CANCELLED).set("cancelledAt", now)
                .set("refundDue", before.getTotal());
        if (before.getTotal() > 0 && before.getPaymentReference() != null) {
            update.set("refundAfter", now); // paid back through the payment service, against the recorded charge
        }
        CustomerOrder cancelled = mongo.findAndModify(query, update,
                FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
        if (cancelled == null) {
            throw notChangeable(orderId, customerId, now);
        }
        LOG.info("Cancelled order " + orderId + (customerId == null ? " (admin)" : "") + ", refund due " + cancelled.getRefundDue());
        if (cancelled.getDeliveredAt() != null) {
            LOG.warn("Cancelled order " + orderId + " after it was delivered (afterDelivery): refunded in full and its "
                    + "stock put back.");
        }
        if (cancelled.getShipment() != null || cancelled.getShipmentRequestedAt() != null) {
            LOG.warn("Cancelled order " + orderId + " had already been sent for shipping"
                    + (cancelled.getShipment() != null ? " (shipment " + cancelled.getShipment().getId() + ")" : "")
                    + ": stop or recover the parcel by hand.");
        }
        giveBack(cancelled);
        if (returns != null) {
            returns.replacementCancelled(cancelled, now); // a cancelled replacement re-opens its return
        }
        return refunds.refundNow(cancelled, now);
    }

    /**
     * Settles an order whose payment outcome was unknown, after checking with the payment provider.
     *
     * @param paid true if the customer was charged: the order is placed, and shipped by the dispatcher once its
     *             cancellation window has closed (straight away if it already has); false: it is cancelled, its stock
     *             and coupon are given back, and nothing is owed
     */
    public CustomerOrder settlePayment(String orderId, boolean paid, Date now) {
        Query query = Query.query(Criteria.where("_id").is(orderId).and("status").is(CustomerOrder.STATUS_PAYMENT_UNCONFIRMED));
        Update update = paid
                // $max: keeps a later shipAfter, and sets one on orders from before shipments were held.
                ? new BasicUpdate(new BasicDBObject("$set", new BasicDBObject("status", CustomerOrder.STATUS_PLACED)
                        .append("confirmedAt", now))
                        .append("$max", new BasicDBObject("shipAfter", now)))
                : new Update().set("status", CustomerOrder.STATUS_CANCELLED).set("cancelledAt", now).set("refundDue", 0f);
        CustomerOrder settled = mongo.findAndModify(query, update, FindAndModifyOptions.options().returnNew(true),
                CustomerOrder.class);
        if (settled == null) {
            if (mongo.findOne(Query.query(Criteria.where("_id").is(orderId)), CustomerOrder.class) == null) {
                throw new OrderNotFoundException("Order not found.");
            }
            throw new OrderNotCancellableException("This order's payment is not awaiting confirmation.");
        }
        LOG.info("Settled payment of order " + orderId + ": " + (paid ? "paid" : "not paid"));
        if (!paid) {
            giveBack(settled);
        }
        return settled;
    }

    /**
     * A refund an administrator must handle: refused by the payment service, or from before automatic refunds.
     * Refunds still being paid automatically are not, so nothing is paid both by hand and by the payment service.
     */
    private static Criteria needsAttention(String orderId) {
        return Criteria.where("_id").is(orderId).and("status").is(CustomerOrder.STATUS_CANCELLED)
                .and("refundDue").gt(0).and("refundedAt").exists(false)
                .orOperator(Criteria.where("refundFailedAt").exists(true), Criteria.where("refundAfter").exists(false));
    }

    /** Records that a cancelled order's refundDue has been paid back by hand. */
    public CustomerOrder markRefunded(String orderId, Date now) {
        CustomerOrder refunded = mongo.findAndModify(Query.query(needsAttention(orderId)),
                new Update().set("refundedAt", now).unset("refundMessage"),
                FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
        if (refunded == null) {
            throw noRefundToHandle(orderId);
        }
        LOG.info("Refund of " + refunded.getRefundDue() + " recorded as paid by hand for order " + orderId);
        return refunded;
    }

    /**
     * Hands a refund that needs attention (back) to the payment service, and tries it straight away. Only for orders
     * whose charge has a payment reference: the payment service cannot refund the others, which are paid by hand.
     */
    public CustomerOrder retryRefund(String orderId, Date now) {
        CustomerOrder retrying = mongo.findAndModify(
                Query.query(needsAttention(orderId).and("paymentReference").exists(true)),
                new Update().unset("refundFailedAt").set("refundAfter", now),
                FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
        if (retrying == null) {
            throw noRefundToHandle(orderId);
        }
        LOG.info("Refund of order " + orderId + " handed to the payment service again");
        return refunds.refundNow(retrying, now);
    }

    private RuntimeException noRefundToHandle(String orderId) {
        CustomerOrder order = mongo.findOne(Query.query(Criteria.where("_id").is(orderId)), CustomerOrder.class);
        if (order == null) {
            return new OrderNotFoundException("Order not found.");
        }
        if (CustomerOrder.REFUND_PENDING.equals(order.getRefundState())) {
            return new OrderNotCancellableException("This refund is being paid through the payment service.");
        }
        if (CustomerOrder.REFUND_NEEDS_ATTENTION.equals(order.getRefundState()) && order.getPaymentReference() == null) {
            return new OrderNotCancellableException("This order was charged before refunds could be paid through the "
                    + "payment service: pay it by hand, then record it (POST /orders/{id}/refunded).");
        }
        return new OrderNotCancellableException("This order has no refund outstanding.");
    }

    /** Cancelled orders whose refund has not been paid yet, oldest first. */
    public List<CustomerOrder> refundsDue() {
        Query query = Query.query(Criteria.where("status").is(CustomerOrder.STATUS_CANCELLED).and("refundDue").gt(0)
                .and("refundedAt").exists(false));
        query.with(new Sort(Sort.Direction.ASC, "cancelledAt"));
        return mongo.find(query, CustomerOrder.class);
    }

    /** Orders whose payment outcome is unknown, oldest first. */
    public List<CustomerOrder> paymentsToConfirm() {
        Query query = Query.query(Criteria.where("status").is(CustomerOrder.STATUS_PAYMENT_UNCONFIRMED));
        query.with(new Sort(Sort.Direction.ASC, "date"));
        return mongo.find(query, CustomerOrder.class);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReturnService returns;

    void setReturns(ReturnService returns) {
        this.returns = returns;
    }

    private void giveBack(CustomerOrder order) {
        inventory.release(order.getStockReservation());
        if (order.getCouponCode() != null) {
            coupons.release(order.getCouponCode(), order.getCustomerId());
        }
        // Points it spent come back; points it earned (if it had shipped) are taken back. Each once.
        loyalty.undo(order, new Date());
    }

    private RuntimeException notChangeable(String orderId, String customerId, Date now) {
        CustomerOrder order = mongo.findOne(Query.query(order(orderId, customerId)), CustomerOrder.class);
        if (order == null) {
            return new OrderNotFoundException("Order not found.");
        }
        if (CustomerOrder.STATUS_PAYMENT_UNCONFIRMED.equals(order.getStatus())) {
            return new OrderNotCancellableException(
                    "This order's payment is still being checked. It can be cancelled once it is confirmed.");
        }
        if (order.isCancelled()) {
            return new OrderNotCancellableException("This order has already been cancelled.");
        }
        if (order.getDeliveredAt() != null && order.getActiveReturns() > 0) {
            return new OrderNotCancellableException(customerId == null
                    ? "This order has return requests: refund its items through them (GET /returns), not by cancelling it."
                    : "This order has been delivered, so it can no longer be cancelled online. Please contact us.");
        }
        if (order.getDeliveredAt() != null) {
            return new OrderNotCancellableException(customerId == null
                    ? "This order was delivered. To cancel and fully refund it (e.g. once the goods are back), add "
                    + "force=true&afterDelivery=true; its stock is then put back."
                    : "This order has been delivered, so it can no longer be cancelled online. Please contact us.");
        }
        if (order.getShipment() != null || order.getShipmentRequestedAt() != null) {
            return new OrderNotCancellableException(customerId == null
                    ? "This order has already been sent for shipping. To cancel and refund it anyway, add force=true; "
                    + "the parcel must then be stopped by hand."
                    : "This order has already been sent for shipping, so it can no longer be cancelled online. Please contact us.");
        }
        return new OrderNotCancellableException(
                "This order can no longer be cancelled online, as it may already be on its way. Please contact us.");
    }

    @ResponseStatus(value = HttpStatus.NOT_FOUND)
    public static class OrderNotFoundException extends RuntimeException {
        public OrderNotFoundException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.CONFLICT)
    public static class OrderNotCancellableException extends IllegalStateException {
        public OrderNotCancellableException(String s) {
            super(s);
        }
    }
}
