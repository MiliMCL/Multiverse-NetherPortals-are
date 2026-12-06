package org.mvplugins.multiverse.netherportals.links;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.dumptruckman.minecraft.util.Logging;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.UnmodifiableView;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.core.utils.Schedulers;
import org.mvplugins.multiverse.core.world.MultiverseWorld;
import org.mvplugins.multiverse.external.jakarta.inject.Inject;
import org.mvplugins.multiverse.external.vavr.control.Option;
import org.mvplugins.multiverse.external.vavr.control.Try;
import org.mvplugins.multiverse.netherportals.MultiverseNetherPortals;
import org.mvplugins.multiverse.netherportals.config.NetherPortalsConfig;

/**
 * Manages the links.yml file.
 *
 * @since 5.1
 */
@ApiStatus.AvailableSince("5.1")
@Service
public final class LinksManager {

    public static final String LINKS_FILENAME = "links.yml";

    private static final String LEGACY_WORLDS_PATH = "worlds";
    private static final String LEGACY_PORTAL_GOES_TO = "portalgoesto";

    private final SortedMap<String, WorldLink> worldLinkMap;
    private final File linksConfigFile;
    private final NetherPortalsConfig config;

    /**
     * 保护 {@link #worldLinkMap} 的读写锁。命令在全局 tick 线程修改链接，而区域线程上的事件
     * 与异步补全会读取链接，因此所有结构变更与遍历都必须加锁。
     */
    private final ReadWriteLock linksLock = new ReentrantReadWriteLock();

    /** 结构版本号：每次增删链接都会自增，用于避免并发异步落盘写入过期快照。 */
    private final AtomicLong revision = new AtomicLong();

    /** 串行化磁盘写入，保证版本检查与写盘之间的原子性。 */
    private final Object ioLock = new Object();

    private volatile YamlConfiguration linksConfig;

    @Inject
    LinksManager(@NotNull MultiverseNetherPortals plugin, @NotNull NetherPortalsConfig config) {
        worldLinkMap = new TreeMap<>();
        linksConfigFile = plugin.getDataFolder().toPath().resolve(LINKS_FILENAME).toFile();
        this.config = config;
    }

