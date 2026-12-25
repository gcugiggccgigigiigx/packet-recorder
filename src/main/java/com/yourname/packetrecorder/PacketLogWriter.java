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
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.stream.Stream;

public class PacketLogWriter {
    private static final String MOD_ID = "packet-recorder";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    private static final Gson GSON = new Gson();
    private static final long KEEP_DAYS = 7L;

    private static Path c2sFile;
    private static Path s2cFile;
    private static volatile boolean initialized = false;
    private static volatile boolean sessionInfoWritten = false;

    private static final List<JsonObject> pendingC2S = new ArrayList<>();
    private static final List<JsonObject> pendingS2C = new ArrayList<>();

    // 高频聚合包（按秒折叠，不跨操作）
    private static final Set<String> FLOOD_C2S = Set.of(
            "Pos", "Rot", "PosRot", "StatusOnly", "ServerboundMovePlayerPacket",
            "ServerboundClientTickEndPacket",
            "ServerboundPlayerInputPacket",
            "ServerboundChunkBatchReceivedPacket"
    );
    private static final Set<String> FLOOD_S2C = Set.of(
            "Pos", "Rot", "PosRot",
            "ClientboundEntityPositionSyncPacket",
            "ClientboundRotateHeadPacket",
            "ClientboundSetEntityMotionPacket",
            "ClientboundSetEntityDataPacket",
            "ClientboundUpdateAttributesPacket",
            "ClientboundSetTimePacket",
            "ClientboundTabListPacket",
            "ClientboundSetTitlesAnimationPacket",
            "ClientboundSetTitleTextPacket",
            "ClientboundSetSubtitleTextPacket",
            "ClientboundSetActionBarTextPacket",
            "ClientboundChunkBatchStartPacket",
            "ClientboundChunkBatchFinishedPacket",
            "ClientboundLevelChunkWithLightPacket",
            "ClientboundLightUpdatePacket",
            "ClientboundForgetLevelChunkPacket"
    );

    // 大包：跳过字段提取，只记包名
    private static final Set<String> SKIP_EXTRACT = Set.of(
            "ClientboundLevelChunkWithLightPacket",
            "ClientboundLightUpdatePacket",
            "ClientboundRegistryDataPacket",
            "ClientboundUpdateTagsPacket",
            "ClientboundCommandsPacket",
            "ClientboundUpdateRecipesPacket",
            "ClientboundRecipeBookAddPacket",
            "ClientboundPlayerInfoUpdatePacket",
            "ClientboundUpdateAdvancementsPacket"
    );

    // 通用反射时跳过这些字段名（反序列化器、类型常量等）
    private static final Set<String> SKIP_FIELDS = Set.of(
            "serializer", "streamCodec", "type", "direction", "TYPE", "STREAM_CODEC"
    );

    // C2S 1秒窗口
    private static long c2sWinSec = -1;
    private static long c2sWinFirst = 0;
    private static long c2sWinLast = 0;
    private static int c2sWinMove = 0;
    private static int c2sWinTick = 0;
    private static int c2sWinInput = 0;
    private static int c2sWinChunkBatch = 0;
    private static int c2sOnGroundTrue = 0;
    private static int c2sOnGroundFalse = 0;
    private static final Set<String> c2sWinTypes = new LinkedHashSet<>();
    private static final JsonObject c2sWinFirstData = new JsonObject();
    private static final JsonObject c2sWinLastData = new JsonObject();

    // S2C 1秒窗口
    private static long s2cWinSec = -1;
    private static long s2cWinFirst = 0;
    private static long s2cWinLast = 0;
    private static int s2cWinCount = 0;
    private static final Set<String> s2cWinTypes = new LinkedHashSet<>();
    private static final JsonObject s2cWinLastData = new JsonObject();

    // 各包类型的最后一次数据（用于窗口 last）
    private static final Map<String, JsonObject> c2sLastByType = new java.util.HashMap<>();
    private static final Map<String, JsonObject> s2cLastByType = new java.util.HashMap<>();

