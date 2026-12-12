import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/**
 * Times Argon2id key derivation with the same library and call shape as Amicorum's Kdf.derive.
 * Args: pairs of memoryKiB:iterations, then the number of runs per pair.
 */
public class Bench {
    public static void main(String[] args) {
        int runs = Integer.parseInt(args[args.length - 1]);
        byte[] salt = new byte[16];
        byte[] pass = "correct horse battery staple".getBytes();
        derive(1024, 1, salt, pass); // warm-up
        for (int a = 0; a < args.length - 1; a++) {
            String[] p = args[a].split(":");
            int mem = Integer.parseInt(p[0]);
            int it = Integer.parseInt(p[1]);
            long[] ms = new long[runs];
            for (int r = 0; r < runs; r++) {
                long t0 = System.nanoTime();
                derive(mem, it, salt, pass);
                ms[r] = (System.nanoTime() - t0) / 1_000_000;
            }
            java.util.Arrays.sort(ms);
            StringBuilder sb = new StringBuilder();
            for (long m : ms) sb.append(m).append(' ');
            System.out.println("m=" + mem + " t=" + it + " median_ms=" + ms[runs / 2] + " all=" + sb.toString().trim());
        }
    }

    static byte[] derive(int memKiB, int iterations, byte[] salt, byte[] pass) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(memKiB)
                .withIterations(iterations)
                .withParallelism(1)
                .withSalt(salt)
                .build();
        Argon2BytesGenerator gen = new Argon2BytesGenerator();
        gen.init(params);
        byte[] out = new byte[32];
        gen.generateBytes(pass, out);
        return out;
    }
}
