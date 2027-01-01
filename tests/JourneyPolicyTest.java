package com.varina.cinecoche;

public class JourneyPolicyTest {
    private static void require(boolean value) {
        if (!value) throw new AssertionError("Journey policy");
    }
    public static void main(String[] args) throws Exception {
        var ext = java.util.Set.of("mp4");
        require(Transfer.valid("Viaje.MP4", 3, ext));
        require(!Transfer.valid("../a.mp4", 3, ext));
        require(!Transfer.valid("a.mp4", 0, ext));
        var out = new java.io.ByteArrayOutputStream();
        Transfer.copy(new java.io.ByteArrayInputStream(new byte[70000]),out,66000,()->false);
        require(out.size()==66000);
        try { Transfer.copy(new java.io.ByteArrayInputStream(new byte[1]),out,2,()->false); throw new AssertionError(); } catch(java.io.EOFException expected) { }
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
