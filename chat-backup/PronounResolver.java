package com.jujin.agent.chat;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Resolves pronouns and references in user messages.
 *
 * <p>Converts:
 * <ul>
 *   <li>"它" → current stock code</li>
 *   <li>"这只股票" → current stock code</li>
 *   <li>"上一个" → previous stock</li>
 * </ul>
 */
public class PronounResolver {

    private static final Pattern IT_PATTERN = Pattern.compile("它|这只股票|这个股票|这支股票");
    private static final Pattern PREVIOUS_PATTERN = Pattern.compile("上一个|上一只|前一个|前一只");

    /**
     * Resolve pronouns in user message using context.
     *
     * @param message user message
     * @param context conversation context
     * @return resolved message
     */
    public static String resolve(String message, ConversationContext context) {
        if (message == null || message.isBlank()) {
            return message;
        }

        String resolved = message;

        // Resolve "它" → current stock
        var currentStock = context.getCurrentStock();
        if (currentStock != null) {
            resolved = IT_PATTERN.matcher(resolved).replaceAll(currentStock);
        }

        // Resolve "上一个" → previous stock
        var mentioned = new ArrayList<>(context.getMentionedStocks());
        if (mentioned.size() >= 2) {
            String previous = mentioned.get(mentioned.size() - 2);
            resolved = PREVIOUS_PATTERN.matcher(resolved).replaceAll(previous);
        }

        return resolved;
    }

    /**
     * Extract stock references from message.
     *
     * @param message user message
     * @return list of stock codes mentioned
     */
    public static List<String> extractStockCodes(String message) {
        if (message == null) {
            return List.of();
        }

        var codes = new ArrayList<String>();

        // CN stocks: 6 digits
        var cnPattern = Pattern.compile("\\b(\\d{6})\\b");
        var cnMatcher = cnPattern.matcher(message);
        while (cnMatcher.find()) {
            codes.add(cnMatcher.group(1));
        }

        // US stocks: 2-5 uppercase letters
        var usPattern = Pattern.compile("\\b([A-Z]{2,5})\\b");
        var usMatcher = usPattern.matcher(message);
        while (usMatcher.find()) {
            String code = usMatcher.group(1);
            if (!isCommonWord(code)) {
                codes.add(code);
            }
        }

        return codes;
    }

    /**
     * Check if message contains pronouns that need resolution.
     */
    public static boolean containsPronouns(String message) {
        if (message == null) {
            return false;
        }
        return IT_PATTERN.matcher(message).find() ||
               PREVIOUS_PATTERN.matcher(message).find();
    }

    private static boolean isCommonWord(String word) {
        var commonWords = Set.of(
            "THE", "AND", "OR", "NOT", "FOR", "TO", "IN", "ON", "AT",
            "IS", "ARE", "WAS", "WERE", "BE", "BEEN", "AM",
            "IT", "HE", "SHE", "YOU", "WE", "THEY"
        );
        return commonWords.contains(word);
    }
}
