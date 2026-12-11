package com.neko.music.plugin.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.neko.music.plugin.api.NekoPlugin;
import com.neko.music.plugin.api.PluginContext;
import com.neko.music.plugin.api.PluginException;
import com.neko.music.plugin.api.ServerStartedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import javax.sql.DataSource;

/** 插件目录、生命周期、路由与 Hook 的总协调器。 */
public final class PluginManager {

    public enum Status {
        DISABLED,
        ENABLED,
        FAILED
    }

    public record PluginInfo(String id, String name, String version, String description,
                             String author, String fileName, long size, Status status,
                             boolean enabled, String lastError, int hooks, int routes,
                             String loadedAt, String adminPage, String adminTitle,
                             String adminIcon) {
    }

    public record ManagerInfo(boolean instrumentationAvailable, String directory,
                              int installed, int enabled) {
    }

    private static final Logger logger = LoggerFactory.getLogger(PluginManager.class);
    private final Path root;
    private final Path dataRoot;
    private final Path backups;
    private final ObjectMapper mapper;
    private final DataSource dataSource;
    private final HookRegistry hookRegistry = HookRegistry.global();
    private final PluginRouteRegistry routeRegistry = new PluginRouteRegistry();
    private final PluginEventBusImpl eventBus = new PluginEventBusImpl();
    private final PluginStateStore stateStore;
    private final Map<String, ManagedPlugin> plugins = new ConcurrentHashMap<>();
    private final ReentrantLock mutationLock = new ReentrantLock();

    public PluginManager(Path root, ObjectMapper mapper) {
        this(root, mapper, null);
    }

    public PluginManager(Path root, ObjectMapper mapper, DataSource dataSource) {
        this.root = root.toAbsolutePath().normalize();
        this.dataRoot = this.root.resolve("data");
        this.backups = this.root.resolve(".backups");
        this.mapper = mapper;
        this.dataSource = dataSource;
        this.stateStore = new PluginStateStore(this.root.resolve("state.json"), mapper, logger);
    }

    public void initialize() {
        mutationLock.lock();
        try {
            Files.createDirectories(root);
            Files.createDirectories(dataRoot);
            scanJars();
            Set<String> enabled = stateStore.load();
            for (String id : List.copyOf(enabled)) {
                ManagedPlugin plugin = plugins.get(id);
                if (plugin == null) {
                    continue;
                }
                try {
                    enableInternal(plugin);
                } catch (PluginException e) {
                    logger.error("启动时加载插件失败 id={}: {}", id, e.getMessage());
                }
            }
            persistState();
            logger.info("插件系统已初始化：目录={} 已安装={} 已启用={} 字节码引擎={}",
                    root, plugins.size(), enabledCount(), InstrumentationBridge.available());
            if (!InstrumentationBridge.available()) {
                logger.warn("插件字节码引擎未启用：请使用 -javaagent:<backend.jar> 启动；"
                        + "生命周期、路由与事件仍可用，但方法 Hook 不可用");
            }
        } catch (Exception e) {
            logger.error("初始化插件系统失败，服务继续启动", e);
        } finally {
            mutationLock.unlock();
        }
    }

    public ManagerInfo info() {
        return new ManagerInfo(InstrumentationBridge.available(), root.toString(),
                plugins.size(), enabledCount());
    }

