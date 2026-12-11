package dev.kblang.kotlin.k2;

import java.nio.file.Path;

/**
 * Pure-Java file offset span returned by K2 highlights, references, implementations, and prepareRename.
 */
public record K2TextSpan(
        Path file,
        int startOffset,
        int endOffset,
        boolean writeAccess
) {
}
