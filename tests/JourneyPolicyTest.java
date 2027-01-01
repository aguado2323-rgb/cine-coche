package com.varina.cinecoche;

public class JourneyPolicyTest {
    private static void require(boolean value) {
        if (!value) throw new AssertionError("Journey policy");
    }
    public static void main(String[] args) {
        require(JourneyPolicy.keepCpuAwake(false, false, true));
        require(!JourneyPolicy.keepCpuAwake(false, true, true));
        require(!JourneyPolicy.keepCpuAwake(false, false, false));
        require(!JourneyPolicy.keepCpuAwake(true, false, true));
        require(JourneyPolicy.shouldPauseWhenDetached(false));
        require(!JourneyPolicy.shouldPauseWhenDetached(true));
        require(JourneyPolicy.remaining(90000, 30000) == 60000);
        require(JourneyPolicy.remaining(90000, 90001) == 0);
        require(JourneyPolicy.remaining(0, 90001) == 0);
        System.out.println("JourneyPolicy OK");
    }
}
