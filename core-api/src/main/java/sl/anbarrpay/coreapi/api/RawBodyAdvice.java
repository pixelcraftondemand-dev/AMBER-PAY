package sl.anbarrpay.coreapi.api;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * Captures the RAW request body bytes before JSON deserialization so HMAC
 * signature verification runs against the exact bytes the provider signed —
 * not a re-serialized copy (docs/providers-webhooks.md §2.1 step 2).
 *
 * ThreadLocal lifecycle: the value is overwritten on every body-read and
 * consumed only by signed-callback endpoints within the same request. The
 * signed-callback path always reads a body, so a stale value from a prior
 * request can never be verified against a fresh signature (the signature is
 * computed over a body the current request did not carry and fails).
 */
@ControllerAdvice
public class RawBodyAdvice extends RequestBodyAdviceAdapter {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    /** The raw body captured for the current request, or null. */
    public static String currentBody() {
        return CURRENT.get();
    }

    @Override
    public boolean supports(MethodParameter methodParameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage inputMessage, MethodParameter parameter,
            Type targetType, Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (InputStream is = inputMessage.getBody()) {
            is.transferTo(buffer);
        }
        byte[] bytes = buffer.toByteArray();
        CURRENT.set(new String(bytes, StandardCharsets.UTF_8));
        return new HttpInputMessage() {
            @Override
            public InputStream getBody() {
                return new ByteArrayInputStream(bytes);
            }

            @Override
            public HttpHeaders getHeaders() {
                return inputMessage.getHeaders();
            }
        };
    }
}
