package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.entities.ReturnRequest;
import works.weave.socks.orders.services.OrderCancellationService;
import works.weave.socks.orders.services.ReturnService;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Returns and replacements (see ReturnService).
 * <ul>
 * <li>Customers, through the shop (internal token, for the logged-in customer): GET/POST /orders/{id}/returns,
 * POST /returns/{id}/cancel, POST /returns/{id}/sent.</li>
 * <li>Administrators (admin token): GET /returns, POST /returns/{id}/approve, /reject, /received, /refund,
 * /refunded, /replace, /refund-instead, /restock, /points.</li>
 * </ul>
 */
@RestController
public class ReturnsController {
    private static final Pattern ID = Pattern.compile("^[a-f0-9]{24}$");
    private static final Pattern CUSTOMER = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    @Autowired
    private ReturnService returns;

    @Autowired
    private ApiTokens tokens;

    /** Body of POST /orders/{id}/returns. */
    public static class NewReturn {
        public String type;
        public String reason;
        public String comment;
        public List<ReturnService.Wanted> items;
    }

    private static String id(String id) {
        if (id == null || !ID.matcher(id).matches()) {
            throw new OrderCancellationService.OrderNotFoundException("Not found.");
        }
        return id;
    }

    private String customer(String internalToken, String customerId) {
        tokens.requireInternal(internalToken);
        if (customerId == null || !CUSTOMER.matcher(customerId).matches()) {
            throw new OrderCancellationService.OrderNotFoundException("Order not found.");
        }
        return customerId;
    }

    // ---- Customers (through the shop) -----------------------------------------------------------------------

    @RequestMapping(path = "/orders/{id}/returns", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> overview(@PathVariable("id") String orderId, @RequestParam("customerId") String customerId,
                                        @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String internalToken) {
        return returns.overview(id(orderId), customer(internalToken, customerId), new Date());
    }

    @ResponseStatus(HttpStatus.CREATED)
    @RequestMapping(path = "/orders/{id}/returns", method = RequestMethod.POST, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest request(@PathVariable("id") String orderId, @RequestParam("customerId") String customerId,
                                 @RequestBody NewReturn body,
                                 @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String internalToken) {
        String cust = customer(internalToken, customerId);
        if (body == null) {
            throw new ReturnService.InvalidReturnException("Invalid return request.");
        }
        return returns.request(id(orderId), cust, body.type, body.reason, body.comment, body.items, new Date());
    }

    @RequestMapping(path = "/returns/{id}/cancel", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest cancel(@PathVariable("id") String returnId, @RequestParam("customerId") String customerId,
                                @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String internalToken) {
        return returns.cancel(id(returnId), customer(internalToken, customerId), new Date());
    }

    /** Body of POST /returns/{id}/sent (both optional). */
    public static class SentBack {
        public String carrier;
        public String trackingNumber;
    }

    @RequestMapping(path = "/returns/{id}/sent", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest sentBack(@PathVariable("id") String returnId, @RequestParam("customerId") String customerId,
                                  @RequestBody(required = false) SentBack body,
                                  @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String internalToken) {
        String cust = customer(internalToken, customerId);
        return returns.sentBack(id(returnId), cust, body == null ? null : body.carrier, body == null ? null : body.trackingNumber,
                new Date());
    }

    // ---- Administrators -------------------------------------------------------------------------------------

    /** Loyalty points of a return that were refused: try again, or (done=true) record them as settled by hand. */
    @RequestMapping(path = "/returns/{id}/points", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest retryPoints(@PathVariable("id") String returnId,
                                     @RequestParam(value = "done", defaultValue = "false") boolean done,
                                     @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.retryPoints(id(returnId), done, new Date());
    }

    @RequestMapping(path = "/returns", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<ReturnRequest> list(@RequestParam(value = "status", required = false) String status,
                                    @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        if (status != null && !status.matches("^[A-Z]{1,20}$")) {
            throw new ReturnService.InvalidReturnException("Invalid status.");
        }
        return returns.list(status);
    }

    @RequestMapping(path = "/returns/{id}/approve", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest approve(@PathVariable("id") String returnId,
                                 @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.approve(id(returnId), new Date());
    }

    @RequestMapping(path = "/returns/{id}/reject", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest reject(@PathVariable("id") String returnId, @RequestParam(value = "reason", required = false) String reason,
                                @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.reject(id(returnId), reason, new Date());
    }

    /** The parcel is back; restock=false if its socks cannot be sold again. */
    @RequestMapping(path = "/returns/{id}/received", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest received(@PathVariable("id") String returnId,
                                  @RequestParam(value = "restock", defaultValue = "true") boolean restock,
                                  @RequestParam(value = "shopFault", required = false) Boolean shopFault,
                                  @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.receive(id(returnId), restock, shopFault, new Date());
    }

    @RequestMapping(path = "/returns/{id}/refund", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest retryRefund(@PathVariable("id") String returnId,
                                     @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.retryRefund(id(returnId), new Date());
    }

    @RequestMapping(path = "/returns/{id}/refunded", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest refundedByHand(@PathVariable("id") String returnId,
                                        @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.refundedByHand(id(returnId), new Date());
    }

    @RequestMapping(path = "/returns/{id}/replace", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest retryReplacement(@PathVariable("id") String returnId,
                                          @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.retryReplacement(id(returnId), new Date());
    }

    @RequestMapping(path = "/returns/{id}/refund-instead", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest refundInstead(@PathVariable("id") String returnId,
                                       @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.refundInstead(id(returnId), new Date());
    }

    @RequestMapping(path = "/returns/{id}/restock", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ReturnRequest retryRestock(@PathVariable("id") String returnId,
                                      @RequestParam(value = "done", defaultValue = "false") boolean done,
                                      @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return returns.retryRestock(id(returnId), done, new Date());
    }
}
