package contour.terrain;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

/** One ImprovedNoise octave. Only the gradient Y coordinate is smeared, never the interpolation weight. */
final class ImprovedColumn {
    private final ImprovedNoise noise;
    private final byte[] permutation;
    private final int[][] gradients;
    private final double[] gx = new double[8], gy = new double[8], gz = new double[8];
    private double dx, dz, sx, sz;
    private int px, qx, iz, previous;

    ImprovedColumn(ImprovedNoise noise, byte[] permutation, int[][] gradients) {
        this.noise = noise;
        this.permutation = permutation;
        this.gradients = gradients;
    }

    void start(double x, double z) {
        double tx = PerlinNoise.wrap(x) + noise.xo;
        double tz = PerlinNoise.wrap(z) + noise.zo;
        int ix = Mth.floor(tx);
        iz = Mth.floor(tz);
        dx = tx - ix;
        dz = tz - iz;
        sx = Mth.smoothstep(dx);
        sz = Mth.smoothstep(dz);
        px = p(ix);
        qx = p(ix + 1);
        previous = Integer.MIN_VALUE;
    }

    double sample(double y, double scale, double max) {
        double ty = PerlinNoise.wrap(y) + noise.yo;
        int iy = Mth.floor(ty);
        if (previous != iy) {
            pair(0, p(px + iy) + iz, dx);
            pair(1, p(qx + iy) + iz, dx - 1.0);
            pair(2, p(px + iy + 1) + iz, dx);
            pair(3, p(qx + iy + 1) + iz, dx - 1.0);
            previous = iy;
        }
        double fraction = ty - iy;
        double adjustment = 0.0;
        if (scale != 0.0) {
            double limited = max >= 0.0 && max < fraction ? max : fraction;
            adjustment = Mth.floor(limited / scale + 1.0E-7F) * scale;
        }
        double dy = fraction - adjustment;
        return Mth.lerp3(sx, Mth.smoothstep(fraction), sz,
                dot(0, dy), dot(1, dy), dot(2, dy - 1.0), dot(3, dy - 1.0),
                dot(4, dy), dot(5, dy), dot(6, dy - 1.0), dot(7, dy - 1.0));
    }

    private int p(int index) { return permutation[index & 255] & 255; }

    private void pair(int corner, int index, double x) {
        gradient(corner, index, x, dz);
        gradient(corner + 4, index + 1, x, dz - 1.0);
    }

    private void gradient(int corner, int index, double x, double z) {
        int[] g = gradients[p(index) & 15];
        gx[corner] = g[0] * x;
        gy[corner] = g[1];
        gz[corner] = g[2] * z;
    }

    private double dot(int corner, double y) {
        return (gx[corner] + gy[corner] * y) + gz[corner];
    }
}
