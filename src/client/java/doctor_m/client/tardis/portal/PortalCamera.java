package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import doctor_m.client.tardis.portal.PortalDoorHole.DoorHole;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * 穿门视角域：虚拟相机 + 钉洞视锥 + 离屏渲染目标。
 *
 * <p>合并自原 PortalCamera / PortalFrustum / PortalFramebuffer 三个顶层文件 ——
 * 三者共同构成"一次穿门渲染的视角端"：
 * Camera 由门洞几何派生，Frustum 由 Camera + 远程门洞派生（构造签名直接吃 PortalCamera），
 * Framebuffer 是该视角的输出画布。
 *
 * <p>对外引用变化：
 * <pre>
 *   PortalFrustum      →  PortalCamera.Frustum
 *   PortalFramebuffer  →  PortalCamera.Framebuffer
 * </pre>
 */
public final class PortalCamera {

    private static final Vec3 WORLD_UP = new Vec3(0, 1, 0);

    public final Vec3 position;
    public final Vec3 forward;
    public final Vec3 right;
    public final Vec3 up;

    /** 世界 → 视图空间的变换矩阵（相机朝 -Z 看），供 DynamicTransforms 使用。 */
    public final Matrix4f viewMatrix;

    public PortalCamera(DoorHole localHole, Direction localFacing,
                        DoorHole remoteHole, Direction remoteFacing,
                        Vec3 playerPos) {
        Vec3 localCenter = centerOf(localHole);
        Vec3 remoteCenter = centerOf(remoteHole);

        Vec3 fA = dirVec(localFacing);
        Vec3 fB = dirVec(remoteFacing);
        Vec3 rA = dirVec(localFacing.getClockWise());
        Vec3 rB = dirVec(remoteFacing.getClockWise());

        Vec3 rel = playerPos.subtract(localCenter);
        double w = rel.dot(fA);
        double u = rel.dot(rA);
        double v = rel.dot(WORLD_UP);

        // 映射约定 —— 由 TardisTeleporter 推导（终审依据）：
        // interiorFacing == exteriorFacing == F（TardisManager.createNewTardis），
        // computeTeleportYRot 给出 yaw' = yaw + 180°，
        // 即穿门映射 = 绕竖直轴 180° 旋转：(u,v,w) → (-u, +v, -w)。
        // 两门正面同向（都朝玩家使用侧），rB 与 rA 为同一世界方向向量，
        // 故相机位置 = remoteCenter - rA·u + up·v - F·w。
        // forward 恒为 remoteFacing：视锥钉洞方案下图像只取决于相机位置，
        // 朝向不影响合成正确性（Frustum 与 viewMatrix 用同一 basis，自洽）。
        this.position = remoteCenter
                .add(rB.scale(-u))
                .add(WORLD_UP.scale(v))
                .add(fB.scale(-w));

        this.forward = fB;
        this.right = rB.scale(-1);
        this.up = WORLD_UP;

        this.viewMatrix = new Matrix4f().lookAt(
                (float) position.x, (float) position.y, (float) position.z,
                (float) (position.x + forward.x),
                (float) (position.y + forward.y),
                (float) (position.z + forward.z),
                (float) up.x, (float) up.y, (float) up.z);
    }

    private static Vec3 centerOf(DoorHole hole) {
        return hole.tl().add(hole.tr()).add(hole.br()).add(hole.bl()).scale(0.25);
    }

    private static Vec3 dirVec(Direction dir) {
        return new Vec3(dir.getStepX(), dir.getStepY(), dir.getStepZ());
    }

    // =========================================================================
    // 嵌套：钉洞视锥（原 PortalFrustum）
    // =========================================================================

    public static final class Frustum {

        public final Matrix4f projectionMatrix;

        /** false 表示视锥无效，当前视角已超出安全范围，应跳过渲染 */
        public final boolean valid;

        /** near 相对门洞平面的回退量，避免角点恰好压在 near 上产生边界锯齿 */
        private static final float NEAR_BACKOFF = 0.005f;

        /** 玩家贴门到这个距离以内就停渲（穿门语义，fade 会盖住） */
        private static final float MIN_PLANE_DIST = 0.02f;

        public Frustum(PortalCamera cam, DoorHole remoteHole, float far) {
            this(cam.position, cam.forward, cam.right, cam.up, remoteHole, far);
        }

        public Frustum(Vec3 camPos, Vec3 camForward, Vec3 camRight, Vec3 camUp,
                       DoorHole remoteHole, float far) {
            Vec3 tl = remoteHole.tl();
            Vec3 tr = remoteHole.tr();
            Vec3 br = remoteHole.br();
            Vec3 bl = remoteHole.bl();

            Matrix4f view = new Matrix4f().setLookAt(
                    (float) camPos.x, (float) camPos.y, (float) camPos.z,
                    (float) (camPos.x + camForward.x),
                    (float) (camPos.y + camForward.y),
                    (float) (camPos.z + camForward.z),
                    (float) camUp.x, (float) camUp.y, (float) camUp.z);

            Vec3 holeCenter = tl.add(tr).add(br).add(bl).scale(0.25);
            Vec3 fwd = new Vec3(camForward.x, camForward.y, camForward.z);
            float planeDist = (float) holeCenter.subtract(camPos).dot(fwd);
            if (planeDist < MIN_PLANE_DIST) {
                this.projectionMatrix = new Matrix4f();
                this.valid = false;
                return;
            }

            float near = planeDist - NEAR_BACKOFF;
            float farClamped = Math.max(far, near + 0.01f);

            float left = Float.POSITIVE_INFINITY, right = Float.NEGATIVE_INFINITY;
            float bottom = Float.POSITIVE_INFINITY, top = Float.NEGATIVE_INFINITY;
            Vec3[] corners = { tl, tr, br, bl };
            for (Vec3 corner : corners) {
                Vector3f v = view.transformPosition(corner.toVector3f());

                // 角点落在 near 之上（即相机已贴近/穿过门平面）→ 作废
                if (-v.z <= near) {
                    this.projectionMatrix = new Matrix4f();
                    this.valid = false;
                    return;
                }

                float px = v.x * near / -v.z;
                float py = v.y * near / -v.z;
                if (px < left)  left = px;
                if (px > right) right = px;
                if (py < bottom) bottom = py;
                if (py > top)    top = py;
            }

            this.projectionMatrix = frustumReversedZ(left, right, bottom, top, near, farClamped);
            this.valid = true;
        }

        private static Matrix4f frustumReversedZ(float l, float r, float b, float t, float n, float f) {
            Matrix4f m = new Matrix4f();
            m.m00(2f * n / (r - l));
            m.m20((r + l) / (r - l));
            m.m11(2f * n / (t - b));
            m.m21((t + b) / (t - b));
            m.m22(n / (f - n));
            m.m32(f * n / (f - n));
            m.m23(-1f);
            m.m33(0f);
            return m;
        }
    }

    // =========================================================================
    // 嵌套：离屏渲染目标（原 PortalFramebuffer）
    // =========================================================================

    public static final class Framebuffer {

        private final TextureTarget target;

        public Framebuffer() {
            this.target = new TextureTarget("Tardis_Portal_Target", 1920, 1080,
                    GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
        }

        public void resize(int width, int height) {
            if (target.width != width || target.height != height) {
                target.resize(width, height);
            }
        }

        public TextureTarget getTarget() { return target; }

        /** 注意：26.3 的 getColorTextureView() 实际是 @Nullable，destroy() 后为 null。 */
        public GpuTextureView getColorTextureView() {
            return target.getColorTextureView();
        }

        public void destroy() {
            target.destroyBuffers();
        }
    }
}