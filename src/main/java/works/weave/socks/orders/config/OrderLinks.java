package works.weave.socks.orders.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ResponseStatus;
import works.weave.socks.orders.resources.NewOrderResource;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the links in a new order before orders fetches them: the customer, address and card must be on the user
 * service and the items must be the same customer's cart on the carts service, as the shop sends them, e.g.
 * http://user/customers/{id}, http://user/addresses/{id}, http://user/cards/{id}, http://carts/carts/{customerId}/items.
 * A buy-now order names no cart (orders prices its single sock from the catalogue). Anything else is refused, so orders never fetches an address chosen by the caller, and never prices an order from
 * someone else's cart or a server that makes up prices.
 */
@Component
public class OrderLinks {
    private static final String ID = "([A-Za-z0-9_-]{1,64})";
    private static final Pattern CUSTOMER = Pattern.compile("^/customers/" + ID + "$");
    private static final Pattern ADDRESS = Pattern.compile("^/addresses/" + ID + "$");
    private static final Pattern CARD = Pattern.compile("^/cards/" + ID + "$");
    private static final Pattern ITEMS = Pattern.compile("^/carts/" + ID + "/items$");

    private final String userHost;
    private final String cartsHost;

    public OrderLinks(@Value("${domain:}") String domain) {
        String suffix = domain == null || domain.isEmpty() ? "" : "." + domain;
        this.userHost = "user" + suffix;
        this.cartsHost = "carts" + suffix;
    }

    public void check(NewOrderResource order) {
        String customerId = customerIdOf(order.customer);
        match(order.address, userHost, ADDRESS);
        match(order.card, userHost, CARD);
        // Either the customer's own cart, or a buy-now line (priced by orders from the catalogue): never both.
        if ((order.items == null) == (order.buyNow == null)) {
            throw new InvalidOrderLinkException();
        }
        if (order.items != null && !customerId.equals(match(order.items, cartsHost, ITEMS))) {
            throw new InvalidOrderLinkException();
        }
    }

    /** The customer id in a customer link (checked as by {@link #check}). */
    public String customerIdOf(URI customer) {
        return match(customer, userHost, CUSTOMER);
    }

    private static String match(URI link, String host, Pattern path) {
        if (link == null || !"http".equals(link.getScheme()) || !host.equalsIgnoreCase(link.getHost())
                || (link.getPort() != -1 && link.getPort() != 80) || link.getRawUserInfo() != null
                || link.getRawQuery() != null || link.getRawFragment() != null || link.getRawPath() == null) {
            throw new InvalidOrderLinkException();
        }
        Matcher m = path.matcher(link.getRawPath());
        if (!m.matches()) {
            throw new InvalidOrderLinkException();
        }
        return m.group(1);
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidOrderLinkException extends IllegalArgumentException {
        public InvalidOrderLinkException() {
            super("Invalid order request.");
        }
    }
}
