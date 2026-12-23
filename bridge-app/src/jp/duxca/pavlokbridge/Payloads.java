package jp.duxca.pavlokbridge;

/** Builds Pavlok 2 stimulus payloads in the PyPav2 wire format. */
final class Payloads {
    private Payloads() {}

    // duration byte: round(ln(sec / 0.104) / 0.075); 0.65s -> 0x18
    static int durationByte(double seconds) {
        return (int) Math.round(Math.log(seconds / 0.104) / 0.075);
    }

    static byte[] zap(int percent, int count) {
        return new byte[]{(byte) (0x80 + count), (byte) percent};
    }

    static byte[] vibrateOrBeep(int percent, int count, double durationOnSec, double gapSec) {
        return new byte[]{
            (byte) (0x80 + count),
            (byte) 0x0C,
            (byte) percent,
            (byte) durationByte(durationOnSec),
            (byte) durationByte(gapSec)
        };
    }

    static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) sb.append(String.format("%02x", b & 0xFF));
        return sb.toString();
    }
}
