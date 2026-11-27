package com.javatechie.modulithallocationservice.chatallocation.api;

/** Body of API-9: the per-agent capacity ceiling, 1 to 99. */
public record OverrideRequest(Integer maxActiveChats) {
}
