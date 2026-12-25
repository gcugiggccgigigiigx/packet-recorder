package com.yourname.packetrecorder;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

public class PacketLogWriter {
    private static final String MOD_ID = "packet-recorder";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final Gson GSON = new Gson();

    private static Path c2sFile;
    private static Path s2cFile;
    private static boolean initialized = false;

    private static final Set<String> NEVER_MERGE = Set.of(
            "ServerboundContainerClickPacket", "ServerboundClickSlotPacket",
            "ClientboundContainerSetContentPacket", "ClientboundContainerSetSlotPacket",
            "ClientboundInventoryPacket", "ServerboundSetCreativeModeSlotPacket",
            "ServerboundChatPacket", "ServerboundChatCommandPacket",
            "ClientboundPlayerChatPacket", "ClientboundSystemChatPacket",
            "ServerboundUseItemPacket", "ServerboundUseItemOnPacket",
            "ServerboundPlayerActionPacket", "ServerboundPunchPacket",
            "ServerboundSwingPacket", "ServerboundInteractPacket",
            "ServerboundPickItemFromBlockPacket"
    );

    private static String lastC2sKey = null;
    private static JsonObject lastC2sObj = null;
    private static long lastC2sFirst = 0;
    private static long lastC2sLast = 0;
    private static int lastC2sCount = 0;

    private static String lastS2cKey = null;
    private static JsonObject lastS2cObj = null;
    private static long lastS2cFirst = 0;
    private static long lastS2cLast = 0;
    private static int lastS2cCount = 0;

