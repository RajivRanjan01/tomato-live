package live.tomato.auth;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    record Registration(@NotBlank @Email String email, @NotBlank @Size(max = 72) String password,
                        Role role, @JsonAlias({"display_name", "name"}) String displayName,
                        @DecimalMin("-90") @DecimalMax("90") double lat,
                        @DecimalMin("-180") @DecimalMax("180") double lng) {}
    record Login(@NotBlank @Email String email, @NotBlank @Size(max = 72) String password) {}

    private final Accounts accounts;

    public AuthController(Accounts accounts) {
        this.accounts = accounts;
    }

    @PostMapping("/register")
    Accounts.Session register(@Valid @RequestBody Registration request) {
        return accounts.create(request.email(), request.password(), request.role() == null ? Role.CUSTOMER : request.role(),
                request.displayName(), request.lat(), request.lng(), 2).session();
    }

    @PostMapping("/login")
    Accounts.Session login(@Valid @RequestBody Login request) {
        return accounts.login(request.email(), request.password());
    }
}
