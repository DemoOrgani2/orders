package works.weave.socks.orders.services;

import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import works.weave.socks.orders.config.OrdersConfigurationProperties;
import works.weave.socks.orders.entities.Item;

import static org.junit.Assert.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

public class UnitCatalogueService {
    private static final String ID = "3395a43e-2d88-40de-b95f-e00e1502085b";
    private MockRestServiceServer server;
    private CatalogueService catalogue;

    @Before
    public void setUp() {
        RestTemplate rest = new RestTemplate();
        server = MockRestServiceServer.createServer(rest);
        catalogue = new CatalogueService(new OrdersConfigurationProperties(), rest);
    }

    private void answers(String json) {
        server.expect(requestTo("http://catalogue/catalogue/" + ID)).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    }

    @Test
    public void pricesTheLineFromTheCatalogue() {
        answers("{\"id\":\"" + ID + "\",\"name\":\"Colourful\",\"price\":18,\"count\":438,\"tag\":[\"blue\"]}");
        Item item = catalogue.buyNowItem(ID, 3);
        assertEquals(ID, item.getItemId());
        assertEquals(3, item.getQuantity());
        assertEquals(18D, item.getUnitPrice(), 0D);
        server.verify();
    }

    @Test(expected = CatalogueService.SockNotAvailableException.class)
    public void anUnknownSockIsRefused() {
        server.expect(requestTo("http://catalogue/catalogue/" + ID)).andRespond(withStatus(HttpStatus.NOT_FOUND));
        catalogue.buyNowItem(ID, 1);
    }

    @Test
    public void anAnswerForAnotherSockOrWithoutAPriceIsRefused() {
        for (String json : new String[]{"{\"id\":\"someone-else\",\"price\":1}", "{\"id\":\"" + ID + "\"}",
                "{\"id\":\"" + ID + "\",\"price\":0}", "{\"id\":\"" + ID + "\",\"price\":-5}"}) {
            setUp();
            answers(json);
            try {
                catalogue.buyNowItem(ID, 1);
                fail("accepted " + json);
            } catch (CatalogueService.SockNotAvailableException expected) {
            }
        }
    }

    @Test(expected = CatalogueService.CatalogueUnavailableException.class)
    public void aCatalogueErrorIsUnavailableNotUnknown() {
        server.expect(requestTo("http://catalogue/catalogue/" + ID)).andRespond(withServerError());
        catalogue.buyNowItem(ID, 1);
    }

    @Test
    public void idsThatAreNotSockIdsAreNeverSentToTheCatalogue() {
        for (String id : new String[]{null, "", "../stock", "a/b", "x?y=1", "%2e%2e"}) {
            try {
                catalogue.buyNowItem(id, 1);
                fail("accepted " + id);
            } catch (CatalogueService.SockNotAvailableException expected) {
            }
        }
        server.verify(); // no request made
    }
}
