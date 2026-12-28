package works.weave.socks.orders.controllers;

import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Which payment failures certainly took no money (order refused) and which may have (order put on hold). */
public class UnitPaymentOutcome {

    @Test
    public void unreachablePaymentServiceTookNoMoney() {
        assertTrue(OrdersController.paymentNotTaken(new ResourceAccessException("x", new ConnectException("refused"))));
        assertTrue(OrdersController.paymentNotTaken(new ResourceAccessException("x", new UnknownHostException("payment"))));
    }

    @Test
    public void errorAnswerTookNoMoney() {
        assertTrue(OrdersController.paymentNotTaken(new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR)));
    }

    @Test
    public void noAnswerMayHaveTakenMoney() {
        assertFalse(OrdersController.paymentNotTaken(new ResourceAccessException("x", new SocketTimeoutException("read"))));
        assertFalse(OrdersController.paymentNotTaken(new ResourceAccessException("x", new IOException("reset"))));
        assertFalse(OrdersController.paymentNotTaken(null));
    }
}
