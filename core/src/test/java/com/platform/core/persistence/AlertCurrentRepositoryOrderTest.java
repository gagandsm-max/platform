package com.platform.core.persistence;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlertCurrentRepositoryOrderTest {

    @Test
    void listOrderUsesTheImmutableAlertId() throws Exception {
        assertEquals("alert_id DESC", AlertCurrentRepository.LIST_ORDER_BY);
        assertFalse(AlertCurrentRepository.LIST_ORDER_BY.contains("last_evaluated_at"));

        Path modulePath = Path.of("src/main/java/com/platform/core/persistence/AlertCurrentRepository.java");
        Path repoPath = Path.of("core/src/main/java/com/platform/core/persistence/AlertCurrentRepository.java");
        String source = Files.readString(Files.exists(modulePath) ? modulePath : repoPath, StandardCharsets.UTF_8);
        assertTrue(source.contains("ORDER BY \" + LIST_ORDER_BY + \" LIMIT :limit OFFSET :offset"));
        assertFalse(source.contains("ORDER BY last_evaluated_at"));
    }
}
