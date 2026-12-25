package com.yourname.packetrecorder;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class PacketRecorder implements ModInitializer {
    public static final String MOD_ID = "packet-recorder";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> PacketLogWriter.flushAll());
        LOGGER.info("Packet Recorder initialized");
    }

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }
}
