package com.lectometro.readingwrapped.analytics;

import java.util.List;
import java.util.UUID;

public record WrappedPayload(
        UUID userId,
        int year,
        String shareToken,
        SummaryMetrics summary,
        SeasonalityMetrics seasonality,
        PreferencesMetrics preferences,
        ArchetypeMetrics archetype
) {
    public record BookExtreme(
            String title,
            String author,
            int pages,
            String coverUrl
    ) {}

    public record SummaryMetrics(
            int totalBooks,
            int totalPages,
            double averagePagesPerDay,
            double averageRatingGiven,
            BookExtreme longestBook,
            BookExtreme shortestBook
    ) {}

    public record SeasonalityMetrics(
            String topMonth,
            List<Integer> booksPerMonth,
            int longestStreakMonths
    ) {}

    public record GenreStat(
            String genre,
            int count,
            double percentage
    ) {}

    public record AuthorStat(
            String author,
            int booksRead,
            int totalPages
    ) {}

    public record PreferencesMetrics(
            List<GenreStat> topGenres,
            List<AuthorStat> topAuthors
    ) {}

    public record ArchetypeMetrics(
            String code,
            String title,
            String description
    ) {}
}
