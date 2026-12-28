package works.weave.socks.orders.config;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Orders can only be created (POST /orders, priced by OrdersController), read, and cancelled
 * (POST /orders/{id}/cancel), settled, refunded or have their shipment settled by an administrator
 * (POST /orders/{id}/payment, /orders/{id}/refunded, /orders/{id}/refund, /orders/{id}/shipment) or marked
 * delivered (POST /orders/{id}/delivered), or have a return requested (POST /orders/{id}/returns, ReturnsController):
 * OrderCancellationController, which changes only status, refund and shipment fields. Spring Data REST would otherwise
 * accept PUT, PATCH and DELETE on /orders/{id}, rewriting recorded totals and member savings; it also parses the
 * body before checking the method, so its error replies leaked internal details. Refused here, before any of that.
 * Reads of orders need the internal or admin token. Checked on the decoded path; URLs with ";", "//" or encoded slashes, which Spring would route to the same handlers
 * under another spelling, are refused outright.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ReadOnlyOrdersFilter extends OncePerRequestFilter {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ApiTokens tokens;

    public ReadOnlyOrdersFilter() {
    }

    public ReadOnlyOrdersFilter(ApiTokens tokens) {
        this.tokens = tokens;
    }

    private static final org.springframework.web.util.UrlPathHelper PATHS = new org.springframework.web.util.UrlPathHelper();

    private static final Pattern CANCEL = Pattern.compile("^/orders/[a-f0-9]{24}/(cancel|payment|refunded|refund|shipment|delivered|returns)$");

    private static boolean isOrders(String path) {
        String p = path.toLowerCase(java.util.Locale.ROOT);
        return p.equals("/orders") || p.startsWith("/orders/") || p.startsWith("/orders.");
    }

    /** "/./" or "/../" (or a path ending "/." or "/.."): resolved by the container before routing, so refused. */
    static boolean hasDotSegment(String raw) {
        String path = raw;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        for (String segment : path.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String raw = request.getRequestURI();
        // Spring strips ";..." parameters and collapses "//" before routing, so "/orders;x/<id>" would reach the
        // same handler as "/orders/<id>" while not matching the checks below. No endpoint here needs such URLs.
        String lower = raw.toLowerCase(java.util.Locale.ROOT);
        if (raw.contains(";") || raw.contains("//") || lower.contains("%2f") || lower.contains("%5c")
                || lower.contains("%3b") || raw.contains("\\") || lower.contains("%2e") || hasDotSegment(raw)) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            response.setContentType("application/json");
            response.getWriter().write("{\"message\":\"Invalid path.\"}");
            return;
        }
        String path = PATHS.getPathWithinApplication(request);
        // The path as the servlet container resolved it (what Spring routes on), checked as well.
        String resolved = (request.getServletPath() == null ? "" : request.getServletPath())
                + (request.getPathInfo() == null ? "" : request.getPathInfo());
        String method = request.getMethod();
        boolean orders = isOrders(path) || isOrders(resolved);
        boolean write = "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method)
                || ("POST".equals(method) && !path.equals("/orders") && !CANCEL.matcher(path).matches());
        // Reading orders (Spring Data REST: /orders, /orders/{id}, /orders/search/...) shows customers' names,
        // addresses and orders: only for the shop (internal token) or an administrator.
        boolean read = "GET".equals(method) || "HEAD".equals(method);
        if (orders && read && (tokens == null || !tokens.isAdminOrInternal(request.getHeader(ApiTokens.ADMIN_HEADER),
                request.getHeader(ApiTokens.INTERNAL_HEADER)))) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.getWriter().write("{\"message\":\"Missing or wrong token.\"}");
            return;
        }
        if (orders && write) {
            response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            response.setHeader("Allow", path.equals("/orders") ? "GET, HEAD, OPTIONS, POST" : "GET, HEAD, OPTIONS");
            response.setContentType("application/json");
            response.getWriter().write("{\"message\":\"Orders cannot be changed or deleted.\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
