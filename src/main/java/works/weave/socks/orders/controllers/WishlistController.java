package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.entities.WishlistItem;
import works.weave.socks.orders.services.WishlistService;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wishlists, for the front-end acting for the logged-in customer (header X-Internal-Token):
 * GET /wishlist/{customerId}; PUT /wishlist/{customerId}/{itemId} with {"price": 7.99} (the catalogue price, to show
 * when it drops) saves a product (once); DELETE /wishlist/{customerId}/{itemId} removes it.
 */
@RestController
public class WishlistController {
    @Autowired
    private WishlistService wishlists;

    @Autowired
    private ApiTokens tokens;

    @RequestMapping(path = "/wishlist/{customerId}", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public List<WishlistItem> list(@PathVariable("customerId") String customerId,
                                   @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token) {
        tokens.requireInternal(token);
        return wishlists.list(customerId);
    }

    @RequestMapping(path = "/wishlist/{customerId}/{itemId}", method = RequestMethod.PUT, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> add(@PathVariable("customerId") String customerId, @PathVariable("itemId") String itemId,
                                   @RequestBody(required = false) Map<String, Object> body,
                                   @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token) {
        tokens.requireInternal(token);
        Object price = body == null ? null : body.get("price");
        double p = price instanceof Number && ((Number) price).doubleValue() >= 0 ? ((Number) price).doubleValue() : 0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("added", wishlists.add(customerId, itemId, p, new Date())); // false: it was already there
        return out;
    }

    /**
     * POST /wishlist/{customerId}/{itemId}/take: takes the product off the wishlist atomically, for moving it to the
     * basket. {"taken": true, "item": {...}} for the one request that got it; {"taken": false} if it was not there
     * (another request took it). PUT the item back if the basket refuses it.
     */
    @RequestMapping(path = "/wishlist/{customerId}/{itemId}/take", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> take(@PathVariable("customerId") String customerId, @PathVariable("itemId") String itemId,
                                    @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token) {
        tokens.requireInternal(token);
        WishlistItem item = wishlists.take(customerId, itemId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taken", item != null);
        if (item != null) {
            out.put("item", item);
        }
        return out;
    }

    /** PUT back what was taken (the basket refused it), with its original saved price and date. */
    @RequestMapping(path = "/wishlist/{customerId}/{itemId}/restore", method = RequestMethod.POST, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> restore(@PathVariable("customerId") String customerId, @PathVariable("itemId") String itemId,
                                       @RequestBody Map<String, Object> body,
                                       @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token) {
        tokens.requireInternal(token);
        WishlistService.check(customerId, itemId);
        Object price = body == null ? null : body.get("priceWhenAdded");
        Object at = body == null ? null : body.get("addedAt");
        Date addedAt = new Date();
        if (at instanceof String) {
            try {
                java.text.SimpleDateFormat iso = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ");
                addedAt = iso.parse((String) at);
            } catch (java.text.ParseException ignored) {
            }
        }
        boolean restored = wishlists.putBack(new WishlistItem(customerId, itemId, price instanceof Number ? ((Number) price).doubleValue() : 0, addedAt));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("restored", restored);
        return out;
    }

    @RequestMapping(path = "/wishlist/{customerId}/{itemId}", method = RequestMethod.DELETE, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> remove(@PathVariable("customerId") String customerId, @PathVariable("itemId") String itemId,
                                      @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token) {
        tokens.requireInternal(token);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("removed", wishlists.remove(customerId, itemId));
        return out;
    }
}
