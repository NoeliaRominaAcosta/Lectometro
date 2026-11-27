package com.lectometro.readingwrapped.catalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.util.StringUtils;

public final class IsbnResolver {

    private IsbnResolver() {}

    public static String resolveIsbn13OrSynthetic(String rawIsbn13, String rawIsbn10, String title, String author) {
        String cleaned13 = cleanIsbn(rawIsbn13);
        if (cleaned13.length() == 13 && cleaned13.chars().allMatch(Character::isDigit)) {
            return cleaned13;
        }
        if (cleaned13.length() == 10) {
            String converted = convertIsbn10To13(cleaned13);
            if (converted != null) {
                return converted;
            }
        }

        String cleaned10 = cleanIsbn(rawIsbn10);
        if (cleaned10.length() == 13 && cleaned10.chars().allMatch(Character::isDigit)) {
            return cleaned10;
        }
        if (cleaned10.length() == 10) {
            String converted = convertIsbn10To13(cleaned10);
            if (converted != null) {
                return converted;
            }
        }

        // Si viene un ISBN válido entre 10 y 20 chars que no empieza con SYNTH-, pero tampoco está vacío
        if (StringUtils.hasText(cleaned13) && cleaned13.length() >= 10 && cleaned13.length() <= 20
                && cleaned13.chars().allMatch(Character::isDigit)) {
            return cleaned13;
        }

        return generateSyntheticIsbn(title, author);
    }

    public static String cleanIsbn(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        // Limpia formato de Goodreads ="9780441172719" -> solo digitos o X
        return raw.toUpperCase(Locale.ROOT).replaceAll("[^0-9X]", "");
    }

    public static String convertIsbn10To13(String isbn10) {
        if (isbn10 == null || isbn10.length() != 10) {
            return null;
        }
        String core9 = isbn10.substring(0, 9);
        if (!core9.chars().allMatch(Character::isDigit)) {
            return null;
        }
        String prefix12 = "978" + core9;
        int sum = 0;
        for (int i = 0; i < 12; i++) {
            int digit = prefix12.charAt(i) - '0';
            sum += (i % 2 == 0) ? digit : digit * 3;
        }
        int checkDigit = (10 - (sum % 10)) % 10;
        return prefix12 + checkDigit;
    }

    public static String generateSyntheticIsbn(String title, String author) {
        String normTitle = normalizeText(title);
        String normAuthor = normalizeText(author);
        String canonical = normTitle + "|" + normAuthor;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            return "SYNTH-" + hex.substring(0, 14);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 no disponible", e);
        }
    }

    public static boolean isSynthetic(String isbn13) {
        return isbn13 != null && isbn13.startsWith("SYNTH-");
    }

    private static String normalizeText(String input) {
        if (!StringUtils.hasText(input)) {
            return "unknown";
        }
        String nfd = Normalizer.normalize(input.trim().toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        return nfd.replaceAll("\\p{M}", "").replaceAll("\\s+", " ");
    }
}
