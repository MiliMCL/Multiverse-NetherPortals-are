package org.mvplugins.multiverse.netherportals.utils;

import com.dumptruckman.minecraft.util.Logging;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.PortalType;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.external.jakarta.inject.Inject;
import org.mvplugins.multiverse.netherportals.MultiverseNetherPortals;
import org.mvplugins.multiverse.netherportals.runnables.PlayerTouchingPortalTask;
import org.jvnet.hk2.annotations.Service;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class MVEventRecord {
    private final MultiverseNetherPortals plugin;

    /**
     * 记录站在传送门中的玩家。值为平台 {@code ScheduledTask}，使用并发容器是因为
     * 区域线程上的事件回调与异步补全线程可能同时读取。
     */
    private final Map<UUID, ScheduledTask> ender;
    private final Map<UUID, ScheduledTask> nether;

    @Inject
    MVEventRecord(MultiverseNetherPortals plugin) {
        this.plugin = plugin;
        this.ender = new ConcurrentHashMap<>();
        this.nether = new ConcurrentHashMap<>();
    }

    private Map<UUID, ScheduledTask> getPortalRecord(PortalType type) {
        switch (type) {
            case ENDER:
                return this.ender;
            case NETHER:
                return this.nether;
            default:
                throw new IllegalArgumentException();
        }
    }

    /**
     * Checks whether the given Player UUID is present in the specified
     * PortalType's event record.
     *
     * @param portalType {@code PortalType.ENDER} or {@code PortalType.NETHER}.
     * @param uuid       The UUID to check.
     * @return           True if the UUID is present in the event record.
     */
    public boolean isInRecord(PortalType portalType, UUID uuid) {
        Map<UUID, ScheduledTask> portalRecord = this.getPortalRecord(portalType);
        return portalRecord.containsKey(uuid);
    }

    /**
     * Adds the given Player UUID to the specified PortalType's event record.
     * <p>
     * 原实现使用 {@code runTaskTimer(plugin, 200, 200)} 注册周期任务，但 Arbor-re（Folia 系）
     * 的 CraftScheduler 已无条件禁用同步任务接口，该调用必然抛出 {@link UnsupportedOperationException}；
     * 且玩家位置/方块只能在其所属区域线程访问，全局 tick 线程并不安全。因此改为通过玩家的
     * {@code EntityScheduler} 在玩家区域线程上每 200 tick 轮询一次，首次延迟沿用原来的 200 tick 语义。
     * <p>
     * 不再依赖 {@code EntityPortalExitEvent} 清理记录：该事件在 Arbor-re 上不会触发，
     * 由轮询自行判断玩家是否已离开传送门。
     *
     * @param portalType {@code PortalType.ENDER} or {@code PortalType.NETHER}.
     * @param uuid       The UUID to add to the event record.
     */
    public void addToRecord(PortalType portalType, UUID uuid) {
        Map<UUID, ScheduledTask> portalRecord = this.getPortalRecord(portalType);

        if (portalRecord.containsKey(uuid)) {
            return;
        }

        Player player = Bukkit.getPlayer(uuid);
        if (player == null || !player.isOnline()) {
            return;
        }

        try {
            ScheduledTask task = player.getScheduler().runAtFixedRate(
                    this.plugin,
                    new PlayerTouchingPortalTask(this, portalType, uuid),
                    // 玩家退出/实体失效时清理记录，避免残留。
                    () -> this.removeFromRecord(portalType, uuid),
                    200L,
                    200L);
            ScheduledTask previous = portalRecord.putIfAbsent(uuid, task);
            if (previous != null) {
                // 并发下已有其它回调抢先登记，取消本次多余的轮询。
                cancelQuietly(task);
            }
        } catch (RuntimeException | LinkageError e) {
            Logging.fine("无法为 %s 启动传送门站立状态轮询：%s", player.getName(), e.getMessage());
        }
    }

    /**
     * Removes the given Player UUID from the specified PortalType's event record
     * if present. Additionally, the task made when adding the UUID to the event
     * record will be cancelled.
     *
     * @param portalType {@code PortalType.ENDER} or {@code PortalType.NETHER}.
     * @param uuid       The UUID to remove from the event record.
     */
    public void removeFromRecord(PortalType portalType, UUID uuid) {
        ScheduledTask task = this.getPortalRecord(portalType).remove(uuid);
        if (task != null) {
            cancelQuietly(task);
        }
    }

    private static void cancelQuietly(ScheduledTask task) {
        try {
            task.cancel();
        } catch (RuntimeException | LinkageError ignored) {
            // 任务可能已被平台取消或玩家已下线，无需处理。
        }
    }
}