    /**
     * Loads links.yml and imports any legacy links from config.yml.
     *
     * @return The result of the load operation.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public Try<Void> load() {
        return Try.run(() -> {
                    loadLinksYmlFile();
                    parseLinks();
                    migrateLegacyConfigLinks();
                })
                .onFailure(e -> Logging.severe("Failed to load links.yml file: %s", e.getMessage()));
    }

    private void loadLinksYmlFile() throws IOException, InvalidConfigurationException {
        if (!linksConfigFile.exists() && !linksConfigFile.createNewFile()) {
            throw new IllegalStateException("Could not create links.yml config file");
        }
        YamlConfiguration loadedConfig = new YamlConfiguration();
        loadedConfig.load(linksConfigFile);
        linksConfig = loadedConfig;
    }

    private void parseLinks() {
        Collection<String> allWorldsInConfig = linksConfig.getKeys(false).stream()
                .map(this::decodeConfigKey)
                .toList();

        SortedMap<String, WorldLink> parsedWorldLinks = new TreeMap<>();
        for (String worldName : allWorldsInConfig) {
            ConfigurationSection linkSection = getLinkConfigSection(worldName);
            WorldLink worldLink = new WorldLink(worldName, linkSection);
            if (worldLink.hasLinks()) {
                parsedWorldLinks.put(worldName, worldLink);
            }
        }
        linksLock.writeLock().lock();
        try {
            worldLinkMap.clear();
            worldLinkMap.putAll(parsedWorldLinks);
            revision.incrementAndGet();
        } finally {
            linksLock.writeLock().unlock();
        }
    }

    /**
     * Checks whether links.yml has been loaded.
     *
     * @return Whether the manager is loaded.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public boolean isLoaded() {
        return linksConfig != null;
    }

    /**
     * Saves all world links to links.yml.
     *
     * @return The result of the save operation.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public Try<Void> save() {
        final YamlConfiguration configToWrite;
        final long revisionAtSnapshot;
        linksLock.readLock().lock();
        try {
            if (!isLoaded()) {
                throw new IllegalStateException("LinksManager is not loaded!");
            }
            revisionAtSnapshot = revision.get();
            configToWrite = new YamlConfiguration();
            worldLinkMap.forEach((worldName, worldLink) ->
                    configToWrite.set(encodeConfigKey(worldName), worldLink.save()));
            linksConfig = configToWrite;
        } catch (RuntimeException e) {
            Logging.severe("Failed to save links.yml file: %s", e.getMessage());
            return Try.<Void>failure(e);
        } finally {
            linksLock.readLock().unlock();
        }

        synchronized (ioLock) {
            // 快照之后若有其它线程修改了链接，本次写入已过期，直接放弃，
            // 由更新的保存负责落盘，避免旧数据覆盖新数据。
            if (revision.get() != revisionAtSnapshot) {
                Logging.fine("链接在保存期间被修改，跳过本次已过期的写入。");
                return Try.<Void>success(null);
            }
            try {
                configToWrite.save(linksConfigFile);
            } catch (IOException e) {
                Logging.severe("Failed to save links.yml file: %s", e.getMessage());
                return Try.<Void>failure(e);
            }
        }
        return Try.<Void>success(null);
    }

    /**
     * 异步保存所有世界链接到 links.yml。
     * <p>
     * 内存中的链接修改已由 {@link #addWorldLink} / {@link #removeWorldLink} 完成；本方法把磁盘写入
     * 交给平台异步调度器，避免在全局 tick 线程或区域线程上做阻塞 IO。写盘前会重新校验版本，
     * 若期间链接又被修改则跳过本次写入。
     * </p>
     *
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public void saveAsync() {
        Schedulers.async(this::save);
    }

    /**
     * Gets the complete link configuration for a source world.
     *
     * @param worldName The source world name.
     * @return The world link, or an empty option when none exists.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public @NotNull Option<WorldLink> getWorldLink(@NotNull String worldName) {
        linksLock.readLock().lock();
        try {
            return Option.of(worldLinkMap.get(worldName));
        } finally {
            linksLock.readLock().unlock();
        }
    }

    /**
     * Gets a destination for a source world and link type.
     *
     * @param worldName The source world name.
     * @param worldLinkType The link type.
     * @return The destination world, or an empty option when unset.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public @NotNull Option<String> getWorldLink(
            @NotNull String worldName,
            @NotNull WorldLinkType worldLinkType) {
        linksLock.readLock().lock();
        try {
            return Option.of(worldLinkMap.get(worldName))
                    .flatMap(worldLink -> worldLink.getLinkTo(worldLinkType));
        } finally {
            linksLock.readLock().unlock();
        }
    }

    /**
     * Gets all configured world links.
     *
     * @return An unmodifiable collection of world links.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public @NotNull @UnmodifiableView Collection<WorldLink> getWorldLinks() {
        linksLock.readLock().lock();
        try {
            // 返回快照而不是 live view：调用方（例如异步命令补全）可能不在加锁线程上遍历。
            return List.copyOf(worldLinkMap.values());
        } finally {
            linksLock.readLock().unlock();
        }
    }

    /**
     * Gets all source-to-destination mappings for a link type.
     *
     * @param worldLinkType The link type.
     * @return The configured source-to-destination mappings.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public @NotNull Map<String, String> getLinksMapForType(@NotNull WorldLinkType worldLinkType) {
        Map<String, String> links = new LinkedHashMap<>();
        linksLock.readLock().lock();
        try {
            worldLinkMap.forEach((worldName, worldLink) -> worldLink.getLinkTo(worldLinkType)
                    .peek(destination -> links.put(worldName, destination)));
        } finally {
            linksLock.readLock().unlock();
        }
        return links;
    }

    /**
     * Adds or replaces a world link in memory.
     *
     * @param fromWorld The source world name.
     * @param toWorld The destination world name.
     * @param worldLinkType The link type.
     * @return Whether the link was updated.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public boolean addWorldLink(
            @NotNull String fromWorld,
            @NotNull String toWorld,
            @NotNull WorldLinkType worldLinkType) {
        linksLock.writeLock().lock();
        try {
            WorldLink worldLink = worldLinkMap.computeIfAbsent(fromWorld,
                    WorldLink::new);
            worldLink.setLinkTo(worldLinkType, toWorld);
            revision.incrementAndGet();
            return true;
        } finally {
            linksLock.writeLock().unlock();
        }
    }

    /**
     * Adds or replaces a world link in memory.
     *
     * @param fromWorld The source world.
     * @param toWorld The destination world.
     * @param worldLinkType The link type.
     * @return Whether the link was updated.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public boolean addWorldLink(
            @NotNull MultiverseWorld fromWorld,
            @NotNull MultiverseWorld toWorld,
            @NotNull WorldLinkType worldLinkType) {
        return addWorldLink(fromWorld.getName(), toWorld.getName(), worldLinkType);
    }

    /**
     * Removes a world link from memory.
     *
     * @param fromWorld The source world name.
     * @param worldLinkType The link type.
     * @return Whether the link existed and was removed.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public boolean removeWorldLink(
            @NotNull String fromWorld,
            @NotNull WorldLinkType worldLinkType) {
        linksLock.writeLock().lock();
        try {
            WorldLink worldLink = worldLinkMap.get(fromWorld);
            if (worldLink == null || worldLink.getLinkTo(worldLinkType).isEmpty()) {
                return false;
            }
            worldLink.removeLinkTo(worldLinkType);
            if (!worldLink.hasLinks()) {
                worldLinkMap.remove(fromWorld);
            }
            revision.incrementAndGet();
            return true;
        } finally {
            linksLock.writeLock().unlock();
        }
    }

    /**
     * Removes a world link from memory.
     *
     * @param fromWorld The source world.
     * @param worldLinkType The link type.
     * @return Whether the link existed and was removed.
     * @since 5.1
     */
    @ApiStatus.AvailableSince("5.1")
    public boolean removeWorldLink(
            @NotNull MultiverseWorld fromWorld,
            @NotNull WorldLinkType worldLinkType) {
        return removeWorldLink(fromWorld.getName(), worldLinkType);
    }

