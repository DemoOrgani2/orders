package works.weave.socks.orders.services;

import org.junit.Test;
import org.springframework.http.HttpStatus;

import static org.junit.Assert.assertEquals;

public class UnitPaymentRefundClient {

    private static PaymentRefundClient.Reply reply(boolean refunded, String id, String message) {
        PaymentRefundClient.Reply r = new PaymentRefundClient.Reply();
        r.refunded = refunded;
        r.id = id;
        r.message = message;
        return r;
    }

    @Test
    public void repliesAreInterpreted() {
        RefundClient.Outcome ok = PaymentRefundClient.interpret(reply(true, "rf-1", "Refund issued"));
        assertEquals(RefundClient.Outcome.Kind.REFUNDED, ok.kind);
        assertEquals("rf-1", ok.refundId);
        assertEquals(RefundClient.Outcome.Kind.DECLINED, PaymentRefundClient.interpret(reply(false, null, "no")).kind);
        assertEquals(RefundClient.Outcome.Kind.RETRY, PaymentRefundClient.interpret((PaymentRefundClient.Reply) null).kind);
    }

    @Test
    public void onlyRequestErrorsAndConflictsNeedAPerson() {
        assertEquals(RefundClient.Outcome.Kind.DECLINED, PaymentRefundClient.interpret(HttpStatus.BAD_REQUEST, "").kind);
        assertEquals(RefundClient.Outcome.Kind.DECLINED, PaymentRefundClient.interpret(HttpStatus.CONFLICT, "").kind);
        assertEquals(RefundClient.Outcome.Kind.DECLINED, PaymentRefundClient.interpret(HttpStatus.NOT_FOUND, "").kind);
        assertEquals(RefundClient.Outcome.Kind.DECLINED, PaymentRefundClient.interpret(HttpStatus.UNPROCESSABLE_ENTITY, "").kind);
        assertEquals(RefundClient.Outcome.Kind.RETRY, PaymentRefundClient.interpret(HttpStatus.FORBIDDEN, "").kind);
        assertEquals(RefundClient.Outcome.Kind.RETRY, PaymentRefundClient.interpret(HttpStatus.SERVICE_UNAVAILABLE, "").kind);
        assertEquals(RefundClient.Outcome.Kind.RETRY, PaymentRefundClient.interpret(HttpStatus.INTERNAL_SERVER_ERROR, "").kind);
    }
}
