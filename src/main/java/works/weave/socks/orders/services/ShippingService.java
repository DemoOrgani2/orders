package works.weave.socks.orders.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import works.weave.socks.orders.config.OrdersConfigurationProperties;
import works.weave.socks.orders.entities.Shipment;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Asks the shipping service to ship a paid order (called by {@link ShipmentDispatcher} once it may be shipped). */
@Service
public class ShippingService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    @Autowired
    private AsyncGetService asyncGetService;

    @Autowired
    private OrdersConfigurationProperties config;

    @Value(value = "${http.timeout:5}")
    private long timeout;

    /**
     * @return the shipment, or null if the request was sent but no answer came back (it may have been queued, so it
     * must not simply be sent again)
     * @throws NotSentException if the request certainly did not reach shipping (unreachable, or it refused it), so
     *                          it can be sent again later
     */
    public Shipment ship(String customerId) throws NotSentException {
        try {
            return asyncGetService.postResource(config.getShippingUri(), new Shipment(customerId),
                    new ParameterizedTypeReference<Shipment>() {
                    }).get(timeout, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (notSent(e.getCause())) {
                throw new NotSentException(String.valueOf(e.getCause()));
            }
            LOG.error("Shipment request for customer " + customerId + " has no answer: " + e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.error("Shipment request for customer " + customerId + " has no answer: " + e);
        }
        return null;
    }

    /** True if the request certainly did not reach shipping: an error status, a refused connection or no such host. */
    static boolean notSent(Throwable cause) {
        if (cause instanceof HttpStatusCodeException) {
            return true;
        }
        if (cause instanceof ResourceAccessException) {
            Throwable io = cause.getCause();
            return io instanceof ConnectException || io instanceof UnknownHostException;
        }
        return false;
    }

    public static class NotSentException extends Exception {
        public NotSentException(String message) {
            super(message);
        }
    }
}