    public static void init() {
        if (initialized) return;
        initialized = true;

        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
        Path root = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID).resolve(ts);
        try {
            boolean singleplayer = false;
            try {
                Minecraft mc = Minecraft.getInstance();
                singleplayer = mc != null && mc.getSingleplayerServer() != null;
            } catch (Throwable ignored) {}

            Path dir = root.resolve(singleplayer ? "singleplayer" : "multiplayer");
            Files.createDirectories(dir);
            c2sFile = dir.resolve("c2s.jsonl");
            s2cFile = dir.resolve("s2c.jsonl");

            writeMeta(c2sFile, "c2s");
            writeMeta(s2cFile, "s2c");
            LOGGER.info("[PacketRecorder] Logging to {}", dir.toAbsolutePath());
        } catch (IOException e) {
            LOGGER.error("[PacketRecorder] Init failed", e);
        }
    }

    private static void writeMeta(Path file, String side) {
        JsonObject meta = new JsonObject();
        meta.addProperty("side", side);
        meta.addProperty("mcVersion", "26.3");
        meta.addProperty("loader", "fabric");
        meta.addProperty("loaderVersion", FabricLoader.getInstance()
                .getModContainer("fabricloader")
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown"));

        meta.addProperty("os", System.getProperty("os.name"));
        meta.addProperty("osVersion", System.getProperty("os.version"));
        meta.addProperty("arch", System.getProperty("os.arch"));
        meta.addProperty("javaVersion", System.getProperty("java.version"));
        meta.addProperty("javaVendor", System.getProperty("java.vendor"));
        meta.addProperty("javaVmName", System.getProperty("java.vm.name"));
        meta.addProperty("userName", System.getProperty("user.name"));
        meta.addProperty("userDir", System.getProperty("user.dir"));
        meta.addProperty("locale", Locale.getDefault().toString());
        meta.addProperty("timeZone", TimeZone.getDefault().getID());

        meta.addProperty("deviceBrand", getAndroidProp("ro.product.brand"));
        meta.addProperty("deviceModel", getAndroidProp("ro.product.model"));
        meta.addProperty("androidVersion", getAndroidProp("ro.build.version.release"));
        meta.addProperty("androidSdk", getAndroidProp("ro.build.version.sdk"));

        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                meta.addProperty("screenWidth", mc.getWindow().getWidth());
                meta.addProperty("screenHeight", mc.getWindow().getHeight());
                meta.addProperty("singleplayer", mc.getSingleplayerServer() != null);
                if (mc.getConnection() != null && mc.getConnection().getServerData() != null) {
                    meta.addProperty("serverAddress", mc.getConnection().getServerData().ip);
                }
                if (mc.player != null) {
                    meta.addProperty("playerName", mc.player.getName().getString());
                    meta.addProperty("playerUUID", mc.player.getUUID().toString());
                }
            }
        } catch (Throwable ignored) {}

        meta.addProperty("modVersion", FabricLoader.getInstance()
                .getModContainer(MOD_ID)
                .map(m -> m.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown"));
        try {
            var mods = FabricLoader.getInstance().getAllMods();
            meta.addProperty("modCount", mods.size());
            JsonArray arr = new JsonArray();
            for (var m : mods) {
                arr.add(m.getMetadata().getId() + "@" + m.getMetadata().getVersion().getFriendlyString());
            }
            meta.add("modList", arr);
        } catch (Throwable ignored) {}

        meta.addProperty("sessionStart", System.currentTimeMillis());
        appendLine(file, GSON.toJson(meta));
    }

    private static String getAndroidProp(String key) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"getprop", key});
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String line = br.readLine();
                if (line != null && !line.isEmpty()) return line.trim();
            }
        } catch (Throwable ignored) {}
        return "unknown";
    }

    public static void record(String dir, Object packet) {
        if (!initialized) init();
        Path file = "C2S".equals(dir) ? c2sFile : s2cFile;
        if (file == null) return;

        String name = packet.getClass().getSimpleName();
        String outerName = name.contains("$") ? name.substring(0, name.indexOf('$')) : name;

        if ("S2C".equals(dir) && (name.startsWith("Serverbound") || outerName.startsWith("Serverbound"))) {
            return;
        }

        boolean neverMerge = NEVER_MERGE.contains(name) || NEVER_MERGE.contains(outerName);
        JsonObject data = extractFields(packet);

        if ("C2S".equals(dir)) {
            handleC2S(file, name, data, neverMerge);
        } else {
            handleS2C(file, name, data, neverMerge);
        }
    }

    private static void handleC2S(Path file, String name, JsonObject data, boolean neverMerge) {
        long now = System.currentTimeMillis();
        if (neverMerge) {
            flushC2S(file);
            writeSingle(file, now, "C2S", name, data);
            return;
        }
        if (name.equals(lastC2sKey) && lastC2sObj != null) {
            lastC2sCount++;
            lastC2sLast = now;
            lastC2sObj.addProperty("count", lastC2sCount);
            lastC2sObj.addProperty("from", lastC2sFirst);
            lastC2sObj.addProperty("to", lastC2sLast);
        } else {
            flushC2S(file);
            lastC2sKey = name;
            lastC2sFirst = now;
            lastC2sLast = now;
            lastC2sCount = 1;
            lastC2sObj = new JsonObject();
            lastC2sObj.addProperty("dir", "C2S");
            lastC2sObj.addProperty("pkt", name);
            if (data.size() > 0) lastC2sObj.add("d", data);
        }
    }

    private static void handleS2C(Path file, String name, JsonObject data, boolean neverMerge) {
        long now = System.currentTimeMillis();
        if (neverMerge) {
            flushS2C(file);
            writeSingle(file, now, "S2C", name, data);
            return;
        }
        if (name.equals(lastS2cKey) && lastS2cObj != null) {
            lastS2cCount++;
            lastS2cLast = now;
            lastS2cObj.addProperty("count", lastS2cCount);
            lastS2cObj.addProperty("from", lastS2cFirst);
            lastS2cObj.addProperty("to", lastS2cLast);
        } else {
            flushS2C(file);
            lastS2cKey = name;
            lastS2cFirst = now;
            lastS2cLast = now;
            lastS2cCount = 1;
            lastS2cObj = new JsonObject();
            lastS2cObj.addProperty("dir", "S2C");
            lastS2cObj.addProperty("pkt", name);
            if (data.size() > 0) lastS2cObj.add("d", data);
        }
    }

    private static void flushC2S(Path file) {
        if (lastC2sObj != null) {
            lastC2sObj.addProperty("t", lastC2sFirst);
            appendLine(file, GSON.toJson(lastC2sObj));
            lastC2sObj = null;
            lastC2sKey = null;
        }
    }

    private static void flushS2C(Path file) {
        if (lastS2cObj != null) {
            lastS2cObj.addProperty("t", lastS2cFirst);
            appendLine(file, GSON.toJson(lastS2cObj));
            lastS2cObj = null;
            lastS2cKey = null;
        }
    }

    public static void flushAll() {
        if (!initialized) return;
        if (c2sFile != null) flushC2S(c2sFile);
        if (s2cFile != null) flushS2C(s2cFile);
    }

    private static void writeSingle(Path file, long t, String dir, String name, JsonObject data) {
        JsonObject obj = new JsonObject();
        obj.addProperty("t", t);
        obj.addProperty("dir", dir);
        obj.addProperty("pkt", name);
        if (data.size() > 0) obj.add("d", data);
        appendLine(file, GSON.toJson(obj));
    }

    private static JsonObject extractFields(Object packet) {
        JsonObject d = new JsonObject();
        putIfExists(packet, d, "window_id");
        putIfExists(packet, d, "state_id");
        putIfExists(packet, d, "slot");
        putIfExists(packet, d, "button");
        putIfExists(packet, d, "mode");
        putIfExists(packet, d, "revision");
        putIfExists(packet, d, "syncId");
        putIfExists(packet, d, "actionType");
        putIfExists(packet, d, "action");

        Object stack = readField(packet, "stack");
        if (stack == null) stack = readField(packet, "itemStack");
        if (stack == null) stack = readField(packet, "slot_data");
        if (stack == null) stack = readField(packet, "carried_item");
        if (stack != null) {
            Object item = readField(stack, "item");
            if (item != null) {
                Object id = readField(item, "value");
                d.addProperty("item", String.valueOf(id != null ? id : item));
            }
            Object count = readField(stack, "count");
            if (count != null) d.addProperty("count", String.valueOf(count));
        }

        extractChatText(packet, d);
        return d;
    }

    // 聊天文本提取：兼容 26.3 的几种包名和字段名
    private static void extractChatText(Object packet, JsonObject d) {
        String name = packet.getClass().getSimpleName();
        boolean isChatPacket = name.contains("Chat") || name.contains("SystemChat");
        if (!isChatPacket) return;

        // 1. 直接是 Component 的字段
        for (String field : new String[]{"message", "content", "text", "unsignedContent", "formatted"}) {
            Object v = readField(packet, field);
            if (v == null) continue;
            if (v instanceof Component c) {
                d.addProperty("text", c.getString());
                return;
            }
            if (v instanceof String s) {
                d.addProperty("text", s);
                return;
            }
        }

        // 2. ServerboundChatPacket 可能在 message / content 里是 String，上面已覆盖
        // 3. ClientboundPlayerChatPacket 的 content 可能是 PlayerChatMessage 对象，里面有 signedContent / unsignedContent
        Object content = readField(packet, "content");
        if (content != null && !(content instanceof Component)) {
            Object inner = readField(content, "unsignedContent");
            if (inner instanceof Component c) {
                d.addProperty("text", c.getString());
                return;
            }
            inner = readField(content, "decoratedContent");
            if (inner instanceof Component c) {
                d.addProperty("text", c.getString());
                return;
            }
            inner = readField(content, "signedContent");
            if (inner instanceof Component c) {
                d.addProperty("text", c.getString());
                return;
            }
        }
    }

    private static void putIfExists(Object obj, JsonObject d, String fieldName) {
        Object v = readField(obj, fieldName);
        if (v == null) return;
        if (v instanceof Number n) d.addProperty(fieldName, n);
        else if (v instanceof Boolean b) d.addProperty(fieldName, b);
        else d.addProperty(fieldName, String.valueOf(v));
    }

    private static Object readField(Object obj, String fieldName) {
        Class<?> c = obj.getClass();
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static synchronized void appendLine(Path file, String line) {
        try {
            Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOGGER.error("[PacketRecorder] Write failed", e);
        }
    }
}
