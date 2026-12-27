package live.tomato.config;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import live.tomato.common.GlobalExceptionHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.*;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.*;
import org.springframework.security.web.access.AccessDeniedHandler;

import static org.springframework.http.HttpStatus.*;

@Configuration
public class SecurityConfig {
    @Bean
    SecretKey secretKey(@Value("${JWT_SECRET:}") String secret, Environment env) {
        if (secret.isEmpty() && env.matchesProfiles("local", "test")) {
            byte[] generated = new byte[32];
            new java.security.SecureRandom().nextBytes(generated);
            return new SecretKeySpec(generated, "HmacSHA256");
        }
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException("JWT_SECRET must contain at least 32 bytes");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder encoder(SecretKey key) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(key));
    }

    @Bean
    JwtDecoder decoder(SecretKey key) {
        return NimbusJwtDecoder.withSecretKey(key).build();
    }

    @Bean
    PasswordEncoder passwords() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, GlobalExceptionHandler errors, StringRedisTemplate redis,
                                 @Value("${eval.hooks.enabled}") boolean eval) throws Exception {
        var roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName("role");
        roles.setAuthorityPrefix("ROLE_");
        var converter = new JwtAuthenticationConverter();
        var bearer = new DefaultBearerTokenResolver();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        AuthenticationEntryPoint unauthorized = (req, res, ex) -> errors.write(res, UNAUTHORIZED);
        AccessDeniedHandler forbidden = (req, res, ex) -> errors.write(res, FORBIDDEN);
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new RequestFilter(redis, errors, eval), BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(HttpMethod.GET, "/").permitAll();
                    auth.requestMatchers("/docs", "/docs/**", "/swagger-ui/**", "/v3/api-docs/**",
                            "/actuator/health", "/api/auth/register", "/api/auth/login", "/api/payments/webhook").permitAll();
                    if (eval) {
                        auth.requestMatchers("/api/eval/**").permitAll();
                    }
                    auth.requestMatchers("/api/ops/delays").hasRole("ADMIN");
                    auth.requestMatchers("/api/support/ask").hasAnyRole("CUSTOMER", "ADMIN");
                    auth.anyRequest().authenticated();
                })
                .exceptionHandling(e -> e.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .oauth2ResourceServer(o -> o.bearerTokenResolver(request -> {
                    if (request.getHeader("Authorization") == null && "GET".equals(request.getMethod())
                            && request.getRequestURI().matches("/api/orders/[a-fA-F0-9-]{36}/track")) {
                        return request.getParameter("token");
                    }
                    return bearer.resolve(request);
                }).jwt(j -> j.jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .build();
    }
}
