package com.yourname.packetrecorder;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class PacketLogWriter {
    private static final String MOD_ID = "packet-recorder";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final Gson GSON = new Gson();

    private static Path clientFile;
    private static boolean initialized = false;

    public static void init() {
        if (initialized) return;
        initialized = true;

        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        Path base = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID).resolve(ts);
        try {
            Files.createDirectories(base);
            clientFile = base.resolve("client.jsonl");

            JsonObject meta = new JsonObject();
            meta.addProperty("side", "client");
            meta.addProperty("mcVersion", "26.3");
            meta.addProperty("loader", "fabric");
            meta.addProperty("loaderVersion", FabricLoader.getInstance()
                    .getModContainer("fabricloader")
                    .map(m -> m.getMetadata().getVersion().getFriendlyString())
                    .orElse("unknown"));
            meta.addProperty("javaVersion", System.getProperty("java.version"));
            meta.addProperty("os", System.getProperty("os.name"));
            meta.addProperty("arch", System.getProperty("os.arch"));
            meta.addProperty("modVersion", FabricLoader.getInstance()
                    .getModContainer(MOD_ID)
                    .map(m -> m.getMetadata().getVersion().getFriendlyString())
                    .orElse("unknown"));
            meta.addProperty("sessionStart", System.currentTimeMillis());

            appendLine(clientFile, GSON.toJson(meta));
            LOGGER.info("[PacketRecorder] Logging to {}", clientFile.toAbsolutePath());
        } catch (IOException e) {
            LOGGER.error("[PacketRecorder] Init failed", e);
        }
    }

    public static void record(String dir, Object packet) {
        if (!initialized) init();
        if (clientFile == null) return;

        String name = packet.getClass().getSimpleName();

        // 过滤挂机时刷屏的移动包，避免日志被撑爆
        if (name.startsWith("PlayerMoveC2SPacket")) {
            return;
        }

        JsonObject obj = new JsonObject();
        obj.addProperty("t", System.currentTimeMillis());
        obj.addProperty("dir", dir);
        obj.addProperty("pkt", name);
        obj.add("d", extractFields(packet, name));

        appendLine(clientFile, GSON.toJson(obj));
    }

    private static JsonObject extractFields(Object packet, String name) {
        JsonObject d = new JsonObject();
        // 第 4 步后半段会在这里补 ClickSlot / Inventory / SlotUpdate 的字段提取
        // 现在先保持空对象，保证能编译能落盘
        return d;
    }

    private static synchronized void appendLine(Path file, String line) {
        try {
            Files.writeString(
                    file,
                    line + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            LOGGER.error("[PacketRecorder] Write failed", e);
        }
    }
}

