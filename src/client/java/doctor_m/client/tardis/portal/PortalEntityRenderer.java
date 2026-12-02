package doctor_m.client.tardis.portal;

import com.mojang.blaze3d.systems.RenderSystem;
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
 * {@link StpClientState#injectedEntities()}（注入权威列表，含 RemotePlayer），
 * 驱动来自 StpDeltaStream 增量（服务端 10Hz 真值 → 客户端原版 lerp 插值，
 * tickShadowWorld 的实体 tick 推进）：走路摆臂、游泳摆尾、物品悬浮旋转、
 * 盔甲架姿态全部实时，partialTick 参与 lerp，无 20Hz 抖动。
 *
 * <p>玩家：prepared level 里的 Player 全部是 StpClientState 用 RemotePlayer
 * 重建的快照玩家（皮肤来自标签列表 PlayerInfo），经 AvatarRenderer 正常提取
 * 渲染，无需特判。原版/模组的真玩家实体不可能出现在隔离的 prepared level 里。
 *
 * <p>管线完全复用 typeQuads 通道：按提交时 RenderType 分组，RT 自带的
 * pipeline()/prepare() 纹理集，addTypeVertex 里的天光压暗同样生效——活体实体
 * 与静态地形在夜晚同步压暗。顶点是世界坐标，portalCam.viewMatrix 统一变换，
 * 与烘焙网格在同一个 FBO 里经深度测试正确合成。
 *
 * <p>纹理时序（26.3 RenderPearl 约束：上传禁止发生在任何 render pass 内）：
 * {@link #prepareLive} 在 pass 打开前以 prepareOnly 模式跑一遍完整捕获，
 * 让本帧涉及的每组 RT 的全部纹理（基础皮肤/变体/图层，原版或模组一律适用）
 * 在无 pass 环境下合法完成首次上传；pass 内 {@link #renderLive} 再次 prepare
 * 时全部命中缓存。与静态网格 pass 前 rt.prepare() 循环（PortalViewManager
 * .doRenderToTarget）同款模式。
 *
 * <p>已知取舍（沿承 PortalMesher v1.2）：billboard 类实体朝真实相机而非虚拟
 * 相机；手臂挥动/攻击动画暂无（v2 触发相位）。
 */
public final class PortalEntityRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger(PortalEntityRenderer.class);

    private PortalEntityRenderer() {}

    private static final double RENDER_RADIUS = 24.0;

    private static final PortalMesher.PortalBeCollector SUBMIT_BRIDGE = new PortalMesher.PortalBeCollector();

    private static final Set<UUID> REPORTED = ConcurrentHashMap.newKeySet();

    /**
     * 预备入口：在离屏 RenderPass 打开之前调用。
     *
     * <p>与 {@link #renderLive} 走<b>完全相同</b>的实体遍历/提取/提交路径
     * （纯 CPU 侧烘焙，与 GPU pass 无关），但只对每组 RenderType 执行
     * prepare()——RT 引用的全部纹理在无 pass 打开时合法完成首次 GPU 上传。
     * prepare 只需要 RT（纹理集），不需要几何数据，因此 prepareOnly 分支
     * 早于一切 pass 操作与 VBO 构建。
     *
     * <p>代价：每门每帧多一遍实体捕获（CPU 提取）。门边实体通常个位数，
     * 可忽略；实体规模上来后可重构为 capture→prepare→execute 三段复用捕获
     * 结果（原版 extract→prepare→execute 的完整同构），属后续清理项。
     */
    public static void prepareLive(ClientLevel prepared, BlockPos anchor, CameraRenderState camera) {
        renderLive(prepared, anchor, null, camera, true);
    }

    /**
     * 在离屏 RenderPass 内调用：把锚点周围实体的本帧渲染输出烘焙并绘入 FBO。
     * 必须在网格 pass 之后、pass 关闭之前。
     *
     * <p>prepareOnly=true 时 {@code pass} 可为 null——只构建 RT 分组并逐组
     * prepare（纹理预热），不触碰 pass、不构建 VBO。
     */
    public static void renderLive(ClientLevel prepared, BlockPos anchor, RenderPass pass,
                                  CameraRenderState camera, boolean prepareOnly) {
        Minecraft mc = Minecraft.getInstance();
        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
        float partialTick = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);

        AABB box = new AABB(
                anchor.getX() - RENDER_RADIUS,
                anchor.getY() - RENDER_RADIUS,
                anchor.getZ() - RENDER_RADIUS,
                anchor.getX() + RENDER_RADIUS + 1,
                anchor.getY() + RENDER_RADIUS + 1,
                anchor.getZ() + RENDER_RADIUS + 1);

        PortalMesher.Collector collector = new PortalMesher.Collector();
        SUBMIT_BRIDGE.begin(collector);
        for (Entity e : StpClientState.injectedEntities()) {
            if (e.isRemoved()) continue;
            if (!e.getBoundingBox().intersects(box)) continue;
            try {
                EntityRenderer renderer = dispatcher.getRenderer(e);
                if (renderer == null) continue;
                EntityRenderState state = dispatcher.extractEntity(e, partialTick);
                PoseStack pose = new PoseStack();
                pose.translate(e.getX(), e.getY(), e.getZ());
                renderer.submit(state, pose, SUBMIT_BRIDGE, camera);
            } catch (Throwable t) {
                collector.abortPending(); // 丢弃半顶点，防污染 RT 分组
                if (REPORTED.add(e.getUUID())) {
                    LOGGER.error("Portal live entities: failed to bake {} at {}", e.getType(), e.blockPosition(), t);
                }
            }
        }

        for (Map.Entry<RenderType, List<PortalMesh.Quad>> group : collector.drainTypeQuads().entrySet()) {
            drawGroup(pass, group.getKey(), group.getValue(), prepareOnly);
        }
    }

    private static void drawGroup(RenderPass pass, RenderType rt, List<PortalMesh.Quad> quads,
                                  boolean prepareOnly) {
        var compiled = RenderSystem.getCompiledPipeline(rt.pipeline());
        if (compiled == null || quads.isEmpty()) return;
        if (prepareOnly) {
            // 无 pass 打开：本 RT 引用的全部纹理在此合法完成首次上传。
            // 必须早于一切 pass.xxx 调用——prepare 只需 RT（纹理集），不需几何。
            rt.prepare();
            return;
        }
        PreparedRenderType preparedRT = rt.prepare();
        pass.setPipeline(compiled);
        for (PreparedRenderType.Texture t : preparedRT.textures()) {
            pass.setUniform(t.name(), t.textureView(), t.sampler());
        }
        GpuBuffer buffer = PortalViewManager.buildTypeBuffer(rt, quads);
        if (buffer == null) return;
        try {
            pass.setVertexBuffer(0, buffer.slice());
            var autoIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            pass.setIndexBuffer(autoIndices.getBuffer(quads.size() * 4), autoIndices.type());
            pass.drawIndexed(quads.size() * 6, 1, 0, 0, 0);
        } finally {
            buffer.close();
        }
    }
}