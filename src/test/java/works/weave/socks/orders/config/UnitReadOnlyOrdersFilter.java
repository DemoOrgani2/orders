package works.weave.socks.orders.config;

import org.junit.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.Assert.assertEquals;

public class UnitReadOnlyOrdersFilter {
    private static final String ID = "6b31209c537eb300078ae5fe";

    private final ApiTokens tokens = new ApiTokens("admin-secret", "internal-secret");

    private int status(String method, String uri) throws Exception {
        return status(method, uri, "X-Internal-Token", "internal-secret");
    }

    private int status(String method, String uri, String header, String value) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        if (header != null) {
            request.addHeader(header, value);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        new ReadOnlyOrdersFilter(tokens).doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    public void readingOrdersNeedsAToken() throws Exception {
        assertEquals(403, status("GET", "/orders", null, null));
        assertEquals(403, status("GET", "/orders/" + ID, null, null));
        assertEquals(403, status("GET", "/orders/search/customerId", null, null));
        assertEquals(403, status("HEAD", "/orders/" + ID, null, null));
        assertEquals(403, status("GET", "/orders/" + ID, "X-Internal-Token", "wrong"));
        assertEquals(200, status("GET", "/orders/" + ID, "X-Internal-Token", "internal-secret"));
        assertEquals(200, status("GET", "/orders", "X-Admin-Token", "admin-secret"));
        assertEquals(200, status("GET", "/health", null, null));
        assertEquals(200, status("GET", "/currencies", null, null));
    }

    @Test
    public void allowedRequestsPass() throws Exception {
        assertEquals(200, status("GET", "/orders/" + ID));
        assertEquals(200, status("POST", "/orders"));
        assertEquals(200, status("POST", "/orders/" + ID + "/cancel"));
        assertEquals(200, status("POST", "/orders/" + ID + "/refund"));
        assertEquals(200, status("POST", "/orders/" + ID + "/shipment"));
        assertEquals(200, status("POST", "/orders/" + ID + "/delivered"));
        assertEquals(200, status("GET", "/health"));
    }

    @Test
    public void writesToOrdersAreRefused() throws Exception {
        assertEquals(405, status("PUT", "/orders/" + ID));
        assertEquals(405, status("PATCH", "/orders/" + ID));
        assertEquals(405, status("DELETE", "/orders/" + ID));
        assertEquals(405, status("POST", "/orders/" + ID));
        assertEquals(405, status("POST", "/orders/" + ID + "/items"));
    }

    @Test
    public void otherSpellingsOfAPathAreRefused() throws Exception {
        assertEquals(400, status("PUT", "/orders;x/" + ID));
        assertEquals(400, status("PUT", "//orders/" + ID));
        assertEquals(400, status("PUT", "/orders%2F" + ID));
        assertEquals(400, status("DELETE", "/orders/" + ID + ";jsessionid=1"));
        assertEquals(400, status("GET", "/orders/%3B"));
    }

    @Test
    public void dotSegmentsCannotDodgeTheTokenCheck() throws Exception {
        for (String uri : new String[]{"/./orders", "/x/../orders", "/%2e/orders", "/%2E%2E/orders", "/orders/.",
                "/./orders/search/customerId", "/orders/" + ID + "/..", "/.%2e/orders"}) {
            assertEquals(uri, 400, status("GET", uri, null, null));
        }
        assertEquals(403, status("GET", "/Orders", null, null));
        assertEquals(403, status("GET", "/orders.json", null, null));
    }

    @Test
    public void theResolvedPathIsCheckedToo() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/something-else");
        request.setServletPath("/orders");
        MockHttpServletResponse response = new MockHttpServletResponse();
        new ReadOnlyOrdersFilter(tokens).doFilter(request, response, new MockFilterChain());
        assertEquals(403, response.getStatus());
    }
}