    private void migrateLegacyConfigLinks() {
        ConfigurationSection worldsSection = config.getRawConfig().getConfigurationSection(LEGACY_WORLDS_PATH);
        if (worldsSection == null) {
            return;
        }

        int migratedLinks = migrateLegacyWorldSections(worldsSection.getValues(false), "");
        if (migratedLinks > 0) {
            Logging.info("Migrated %s portal links from config.yml to links.yml.", migratedLinks);
        }
    }

    private int migrateLegacyWorldSections(Map<String, Object> worldSections, String parentPath) {
        linksLock.writeLock().lock();
        try {
            return migrateLegacyWorldSectionsLocked(worldSections, parentPath);
        } finally {
            linksLock.writeLock().unlock();
        }
    }

    private int migrateLegacyWorldSectionsLocked(Map<String, Object> worldSections, String parentPath) {
        int migratedLinks = 0;
        for (Map.Entry<String, Object> entry : worldSections.entrySet()) {
            String worldName = parentPath + entry.getKey();
            Map<String, Object> world = asMap(entry.getValue());
            Map<String, Object> portalGoesTo = asMap(world.get(LEGACY_PORTAL_GOES_TO));
            if (portalGoesTo.isEmpty()) {
                migratedLinks += migrateLegacyWorldSections(world, worldName + ".");
                continue;
            }

            String netherLink = asString(portalGoesTo.get(WorldLinkType.NETHER.toPortalType().name()));
            String endLink = asString(portalGoesTo.get(WorldLinkType.END.toPortalType().name()));
            if (endLink == null) {
                endLink = asString(portalGoesTo.get(WorldLinkType.END.name()));
            }
            if (netherLink == null && endLink == null) {
                continue;
            }

            WorldLink worldLink = worldLinkMap.computeIfAbsent(worldName,
                    WorldLink::new);
            if (worldLink.getLinkTo(WorldLinkType.NETHER).isEmpty() && netherLink != null) {
                worldLink.setLinkTo(WorldLinkType.NETHER, netherLink);
                migratedLinks++;
            }
            if (worldLink.getLinkTo(WorldLinkType.END).isEmpty() && endLink != null) {
                worldLink.setLinkTo(WorldLinkType.END, endLink);
                migratedLinks++;
            }
        }
        if (migratedLinks > 0) {
            revision.incrementAndGet();
        }
        return migratedLinks;
    }

    private @NotNull ConfigurationSection getLinkConfigSection(@NotNull String worldName) {
        String encodedWorldName = encodeConfigKey(worldName);
        ConfigurationSection section = linksConfig.getConfigurationSection(encodedWorldName);
        return section == null ? linksConfig.createSection(encodedWorldName) : section;
    }

    private String encodeConfigKey(@NotNull String worldName) {
        return worldName.replace(".", "[dot]");
    }

    private String decodeConfigKey(@NotNull String worldName) {
        return worldName.replace("[dot]", ".");
    }

    private static Map<String, Object> asMap(Object value) {
        Map<?, ?> source;
        if (value instanceof ConfigurationSection section) {
            source = section.getValues(false);
        } else if (value instanceof Map<?, ?> map) {
            source = map;
        } else {
            return Collections.emptyMap();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, childValue) -> result.put(Objects.toString(key), childValue));
        return result;
    }

    private static @Nullable String asString(Object value) {
        return value instanceof String stringValue ? stringValue : null;
    }
}
