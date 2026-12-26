package live.tomato.config;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import live.tomato.common.GlobalExceptionHandler;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.web.filter.OncePerRequestFilter;

import static org.springframework.http.HttpStatus.*;

class RequestFilter extends OncePerRequestFilter {
    private static final DefaultRedisScript<Long> COUNT = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then redis.call('EXPIRE', KEYS[1], 1) end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;
    private final GlobalExceptionHandler errors;
    private final boolean eval;

    RequestFilter(StringRedisTemplate redis, GlobalExceptionHandler errors, boolean eval) {
        this.redis = redis;
        this.errors = errors;
        this.eval = eval;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        if (path.startsWith("/api/eval/") || path.equals("/api/eval")) {
            if (!eval) {
                errors.write(res, NOT_FOUND);
                return;
            }
        } else if (!documentation(req.getMethod(), path)
                && !path.equals("/actuator") && !path.startsWith("/actuator/")
                && !path.equals("/api/payments/webhook")) {
            boolean location = "POST".equals(req.getMethod()) && path.matches("/api/riders/[^/]+/location");
            String key = "rl:" + (location ? path.toLowerCase(Locale.ROOT) : req.getRemoteAddr());
            try {
                if (redis.execute(COUNT, List.of(key)) > (location ? 10 : 100)) {
                    res.setHeader("Retry-After", "1");
                    errors.write(res, TOO_MANY_REQUESTS);
                    return;
                }
            } catch (DataAccessException e) {
                errors.write(res, SERVICE_UNAVAILABLE);
                return;
            }
        }
        chain.doFilter(req, res);
    }

    private boolean documentation(String method, String path) {
        if (path.equals("/docs") || path.startsWith("/docs/")) {
            return true;
        }
        return "GET".equals(method) && (path.startsWith("/swagger-ui/")
                || path.equals("/v3/api-docs") || path.equals("/v3/api-docs/swagger-config"));
    }
}
