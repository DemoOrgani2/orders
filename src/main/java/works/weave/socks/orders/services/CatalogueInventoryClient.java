package works.weave.socks.orders.services;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.RequestEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import works.weave.socks.orders.config.OrdersConfigurationProperties;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Talks to the catalogue's stock endpoints (POST /stock/reservations, POST /stock/reservations/{ref}/release),
 * sending the internal token. Without a configured token orders cannot check stock, so no order can be placed.
 */
@Component
public class CatalogueInventoryClient implements InventoryClient {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    private final ObjectMapper json = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Autowired
    private OrdersConfigurationProperties config;

    /** Header catalogue checks on stock endpoints. */
    public static final String STOCK_HEADER = "X-Stock-Token";

    @Value("${inventory.api-token:}")
    private String stockToken;

    @Value(value = "${http.timeout:5}")
    private long timeout;

    private RestTemplate rest;

    /** Its own client with timeouts: the shared RestTemplate has none, and checkout waits on this call. */
    @PostConstruct
    public void init() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) (timeout * 1000));
        factory.setReadTimeout((int) (timeout * 1000));
        rest = new RestTemplate(factory);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class ShortageReply {
        public List<Shortage> shortages;
    }

    @Override
    public void reserve(String reference, List<StockLine> lines) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", reference);
        body.put("items", lines);
        try {
            send(RequestEntity.post(config.getCatalogueUri("/stock/reservations"))
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                    .header(STOCK_HEADER, token()).body(body));
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode() == HttpStatus.CONFLICT) {
                List<Shortage> shortages = parseShortages(e.getResponseBodyAsString());
                if (shortages != null && !shortages.isEmpty()) {
                    throw new OutOfStockException(shortages);
                }
            }
            LOG.warn("Stock reservation " + reference + " refused: " + e.getStatusCode() + " " + e.getResponseBodyAsString());
            throw new InventoryUnavailableException("Stock reservation refused: " + e.getStatusCode(), e);
        }
    }

    @Override
    public void release(String reference) {
        try {
            send(RequestEntity.post(config.getCatalogueUri("/stock/reservations/" + reference + "/release"))
                    .accept(MediaType.APPLICATION_JSON).header(STOCK_HEADER, token())
                    .body(Collections.emptyMap()));
        } catch (HttpStatusCodeException e) {
            throw new InventoryUnavailableException("Stock release refused: " + e.getStatusCode(), e);
        }
    }

    /**
     * Forwards an administrator's stock request (GET /stock, PUT /stock/{id}, POST /stock/{id}/adjust) to catalogue
     * and returns its status and JSON body unchanged. Callers must have checked the admin token.
     */
    public org.springframework.http.ResponseEntity<String> admin(org.springframework.http.HttpMethod method, String path,
                                                                   Object body) {
        RequestEntity<?> request = new RequestEntity<>(body, headers(), method, config.getCatalogueUri(path));
        try {
            return rest.exchange(request, String.class);
        } catch (HttpStatusCodeException e) {
            return org.springframework.http.ResponseEntity.status(e.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).body(e.getResponseBodyAsString());
        } catch (RestClientException e) {
            throw new InventoryUnavailableException("Catalogue unreachable: " + e.getMessage(), e);
        }
    }

    private org.springframework.http.HttpHeaders headers() {
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setAccept(Collections.singletonList(MediaType.APPLICATION_JSON));
        h.set(STOCK_HEADER, token());
        return h;
    }

    private String token() {
        if (stockToken == null || stockToken.isEmpty()) {
            throw new InventoryUnavailableException("No stock API token is configured, so stock cannot be changed.");
        }
        return stockToken;
    }

    private void send(RequestEntity<?> request) {
        try {
            rest.exchange(request, String.class);
        } catch (HttpStatusCodeException e) {
            throw e;
        } catch (RestClientException e) {
            throw new InventoryUnavailableException("Catalogue unreachable: " + e.getMessage(), e);
        }
    }

    private List<Shortage> parseShortages(String body) {
        try {
            return json.readValue(body, ShortageReply.class).shortages;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
