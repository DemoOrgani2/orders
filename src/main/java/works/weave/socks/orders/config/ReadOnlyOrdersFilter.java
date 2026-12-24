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

/**
 * Orders can only be created (POST /orders, priced by OrdersController) and read. Spring Data REST would otherwise
 * accept PUT, PATCH and DELETE on /orders/{id}, rewriting recorded totals and member savings; it also parses the
 * body before checking the method, so its error replies leaked internal details. Refused here, before any of that.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ReadOnlyOrdersFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();
        boolean orders = path.equals("/orders") || path.startsWith("/orders/");
        boolean write = "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method)
                || ("POST".equals(method) && !path.equals("/orders"));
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
