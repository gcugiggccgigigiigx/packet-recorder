package com.example.miaochat;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;

public class MiaoChatClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        ClientSendMessageEvents.MODIFY_CHAT.register(message -> {
            if (!message.endsWith("喵~")) {
                return message + "喵~";
            }
            return message;
        });
    }
}
