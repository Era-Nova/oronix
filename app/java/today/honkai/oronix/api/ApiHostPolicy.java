package today.honkai.oronix.api;

/** Host foreground state injected per API endpoint/call. Treated as background when absent. */
public interface ApiHostPolicy {
    ApiHostPolicy FAIL_CLOSED = () -> false;

    boolean isHostForeground();

    static ApiHostPolicy orFailClosed(ApiHostPolicy policy) {
        return policy != null ? policy : FAIL_CLOSED;
    }
}
