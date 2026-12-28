package works.weave.socks.orders.config;

import org.junit.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.Assert.assertEquals;

public class UnitReadOnlyOrdersFilter {
    private static final String ID = "6b31209c537eb300078ae5fe";

    private int status(String method, String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new ReadOnlyOrdersFilter().doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    public void allowedRequestsPass() throws Exception {
        assertEquals(200, status("GET", "/orders/" + ID));
        assertEquals(200, status("POST", "/orders"));
        assertEquals(200, status("POST", "/orders/" + ID + "/cancel"));
        assertEquals(200, status("POST", "/orders/" + ID + "/refund"));
        assertEquals(200, status("POST", "/orders/" + ID + "/shipment"));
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
}
