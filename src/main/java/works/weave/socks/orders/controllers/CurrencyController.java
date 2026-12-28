package works.weave.socks.orders.controllers;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.services.CurrencyService;

import java.util.Date;
import java.util.Map;

/**
 * GET /currencies: the currencies orders prices in, with their rates (public: the shop's pages and the payment
 * service use them). PUT /currencies (administrators, header X-Admin-Token): sets the rates, e.g.
 * {"EUR": "0.93", "GBP": "0.79", "INR": "83.50"}; a currency left out is no longer offered. A rate moving more than
 * 25% needs ?force=true. GET /currencies/history (administrators): the changes made. No restart is needed:
 * other orders instances pick it up within 10 seconds, the shop and payment within a minute.
 */
@RestController
public class CurrencyController {
    @Autowired
    private CurrencyService currencies;

    @Autowired
    private ApiTokens tokens;

    @RequestMapping(path = "/currencies", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> currencies() {
        return currencies.describe();
    }

    @RequestMapping(path = "/currencies", method = RequestMethod.PUT, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> setRates(@RequestBody Map<String, String> rates,
                                        @RequestParam(value = "force", defaultValue = "false") boolean force,
                                        @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return currencies.update(rates, force, new Date());
    }

    /** GET /currencies/history (administrators): the last 50 rate changes, newest first, with before and after. */
    @RequestMapping(path = "/currencies/history", method = RequestMethod.GET, produces = MediaType.APPLICATION_JSON_VALUE)
    public java.util.List<Map<String, Object>> history(
            @RequestHeader(value = ApiTokens.ADMIN_HEADER, required = false) String adminToken) {
        tokens.requireAdmin(adminToken);
        return currencies.history(50);
    }
}
