package dev.praml.pibridge;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Parses operator-approved issue text. Only standalone top-level key/value lines
 * outside fenced Markdown code blocks are configuration; the rest is the prompt.
 * Callers must authenticate/authorize a comment BEFORE parsing it.
 */
public record IssueOptions(@Nullable String model, @Nullable String thinking, @Nullable Boolean review, @Nullable BigDecimal budgetUsd,
                           String prompt) {
    private static final String DIRECTIVE_REGEX = "^(model|thinking|review|budget):[ \\t]*(.*?)[ \\t]*$";
    private static final Pattern DIRECTIVE = Pattern.compile(DIRECTIVE_REGEX, Pattern.CASE_INSENSITIVE);
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/-]{0,127}");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,}).*$");
    private static final List<String> THINKING = List.of("off", "minimal", "low", "medium", "high", "xhigh", "max");

    public static IssueOptions parse(String approvedText) {
        if (approvedText == null) {
            throw new IllegalArgumentException("approvedText");
        }
        String model = null;
        String thinking = null;
        Boolean review = null;
        BigDecimal budget = null;
        List<String> prompt = new ArrayList<>();
        var seen = new java.util.HashSet<String>();
        char fence = 0;
        int fenceLength = 0;
        String[] lines = approvedText.split("\\R", -1);
        for (String line : lines) {
            Matcher delimiter = FENCE.matcher(line);
            if (delimiter.matches()) {
                String marks = delimiter.group(1);
                if (fence == 0) {
                    fence = marks.charAt(0);
                    fenceLength = marks.length();
                } else if (marks.charAt(0) == fence && marks.length() >= fenceLength && line
                        .trim()
                        .matches(Pattern.quote(marks) + "[ \\t]*")) {
                    fence = 0;
                    fenceLength = 0;
                }
                prompt.add(line);
                continue;
            }
            if (fence != 0) {
                prompt.add(line);
                continue;
            }
            Matcher m = DIRECTIVE.matcher(line);
            if (!m.matches()) {
                prompt.add(line);
                continue;
            }
            String key = m.group(1).toLowerCase(Locale.ROOT);
            if (!seen.add(key)) {
                throw new IllegalArgumentException("Duplicate " + key + " option");
            }
            String value = m.group(2).trim();
            if (value.isEmpty()) {
                throw new IllegalArgumentException("Missing " + key + " value");
            }
            switch (key) {
                case "model" -> {
                    if (!MODEL.matcher(value).matches()) {
                        throw new IllegalArgumentException("Invalid model");
                    }
                    model = value;
                }
                case "thinking" -> {
                    thinking = value.toLowerCase(Locale.ROOT);
                    if (!THINKING.contains(thinking)) {
                        throw new IllegalArgumentException("Invalid thinking");
                    }
                }
                case "review" -> review = switch (value.toLowerCase(Locale.ROOT)) {
                    case "yes", "true" -> true;
                    case "no", "false" -> false;
                    default -> throw new IllegalArgumentException("Invalid review");
                };
                case "budget" -> {
                    try {
                        if (!value.matches("[0-9]{1,5}(?:\\.[0-9]{1,6})?")) {
                            throw new NumberFormatException();
                        }
                        budget = new BigDecimal(value);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("Invalid budget", e);
                    }
                    if (budget.signum() <= 0 || budget.compareTo(new BigDecimal("10000")) > 0) {
                        throw new IllegalArgumentException("Budget must be between 0 and 10000 USD");
                    }
                }
                default -> throw new AssertionError(key);
            }
        }
        // Keep all non-directive content byte-for-byte, except normalized line endings.
        return new IssueOptions(model, thinking, review, budget, String.join("\n", prompt));
    }
}
