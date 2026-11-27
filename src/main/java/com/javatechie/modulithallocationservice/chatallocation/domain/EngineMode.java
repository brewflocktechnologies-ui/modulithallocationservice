package com.javatechie.modulithallocationservice.chatallocation.domain;

/**
 * Rollout mode in force for one request (spec glossary). LEGACY and SHADOW both leave the committing write to the
 * pre-existing allocator; in this application that allocator is "manual assignment only", so neither of them
 * assigns anyone. NEW is the engine.
 */
public enum EngineMode {
    LEGACY,
    SHADOW,
    NEW
}
