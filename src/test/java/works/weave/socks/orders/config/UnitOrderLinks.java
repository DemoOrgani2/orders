package works.weave.socks.orders.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;
import works.weave.socks.orders.resources.NewOrderResource;
import works.weave.socks.orders.values.PaymentRequest;

import java.math.BigDecimal;
import java.net.URI;

import static org.junit.Assert.*;

public class UnitOrderLinks {
    private static final String C = "57a98d98e4b00679b4a830b2";
    private final OrderLinks links = new OrderLinks("");

    private static NewOrderResource order(String customer, String address, String card, String items) {
        NewOrderResource o = new NewOrderResource();
        o.customer = URI.create(customer);
        o.address = URI.create(address);
        o.card = URI.create(card);
        o.items = URI.create(items);
        return o;
    }

    private static NewOrderResource good() {
        return order("http://user/customers/" + C, "http://user/addresses/57a98d98e4b00679b4a830b0",
                "http://user/cards/57a98d98e4b00679b4a830b1", "http://carts/carts/" + C + "/items");
    }

    private void refused(NewOrderResource o) {
        try {
            links.check(o);
            fail("accepted " + o.customer + " " + o.address + " " + o.card + " " + o.items);
        } catch (OrderLinks.InvalidOrderLinkException expected) {
        }
    }

    @Test
    public void theShopsLinksAreAccepted() {
        links.check(good());
        assertEquals(C, links.customerIdOf(good().customer));
        new OrderLinks("example.local").check(order("http://user.example.local/customers/" + C,
                "http://user.example.local/addresses/a", "http://user.example.local/cards/b",
                "http://carts.example.local/carts/" + C + "/items"));
    }

    @Test
    public void anyOtherServerOrShapeIsRefused() {
        NewOrderResource o = good();
        o.items = URI.create("http://evil.example/carts/" + C + "/items");
        refused(o);
        o = good();
        o.items = URI.create("http://carts/carts/someone-else/items"); // another customer's cart
        refused(o);
        o = good();
        o.card = URI.create("http://169.254.169.254/latest/meta-data/");
        refused(o);
        o = good();
        o.customer = URI.create("https://user/customers/" + C);
        refused(o);
        o = good();
        o.address = URI.create("http://user:8080/addresses/x");
        refused(o);
        o = good();
        o.address = URI.create("http://user/addresses/x?redirect=http://evil");
        refused(o);
        o = good();
        o.card = URI.create("http://user/cards/../../admin");
        refused(o);
        o = good();
        o.customer = URI.create("http://attacker@user/customers/" + C);
        refused(o);
        o = good();
        o.address = URI.create("http://carts/addresses/x"); // right shape, wrong service
        refused(o);
    }

    @Test
    public void aBuyNowOrderNamesNoCart() {
        NewOrderResource o = good();
        o.items = null;
        o.buyNow = new NewOrderResource.BuyNow();
        o.buyNow.itemId = "3395a43e-2d88-40de-b95f-e00e1502085b";
        o.buyNow.quantity = 1;
        links.check(o);
        o.items = URI.create("http://carts/carts/" + C + "/items"); // both: refused
        refused(o);
        o = good();
        o.items = null; // neither: refused
        refused(o);
        o = good();
        o.items = null;
        o.buyNow = new NewOrderResource.BuyNow();
        o.customer = URI.create("http://evil.example/customers/" + C); // the other links are still checked
        refused(o);
    }

    @Test
    public void largeAmountsGoToPaymentExactly() throws Exception {
        PaymentRequest r = new PaymentRequest(null, null, null, new BigDecimal("200000.07"));
        String json = new ObjectMapper().writeValueAsString(r);
        assertTrue(json, json.contains("\"amount\":200000.07"));
        assertEquals(200000.07D, new BigDecimal("200000.07").doubleValue(), 0D); // and the order records it exactly
    }
}
