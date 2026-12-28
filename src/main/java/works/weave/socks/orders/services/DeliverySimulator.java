package works.weave.socks.orders.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Date;

/**
 * Stands in for a carrier's delivery reports, which this shop has none of: a shipped order counts as delivered
 * {@code orders.delivery-simulation-minutes} after it was shipped (env ORDER_DELIVERY_SIMULATION_MINUTES). 0, the
 * default, turns it off: deliveries are then only recorded through POST /orders/{id}/delivered (an administrator or a
 * real carrier integration). Deliveries it records have deliveredBy "simulated-carrier".
 */
@Service
public class DeliverySimulator {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    private final OrderTrackingService tracking;

    @Value("${orders.delivery-simulation-minutes:0}")
    long minutes;

    @Autowired
    public DeliverySimulator(OrderTrackingService tracking) {
        this.tracking = tracking;
    }

    @Scheduled(fixedDelayString = "${orders.delivery-simulation-check-ms:60000}", initialDelay = 40_000L)
    public void run() {
        if (minutes <= 0) {
            return;
        }
        try {
            int n = tracking.deliverArrived(new Date(), minutes * 60_000L);
            if (n > 0) {
                LOG.info("Simulated carrier delivered " + n + " order(s) shipped over " + minutes + " minutes ago");
            }
        } catch (RuntimeException e) {
            LOG.error("Simulated deliveries failed, will retry: " + e);
        }
    }
}
