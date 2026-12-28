package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.entities.CustomerOrder;
import works.weave.socks.orders.services.CatalogueInventoryClient;
import works.weave.socks.orders.services.OrderCancellationService;
import works.weave.socks.orders.services.ShipmentDispatcher;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Changes to placed orders, and stock management.
 * <ul>
 * <li>POST /orders/{id}/cancel: the front-end for the logged-in customer who placed it (header X-Internal-Token and
 * ?customerId=, within the cancellation window, before it is sent for shipping), or an administrator for any placed
 * order not yet sent for shipping (header X-Admin-Token; with ?force=true also one already sent).
 * Puts the stock back and records the refund due.</li>
 * <li>Administrators (header X-Admin-Token):
 * POST /orders/{id}/payment?paid=true|false settles an order whose payment outcome was unknown;
 * GET /refunds lists refunds still owed (refundState PENDING: being paid through the payment service;
 * NEEDS_ATTENTION: refused by it, see refundMessage, or from before automatic refunds);
 * POST /orders/{id}/refund hands a refund that needs attention to the payment service again;
 * POST /orders/{id}/refunded records that one was paid by hand;
 * GET /unconfirmed-shipments lists orders whose shipment request was not answered;
 * POST /orders/{id}/shipment?sent=true|false[&shipmentId=] settles one (false: send it again);
 * GET /unconfirmed-payments lists orders on hold; GET /stock, PUT /stock/{id}?count=N and
 * POST /stock/{id}/adjust?delta=N read and change stock levels in the catalogue.</li>
 * </ul>
 * These are the only writes to an existing order (see ReadOnlyOrdersFilter).
 */
@RestController
public class OrderCancellationController {
    private static final Pattern ORDER_ID = Pattern.compile("^[a-f0-9]{24}$");
    private static final Pattern SOCK_ID = Pattern.compile("^[A-Za-z0-9-]{1,40}$");
    private static final Pattern SHIPMENT_ID = Pattern.compile("^[A-Za-z0-9-]{1,64}$");

    @Autowired
    private OrderCancellationService orders;

    @Autowired
    private CatalogueInventoryClient inventory;

    @Autowired
    private ApiTokens tokens;

    @Autowired
    private ShipmentDispatcher shipments;

    @Autowired
    private works.weave.socks.orders.services.OrderTrackingService tracking;

    @Autowired
    private ObjectMapper json;

    private static String orderId(String id) {
        if (!ORDER_ID.matcher(id).matches()) {
            throw new OrderCancellationService.OrderNotFoundException("Order not found.");
        }
        return id;
    }

    @RequestMapping(path = "/orders/{id}/cancel", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public CustomerOrder cancel(@PathVariable("id") String id,
                                @RequestParam(value = "customerId", required = false) String customerId,
                                @RequestParam(value = "force", defaultValue = "false") boolean force,
                                @RequestParam(value = "afterDelivery", defaultValue = "false") boolean afterDelivery,
                                @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String internalToken,
                                @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        if (adminToken != null) {
            tokens.requireAdmin(adminToken);
            customerId = null;
        } else {
            tokens.requireInternal(internalToken);
            if (customerId == null || customerId.isEmpty()) {
                throw new OrderCancellationService.OrderNotFoundException("Order not found.");
            }
            force = false; // only administrators can force
            afterDelivery = false;
        }
        if (afterDelivery && !force) {
            throw new BadRequestException("afterDelivery needs force=true.");
        }
        return orders.cancel(orderId(id), customerId, force, afterDelivery, new Date());
    }

    @RequestMapping(path = "/orders/{id}/payment", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public CustomerOrder settlePayment(@PathVariable("id") String id, @RequestParam("paid") boolean paid,
                                       @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return orders.settlePayment(orderId(id), paid, new Date());
    }

    @RequestMapping(path = "/orders/{id}/refunded", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public CustomerOrder refunded(@PathVariable("id") String id,
                                  @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return orders.markRefunded(orderId(id), new Date());
    }

    @RequestMapping(path = "/orders/{id}/refund", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public CustomerOrder retryRefund(@PathVariable("id") String id,
                                     @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return orders.retryRefund(orderId(id), new Date());
    }

    /** Owed refunds, each order with its refundMessage (kept off the order JSON that customers see). */
    @RequestMapping(path = "/refunds", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> refunds(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        List<Map<String, Object>> due = new ArrayList<>();
        for (CustomerOrder order : orders.refundsDue()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> view = json.convertValue(order, Map.class);
            view.put("refundMessage", order.getRefundMessage());
            due.add(view);
        }
        return due;
    }

    @RequestMapping(path = "/unconfirmed-shipments", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<CustomerOrder> unconfirmedShipments(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return shipments.unconfirmed(new Date());
    }

    @RequestMapping(path = "/orders/{id}/shipment", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public CustomerOrder settleShipment(@PathVariable("id") String id, @RequestParam("sent") boolean sent,
                                        @RequestParam(value = "shipmentId", required = false) String shipmentId,
                                        @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        if (shipmentId != null && (!sent || !SHIPMENT_ID.matcher(shipmentId).matches())) {
            throw new BadRequestException("shipmentId must be letters, digits and dashes, and only with sent=true.");
        }
        return shipments.settle(orderId(id), sent, shipmentId, new Date());
    }

    /** The carrier delivered the parcel (administrators, or the carrier's integration with the admin token). */
    @RequestMapping(path = "/orders/{id}/delivered", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public CustomerOrder delivered(@PathVariable("id") String id,
                                   @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return tracking.markDelivered(orderId(id), new Date());
    }

    /** Orders shipped and not yet delivered, oldest shipment first (at most 500). */
    @RequestMapping(path = "/in-transit", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> inTransit(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        // Only what is needed to follow the parcels up: never card, customer or address details.
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (CustomerOrder o : tracking.inTransitOrders()) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", o.getId());
            row.put("customerId", o.getCustomerId());
            row.put("shipmentId", o.getShipment() == null ? null : o.getShipment().getId());
            java.text.SimpleDateFormat iso = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ");
            iso.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            Date shippedAt = o.getShipmentRequestedAt() != null ? o.getShipmentRequestedAt() : o.getDate();
            row.put("shippedAt", shippedAt == null ? null : iso.format(shippedAt));
            row.put("trackingStatus", o.getTrackingStatus());
            out.add(row);
        }
        return out;
    }

    @RequestMapping(path = "/unconfirmed-payments", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<CustomerOrder> unconfirmed(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return orders.paymentsToConfirm();
    }

    @RequestMapping(path = "/stock", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> stock(@RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return inventory.admin(HttpMethod.GET, "/stock", null);
    }

    @RequestMapping(path = "/stock/{id}", method = RequestMethod.PUT, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> setStock(@PathVariable("id") String id, @RequestParam("count") int count,
                                           @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return inventory.admin(HttpMethod.PUT, "/stock/" + sockId(id), Collections.singletonMap("count", count));
    }

    @RequestMapping(path = "/stock/{id}/adjust", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> adjustStock(@PathVariable("id") String id, @RequestParam("delta") int delta,
                                              @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return inventory.admin(HttpMethod.POST, "/stock/" + sockId(id) + "/adjust", Collections.singletonMap("delta", delta));
    }

    private static String sockId(String id) {
        if (!SOCK_ID.matcher(id).matches()) {
            throw new OrderCancellationService.OrderNotFoundException("No such sock.");
        }
        return id;
    }

    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.BAD_REQUEST)
    static class BadRequestException extends IllegalArgumentException {
        BadRequestException(String message) {
            super(message);
        }
    }
}
