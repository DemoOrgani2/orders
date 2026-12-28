package works.weave.socks.orders.services;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Calls the payment service's POST /paymentRefund with the refund token (header X-Refund-Token). Without a
 * configured token no refund is sent: refunds stay owed and are retried once one is configured.
 */
@Component
public class PaymentRefundClient implements RefundClient {
    public static final String REFUND_HEADER = "X-Refund-Token";

    @Autowired
    private OrdersConfigurationProperties config;

    @Value("${payment.refund-token:}")
    private String refundToken;

    @Value(value = "${http.timeout:5}")
    private long timeout;

    private RestTemplate rest;

    @PostConstruct
    public void init() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) (timeout * 1000));
        factory.setReadTimeout((int) (timeout * 1000));
        rest = new RestTemplate(factory);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class Reply {
        public boolean refunded;
        public String message;
        public String id;
    }

    @Override
    public Outcome refund(String reference, java.math.BigDecimal amount, String currency) {
        return refund(reference, null, amount, currency);
    }

    @Override
    public Outcome refund(String reference, String key, java.math.BigDecimal amount, String currency) {
        if (refundToken == null || refundToken.isEmpty()) {
            return Outcome.retry("refunds are not configured (PAYMENT_REFUND_TOKEN is not set)");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", reference);
        body.put("amount", amount);
        body.put("currency", currency); // must be the charge's currency: payment refuses any other
        if (key != null) {
            body.put("key", key); // one of several partial refunds of this charge, paid once
        }
        try {
            Reply reply = rest.exchange(RequestEntity.post(config.getPaymentRefundUri())
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                    .header(REFUND_HEADER, refundToken).body(body), Reply.class).getBody();
            return interpret(reply);
        } catch (HttpStatusCodeException e) {
            return interpret(e.getStatusCode(), e.getResponseBodyAsString());
        } catch (RestClientException e) {
            // Unreachable or no answer. Asking again is safe: the payment service refunds a reference once.
            return Outcome.retry(String.valueOf(e.getMessage()));
        }
    }

    static Outcome interpret(Reply reply) {
        if (reply == null) {
            return Outcome.retry("empty reply from the payment service");
        }
        if (reply.refunded) {
            return Outcome.refunded(reply.id);
        }
        return Outcome.declined(reply.message == null ? "Refund declined" : reply.message);
    }

    static Outcome interpret(HttpStatus status, String body) {
        // 400: the request itself is wrong; 404: payment has no such charge; 409: this charge was already refunded a
        // different amount; 422: more than was charged. A person must look at those. Anything else (403 wrong token,
        // 503 refunds off or records unavailable, 5xx) may clear up: try again later.
        if (status == HttpStatus.BAD_REQUEST || status == HttpStatus.NOT_FOUND || status == HttpStatus.CONFLICT
                || status == HttpStatus.UNPROCESSABLE_ENTITY) {
            return Outcome.declined("Payment service refused the refund (" + status.value() + "): " + body);
        }
        return Outcome.retry("payment service answered " + status.value());
    }
}
