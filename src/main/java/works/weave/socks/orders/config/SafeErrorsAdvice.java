package works.weave.socks.orders.config;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.ResponseStatus;

import java.util.Collections;
import java.util.Map;

/**
 * Unreadable request bodies get a plain message. Without this, Spring Data REST's handler answers with the whole
 * chain of causes (class and property names).
 */
@ControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SafeErrorsAdvice {

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ResponseBody
    public Map<String, String> unreadable(HttpMessageNotReadableException e) {
        return Collections.singletonMap("message", "The request body could not be read.");
    }
}
