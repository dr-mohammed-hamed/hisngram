package org.telegram.messenger.puregram;

import org.telegram.messenger.puregram.guard.ContentGuardManager;

public final class PuregramShield {

    private static volatile boolean initialized = false;

    public static synchronized void init() {
        if (!initialized) {
            initialized = true;
            // Preload memory cache
            ContentGuardManager.getInstance();
        }
    }
}
