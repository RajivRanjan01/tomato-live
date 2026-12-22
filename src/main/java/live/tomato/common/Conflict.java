package live.tomato.common;

public class Conflict extends RuntimeException {
    private final String code;

    public Conflict(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
