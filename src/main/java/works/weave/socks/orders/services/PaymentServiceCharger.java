package works.weave.socks.orders.services;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.hateoas.Resource;
import org.springframework.hateoas.mvc.TypeReferences;
import org.springframework.stereotype.Component;
import works.weave.socks.orders.config.OrdersConfigurationProperties;
import works.weave.socks.orders.entities.Address;
import works.weave.socks.orders.entities.Card;
import works.weave.socks.orders.entities.Customer;
import works.weave.socks.orders.values.PaymentRequest;
import works.weave.socks.orders.values.PaymentResponse;

import java.math.BigDecimal;
import java.net.URI;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Charges membership fees through the payment service, the same way orders are paid. */
@Component
public class PaymentServiceCharger implements MembershipCharger {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    @Autowired
    private AsyncGetService asyncGetService;

    @Autowired
    private OrdersConfigurationProperties config;

    @Value(value = "${http.timeout:5}")
    private long timeout;

    @Override
    public void charge(String customerHref, String addressHref, String cardHref, BigDecimal amount) {
        PaymentRequest request;
        try {
            Future<Resource<Customer>> customer = asyncGetService.getResource(new URI(customerHref),
                    new TypeReferences.ResourceType<Customer>() {
                    });
            Future<Resource<Address>> address = asyncGetService.getResource(new URI(addressHref),
                    new TypeReferences.ResourceType<Address>() {
                    });
            Future<Resource<Card>> card = asyncGetService.getResource(new URI(cardHref),
                    new TypeReferences.ResourceType<Card>() {
                    });
            request = new PaymentRequest(
                    address.get(timeout, TimeUnit.SECONDS).getContent(),
                    card.get(timeout, TimeUnit.SECONDS).getContent(),
                    customer.get(timeout, TimeUnit.SECONDS).getContent(),
                    amount.floatValue());
            request.setCurrency("USD"); // membership fees are priced and charged in USD
        } catch (Exception e) {
            // Nothing was sent to the payment service, so nothing was charged.
            LOG.warn("Membership payment not sent: " + e);
            throw new PaymentFailedException("The membership payment could not be completed. Please try again.");
        }
        PaymentResponse response;
        try {
            LOG.info("Charging membership fee " + amount + " for " + customerHref);
            response = asyncGetService.postResource(config.getPaymentUri(), request,
                    new ParameterizedTypeReference<PaymentResponse>() {
                    }).get(timeout, TimeUnit.SECONDS);
        } catch (Exception e) {
            // Sent, but no answer: the card may have been charged.
            LOG.warn("Membership payment outcome unknown for " + customerHref + ": " + e);
            throw new PaymentUncertainException("No answer from the payment service.");
        }
        if (response == null || !response.isAuthorised()) {
            throw new PaymentFailedException("Your card was declined"
                    + (response != null && response.getMessage() != null ? ": " + response.getMessage() : "."));
        }
    }
}
