package com.portfolio.securerag;

import com.portfolio.securerag.service.Chunker;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkerTest {

    @Test
    void createsChunksWithinSize() {
        Chunker chunker = new Chunker();
        String text = "This is a long text that should be split into smaller chunks for embedding and retrieval.".repeat(10);

        var chunks = chunker.chunk(text, 120, 20);

        assertFalse(chunks.isEmpty());
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 120);
        }
    }

    @Test
    void preservesSplitBoundariesAndOverlap() {
        Chunker chunker = new Chunker();
        assertEquals(List.of("abcdefgh", "gh xyz"), chunker.chunk("abcdefgh xyz", 8, 2));
        assertEquals(List.of("abcdef", "ef ghijk"), chunker.chunk("abcdef ghijk", 8, 2));
        assertEquals(List.of("abcd efg", "fghijk"), chunker.chunk("abcd efghijk", 8, 2));
    }
}
