package org.example.servers;

/**
 * Marker class touched by background session-expiry listeners in
 * {@link SessionExpiryApp} so forked tests can verify listener execution.
 */
public final class SessionExpiryTail {

    private static volatile int hits;

    private SessionExpiryTail() {
    }

    public static int hit() {
        hits = hits + 1;
        return hits;
    }
}
