package works.weave.socks.orders.services;

/** Asks the payment service to pay an amount back. */
public interface RefundClient {

    /**
     * Idempotent by reference: asking again with the same reference and amount pays nothing more, so a request
     * that got no answer can be sent again.
     */
    Outcome refund(String reference, java.math.BigDecimal amount, String currency);

    /**
     * Pays back part of a charge under its own key (e.g. one per return), each key at most once; all of a charge's
     * refunds together never exceed it.
     */
    default Outcome refund(String reference, String key, java.math.BigDecimal amount, String currency) {
        return refund(reference, amount, currency);
    }

    final class Outcome {
        public enum Kind {
            /** Paid back. */
            REFUNDED,
            /** The payment service refused it for good (declined, or conflicting with an earlier refund): needs a person. */
            DECLINED,
            /** Not done now (unreachable, no answer, refunds switched off): safe to ask again later. */
            RETRY
        }

        public final Kind kind;
        public final String refundId;
        public final String message;

        private Outcome(Kind kind, String refundId, String message) {
            this.kind = kind;
            this.refundId = refundId;
            this.message = message;
        }

        public static Outcome refunded(String refundId) {
            return new Outcome(Kind.REFUNDED, refundId, "Refund issued");
        }

        public static Outcome declined(String message) {
            return new Outcome(Kind.DECLINED, null, message);
        }

        public static Outcome retry(String message) {
            return new Outcome(Kind.RETRY, null, message);
        }
    }
}
