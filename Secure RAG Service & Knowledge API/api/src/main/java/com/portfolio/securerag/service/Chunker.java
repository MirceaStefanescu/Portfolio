package com.portfolio.securerag.service;

import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class Chunker {

    public List<String> chunk(String text, int chunkSize, int overlap) {
        if (chunkSize <= 0 || overlap < 0 || overlap >= chunkSize) {
            throw new IllegalArgumentException("Chunk size must be positive and overlap between zero and chunk size minus one.");
        }
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return chunks;
        }

        String cleaned = text.trim();
        int start = 0;
        while (start < cleaned.length()) {
            int end = start + Math.min(chunkSize, cleaned.length() - start);
            if (end < cleaned.length()) {
                int midpoint = start + chunkSize / 2;
                for (int split = end; split > midpoint; split--) {
                    if (cleaned.charAt(split) == ' ') {
                        end = split;
                        break;
                    }
                }
            }
            String chunk = cleaned.substring(start, end).trim();
            if (!chunk.isBlank()) {
                chunks.add(chunk);
            }
            if (end == cleaned.length()) {
                break;
            }
            int nextStart = end - overlap;
            if (nextStart <= start) {
                nextStart = end;
            }
            start = nextStart;
        }
        return chunks;
    }
}
