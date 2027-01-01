package com.varina.cinecoche;

/** La disponibilidad del mando depende de la sesión, nunca del estado de VLC ni de Safari. */
final class JourneyPolicy {
    private JourneyPolicy() {}
    static boolean keepCpuAwake(boolean ending, boolean screenOn, boolean keepRemoteWhenScreenOff) {
        return !ending && !screenOn && keepRemoteWhenScreenOff;
    }
    static boolean shouldPauseWhenDetached(boolean locked) {
        return !locked;
    }
    static long remaining(long deadline, long now) {
        return deadline == 0 ? 0 : Math.max(0, deadline - now);
    }
}
