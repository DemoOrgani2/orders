package works.weave.socks.orders.services;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Currencies the shop sells in. Catalogue prices, standard shipping and fixed coupon amounts are in the base
 * currency (USD); an order in another currency converts each of them once with {@link #convert}, and everything
 * else (member discount, percentage coupons, totals) is computed on the converted amounts, as for USD. The shop's
 * pages convert with the same rule and the same rates (GET /currencies), so the prices shown are the prices charged.
 * <p>
 * Rates are units of the currency per US dollar, at most 6 decimals, e.g. "EUR=0.92,GBP=0.79,INR=83.50"; a currency
 * left out is not offered. They are kept in the currencyRates collection, so every orders instance uses the same ones
 * and an administrator can change them without a restart ({@link #update}, PUT /currencies): each instance reloads
 * them every 10 seconds. On first start the collection is filled from currency.rates (CURRENCY_RATES). An order reads
 * its rate once and records it, so a change never affects an order being placed.
 */
@Service
public class CurrencyService {
    private final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(getClass());
    public static final String BASE = "USD";

    /** The currencies the shop can offer, in display order. */
    public static final List<String> SUPPORTED = Collections.unmodifiableList(Arrays.asList("USD", "EUR", "GBP", "INR"));

    private final org.springframework.data.mongodb.core.MongoOperations mongo;
    private final java.util.concurrent.atomic.AtomicReference<Map<String, BigDecimal>> current =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** Fixed rates, not stored (tests). */
    public CurrencyService(String spec) {
        this.mongo = null;
        this.current.set(parse(spec));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CurrencyService(@Value("${currency.rates:EUR=0.92,GBP=0.79,INR=83.50}") String spec,
                           org.springframework.data.mongodb.core.MongoOperations mongo) {
        this.mongo = mongo;
        this.current.set(parse(spec)); // checked at startup; replaced by the stored rates below
    }

    /** Stores the configured rates if none are stored yet, then uses the stored ones. */
    @javax.annotation.PostConstruct
    public void init() {
        if (mongo == null) {
            return;
        }
        mongo.upsert(org.springframework.data.mongodb.core.query.Query.query(
                org.springframework.data.mongodb.core.query.Criteria.where("_id").is(works.weave.socks.orders.entities.CurrencyRates.ID)),
                new org.springframework.data.mongodb.core.query.Update().setOnInsert("rates", spec(current.get()))
                        .setOnInsert("updatedAt", new java.util.Date()),
                works.weave.socks.orders.entities.CurrencyRates.class);
        reload();
    }

    /** Picks up rates changed by another instance. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${currency.reload-ms:10000}", initialDelay = 10_000L)
    public void reload() {
        if (mongo == null) {
            return;
        }
        try {
            works.weave.socks.orders.entities.CurrencyRates stored =
                    mongo.findById(works.weave.socks.orders.entities.CurrencyRates.ID, works.weave.socks.orders.entities.CurrencyRates.class);
            if (stored != null) {
                Map<String, BigDecimal> rates = parse(stored.getRates());
                if (!rates.equals(current.get())) {
                    LOG.info("Currency rates now " + spec(rates));
                }
                current.set(rates);
            }
        } catch (RuntimeException e) {
            LOG.error("Could not load currency rates, keeping " + spec(current.get()) + ": " + e);
        }
    }

    /** Largest change of an offered currency's rate accepted at once without force (a typo guard). */
    static final BigDecimal MAX_CHANGE = new BigDecimal("0.25");

    /**
     * Administrator: sets the rates (code to rate; a currency left out is no longer offered). Orders already placed
     * keep the rate they recorded; baskets shown at the old rates are refused at checkout with the new total.
     * A rate that moves more than 25% from the one in force is refused unless {@code force}: a mistyped rate would
     * otherwise sell at a fraction of the price. Every change is recorded in currencyRateChanges (before, after).
     */
    public Map<String, Object> update(Map<String, String> rates, boolean force, java.util.Date now) {
        Map<String, String> normalised = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : rates.entrySet()) {
            String code = e.getKey() == null ? "" : e.getKey().trim().toUpperCase(Locale.ROOT);
            if (BASE.equals(code)) {
                continue; // USD is always 1
            }
            if (normalised.put(code, e.getValue()) != null) {
                throw new UnsupportedCurrencyException(code + " is given more than once.");
            }
        }
        StringBuilder spec = new StringBuilder();
        for (Map.Entry<String, String> e : normalised.entrySet()) {
            if (spec.length() > 0) {
                spec.append(',');
            }
            spec.append(e.getKey()).append('=').append(e.getValue());
        }
        Map<String, BigDecimal> parsed;
        try {
            parsed = parse(spec.toString());
        } catch (IllegalArgumentException e) {
            throw new UnsupportedCurrencyException(e.getMessage().replace("currency.rates: ", ""));
        }
        Map<String, BigDecimal> before = current.get();
        if (!force) {
            List<String> big = new ArrayList<>();
            for (Map.Entry<String, BigDecimal> e : parsed.entrySet()) {
                BigDecimal old = before.get(e.getKey());
                if (old != null && !BASE.equals(e.getKey())
                        && e.getValue().subtract(old).abs().divide(old, 6, RoundingMode.HALF_UP).compareTo(MAX_CHANGE) > 0) {
                    big.add(e.getKey() + " " + old.toPlainString() + " -> " + e.getValue().toPlainString());
                }
            }
            if (!big.isEmpty()) {
                throw new UnsupportedCurrencyException("These rates change by more than 25%: " + String.join(", ", big)
                        + ". Check them, and add force=true if they are right.");
            }
        }
        if (mongo != null) {
            mongo.save(new works.weave.socks.orders.entities.CurrencyRates(spec(parsed), now));
            com.mongodb.BasicDBObject change = new com.mongodb.BasicDBObject("at", now)
                    .append("before", spec(before)).append("after", spec(parsed)).append("forced", force);
            mongo.insert(change, "currencyRateChanges");
        }
        current.set(parsed);
        LOG.info("Currency rates changed from " + spec(before) + " to " + spec(parsed) + (force ? " (forced)" : ""));
        return describe();
    }

    /** The last changes of the rates, newest first (administrators). */
    public List<Map<String, Object>> history(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (mongo == null) {
            return out;
        }
        org.springframework.data.mongodb.core.query.Query q = new org.springframework.data.mongodb.core.query.Query()
                .with(new org.springframework.data.domain.Sort(org.springframework.data.domain.Sort.Direction.DESC, "at"))
                .limit(limit);
        for (com.mongodb.DBObject d : mongo.find(q, com.mongodb.DBObject.class, "currencyRateChanges")) {
            Map<String, Object> m = new LinkedHashMap<>();
            // The same ISO form as every other date orders sends (CustomerOrder.ISO).
            java.text.SimpleDateFormat iso = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ");
            iso.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            m.put("at", d.get("at") instanceof java.util.Date ? iso.format((java.util.Date) d.get("at")) : null);
            m.put("before", d.get("before"));
            m.put("after", d.get("after"));
            m.put("forced", d.get("forced"));
            out.add(m);
        }
        return out;
    }

    /** "EUR=0.92,GBP=0.79" (USD left out). */
    static String spec(Map<String, BigDecimal> rates) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, BigDecimal> e : rates.entrySet()) {
            if (BASE.equals(e.getKey())) {
                continue;
            }
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(e.getKey()).append('=').append(e.getValue().toPlainString());
        }
        return out.toString();
    }

    static Map<String, BigDecimal> parse(String spec) {
        Map<String, BigDecimal> configured = new LinkedHashMap<>();
        configured.put(BASE, BigDecimal.ONE);
        for (String entry : (spec == null ? "" : spec).split(",")) {
            if (entry.trim().isEmpty()) {
                continue;
            }
            String[] parts = entry.split("=");
            if (parts.length != 2) {
                throw new IllegalArgumentException("currency.rates: expected CODE=rate, got '" + entry.trim() + "'");
            }
            String code = parts[0].trim().toUpperCase(Locale.ROOT);
            if (!SUPPORTED.contains(code) || BASE.equals(code)) {
                throw new IllegalArgumentException("currency.rates: unsupported currency '" + code + "' (supported: "
                        + SUPPORTED.subList(1, SUPPORTED.size()) + ")");
            }
            BigDecimal rate;
            try {
                rate = new BigDecimal(parts[1].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("currency.rates: bad rate for " + code + ": '" + parts[1].trim() + "'");
            }
            if (rate.signum() <= 0 || rate.stripTrailingZeros().scale() > 6 || rate.compareTo(new BigDecimal("1000000")) >= 0) {
                throw new IllegalArgumentException("currency.rates: rate for " + code
                        + " must be positive, below 1000000, with at most 6 decimals");
            }
            configured.put(code, rate.stripTrailingZeros());
        }
        // Keep the display order of SUPPORTED.
        Map<String, BigDecimal> ordered = new LinkedHashMap<>();
        for (String code : SUPPORTED) {
            if (configured.containsKey(code)) {
                ordered.put(code, configured.get(code));
            }
        }
        return Collections.unmodifiableMap(ordered);
    }

    /**
     * @param requested a currency code, or null/empty for the base currency
     * @return the code, upper case
     * @throws UnsupportedCurrencyException if the shop does not sell in it
     */
    public String code(String requested) {
        return code(requested, current.get());
    }

    private static String code(String requested, Map<String, BigDecimal> rates) {
        if (requested == null || requested.trim().isEmpty()) {
            return BASE;
        }
        String code = requested.trim().toUpperCase(Locale.ROOT);
        if (!rates.containsKey(code)) {
            throw new UnsupportedCurrencyException("Currency " + (code.length() > 8 ? code.substring(0, 8) : code)
                    + " is not supported. Choose one of " + String.join(", ", rates.keySet()) + ".");
        }
        return code;
    }

    /** The rate in force for code (one consistent read, even while the rates are being changed). */
    public BigDecimal rate(String code) {
        Map<String, BigDecimal> rates = current.get();
        return rates.get(code(code, rates));
    }

    /** A base-currency amount in {@code code}: rounded to cents, multiplied by the rate, rounded half up to cents. */
    public BigDecimal convert(BigDecimal base, String code) {
        return convert(base, rate(code));
    }

    public static BigDecimal convert(BigDecimal base, BigDecimal rate) {
        return base.setScale(2, RoundingMode.HALF_UP).multiply(rate).setScale(2, RoundingMode.HALF_UP);
    }

    /** An amount recorded in another currency, back in the base currency at the rate recorded with it (reports). */
    public static BigDecimal toBase(BigDecimal amount, String rate) {
        if (rate == null || rate.isEmpty()) {
            return amount.setScale(2, RoundingMode.HALF_UP);
        }
        return amount.divide(new BigDecimal(rate), 2, RoundingMode.HALF_UP);
    }

    /** For GET /currencies: base currency and each offered currency with its rate (as a string, exactly). */
    public Map<String, Object> describe() {
        List<Map<String, String>> list = new ArrayList<>();
        for (Map.Entry<String, BigDecimal> e : current.get().entrySet()) {
            Map<String, String> c = new LinkedHashMap<>();
            c.put("code", e.getKey());
            c.put("rate", e.getValue().toPlainString());
            list.add(c);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("base", BASE);
        body.put("currencies", list);
        return body;
    }

    @ResponseStatus(value = HttpStatus.BAD_REQUEST)
    public static class UnsupportedCurrencyException extends IllegalArgumentException {
        public UnsupportedCurrencyException(String s) {
            super(s);
        }
    }
}
