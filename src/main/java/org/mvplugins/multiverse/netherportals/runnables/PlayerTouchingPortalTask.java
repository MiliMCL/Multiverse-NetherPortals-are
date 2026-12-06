package org.mvplugins.multiverse.netherportals.runnables;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.PortalType;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.netherportals.utils.MVEventRecord;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * 定期检查玩家是否仍站在指定类型的传送门中。
 * <p>
 * 原实现继承 {@code BukkitRunnable} 并由 {@code runTaskTimer} 调度；Arbor-re（Folia 系）
 * 已禁用 CraftScheduler 的同步周期任务，且本任务需要读取玩家位置与方块，只能在玩家所属的
 * 区域线程执行。现在改由 {@link MVEventRecord} 通过玩家的 {@code EntityScheduler} 以
 * {@code runAtFixedRate} 调度，因此 {@link #accept(ScheduledTask)} 始终运行在正确的区域线程上。
 * </p>
 */
public class PlayerTouchingPortalTask implements Consumer<ScheduledTask> {
    private final MVEventRecord eventRecord;
    private final PortalType portalType;
    private final UUID uuid;

    public PlayerTouchingPortalTask(MVEventRecord eventRecord, PortalType portalType, UUID uuid) {
        this.eventRecord = eventRecord;
        this.portalType = portalType;
        this.uuid = uuid;
    }

    @Override
    public void accept(ScheduledTask scheduledTask) {
        PortalType type = null;
        Player p = Bukkit.getPlayer(this.uuid);

        if (p != null && p.isOnline()) {
            if (p.getLocation().getBlock().getType() == Material.END_PORTAL) {
                type = PortalType.ENDER;
            } else if (p.getLocation().getBlock().getType() == Material.NETHER_PORTAL) {
                type = PortalType.NETHER;
            }
        }

        if (type != this.portalType) {
            this.eventRecord.removeFromRecord(this.portalType, this.uuid);
        }
    }
}
