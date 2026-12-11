package dev.kblang.kotlin.k2;

/**
 * Pure-Java result describing missing abstract members to implement in a Kotlin class/object.
 */
public record K2AbstractMembersResult(
        int classEndOffset,
        int memberCount,
        String stubsText
) {
}
