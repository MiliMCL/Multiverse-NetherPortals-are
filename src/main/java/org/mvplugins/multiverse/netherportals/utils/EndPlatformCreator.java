package org.mvplugins.multiverse.netherportals.utils;

import com.dumptruckman.minecraft.util.Logging;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.core.world.LoadedMultiverseWorld;
import org.jvnet.hk2.annotations.Service;

@Service
public class EndPlatformCreator {

    /**
     * Creates an end platform at the specified {@code Block}.
     * <p>
     * 警告：本方法会直接改写 (100,49,0) 附近的方块，只能由拥有目标区块的区域线程调用。
     * Arbor-re（Folia 系）的异步传送门逻辑已经会在放入实体前生成末地平台，插件内部不应再调用
     * 本方法；保留它是为了兼容可能仍在使用的外部 API。
     * </p>
     *
     * @param world The world to create the platform in
     * @param dropEndBlocks If the platform should drop the broken blocks or delete them
     */
    public void createEndPlatform(World world, boolean dropEndBlocks) {
        Block spawnLocation = new Location(world, 100, 49, 0).getBlock();
        Logging.fine("Creating an end platform at " + spawnLocation);

        for (int x = spawnLocation.getX() - 2; x <= spawnLocation.getX() + 2; x++) {
            for (int z = spawnLocation.getZ() - 2; z <= spawnLocation.getZ() + 2; z++) {
                Block platformBlock = spawnLocation.getWorld().getBlockAt(x, spawnLocation.getY() - 1, z);
                Logging.finest("Placing blocks at " + platformBlock);

                // Create platform
                if (platformBlock.getType() != Material.OBSIDIAN) {
                    platformBlock.setType(Material.OBSIDIAN);
                    Logging.finest("Placing obsidian at " + platformBlock);
                }

                // Clear space above platform
                for (int yMod = 1; yMod <= 3; yMod++) {
                    Block block = platformBlock.getRelative(BlockFace.UP, yMod);
                    if (block.getType() != Material.AIR) {
                        if (!dropEndBlocks || !block.breakNaturally()) {
                            block.setType(Material.AIR);
                        }
                        Logging.finest("Breaking block at " + block);
                    }
                }
            }
        }
    }

    /**
     * The default vanilla location for the end platform
     */
    public Location getVanillaLocation(Entity entity, World world) {
        return entity instanceof Player
                ? new Location(world, 100, 49, 0, 90, 0)
                : new Location(world, 100.5, 50, 0.5, 90, 0);
    }

    /**
     * The default vanilla location for the end platform
     */
    public Location getVanillaLocation(Entity entity, LoadedMultiverseWorld world) {
        return getVanillaLocation(entity, world.getBukkitWorld().getOrNull());
    }
}
