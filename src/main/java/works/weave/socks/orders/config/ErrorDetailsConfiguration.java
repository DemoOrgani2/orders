package works.weave.socks.orders.config;

import org.springframework.boot.autoconfigure.web.DefaultErrorAttributes;
import org.springframework.boot.autoconfigure.web.ErrorAttributes;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestAttributes;

import java.util.Map;

/** Error replies keep status, error and message, but not the exception class or stack trace. */
@Configuration
public class ErrorDetailsConfiguration {

    @Bean
    public ErrorAttributes errorAttributes() {
        return new DefaultErrorAttributes() {
            @Override
            public Map<String, Object> getErrorAttributes(RequestAttributes requestAttributes, boolean includeStackTrace) {
                Map<String, Object> attributes = super.getErrorAttributes(requestAttributes, false);
                attributes.remove("exception");
                attributes.remove("trace");
                return attributes;
            }
        };
    }
}
