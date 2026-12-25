package com.mystipixel.royalvotes.data;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;

/** The stretches of time a leaderboard covers. A key is a whole number that grows with each new period. */
public enum Period {
    /** Monday to Sunday; the key is the epoch day of the Monday. */
    WEEK {
        @Override
        public long keyOf(LocalDate day) {
            return day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay();
        }

        @Override
        public String label(long key) {
            return LocalDate.ofEpochDay(key).toString();
        }

        @Override
        public long steps(long from, long to) {
            return (to - from) / 7;
        }
    },
    /** A calendar month; the key counts months since year 0. */
    MONTH {
        @Override
        public long keyOf(LocalDate day) {
            return day.getYear() * 12L + day.getMonthValue() - 1;
        }

        @Override
        public String label(long key) {
            return String.format("%04d-%02d", key / 12, key % 12 + 1);
        }

        @Override
        public long steps(long from, long to) {
            return to - from;
        }
    };

    /** A key before the first one was stored. */
    public static final long UNSET = Long.MIN_VALUE;

    public abstract long keyOf(LocalDate day);

    /** The Monday (2026-12-21) or the month (2026-12), for messages. */
    public abstract String label(long key);

    /** Whole periods from one key to another, negative when {@code to} is earlier. */
    public abstract long steps(long from, long to);

    /** The name in config.yml, data.yml and commands. */
    public String id() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
