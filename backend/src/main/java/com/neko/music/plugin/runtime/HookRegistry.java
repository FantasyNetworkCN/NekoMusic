package com.neko.music.plugin.runtime;

import com.neko.music.plugin.api.MethodHook;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** 全进程 Hook 注册表。字节码转换器与调用分派器共享同一份快照。 */
public final class HookRegistry {

    private static final HookRegistry GLOBAL = new HookRegistry();

    record HookEntry(String pluginId, String owner, String methodName, String descriptor,
                     int priority, long sequence, MethodHook hook) {

        boolean matches(String actualName, String actualDescriptor) {
            return methodName.equals(actualName)
                    && (descriptor == null || actualDescriptor.startsWith(descriptor));
        }
    }

    private static final Comparator<HookEntry> ORDER =
            Comparator.comparingInt(HookEntry::priority).thenComparingLong(HookEntry::sequence);

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<HookEntry>> hooks =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> instrumentationErrors = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    public static HookRegistry global() {
        return GLOBAL;
    }

    public HookEntry register(String pluginId, String owner, String methodName, String descriptor,
                              int priority, MethodHook hook) {
        HookEntry entry = new HookEntry(pluginId, owner, methodName, descriptor,
                priority, sequence.incrementAndGet(), hook);
        hooks.compute(owner, (key, existing) -> {
            CopyOnWriteArrayList<HookEntry> list = existing == null
                    ? new CopyOnWriteArrayList<>() : existing;
            list.add(entry);
            return list;
        });
        return entry;
    }

    public void remove(HookEntry entry) {
        if (entry == null) {
            return;
        }
        hooks.computeIfPresent(entry.owner(), (key, list) -> {
            list.remove(entry);
            return list.isEmpty() ? null : list;
        });
    }

    /** 移除一个插件的全部 Hook，返回需要重转换的类名。 */
    public Set<String> removePlugin(String pluginId) {
        Set<String> affected = ConcurrentHashMap.newKeySet();
        for (String owner : hooks.keySet()) {
            hooks.computeIfPresent(owner, (key, list) -> {
                boolean changed = list.removeIf(entry -> entry.pluginId().equals(pluginId));
                if (changed) {
                    affected.add(owner);
                }
                return list.isEmpty() ? null : list;
            });
        }
        return affected;
    }

    public boolean hasHooksForClass(String owner) {
        return hooks.containsKey(owner);
    }

    public boolean hasHooksForMethod(String owner, String methodName, String descriptor) {
        CopyOnWriteArrayList<HookEntry> list = hooks.get(owner);
        if (list == null) {
            return false;
        }
        for (HookEntry entry : list) {
            if (entry.matches(methodName, descriptor)) {
                return true;
            }
        }
        return false;
    }

    public List<HookEntry> snapshot(String owner, String methodName, String descriptor) {
        CopyOnWriteArrayList<HookEntry> list = hooks.get(owner);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<HookEntry> matched = new ArrayList<>();
        for (HookEntry entry : list) {
            if (entry.matches(methodName, descriptor)) {
                matched.add(entry);
            }
        }
        matched.sort(ORDER);
        return List.copyOf(matched);
    }

    public int activeCount(String pluginId) {
        int count = 0;
        for (CopyOnWriteArrayList<HookEntry> list : hooks.values()) {
            for (HookEntry entry : list) {
                if (entry.pluginId().equals(pluginId)) {
                    count++;
                }
            }
        }
        return count;
    }

    public void recordInstrumentationError(String owner, String message) {
        instrumentationErrors.put(owner, message == null ? "未知字节码错误" : message);
    }

    public String takeInstrumentationError(String owner) {
        return instrumentationErrors.remove(owner);
    }

    public void clearInstrumentationError(String owner) {
        instrumentationErrors.remove(owner);
    }

    /** 仅供测试重置全局状态。生产代码不需要调用。 */
    public void clearForTests() {
        hooks.clear();
        instrumentationErrors.clear();
    }
}
