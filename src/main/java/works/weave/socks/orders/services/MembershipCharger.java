package works.weave.socks.orders.services;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.math.BigDecimal;

/** Charges a membership fee to a customer's saved card. */
public interface MembershipCharger {

    /**
     * @throws PaymentFailedException    if the card was declined, or the payment could not be sent (no charge made)
     * @throws PaymentUncertainException if the payment was sent but no answer came back (it may have gone through)
     */
    void charge(String customerHref, String addressHref, String cardHref, BigDecimal amount);

    class PaymentUncertainException extends IllegalStateException {
        public PaymentUncertainException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    class PaymentFailedException extends IllegalStateException {
        public PaymentFailedException(String s) {
            super(s);
        }
    }
}
