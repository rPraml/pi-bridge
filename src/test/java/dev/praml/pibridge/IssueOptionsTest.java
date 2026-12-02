package dev.praml.pibridge;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IssueOptionsTest {
    @Test
    void parsesDirectivesAndKeepsInstructions() {
        var options = IssueOptions.parse("""
                model: gpt-6.2sol
                thinking: high
                review: no
                budget: 20
                
                Implement OAuth2.
                """);
        assertEquals("gpt-6.2sol", options.model());
        assertEquals("high", options.thinking());
        assertEquals(false, options.review());
        assertEquals(new BigDecimal("20"), options.budgetUsd());
        assertTrue(options.prompt().contains("Implement OAuth2."));
        assertFalse(options.prompt().contains("review: no"));
    }

    @Test
    void ignoresDirectivesInFencedCodeAndInlineText() {
        var options = IssueOptions.parse("""
                Here is a config example:
                ```yaml
                model: wrong-example
                review: yes
                ```
                The value model: also is just prose.
                review: no
                """);
        assertNull(options.model());
        assertEquals(false, options.review());
        assertTrue(options.prompt().contains("model: wrong-example"));
        assertTrue(options.prompt().contains("The value model: also"));
    }

    @Test
    void rejectsInvalidOverrides() {
        assertThrows(IllegalArgumentException.class, () -> IssueOptions.parse("thinking: superhigh"));
        assertThrows(IllegalArgumentException.class, () -> IssueOptions.parse("review: maybe"));
        assertThrows(IllegalArgumentException.class, () -> IssueOptions.parse("budget: -1"));
        assertThrows(IllegalArgumentException.class, () -> IssueOptions.parse("model: ../../foo"));
    }

    @Test
    void unknownKeysRemainText() {
        var options = IssueOptions.parse("custom: value\nDo the work.");
        assertEquals("custom: value\nDo the work.", options.prompt());
    }
}
