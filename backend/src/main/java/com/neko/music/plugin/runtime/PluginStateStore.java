package com.neko.music.plugin.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.Set;

/** plugins/state.json：只保存启用状态，插件 JAR 与数据目录是事实来源。 */
final class PluginStateStore {

    private final Path file;
    private final ObjectMapper mapper;
    private final Logger logger;

    PluginStateStore(Path file, ObjectMapper mapper, Logger logger) {
        this.file = file;
        this.mapper = mapper;
        this.logger = logger;
    }

    synchronized Set<String> load() {
        LinkedHashSet<String> enabled = new LinkedHashSet<>();
        if (!Files.isRegularFile(file)) {
            return enabled;
        }
        try {
            JsonNode root = mapper.readTree(Files.readAllBytes(file));
            JsonNode list = root == null ? null : root.get("enabled");
            if (list != null && list.isArray()) {
                for (JsonNode item : list) {
                    String id = item.asText("").trim();
                    if (!id.isEmpty()) {
                        enabled.add(id);
                    }
                }
            }
        } catch (Exception e) {
            logger.warn("读取插件启用状态失败，按全部停用处理: {}", e.getMessage());
        }
        return enabled;
    }

    synchronized void save(Set<String> enabled) {
        try {
            Files.createDirectories(file.getParent());
            ObjectNode root = mapper.createObjectNode();
            ArrayNode list = root.putArray("enabled");
            enabled.stream().sorted().forEach(list::add);
            Path temp = Files.createTempFile(file.getParent(), "plugin-state-", ".tmp");
            Files.write(temp, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(root));
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            logger.warn("保存插件启用状态失败: {}", e.getMessage());
        }
    }
}
