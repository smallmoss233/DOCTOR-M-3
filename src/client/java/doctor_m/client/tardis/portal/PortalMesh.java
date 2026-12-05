package doctor_m.client.tardis.portal;

import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.world.phys.AABB;
import java.util.List;
import java.util.Map;

/**
 * 烘焙网格数据域：单顶点 + 四边形 + 缓存网格。
 *
 * <p>合并自原 PortalVertex / PortalQuad / PortalMesh 三个顶层文件 ——
 * Vertex 和 Quad 是数据原子，Mesh 是聚合容器，三者同属一个抽象域。
 *
 * <p>顶点分两大类捕获，渲染时绝不能混进同一个 VBO：
 * <ul>
 * <li>{@link #blockQuads} —— 地形方块模型（chunk 热路径，无 RenderType 概念），
 * 固定走 CUTOUT_BLOCK 管线 + block atlas + {@code DefaultVertexFormat.BLOCK}；</li>
 * <li>{@link #typeQuads} —— 按 RenderType 分组的输出：BER 输出 + 半透明地形
 * quad（{@link #translucentType()} 桶，PortalMesher 按 state 家族分桶、
 * 桶内锚点降序预排）。每组渲染时使用 RT 自己的 pipeline() / format() /
 * prepare() 纹理集（Sampler0 图集 / Sampler1 overlay / Sampler2 lightmap），
 * 管线·图集·顶点格式三要素与 vanilla 一致：entity 系 RT 归各自纹理 sheet，
 * cutoutMovingBlock / translucentMovingBlock 等归 block 管线 + block atlas
 * （基岩模型类 BER 的 UV 本就是最终 atlas 坐标），淡出半透明由
 * TRANSLUCENT_BLOCK 的混合状态真实生效。</li>
 * </ul>
 *
 * <p>对外引用变化（Java 16+ 嵌套 record 隐式 static，用法与顶层类一致）：
 * <pre>
 * PortalVertex → PortalMesh.Vertex
 * PortalQuad → PortalMesh.Quad
 * </pre>
 */
public final class PortalMesh {

    /**
     * 单个顶点：世界坐标 + 颜色 + UV + packed light + overlay + 法线。（原 PortalVertex）
     *
     * <p>overlay 字段是模型/实体渲染的 UV1 通道：BLOCK 格式的构建器会静默忽略它
     * （地形路径已验证），ENTITY 格式按捕获原值写入。方块 quad 里恒为 NO_OVERLAY，
     * BER quad 里由 submitModel 的 overlayCoords 原样捕获。
     */
    public record Vertex(
            float x, float y, float z,
            int color,
            float u, float v,
            int light, int overlay,
            float nx, float ny, float nz
    ) {
        public Vertex lerp(Vertex other, float t) {
            return new Vertex(
                    x + (other.x - x) * t,
                    y + (other.y - y) * t,
                    z + (other.z - z) * t,
                    color,                              // 颜色不插值，取起点
                    u + (other.u - u) * t,
                    v + (other.v - v) * t,
                    light,
                    overlay,                            // overlay 不插值，取起点
                    nx + (other.nx - nx) * t,
                    ny + (other.ny - ny) * t,
                    nz + (other.nz - nz) * t);
        }
    }

    /** 一个四边形（4 顶点，允许退化）。（原 PortalQuad）
     *
     * <p>不要提供 {@code vertices()} 这类"每次调用新建 4 元素数组"的便捷方法 ——
     * 渲染循环里一帧会遍历成百上千个 quad，那种写法是纯粹的 GC 压力。
     */
    public record Quad(Vertex a, Vertex b, Vertex c, Vertex d) {
    }

    private final List<Quad> blockQuads;
    private final Map<RenderType, List<Quad>> typeQuads;
    private final AABB bounds;

    public PortalMesh(List<Quad> blockQuads, Map<RenderType, List<Quad>> typeQuads) {
        this.blockQuads = List.copyOf(blockQuads);
        this.typeQuads = Map.copyOf(typeQuads);
        this.bounds = computeBounds(this.blockQuads, this.typeQuads);
    }

    private static AABB computeBounds(List<Quad> blockQuads, Map<RenderType, List<Quad>> typeQuads) {
        if (blockQuads.isEmpty() && typeQuads.isEmpty()) return new AABB(0, 0, 0, 0, 0, 0);
        // b = {minX, minY, minZ, maxX, maxY, maxZ}
        double[] b = {
                Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE,
                -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE
        };
        for (Quad q : blockQuads) {
            include(b, q.a()); include(b, q.b()); include(b, q.c()); include(b, q.d());
        }
        for (List<Quad> quads : typeQuads.values()) {
            for (Quad q : quads) {
                include(b, q.a()); include(b, q.b()); include(b, q.c()); include(b, q.d());
            }
        }
        return new AABB(b[0], b[1], b[2], b[3], b[4], b[5]);
    }

    private static void include(double[] b, Vertex v) {
        if (v.x() < b[0]) b[0] = v.x();
        if (v.y() < b[1]) b[1] = v.y();
        if (v.z() < b[2]) b[2] = v.z();
        if (v.x() > b[3]) b[3] = v.x();
        if (v.y() > b[4]) b[4] = v.y();
        if (v.z() > b[5]) b[5] = v.z();
    }

    /** 地形方块 quad（BLOCK 格式 / block atlas / CUTOUT_BLOCK 管线）。 */
    public List<Quad> blockQuads() {
        return blockQuads;
    }

    /** 分组 quad（BER 输出 + 半透明地形桶），键为 vanilla memoize 的稳定 RT 实例。 */
    public Map<RenderType, List<Quad>> typeQuads() {
        return typeQuads;
    }

    public AABB bounds() {
        return bounds;
    }

    public boolean isEmpty() {
        return blockQuads.isEmpty() && typeQuads.isEmpty();
    }

    // ===== 本轮修正：26.3 RenderType 无静态工厂，translucent 在 RenderTypes =====
    private static final RenderType TRANSLUCENT_TYPE = RenderTypes.translucentMovingBlock();

    public static RenderType translucentType() { return TRANSLUCENT_TYPE; }

}