    public List<PluginInfo> list() {
        List<PluginInfo> result = new ArrayList<>();
        for (ManagedPlugin plugin : plugins.values()) {
            result.add(toInfo(plugin));
        }
        result.sort(Comparator.comparing(PluginInfo::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(PluginInfo::id));
        return result;
    }

    /**
     * 安装或替换插件。替换已启用插件时会先卸载旧 ClassLoader，再加载新版本；失败自动回滚。
     */
    public PluginInfo install(Path uploadedJar, boolean enableAfter) throws PluginException {
        PluginDescriptor descriptor = PluginDescriptor.read(uploadedJar, mapper);
        mutationLock.lock();
        try {
            ManagedPlugin previous = plugins.get(descriptor.id());
            boolean wasEnabled = previous != null && previous.enabled;
            Path oldPath = previous == null ? null : previous.jarPath;
            Path backup = null;
            if (previous != null) {
                if (Files.isRegularFile(previous.jarPath)) {
                    Files.createDirectories(backups);
                    backup = backups.resolve(previous.jarPath.getFileName() + "."
                            + System.currentTimeMillis() + ".bak");
                    Files.copy(previous.jarPath, backup, StandardCopyOption.REPLACE_EXISTING);
                }
                disableInternal(previous, false);
                plugins.remove(descriptor.id());
            }

            Path target = root.resolve(safeFileName(descriptor.id(), descriptor.version()));
            Files.createDirectories(root);
            moveReplacing(uploadedJar, target);
            ManagedPlugin installed = new ManagedPlugin(descriptor, target);
            plugins.put(descriptor.id(), installed);

            try {
                if (enableAfter || wasEnabled) {
                    enableInternal(installed);
                }
                if (oldPath != null && !oldPath.equals(target)) {
                    Files.deleteIfExists(oldPath);
                }
            } catch (PluginException e) {
                cleanupFailed(installed);
                plugins.remove(descriptor.id());
                Files.deleteIfExists(target);
                if (previous != null) {
                    if (backup != null) {
                        Files.createDirectories(oldPath.getParent());
                        moveReplacing(backup, oldPath);
                    }
                    previous.enabled = false;
                    previous.status = Status.DISABLED;
                    plugins.put(previous.descriptor.id(), previous);
                    if (wasEnabled) {
                        try {
                            enableInternal(previous);
                        } catch (PluginException rollbackError) {
                            previous.status = Status.FAILED;
                            previous.lastError = "回滚后重新启用旧版本失败: " + rollbackError.getMessage();
                        }
                    }
                }
                persistState();
                throw new PluginException("插件加载失败，已回滚旧版本: " + e.getMessage(), e);
            }

            persistState();
            logger.info("插件已安装 id={} version={} enabled={}", descriptor.id(),
                    descriptor.version(), installed.enabled);
            return toInfo(installed);
        } catch (PluginException e) {
            throw e;
        } catch (Exception e) {
            throw new PluginException("安装插件失败: " + e.getMessage(), e);
        } finally {
            mutationLock.unlock();
        }
    }

    public PluginInfo enable(String id) throws PluginException {
        mutationLock.lock();
        try {
            ManagedPlugin plugin = require(id);
            enableInternal(plugin);
            persistState();
            logger.info("插件已热加载 id={}", id);
            return toInfo(plugin);
        } finally {
            mutationLock.unlock();
        }
    }

    /**
     * 读取插件后台页面资源。
     *
     * <p>资源范围限制在 {@code admin.page} 所在目录；调用方负责管理员鉴权。</p>
     */
    public byte[] readAdminResource(String id, String relativePath) throws PluginException {
        ManagedPlugin plugin = require(id);
        String entry = plugin.descriptor.adminPage();
        if (entry == null || entry.isBlank() || !plugin.enabled) {
            throw new PluginException("插件未提供后台页面");
        }
        int slash = entry.lastIndexOf('/');
        String base = slash < 0 ? "" : entry.substring(0, slash + 1);
        String normalized = relativePath == null || relativePath.isBlank() ? entry : relativePath;
        normalized = normalized.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty() || normalized.contains("..") || normalized.contains("\0")) {
            throw new PluginException("插件资源路径非法");
        }
        String resource = normalized.equals(entry) ? entry : base + normalized;
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(plugin.jarPath.toFile())) {
            java.util.jar.JarEntry jarEntry = jar.getJarEntry(resource);
            if (jarEntry == null || jarEntry.isDirectory()) {
                throw new PluginException("插件资源不存在");
            }
            try (java.io.InputStream in = jar.getInputStream(jarEntry)) {
                return in.readNBytes(8 * 1024 * 1024 + 1);
            }
        } catch (PluginException e) {
            throw e;
        } catch (IOException e) {
            throw new PluginException("读取插件资源失败: " + e.getMessage(), e);
        }
    }

    public PluginInfo disable(String id) throws PluginException {
        mutationLock.lock();
        try {
            ManagedPlugin plugin = require(id);
            String error = disableInternal(plugin, true);
            persistState();
            logger.info("插件已热卸载 id={}", id);
            if (error != null) {
                throw new PluginException("插件已卸载，但 onDisable/onUnload 报错: " + error);
            }
            return toInfo(plugin);
        } finally {
            mutationLock.unlock();
        }
    }

    public PluginInfo reload(String id) throws PluginException {
        mutationLock.lock();
        try {
            ManagedPlugin plugin = require(id);
            String disableError = disableInternal(plugin, true);
            enableInternal(plugin);
            persistState();
            logger.info("插件已热重载 id={}", id);
            if (disableError != null) {
                plugin.lastError = "重载成功，但旧版本关闭时报错: " + disableError;
            }
            return toInfo(plugin);
        } finally {
            mutationLock.unlock();
        }
    }

    public void delete(String id) throws PluginException {
        mutationLock.lock();
        try {
            ManagedPlugin plugin = require(id);
            disableInternal(plugin, false);
            plugins.remove(id);
            Files.deleteIfExists(plugin.jarPath);
            persistState();
            logger.info("插件已移除 id={}", id);
        } catch (IOException e) {
            throw new PluginException("删除插件文件失败: " + e.getMessage(), e);
        } finally {
            mutationLock.unlock();
        }
    }

    public void publishServerStarted(Instant startedAt) {
        eventBus.publish(new ServerStartedEvent(startedAt));
    }

    public void publish(Object event) {
        eventBus.publish(event);
    }

    public com.neko.music.plugin.api.PluginRouteHandler findRoute(
            String pluginId, String method, String path) {
        return routeRegistry.find(pluginId, method, path);
    }

    public com.neko.music.plugin.api.PluginRouteHandler findAbsoluteRoute(String method, String path) {
        return routeRegistry.findAbsolute(method, path);
    }

    public void shutdown() {
        mutationLock.lock();
        try {
            for (ManagedPlugin plugin : plugins.values()) {
                disableInternal(plugin, false);
            }
        } finally {
            mutationLock.unlock();
        }
    }

    private void scanJars() throws IOException {
        try (Stream<Path> paths = Files.list(root)) {
            for (Path jar : paths.filter(path -> path.getFileName().toString().endsWith(".jar"))
                    .sorted().toList()) {
                try {
                    PluginDescriptor descriptor = PluginDescriptor.read(jar, mapper);
                    if (plugins.containsKey(descriptor.id())) {
                        logger.warn("忽略重复插件 id={} file={}", descriptor.id(), jar.getFileName());
                        continue;
                    }
                    plugins.put(descriptor.id(), new ManagedPlugin(descriptor, jar));
                } catch (Exception e) {
                    logger.warn("忽略无效插件文件 {}: {}", jar.getFileName(), e.getMessage());
                }
            }
        }
    }

    private void enableInternal(ManagedPlugin managed) throws PluginException {
        if (managed.enabled) {
            return;
        }
        if (!Files.isRegularFile(managed.jarPath)) {
            fail(managed, "插件文件不存在: " + managed.jarPath);
            throw new PluginException(managed.lastError);
        }
        if (!InstrumentationBridge.available()) {
            logger.warn("插件 {} 未检测到 Java Agent；生命周期/路由可用，方法 Hook 会失败",
                    managed.descriptor.id());
        }

        PluginClassLoader loader = null;
        PluginResources resources = null;
        NekoPlugin instance = null;
        try {
            loader = new PluginClassLoader(managed.descriptor.id(), managed.jarPath.toUri().toURL(),
                    NekoPlugin.class.getClassLoader());
            Class<?> type = Class.forName(managed.descriptor.mainClass(), true, loader);
            if (!NekoPlugin.class.isAssignableFrom(type)) {
                throw new PluginException("主类未实现 NekoPlugin: " + managed.descriptor.mainClass());
            }
            Object created = type.getDeclaredConstructor().newInstance();
            instance = (NekoPlugin) created;

            Logger pluginLogger = LoggerFactory.getLogger("NekoPlugin." + managed.descriptor.id());
            resources = new PluginResources(managed.descriptor.id(), hookRegistry,
                    routeRegistry, eventBus, pluginLogger);
            PluginContext context = new PluginContextImpl(managed.descriptor.id(),
                    dataRoot.resolve(managed.descriptor.id()), pluginLogger, mapper, dataSource, loader,
                    resources, eventBus);

            instance.onLoad(context);
            instance.onEnable();
            managed.classLoader = loader;
            managed.plugin = instance;
            managed.resources = resources;
            managed.context = context;
            managed.enabled = true;
            managed.status = Status.ENABLED;
            managed.lastError = "";
            managed.loadedAt = Instant.now().toString();
            eventBus.publish(new PluginLifecycleEvent(managed.descriptor.id(), "enabled"));
        } catch (Throwable e) {
            if (instance != null) {
                try {
                    instance.onDisable();
                } catch (Throwable ignored) {
                }
                try {
                    instance.onUnload();
                } catch (Throwable ignored) {
                }
            }
            if (resources != null) {
                resources.close();
            }
            closeQuietly(loader);
            fail(managed, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            throw new PluginException("启用插件失败: " + managed.lastError, e);
        }
    }

    private String disableInternal(ManagedPlugin managed, boolean markDisabled) {
        if (!managed.enabled) {
            if (markDisabled && managed.status == Status.FAILED) {
                managed.status = Status.DISABLED;
            }
            return null;
        }
        String error = null;
        if (managed.plugin != null) {
            try {
                managed.plugin.onDisable();
            } catch (Throwable e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                logger.warn("插件 {} onDisable 失败: {}", managed.descriptor.id(), error);
            }
        }
        if (managed.resources != null) {
            managed.resources.close();
        }
        if (managed.plugin != null) {
            try {
                managed.plugin.onUnload();
            } catch (Throwable e) {
                String unloadError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                error = error == null ? unloadError : error + "; " + unloadError;
                logger.warn("插件 {} onUnload 失败: {}", managed.descriptor.id(), unloadError);
            }
        }
        closeQuietly(managed.classLoader);
        managed.classLoader = null;
        managed.plugin = null;
        managed.resources = null;
        managed.context = null;
        managed.enabled = false;
        managed.loadedAt = "";
        managed.status = markDisabled ? Status.DISABLED : managed.status;
        if (error != null) {
            managed.lastError = error;
        } else if (markDisabled) {
            managed.lastError = "";
        }
        eventBus.publish(new PluginLifecycleEvent(managed.descriptor.id(),
                managed.status == Status.DISABLED ? "disabled" : "unloaded"));
        return error;
    }

    private void cleanupFailed(ManagedPlugin managed) {
        if (managed.resources != null) {
            managed.resources.close();
        }
        closeQuietly(managed.classLoader);
        managed.classLoader = null;
        managed.plugin = null;
        managed.resources = null;
        managed.context = null;
        managed.enabled = false;
    }

    private void fail(ManagedPlugin managed, String error) {
        managed.status = Status.FAILED;
        managed.lastError = error == null ? "未知错误" : error;
        managed.enabled = false;
    }

    private ManagedPlugin require(String id) throws PluginException {
        ManagedPlugin plugin = plugins.get(id);
        if (plugin == null) {
            throw new PluginException("插件不存在: " + id);
        }
        return plugin;
    }

    private int enabledCount() {
        int count = 0;
        for (ManagedPlugin plugin : plugins.values()) {
            if (plugin.enabled) {
                count++;
            }
        }
        return count;
    }

    private void persistState() {
        Set<String> enabled = ConcurrentHashMap.newKeySet();
        for (ManagedPlugin plugin : plugins.values()) {
            if (plugin.enabled) {
                enabled.add(plugin.descriptor.id());
            }
        }
        stateStore.save(enabled);
    }

    private PluginInfo toInfo(ManagedPlugin plugin) {
        long size = -1;
        try {
            size = Files.size(plugin.jarPath);
        } catch (IOException ignored) {
        }
        int hooks = hookRegistry.activeCount(plugin.descriptor.id());
        int routes = routeRegistry.count(plugin.descriptor.id());
        return new PluginInfo(plugin.descriptor.id(), plugin.descriptor.name(),
                plugin.descriptor.version(), plugin.descriptor.description(),
                plugin.descriptor.author(), plugin.jarPath.getFileName().toString(), size,
                plugin.status, plugin.enabled, plugin.lastError, hooks, routes,
                plugin.loadedAt == null ? "" : plugin.loadedAt,
                plugin.descriptor.adminPage(), plugin.descriptor.adminTitle(),
                plugin.descriptor.adminIcon());
    }

    private static String safeFileName(String id, String version) {
        return (id + "-" + version + ".jar").replaceAll("[^0-9A-Za-z._-]", "_");
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void closeQuietly(PluginClassLoader loader) {
        if (loader == null) {
            return;
        }
        try {
            loader.close();
        } catch (IOException ignored) {
        }
    }

    private static final class ManagedPlugin {

        private final PluginDescriptor descriptor;
        private final Path jarPath;
        private volatile PluginClassLoader classLoader;
        private volatile NekoPlugin plugin;
        private volatile PluginResources resources;
        private volatile PluginContext context;
        private volatile boolean enabled;
        private volatile Status status = Status.DISABLED;
        private volatile String lastError = "";
        private volatile String loadedAt = "";

        private ManagedPlugin(PluginDescriptor descriptor, Path jarPath) {
            this.descriptor = descriptor;
            this.jarPath = jarPath;
        }
    }

    /** 插件启停事件；插件之间可以通过 EventBus 订阅。 */
    public record PluginLifecycleEvent(String pluginId, String action) {
    }
}
