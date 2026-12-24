package works.weave.socks.orders.services;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.math.BigDecimal;

/** Charges a membership fee to a customer's saved card. */
public interface MembershipCharger {

    /**
     * @throws PaymentFailedException if the payment was declined or could not be completed
     */
    void charge(String customerHref, String addressHref, String cardHref, BigDecimal amount);

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    class PaymentFailedException extends IllegalStateException {
        public PaymentFailedException(String s) {
            super(s);
        }
    }
}
