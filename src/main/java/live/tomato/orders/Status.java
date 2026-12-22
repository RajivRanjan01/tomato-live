package live.tomato.orders;

public enum Status {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    public boolean terminal() {
        return this == DELIVERED || this == CANCELLED;
    }

    boolean allows(Status next) {
        if (next == CANCELLED) {
            return !terminal();
        }
        return switch (this) {
            case PLACED -> next == ACCEPTED;
            case ACCEPTED -> next == READY;
            case READY -> next == PICKED_UP;
            case PICKED_UP -> next == DELIVERED;
            default -> false;
        };
    }
}
