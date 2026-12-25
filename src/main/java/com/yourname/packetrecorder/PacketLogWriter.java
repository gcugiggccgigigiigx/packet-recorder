package com.yourname.packetrecorder;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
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

    // 跳过的字段名（太大或没意义）
    private static final Set<String> SKIP_FIELDS = Set.of(
            "serializer", "streamCodec", "type", "direction", "TYPE", "STREAM_CODEC"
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

    // ====== 通用字段挖掘 ======
    private static JsonObject extractFields(Object packet) {
        JsonObject d = new JsonObject();
        Class<?> c = packet.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (SKIP_FIELDS.contains(f.getName())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(packet);
                    if (v == null) continue;
                    putValue(d, f.getName(), v, 0);
                } catch (Throwable ignored) {}
            }
            c = c.getSuperclass();
        }
        return d;
    }

    private static void putValue(JsonObject d, String key, Object v, int depth) {
        if (v == null) return;
        if (depth > 4) return;

        if (v instanceof Number n) {
            d.addProperty(key, n);
            return;
        }
        if (v instanceof Boolean b) {
            d.addProperty(key, b);
            return;
        }
        if (v instanceof String s) {
            d.addProperty(key, s);
            return;
        }
        if (v instanceof Enum<?> e) {
            d.addProperty(key, e.name());
            return;
        }
        if (v instanceof Identifier id) {
            d.addProperty(key, id.toString());
            return;
        }
        if (v instanceof Component comp) {
            d.addProperty(key, comp.getString());
            return;
        }
        if (v instanceof Item item) {
            try {
                d.addProperty(key, item.toString());
            } catch (Throwable ignored) {
                d.addProperty(key, "item@" + System.identityHashCode(item));
            }
            return;
        }
        if (v instanceof ItemStack stack) {
            try {
                Object item = readField(stack, "item");
                Object count = readField(stack, "count");
                if (item != null) d.addProperty(key + ".item", String.valueOf(item));
                if (count != null) d.addProperty(key + ".count", String.valueOf(count));
            } catch (Throwable ignored) {}
            return;
        }
        if (v instanceof BlockPos pos) {
            d.addProperty(key + ".x", pos.getX());
            d.addProperty(key + ".y", pos.getY());
            d.addProperty(key + ".z", pos.getZ());
            return;
        }
        if (v instanceof Direction dir) {
            d.addProperty(key, dir.name());
            return;
        }
        if (v instanceof byte[] bytes) {
            if (bytes.length <= 512) {
                d.addProperty(key, Base64.getEncoder().encodeToString(bytes));
            } else {
                d.addProperty(key, "byte[" + bytes.length + "]");
            }
            return;
        }
        if (v instanceof int[] arr) {
            if (arr.length <= 64) {
                JsonArray ja = new JsonArray();
                for (int i : arr) ja.add(i);
                d.add(key, ja);
            } else {
                d.addProperty(key, "int[" + arr.length + "]");
            }
            return;
        }
        if (v instanceof Iterable<?> iter) {
            JsonArray ja = new JsonArray();
            int i = 0;
            for (Object o : iter) {
                if (i >= 32) break;
                ja.add(String.valueOf(o));
                i++;
            }
            d.add(key, ja);
            return;
        }
        // 其他对象：递归读一层
        if (depth < 2) {
            Class<?> vc = v.getClass();
            // 只递归 minecraft 包下的类，避免把 java.net.* 之类的序列化进去
            String pkg = vc.getName();
            if (pkg.startsWith("net.minecraft.")) {
                Class<?> cur = vc;
                while (cur != null && cur != Object.class) {
                    for (Field f : cur.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        if (SKIP_FIELDS.contains(f.getName())) continue;
                        try {
                            f.setAccessible(true);
                            Object fv = f.get(v);
                            if (fv == null) continue;
                            putValue(d, key + "." + f.getName(), fv, depth + 1);
                        } catch (Throwable ignored) {}
                    }
                    cur = cur.getSuperclass();
                }
            }
        }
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
