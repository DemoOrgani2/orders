package works.weave.socks.orders.services;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.RequestEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import works.weave.socks.orders.config.OrdersConfigurationProperties;
import works.weave.socks.orders.entities.Item;

import javax.annotation.PostConstruct;
import java.util.regex.Pattern;

/**
 * Prices a buy-now line from the catalogue (GET /catalogue/{id}): the sock's price today, read by orders itself and
 * never taken from the caller, exactly as the shop's product page shows it.
 */
@Component
public class CatalogueService {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    /** Sock ids as the catalogue has them (UUIDs). */
    public static final Pattern SOCK_ID = Pattern.compile("^[A-Za-z0-9-]{1,40}$");

    @Autowired
    private OrdersConfigurationProperties config;

    @Value(value = "${http.timeout:5}")
    private long timeout;

    private RestTemplate rest;

    public CatalogueService() {
    }

    /** For tests. */
    CatalogueService(OrdersConfigurationProperties config, RestTemplate rest) {
        this.config = config;
        this.rest = rest;
    }

    @PostConstruct
    public void init() {
        if (rest == null) {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout((int) (timeout * 1000));
            factory.setReadTimeout((int) (timeout * 1000));
            rest = new RestTemplate(factory);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class Sock {
        public String id;
        public String name;
        public Double price;
    }

    /**
     * The order line for {@code quantity} of sock {@code itemId} at its catalogue price (US dollars).
     *
     * @throws SockNotAvailableException     if there is no such sock (or no usable price for it)
     * @throws CatalogueUnavailableException if the catalogue could not be asked
     */
    public Item buyNowItem(String itemId, int quantity) {
        if (itemId == null || !SOCK_ID.matcher(itemId).matches()) {
            throw new SockNotAvailableException();
        }
        Sock sock;
        try {
            sock = rest.exchange(RequestEntity.get(config.getCatalogueUri("/catalogue/" + itemId))
                    .accept(MediaType.APPLICATION_JSON).build(), Sock.class).getBody();
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
                throw new SockNotAvailableException();
            }
            LOG.warn("Catalogue answered " + e.getStatusCode() + " for sock " + itemId);
            throw new CatalogueUnavailableException();
        } catch (RestClientException e) {
            LOG.warn("Catalogue unreachable for sock " + itemId + ": " + e.getMessage());
            throw new CatalogueUnavailableException();
        }
        if (sock == null || !itemId.equals(sock.id) || sock.price == null || sock.price.isNaN()
                || sock.price.isInfinite() || sock.price <= 0) {
            throw new SockNotAvailableException();
        }
        return new Item(null, sock.id, quantity, sock.price);
    }

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    public static class SockNotAvailableException extends IllegalStateException {
        public SockNotAvailableException() {
            super("This sock is no longer available. Your order was not placed and you have not been charged.");
        }
    }

    @ResponseStatus(value = HttpStatus.SERVICE_UNAVAILABLE)
    public static class CatalogueUnavailableException extends IllegalStateException {
        public CatalogueUnavailableException() {
            super("We could not check this sock right now, so your order was not placed. Please try again shortly.");
        }
    }
}
