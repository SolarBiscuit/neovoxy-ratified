package me.cortex.voxy.client.compat.distant;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.util.Random;

/**
 * verifyCulling (1.47.0): against the same unnormalised planes the viewport has, nothing with a visible point may be
 * rejected, and most of what is off screen must be.
 */
public class CullingVerification {
    public static void main(String[] args) throws Exception {
        var field = FrustumIntersection.class.getDeclaredField("planes");
        field.setAccessible(true);
        var random = new Random(11);
        var clip = new Vector4f();
        int visible = 0, offScreen = 0, boxRejected = 0, sphereRejected = 0;
        for (int round = 0; round < 400; round++) {
            boolean infinite = (round & 1) == 0;
            var mvp = new Matrix4f().perspective((float) Math.toRadians(20 + random.nextInt(100)),
                            0.5f + random.nextFloat() * 2.5f, 0.05f, infinite ? Float.POSITIVE_INFINITY : 4096f, (round & 2) == 0)
                    .rotateX((random.nextFloat() - 0.5f) * 3f).rotateY(random.nextFloat() * 7f);
            var planes = (Vector4f[]) field.get(new FrustumIntersection().set(mvp, false));
            for (int i = 0; i < 500; i++) {
                float x = random.nextFloat(-600, 600), y = random.nextFloat(-200, 200), z = random.nextFloat(-600, 600);
                float sx = random.nextFloat(1, 40), sy = random.nextFloat(1, 40), sz = random.nextFloat(1, 40);
                boolean seen = false;
                for (int corner = 0; corner < 125 && !seen; corner++) {
                    clip.set(x + sx * (corner % 5) / 4f, y + sy * (corner / 5 % 5) / 4f, z + sz * (corner / 25) / 4f, 1);
                    mvp.transform(clip);
                    seen = clip.w > 0.05f && Math.abs(clip.x) < clip.w && Math.abs(clip.y) < clip.w;
                }
                boolean box = DistantCulling.boxOutside(planes, x, y, z, x + sx, y + sy, z + sz);
                boolean sphere = DistantCulling.sphereOutside(planes, x + sx / 2, y + sy / 2, z + sz / 2,
                        (float) Math.sqrt(sx * sx + sy * sy + sz * sz) / 2);
                if (seen) {
                    visible++;
                    if (box || sphere) {
                        System.out.println("FAILED: visible mesh culled (box " + box + ", sphere " + sphere + ")");
                        System.exit(1);
                    }
                } else {
                    offScreen++;
                    if (box) boxRejected++;
                    if (sphere) sphereRejected++;
                }
            }
        }
        if (boxRejected < offScreen * 0.8 || sphereRejected < offScreen * 0.6) {
            System.out.println("FAILED: culling rejects too little: " + boxRejected + " and " + sphereRejected + " of " + offScreen);
            System.exit(1);
        }
        System.out.println("OK: " + visible + " visible meshes kept, " + boxRejected + " (box) and " + sphereRejected
                + " (sphere) of " + offScreen + " off-screen ones culled");
    }
}
