package doctor_m.client.tardis.portal;

import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * 烘焙网格数据域：单顶点 + 四边形 + 缓存网格。
 *
 * <p>合并自原 PortalVertex / PortalQuad / PortalMesh 三个顶层文件 ——
 * Vertex 和 Quad 是数据原子，Mesh 是聚合容器，三者同属一个抽象域。
 *
 * <p>quad 分两组，纹理集与顶点格式不同，渲染时必须各用各的 VBO / 管线 / Sampler0，
 * 绝不能混进同一个 VBO：
 * <ul>
 * <li>{@link #blockQuads} —— 方块模型：{@code DefaultVertexFormat.BLOCK} +
 * block atlas + CUTOUT_BLOCK 管线；</li>
 * <li>{@link #berQuads} —— BER 内容（箱子/告示牌/床/钟/头颅等的 BlockEntityRenderer 输出）：
 * {@code DefaultVertexFormat.NEW_ENTITY} + entity atlas + entity 管线。</li>
 * </ul>
 *
 * <p>对外引用变化（Java 16+ 嵌套 record 隐式 static，用法与顶层类一致）：
 * <pre>
 *   PortalVertex  →  PortalMesh.Vertex
 *   PortalQuad    →  PortalMesh.Quad
 * </pre>
 */
public final class PortalMesh {

    /**
     * 单个顶点：世界坐标 + 颜色 + UV + packed light + overlay + 法线。（原 PortalVertex）
     *
     * <p>overlay 字段是为 BER 烘焙加的：NEW_ENTITY 顶点格式必须携带 overlay
     * 分量（模型/实体渲染的 UV1 通道）。方块 quad 里它恒为 NO_OVERLAY，
     * BER quad 里由 submitModel 的 overlayCoords 原样捕获。
     */
    public record Vertex(
            float x, float y, float z,
            int color,
            float u, float v,
            int light,
            int overlay,
            float nx, float ny, float nz
    ) {
        public Vertex lerp(Vertex other, float t) {
            return new Vertex(
                    x + (other.x - x) * t,
                    y + (other.y - y) * t,
                    z + (other.z - z) * t,
                    color, // 颜色不插值，取起点
                    u + (other.u - u) * t,
                    v + (other.v - v) * t,
                    light,
                    overlay, // overlay 不插值，取起点
                    nx + (other.nx - nx) * t,
                    ny + (other.ny - ny) * t,
                    nz + (other.nz - nz) * t);
        }
    }

    /**
     * 一个四边形（4 顶点，允许退化）。（原 PortalQuad）
     *
     * <p>不要提供 {@code vertices()} 这类"每次调用新建 4 元素数组"的便捷方法 ——
     * 渲染循环里一帧会遍历成百上千个 quad，那种写法是纯粹的 GC 压力。
     */
    public record Quad(Vertex a, Vertex b, Vertex c, Vertex d) { }

    private final List<Quad> blockQuads;
    private final List<Quad> berQuads;
    private final AABB bounds;

    public PortalMesh(List<Quad> blockQuads, List<Quad> berQuads) {
        this.blockQuads = List.copyOf(blockQuads);
        this.berQuads = List.copyOf(berQuads);
        this.bounds = computeBounds(this.blockQuads, this.berQuads);
    }

    private static AABB computeBounds(List<Quad> blockQuads, List<Quad> berQuads) {
        if (blockQuads.isEmpty() && berQuads.isEmpty()) return new AABB(0, 0, 0, 0, 0, 0);
        // b = {minX, minY, minZ, maxX, maxY, maxZ}
        double[] b = {
                Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE,
                -Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE
        };
        for (Quad q : blockQuads) {
            include(b, q.a());
            include(b, q.b());
            include(b, q.c());
            include(b, q.d());
        }
        for (Quad q : berQuads) {
            include(b, q.a());
            include(b, q.b());
            include(b, q.c());
            include(b, q.d());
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

    /** 方块模型 quad（BLOCK 格式 / block atlas）。 */
    public List<Quad> blockQuads() { return blockQuads; }

    /** BER 内容 quad（NEW_ENTITY 格式 / entity atlas）。 */
    public List<Quad> berQuads() { return berQuads; }

    public AABB bounds() { return bounds; }

    public boolean isEmpty() { return blockQuads.isEmpty() && berQuads.isEmpty(); }
}