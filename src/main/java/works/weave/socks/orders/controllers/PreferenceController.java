package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.entities.CustomerPreference;
import works.weave.socks.orders.services.CurrencyService;

import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A customer's currency, kept with their account so it follows them to other devices. Only the front-end calls these,
 * for the logged-in customer (header X-Internal-Token, like /memberships/{customerId}):
 * GET /preferences/{customerId} gives {"currency": "EUR"} (null if never chosen, or no longer offered);
 * PUT /preferences/{customerId} with {"currency": "EUR"} sets it.
 */
@RestController
public class PreferenceController {
    private static final Pattern CUSTOMER_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    @Autowired
    private MongoOperations mongo;

    @Autowired
    private CurrencyService currencies;

    @Autowired
    private ApiTokens tokens;

    private static String customerId(String id) {
        if (id == null || !CUSTOMER_ID.matcher(id).matches()) {
            throw new InvalidPreferenceException("Invalid customer id.");
        }
        return id;
    }

    @RequestMapping(path = "/preferences/{customerId}", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> get(@PathVariable("customerId") String id,
                                   @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token) {
        tokens.requireInternal(token);
        CustomerPreference p = mongo.findById(customerId(id), CustomerPreference.class);
        String currency = p == null ? null : p.getCurrency();
        try {
            currency = currency == null ? null : currencies.code(currency);
        } catch (CurrencyService.UnsupportedCurrencyException e) {
            currency = null; // no longer offered: the shop falls back to USD
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("currency", currency);
        return body;
    }

    @RequestMapping(path = "/preferences/{customerId}", method = RequestMethod.PUT, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> set(@PathVariable("customerId") String id, @RequestBody Map<String, String> body,
                                   @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String token) {
        tokens.requireInternal(token);
        String currency = currencies.code(body == null ? null : body.get("currency"));
        mongo.save(new CustomerPreference(customerId(id), currency, new Date()));
        return Collections.<String, Object>singletonMap("currency", currency);
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class InvalidPreferenceException extends IllegalArgumentException {
        public InvalidPreferenceException(String s) {
            super(s);
        }
    }
}
