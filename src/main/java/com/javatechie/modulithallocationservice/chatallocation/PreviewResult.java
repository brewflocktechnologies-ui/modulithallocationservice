package com.javatechie.modulithallocationservice.chatallocation;

import com.javatechie.modulithallocationservice.chatallocation.domain.Candidate;
import com.javatechie.modulithallocationservice.chatallocation.domain.Rejection;

import java.util.List;

/** Outcome of previewing who would be chosen, without reserving anything (API-5). */
public sealed interface PreviewResult {

    record Preview(String strategyRequested, String strategyUsed, List<Candidate> candidates,
                   List<Rejection> rejections, Long decisionId) implements PreviewResult {
    }

    record ConversationNotFound() implements PreviewResult {
    }

    record NotAllocatable(String conversationStatus) implements PreviewResult {
    }
}
