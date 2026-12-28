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

import java.util.Date;

/**
 * Pays back cancelled orders through the payment service. The refund is tried as soon as the order is cancelled,
 * and again by a job until it goes through. It names the order's charge (paymentReference, sent when the order was
 * charged). The payment service refunds only charges it recorded, never more than was charged, and each charge once,
 * keeping that record across restarts; so attempts that overlap or repeat (a lost answer, two orders instances) never
 * pay twice, and refundedAt is recorded once.
 * <ul>
 * <li>Refunded: refundedAt and refundId are recorded; the customer's order page says the refund was issued.</li>
 * <li>Not done now (payment unreachable, no answer, refunds not configured): tried again after a while.</li>
 * <li>Refused for good (declined, or conflicting with an earlier refund): refundFailedAt and refundMessage are
 * recorded and an administrator takes over (GET /refunds, then POST /orders/{id}/refund to try again, or pay by hand
 * and POST /orders/{id}/refunded).</li>
 * </ul>
 * Only orders with refundAfter are refunded automatically. It is set on cancellation for orders charged with a
 * reference; others (charged before references existed, or cancelled before automatic refunds) are paid by hand,
 * so nothing that may already have been paid by hand is paid again.
 */
@Service
public class RefundService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    static final int BATCH = 100;

    private final MongoOperations mongo;
    private final RefundClient payment;

    @Value("${orders.refund-retry-ms:60000}")
    long retryMs = 60_000L;

    @Autowired
    public RefundService(MongoOperations mongo, RefundClient payment) {
        this.mongo = mongo;
        this.payment = payment;
    }

    /** Owed and to be paid automatically, not refused: what the job works on. */
    private static Criteria owedAutomatically() {
        return Criteria.where("status").is(CustomerOrder.STATUS_CANCELLED).and("refundDue").gt(0)
                .and("refundedAt").exists(false).and("refundFailedAt").exists(false).and("refundAfter").exists(true)
                .and("paymentReference").exists(true);
    }

    /**
     * Tries to pay back a just-cancelled order now. Never throws: if it does not go through, the job retries it.
     *
     * @return the order as it stands afterwards
     */
    public CustomerOrder refundNow(CustomerOrder order, Date now) {
        if (!CustomerOrder.REFUND_PENDING.equals(order.getRefundState())) {
            return order;
        }
        try {
            CustomerOrder after = attempt(order, now);
            return after == null ? order : after;
        } catch (RuntimeException e) {
            LOG.warn("Refund of order " + order.getId() + " not done now, will retry: " + e);
            return order;
        }
    }

    @Scheduled(fixedDelayString = "${orders.refund-dispatch-ms:30000}", initialDelay = 25_000L)
    public void run() {
        try {
            refundDue(new Date());
        } catch (RuntimeException e) {
            LOG.error("Refund run failed, will retry: " + e);
        }
    }

    /** @return how many refunds went through */
    public int refundDue(Date now) {
        Query due = Query.query(new Criteria().andOperator(owedAutomatically(), Criteria.where("refundAfter").lte(now)));
        due.with(new Sort(Sort.Direction.ASC, "refundAfter"));
        due.limit(BATCH);
        int refunded = 0;
        for (CustomerOrder order : mongo.find(due, CustomerOrder.class)) {
            CustomerOrder after = attempt(order, now);
            if (after != null && after.getRefundedAt() != null) {
                refunded++;
            } else if (after != null && after.getRefundFailedAt() == null) {
                break; // not done now: the payment service is probably down, so leave the rest for the next run
            }
        }
        return refunded;
    }

    /** @return the order after the attempt, or null if it no longer needs one (refunded or changed meanwhile) */
    private CustomerOrder attempt(CustomerOrder order, Date now) {
        if (order.getPaymentReference() == null) {
            return null; // not refunded automatically (refundAfter is only set for orders with a reference)
        }
        RefundClient.Outcome outcome = payment.refund(order.getPaymentReference(), CouponService.money(order.getRefundDue()), order.getCurrency());
        Query stillOwed = Query.query(Criteria.where("_id").is(order.getId()).andOperator(owedAutomatically()));
        Update update;
        switch (outcome.kind) {
            case REFUNDED:
                update = new Update().set("refundedAt", now).set("refundId", outcome.refundId).unset("refundMessage");
                LOG.info("Refunded " + order.getRefundDue() + " for order " + order.getId() + " as " + outcome.refundId);
                break;
            case DECLINED:
                update = new Update().set("refundFailedAt", now).set("refundMessage", outcome.message);
                LOG.error("REFUND REFUSED for order " + order.getId() + " (" + order.getRefundDue() + "): "
                        + outcome.message + ". Check it, then retry it or pay it by hand.");
                break;
            default:
                update = new Update().set("refundAfter", new Date(now.getTime() + retryMs)).set("refundMessage", outcome.message);
                LOG.warn("Refund of order " + order.getId() + " not done now, will retry: " + outcome.message);
        }
        return mongo.findAndModify(stillOwed, update, FindAndModifyOptions.options().returnNew(true), CustomerOrder.class);
    }
}
