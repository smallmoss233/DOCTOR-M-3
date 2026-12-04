package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import doctor_m.client.stp.StpClientState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 门内实体的每帧动态渲染 —— 影世界的"活体"层。
 *
 * <p>与 PortalMesher 的静态烘焙相对：地形/静态 BE 走 revision 触发的 VBO 重烘
 * （低频、贵），实体走<b>每帧</b>重提取重烘焙（高频、便宜）。数据源是
 * {@link StpClientState#injectedEntitiesFor}——<b>按该门对侧维度</b>取注入权威
 * 列表（含 RemotePlayer），驱动来自 StpDeltaStream 增量（服务端 10Hz 真值 →
 * 客户端原版 lerp 插值，tickShadowWorld 的实体 tick 推进）：走路摆臂、游泳摆尾、
 * 物品悬浮旋转、盔甲架姿态全部实时，partialTick 参与 lerp，无 20Hz 抖动。
 * 池化后多门各自取各自对侧维度的实体，互不串画。
 *
 * <p>玩家：prepared level 里的 Player 全部是 StpClientState 用 RemotePlayer
 * 重建的快照玩家（皮肤来自标签列表 PlayerInfo），经 AvatarRenderer 正常提取
 * 渲染，无需特判。原版/模组的真玩家实体不可能出现在隔离的 prepared level 里。
 *
 * <p>管线完全复用 typeQuads 通道：按提交时 RenderType 分组，RT 自带的
 * pipeline()/prepare() 纹理集，addTypeVertex 里的天光压暗同样生效——活体实体
 * 与静态地形在夜晚同步压暗（skyFactor 由调用方按门传入）。顶点是世界坐标，
 * portalCam.viewMatrix 统一变换，与烘焙网格在同一个 FBO 里经深度测试正确合成。
 *
 * <p>纹理时序（26.3 RenderPearl 约束：上传禁止发生在任何 render pass 内）：
 * {@link #prepareLive} 在 pass 打开前以 prepareOnly 模式跑一遍完整捕获，让本帧
 * 涉及的每组 RT 的全部纹理在无 pass 环境下合法完成首次上传；pass 内
 * {@link #renderLive} 再次 prepare 时全部命中缓存。
 *
 * <p>已知取舍（沿承 PortalMesher v1.2）：billboard 类实体朝真实相机而非虚拟
 * 相机；手臂挥动/攻击动画暂无（v2 触发相位）。
 */
public final class PortalEntityRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger(PortalEntityRenderer.class);
    private static final double RENDER_RADIUS = 24.0;
    private static final PortalMesher.PortalBeCollector SUBMIT_BRIDGE = new PortalMesher.PortalBeCollector();
    private static final Set<UUID> REPORTED = ConcurrentHashMap.newKeySet();

    private PortalEntityRenderer() {}

    /**
     * pass 外：一次完整提取+捕获。旧版 prepareOnly 和 render 各跑一遍完整管线
     * （extractEntity + submit ×2/帧/门）——动画计算是实体路径最贵的一步，白算一遍。
     * 返回按 RT 分组的 quad，渲染阶段直接消费。纹理首传仍在此完成（RenderPearl 约束）。
     */
    public static Map<RenderType, List<PortalMesh.Quad>> prepareLive(
            ClientLevel prepared, List<Entity> entities, BlockPos anchor, CameraRenderState camera) {
        Minecraft mc = Minecraft.getInstance();
        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
        float partialTick = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        AABB box = new AABB(
                anchor.getX() - RENDER_RADIUS, anchor.getY() - RENDER_RADIUS, anchor.getZ() - RENDER_RADIUS,
                anchor.getX() + RENDER_RADIUS + 1, anchor.getY() + RENDER_RADIUS + 1, anchor.getZ() + RENDER_RADIUS + 1);
        PortalMesher.Collector collector = new PortalMesher.Collector();
        SUBMIT_BRIDGE.begin(collector);
        for (Entity e : entities) {
            if (e.isRemoved()) continue;
            if (!e.getBoundingBox().intersects(box)) continue;
            try {
                EntityRenderer renderer = dispatcher.getRenderer(e);
                if (renderer == null) continue;
                EntityRenderState state = dispatcher.extractEntity(e, partialTick);
                if (state == null) continue;
                PoseStack pose = new PoseStack();
                pose.translate(e.getX(), e.getY(), e.getZ());
                renderer.submit(state, pose, SUBMIT_BRIDGE, camera);
            } catch (Throwable t) {
                collector.abortPending();
                if (REPORTED.add(e.getUUID())) {
                    LOGGER.error("Portal live entities: failed to bake {} at {}", e.getType(), e.blockPosition(), t);
                }
            }
        }
        Map<RenderType, List<PortalMesh.Quad>> groups = collector.drainTypeQuads();
        for (RenderType rt : groups.keySet()) {
            if (RenderSystem.getCompiledPipeline(rt.pipeline()) != null) {
                rt.prepare();   // 纹理在无 pass 环境完成首传
            }
        }
        return groups;
    }

    /** pass 内：按组绘制，顶点缓冲走 per 门 per RT 缓存。 */
    public static void renderLive(Map<RenderType, List<PortalMesh.Quad>> groups, RenderPass pass,
                                  float skyFactor, Map<RenderType, GpuBuffer> buffers,
                                  Map<RenderType, Integer> caps) {
        for (Map.Entry<RenderType, List<PortalMesh.Quad>> g : groups.entrySet()) {
            drawGroup(pass, g.getKey(), g.getValue(), skyFactor, buffers, caps);
        }
    }

    private static void drawGroup(RenderPass pass, RenderType rt, List<PortalMesh.Quad> quads,
                                  float skyFactor, Map<RenderType, GpuBuffer> buffers,
                                  Map<RenderType, Integer> caps) {
        var compiled = RenderSystem.getCompiledPipeline(rt.pipeline());
        if (compiled == null || quads.isEmpty()) return;
        PreparedRenderType preparedRT = rt.prepare();
        pass.setPipeline(compiled);
        for (PreparedRenderType.Texture t : preparedRT.textures()) {
            pass.setUniform(t.name(), t.textureView(), t.sampler());
        }
        GpuBuffer buffer = uploadTypeBuffer(rt, quads, skyFactor, buffers, caps);
        if (buffer == null) return;
        pass.setVertexBuffer(0, buffer.slice());
        var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        pass.setIndexBuffer(autoIndices.getBuffer(quads.size() * 4), autoIndices.type());
        pass.drawIndexed(quads.size() * 6, 1, 0, 0, 0);
        // 不 close：缓冲留在缓存里下帧复用（内容每帧重传）
    }

    /**
     * 构建并上传本帧顶点；容量够就复用旧缓冲，不够按 2× 扩容重建。
     * 旧版每组每帧 createBuffer + close——每门每帧十几次驱动级分配/释放。
     * 注：若 RenderPearl 的 map 不做帧间隐式同步（写后读），把这里改成双缓冲轮换。
     */
    private static GpuBuffer uploadTypeBuffer(RenderType rt, List<PortalMesh.Quad> quads, float skyFactor,
                                              Map<RenderType, GpuBuffer> buffers, Map<RenderType, Integer> caps) {
        ByteBufferBuilder byteBuffer = new ByteBufferBuilder(quads.size() * 4 * 64);
        try {
            BufferBuilder builder = new BufferBuilder(byteBuffer, PrimitiveTopology.QUADS, rt.format());
            for (PortalMesh.Quad q : quads) {
                PortalViewManager.addTypeVertex(builder, q.a(), skyFactor);
                PortalViewManager.addTypeVertex(builder, q.b(), skyFactor);
                PortalViewManager.addTypeVertex(builder, q.c(), skyFactor);
                PortalViewManager.addTypeVertex(builder, q.d(), skyFactor);
            }
            MeshData data = builder.build();
            if (data == null) return null;
            try {
                int bytes = data.vertexBuffer().remaining();
                GpuBuffer buffer = buffers.get(rt);
                Integer cap = caps.get(rt);
                if (buffer == null || cap == null || cap < bytes) {
                    if (buffer != null) buffer.close();
                    int newCap = Math.max(bytes, cap != null ? cap * 2 : bytes);
                    buffer = RenderSystem.getDevice().createBuffer(() -> "portal_live_vbo", 32 | 8 | 2, newCap);
                    buffers.put(rt, buffer);
                    caps.put(rt, newCap);
                }
                try (var view = buffer.map(false, true)) {
                    var src = data.vertexBuffer();
                    src.position(0);
                    view.data().put(src);
                }
                return buffer;
            } finally {
                data.close();
            }
        } finally {
            byteBuffer.close();
        }
    }
}