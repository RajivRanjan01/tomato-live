package live.tomato.auth;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class Accounts {
    public record User(UUID id, String email, Role role) {}
    public record Session(String token, User user) {}
    public record Actor(UUID id, Session session) {}

    private final JdbcTemplate db;
    private final PasswordEncoder passwords;
    private final JwtEncoder encoder;

    public Accounts(JdbcTemplate db, PasswordEncoder passwords, JwtEncoder encoder) {
        this.db = db;
        this.passwords = passwords;
        this.encoder = encoder;
    }

    @Transactional
    public Actor create(String email, String password, Role role, String name, double lat, double lng, int capacity) {
        if (role == Role.ADMIN) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Admin accounts require provisioning");
        }
        UUID id = UUID.randomUUID();
        String hash = password == null ? null : passwords.encode(password);
        User user = new User(id, email.strip().toLowerCase(Locale.ROOT), role);
        int rows = db.update("""
                INSERT INTO users(id,email,password_hash,role,display_name,created_at)
                VALUES (?,?,?,?,?,now()) ON CONFLICT (email) DO NOTHING
                """, id, user.email(), hash, role.name(), name);
        if (rows == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email already registered");
        }
        UUID actor = switch (role) {
            case RIDER -> {
                UUID rider = UUID.randomUUID();
                db.update("INSERT INTO riders(id,user_id,capacity,created_at) VALUES (?,?,?,now())",
                        rider, id, capacity);
                yield rider;
            }
            case RESTAURANT -> {
                UUID restaurant = UUID.randomUUID();
                db.update("""
                        INSERT INTO restaurants(id,owner_user_id,name,lat,lng,created_at)
                        VALUES (?,?,?,?,?,now())
                        """, restaurant, id, name == null ? user.email() : name, lat, lng);
                yield restaurant;
            }
            default -> id;
        };
        return new Actor(actor, session(user, actor));
    }

    public Session login(String email, String password) {
        return db.query("""
                SELECT u.*, coalesce(r.id,s.id,u.id) AS actor
                FROM users u
                LEFT JOIN riders r ON r.user_id=u.id AND u.role='RIDER'
                LEFT JOIN restaurants s ON s.owner_user_id=u.id AND u.role='RESTAURANT'
                WHERE u.email=? AND u.password_hash IS NOT NULL
                ORDER BY s.created_at LIMIT 1
                """, rs -> {
            if (!rs.next() || !passwords.matches(password, rs.getString("password_hash"))) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
            }
            User user = new User(rs.getObject("id", UUID.class), rs.getString("email"),
                    Role.valueOf(rs.getString("role")));
            return session(user, rs.getObject("actor", UUID.class));
        }, email.strip().toLowerCase(Locale.ROOT));
    }

    private Session session(User user, UUID actor) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().subject(user.id().toString())
                .claim("role", user.role().name()).claim("actorId", actor.toString())
                .issuedAt(now).expiresAt(now.plus(24, ChronoUnit.HOURS)).build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        return new Session(encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(), user);
    }
}