    public static void init() {
        if (initialized) return;
        synchronized (PacketLogWriter.class) {
            if (initialized) return;
            initialized = true;

            Path configRoot = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
            cleanupOldLogs(configRoot);

            String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"));
            Path root = configRoot.resolve(ts);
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

                writeMeta(c2sFile, "c2s", singleplayer);
                writeMeta(s2cFile, "s2c", singleplayer);
                LOGGER.info("[PacketRecorder] Logging to {}", dir.toAbsolutePath());
            } catch (IOException e) {
                LOGGER.error("[PacketRecorder] Init failed", e);
            }
        }
    }

    private static void cleanupOldLogs(Path configRoot) {
        if (!Files.isDirectory(configRoot)) return;
        Instant cutoff = Instant.now().minus(Duration.ofDays(KEEP_DAYS));
        try (Stream<Path> stream = Files.list(configRoot)) {
            List<Path> dirs = new ArrayList<>();
            stream.filter(Files::isDirectory).forEach(dirs::add);
            for (Path d : dirs) {
                try {
                    FileTime ft = Files.getLastModifiedTime(d);
                    if (ft.toInstant().isBefore(cutoff)) {
                        deleteRecursive(d);
                        LOGGER.info("[PacketRecorder] Deleted old log dir {}", d.getFileName());
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static void deleteRecursive(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    private static void writeMeta(Path file, String side, boolean singleplayerAtStart) {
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
        meta.addProperty("singleplayer", singleplayerAtStart);
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                meta.addProperty("screenWidth", mc.getWindow().getWidth());
                meta.addProperty("screenHeight", mc.getWindow().getHeight());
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

    private static void tryWriteSessionInfo() {
        if (sessionInfoWritten) return;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.player == null) return;
            long now = System.currentTimeMillis();
            JsonObject info = new JsonObject();
            info.addProperty("t", now);
            info.addProperty("event", "SessionInfo");
            info.addProperty("singleplayer", mc.getSingleplayerServer() != null);
            info.addProperty("playerName", mc.player.getName().getString());
            info.addProperty("playerUUID", mc.player.getUUID().toString());
            if (mc.getConnection() != null && mc.getConnection().getServerData() != null) {
                info.addProperty("serverAddress", mc.getConnection().getServerData().ip);
            }
            String line = GSON.toJson(info);
            if (c2sFile != null) appendLine(c2sFile, line);
            if (s2cFile != null) appendLine(s2cFile, line);
            sessionInfoWritten = true;
        } catch (Throwable ignored) {}
    }

    private static void replayPending() {
        if (c2sFile == null || s2cFile == null) return;
        for (JsonObject o : pendingC2S) appendLine(c2sFile, GSON.toJson(o));
        for (JsonObject o : pendingS2C) appendLine(s2cFile, GSON.toJson(o));
        pendingC2S.clear();
        pendingS2C.clear();
    }

    // ============ 入口 ============
    public static synchronized void record(String dir, Object packet) {
        String name = packet.getClass().getSimpleName();
        String outerName = name.contains("$") ? name.substring(0, name.indexOf('$')) : name;

        // Bundle 展开
        if ("ClientboundBundlePacket".equals(name)) {
            if (!initialized) return;
            handleBundle(packet);
            return;
        }

        // 延迟初始化：ClientboundLoginPacket 触发
        if (!initialized) {
            if ("ClientboundLoginPacket".equals(name)) {
                init();
                replayPending();
                // 继续往下走，把当前 Login 包也记下来
            } else {
                JsonObject p = new JsonObject();
                p.addProperty("t", System.currentTimeMillis());
                p.addProperty("dir", dir);
                p.addProperty("pkt", name);
                if ("C2S".equals(dir)) pendingC2S.add(p);
                else pendingS2C.add(p);
                return;
            }
        }

        // 补 SessionInfo
        if (!sessionInfoWritten) tryWriteSessionInfo();

        // 方向过滤
        if ("C2S".equals(dir) && (name.startsWith("Clientbound") || outerName.startsWith("Clientbound"))) return;
        if ("S2C".equals(dir) && (name.startsWith("Serverbound") || outerName.startsWith("Serverbound"))) return;

        Path file = "C2S".equals(dir) ? c2sFile : s2cFile;
        if (file == null) return;

        boolean isC2S = "C2S".equals(dir);

        // 高频聚合
        if (isC2S && (FLOOD_C2S.contains(name) || FLOOD_C2S.contains(outerName))) {
            handleC2SFlood(name, outerName, packet);
            return;
        }
        if (!isC2S && (FLOOD_S2C.contains(name) || FLOOD_S2C.contains(outerName))) {
            handleS2CFlood(name, outerName, packet);
            return;
        }

        // 关键包：先刷窗口
        flushC2SWin();
        flushS2CWin();

        JsonObject data;
        if (SKIP_EXTRACT.contains(name) || SKIP_EXTRACT.contains(outerName)) {
            data = new JsonObject();
            data.addProperty("_skipped", "large");
        } else {
            data = extractFields(packet);
        }

        JsonObject obj = new JsonObject();
        obj.addProperty("t", System.currentTimeMillis());
        obj.addProperty("dir", dir);
        obj.addProperty("pkt", name);
        if (data.size() > 0) obj.add("d", data);
        appendLine(file, GSON.toJson(obj));
    }

    private static void handleBundle(Object bundlePacket) {
        Object sub = readField(bundlePacket, "packets");
        if (sub == null) sub = readField(bundlePacket, "subPackets");
        if (sub == null) return;
        try {
            if (sub instanceof Iterable<?> iter) {
                for (Object p : iter) {
                    if (p != null) record("S2C", p);
                }
            }
        } catch (Throwable ignored) {}
    }

    // ============ C2S 高频聚合 ============
    private static void handleC2SFlood(String name, String outer, Object packet) {
        if (c2sFile == null) return;
        long now = System.currentTimeMillis();
        long sec = now / 1000L;
        if (c2sWinSec != -1 && sec != c2sWinSec) {
            flushC2SWin();
        }
        if (c2sWinSec == -1) {
            c2sWinSec = sec;
            c2sWinFirst = now;
            c2sWinMove = 0;
            c2sWinTick = 0;
            c2sWinInput = 0;
            c2sWinChunkBatch = 0;
            c2sOnGroundTrue = 0;
            c2sOnGroundFalse = 0;
            c2sWinTypes.clear();
            c2sWinFirstData.entrySet().clear();
            c2sWinLastData.entrySet().clear();
            c2sLastByType.clear();
        }
        c2sWinLast = now;

        boolean isMove = "Pos".equals(name) || "Rot".equals(name) || "PosRot".equals(name)
                || "StatusOnly".equals(name) || "ServerboundMovePlayerPacket".equals(outer);
        boolean isTick = "ServerboundClientTickEndPacket".equals(name);
        boolean isInput = "ServerboundPlayerInputPacket".equals(name);
        boolean isChunkBatch = "ServerboundChunkBatchReceivedPacket".equals(name);

        c2sWinTypes.add(name);

        JsonObject d = null;
        if (isMove) {
            c2sWinMove++;
            d = extractFields(packet);
            if (c2sWinFirstData.size() == 0 && d.size() > 0) {
                d.entrySet().forEach(e -> c2sWinFirstData.add(e.getKey(), e.getValue()));
            }
            if (d.size() > 0) {
                c2sWinLastData.entrySet().clear();
                d.entrySet().forEach(e -> c2sWinLastData.add(e.getKey(), e.getValue()));
            }
            if (d.has("onGround")) {
                try {
                    if (d.get("onGround").getAsBoolean()) c2sOnGroundTrue++;
                    else c2sOnGroundFalse++;
                } catch (Throwable ignored) {}
            }
        } else if (isTick) {
            c2sWinTick++;
        } else if (isInput) {
            c2sWinInput++;
            d = extractFields(packet);
            if (d != null && d.size() > 0) {
                JsonObject copy = new JsonObject();
                d.entrySet().forEach(e -> copy.add(e.getKey(), e.getValue()));
                c2sLastByType.put(name, copy);
            }
        } else if (isChunkBatch) {
            c2sWinChunkBatch++;
        }
    }

    private static void flushC2SWin() {
        if (c2sFile == null || c2sWinSec == -1) return;
        if (c2sWinMove + c2sWinTick + c2sWinInput + c2sWinChunkBatch == 0) {
            c2sWinSec = -1;
            return;
        }
        JsonObject obj = new JsonObject();
        obj.addProperty("t", c2sWinFirst);
        obj.addProperty("dir", "C2S");
        obj.addProperty("pkt", "FloodWindow");
        JsonObject d = new JsonObject();
        d.addProperty("from", c2sWinFirst);
        d.addProperty("to", c2sWinLast);
        if (c2sWinMove > 0) d.addProperty("moveCount", c2sWinMove);
        if (c2sWinTick > 0) d.addProperty("tickCount", c2sWinTick);
        if (c2sWinInput > 0) d.addProperty("inputCount", c2sWinInput);
        if (c2sWinChunkBatch > 0) d.addProperty("chunkBatchCount", c2sWinChunkBatch);
        if (c2sOnGroundTrue + c2sOnGroundFalse > 0) {
            d.addProperty("onGroundTrue", c2sOnGroundTrue);
            d.addProperty("onGroundFalse", c2sOnGroundFalse);
        }
        if (!c2sWinTypes.isEmpty()) {
            JsonArray types = new JsonArray();
            for (String t : c2sWinTypes) types.add(t);
            d.add("types", types);
        }
        if (c2sWinFirstData.size() > 0) d.add("first", c2sWinFirstData);
        if (c2sWinLastData.size() > 0) d.add("last", c2sWinLastData);
        if (!c2sLastByType.isEmpty()) {
            JsonObject lastByType = new JsonObject();
            c2sLastByType.forEach((k, v) -> lastByType.add(k, v));
            d.add("lastByType", lastByType);
        }
        obj.add("d", d);
        appendLine(c2sFile, GSON.toJson(obj));
        c2sWinSec = -1;
    }

    // ============ S2C 高频聚合 ============
    private static void handleS2CFlood(String name, String outer, Object packet) {
        if (s2cFile == null) return;
        long now = System.currentTimeMillis();
        long sec = now / 1000L;
        if (s2cWinSec != -1 && sec != s2cWinSec) {
            flushS2CWin();
        }
        if (s2cWinSec == -1) {
            s2cWinSec = sec;
            s2cWinFirst = now;
            s2cWinCount = 0;
            s2cWinTypes.clear();
            s2cWinLastData.entrySet().clear();
            s2cLastByType.clear();
        }
        s2cWinLast = now;
        s2cWinCount++;
        s2cWinTypes.add(name);

        JsonObject d = null;
        if (!SKIP_EXTRACT.contains(name) && !SKIP_EXTRACT.contains(outer)) {
            try {
                d = extractFields(packet);
            } catch (Throwable ignored) {}
        }
        if (d != null && d.size() > 0) {
            JsonObject copy = new JsonObject();
            d.entrySet().forEach(e -> copy.add(e.getKey(), e.getValue()));
            s2cLastByType.put(name, copy);
            // 通用 last 也更新
            s2cWinLastData.entrySet().clear();
            d.entrySet().forEach(e -> s2cWinLastData.add(e.getKey(), e.getValue()));
        }
    }

    private static void flushS2CWin() {
        if (s2cFile == null || s2cWinSec == -1 || s2cWinCount == 0) {
            s2cWinSec = -1;
            return;
        }
        JsonObject obj = new JsonObject();
        obj.addProperty("t", s2cWinFirst);
        obj.addProperty("dir", "S2C");
        obj.addProperty("pkt", "FloodWindow");
        JsonObject d = new JsonObject();
        d.addProperty("from", s2cWinFirst);
        d.addProperty("to", s2cWinLast);
        d.addProperty("count", s2cWinCount);
        if (!s2cWinTypes.isEmpty()) {
            JsonArray types = new JsonArray();
            for (String t : s2cWinTypes) types.add(t);
            d.add("types", types);
        }
        if (s2cWinLastData.size() > 0) d.add("last", s2cWinLastData);
        if (!s2cLastByType.isEmpty()) {
            JsonObject lastByType = new JsonObject();
            s2cLastByType.forEach((k, v) -> lastByType.add(k, v));
            d.add("lastByType", lastByType);
        }
        obj.add("d", d);
        appendLine(s2cFile, GSON.toJson(obj));
        s2cWinSec = -1;
    }

    public static synchronized void flushAll() {
        tryWriteSessionInfo();
        flushC2SWin();
        flushS2CWin();
    }

    // ============ 通用字段挖掘 ============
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
        String name = packet.getClass().getSimpleName();
        if (name.contains("ChatCommand") && !d.has("command")) {
            Object cmd = readField(packet, "command");
            if (cmd instanceof String s) d.addProperty("command", s);
        }
        return d;
    }

    private static void putValue(JsonObject d, String key, Object v, int depth) {
        if (v == null || depth > 4) return;
        if (v instanceof Number n) { d.addProperty(key, n); return; }
        if (v instanceof Boolean b) { d.addProperty(key, b); return; }
        if (v instanceof String s) { d.addProperty(key, s); return; }
        if (v instanceof Enum<?> e) { d.addProperty(key, e.name()); return; }
        if (v instanceof Identifier id) { d.addProperty(key, id.toString()); return; }
        if (v instanceof Component comp) { d.addProperty(key, comp.getString()); return; }
        if (v instanceof Item item) { d.addProperty(key, String.valueOf(item)); return; }
        if (v instanceof ItemStack stack) {
            Object item = readField(stack, "item");
            Object count = readField(stack, "count");
            if (item != null) d.addProperty(key + ".item", String.valueOf(item));
            if (count != null) d.addProperty(key + ".count", String.valueOf(count));
            return;
        }
        if (v instanceof BlockPos pos) {
            d.addProperty(key + ".x", pos.getX());
            d.addProperty(key + ".y", pos.getY());
            d.addProperty(key + ".z", pos.getZ());
            return;
        }
        if (v instanceof Direction dir) { d.addProperty(key, dir.name()); return; }
        if (v instanceof byte[] bytes) {
            if (bytes.length <= 512) d.addProperty(key, Base64.getEncoder().encodeToString(bytes));
            else d.addProperty(key, "byte[" + bytes.length + "]");
            return;
        }
        if (v instanceof int[] arr) {
            if (arr.length <= 64) {
                JsonArray ja = new JsonArray();
                for (int i : arr) ja.add(i);
                d.add(key, ja);
            } else d.addProperty(key, "int[" + arr.length + "]");
            return;
        }
        if (v instanceof Iterable<?> iter) {
            JsonArray ja = new JsonArray();
            int i = 0;
            for (Object o : iter) {
                if (i >= 64) break;
                if (o == null) { ja.add((String) null); i++; continue; }
                if (o instanceof ItemStack stk) {
                    JsonObject so = new JsonObject();
                    Object item = readField(stk, "item");
                    Object count = readField(stk, "count");
                    if (item != null) so.addProperty("item", String.valueOf(item));
                    if (count != null) so.addProperty("count", String.valueOf(count));
                    ja.add(so);
                } else if (o instanceof Component comp) {
                    ja.add(comp.getString());
                } else if (o instanceof Number || o instanceof Boolean || o instanceof String) {
                    ja.add(GSON.toJsonTree(o));
                } else {
                    ja.add(String.valueOf(o));
                }
                i++;
            }
            d.add(key, ja);
            return;
        }
        if (v instanceof Map<?, ?> map) {
            JsonObject mo = new JsonObject();
            int i = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (i >= 32) break;
                String k = String.valueOf(e.getKey());
                Object val = e.getValue();
                if (val instanceof Number n) mo.addProperty(k, n);
                else if (val instanceof Boolean b) mo.addProperty(k, b);
                else if (val instanceof String s) mo.addProperty(k, s);
                else if (val instanceof Component c) mo.addProperty(k, c.getString());
                else if (val instanceof ItemStack stk) {
                    JsonObject so = new JsonObject();
                    Object item = readField(stk, "item");
                    Object count = readField(stk, "count");
                    if (item != null) so.addProperty("item", String.valueOf(item));
                    if (count != null) so.addProperty("count", String.valueOf(count));
                    mo.add(k, so);
                } else mo.addProperty(k, String.valueOf(val));
                i++;
            }
            d.add(key, mo);
            return;
        }
        if (depth < 2) {
            Class<?> vc = v.getClass();
            if (vc.getName().startsWith("net.minecraft.")) {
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
