package me.cortex.voxy.client.compat.distant;

import me.cortex.voxy.client.core.rendering.Viewport;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * Frustum tests for the distant meshes (Create, beacons), in camera-relative blocks. Only the four side planes are used:
 * they meet at the camera, so they also reject what is behind it, and unlike the depth planes they do not depend on the
 * projection's depth range (a plane of an infinite projection can be NaN, which every comparison here treats as inside).
 */
public final class DistantCulling {
    private DistantCulling() {}

    /** True when the box is certainly off screen. */
    public static boolean boxOutside(Viewport<?> viewport, double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ) {
        return boxOutside(viewport.frustumPlanes, (float) minX, (float) minY, (float) minZ,
                (float) maxX, (float) maxY, (float) maxZ);
    }

    static boolean boxOutside(Vector4f[] planes, float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        for (int i = 0; i < 4; i++) {
            Vector4f p = planes[i];
            //The corner furthest along the plane's normal
            float x = p.x < 0 ? minX : maxX, y = p.y < 0 ? minY : maxY, z = p.z < 0 ? minZ : maxZ;
            if (p.x * x + p.y * y + p.z * z + p.w < 0.0f) return true;
        }
        return false;
    }

    /** True when the mesh, drawn unrotated at (dx, dy, dz) from the camera, is certainly off screen. */
    public static boolean meshOutside(Viewport<?> viewport, DistantMesh mesh, double dx, double dy, double dz) {
        return boxOutside(viewport, dx + mesh.minX, dy + mesh.minY, dz + mesh.minZ,
                dx + mesh.maxX, dy + mesh.maxY, dz + mesh.maxZ);
    }

    /**
     * The same for a mesh with its own transform (contraptions, trains), through its bounding sphere grown by
     * {@code margin} blocks.
     */
    public static boolean meshOutside(Viewport<?> viewport, DistantMesh mesh, Matrix4f local,
                                      double dx, double dy, double dz, float margin) {
        float cx = (mesh.minX + mesh.maxX) * 0.5f, cy = (mesh.minY + mesh.maxY) * 0.5f, cz = (mesh.minZ + mesh.maxZ) * 0.5f;
        float ex = mesh.maxX - cx, ey = mesh.maxY - cy, ez = mesh.maxZ - cz;
        float scale = (float) Math.sqrt(Math.max(local.m00() * local.m00() + local.m01() * local.m01() + local.m02() * local.m02(),
                Math.max(local.m10() * local.m10() + local.m11() * local.m11() + local.m12() * local.m12(),
                        local.m20() * local.m20() + local.m21() * local.m21() + local.m22() * local.m22())));
        float radius = (float) Math.sqrt(ex * ex + ey * ey + ez * ez) * scale + margin;
        double x = dx + local.m00() * cx + local.m10() * cy + local.m20() * cz + local.m30();
        double y = dy + local.m01() * cx + local.m11() * cy + local.m21() * cz + local.m31();
        double z = dz + local.m02() * cx + local.m12() * cy + local.m22() * cz + local.m32();
        return sphereOutside(viewport.frustumPlanes, x, y, z, radius);
    }

    static boolean sphereOutside(Vector4f[] planes, double x, double y, double z, float radius) {
        for (int i = 0; i < 4; i++) {
            Vector4f p = planes[i];
            //The viewport's planes are not normalised (FrustumIntersection.set(matrix, false))
            double length = Math.sqrt(p.x * p.x + p.y * p.y + p.z * p.z);
            if (p.x * x + p.y * y + p.z * z + p.w < -radius * length) return true;
        }
        return false;
    }
}
