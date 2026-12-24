package com.mystipixel.royalvotes.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.yaml.snakeyaml.error.MarkedYAMLException;

import java.io.File;
import java.io.IOException;
import java.util.Optional;

/**
 * Strict YAML loading. {@code YamlConfiguration.loadConfiguration} answers a file it cannot parse with an
 * empty configuration, and code that then saves, or carries on as if nothing were configured, destroys
 * what the owner wrote. These helpers say that the file is broken instead.
 */
public final class ConfigFiles {

    private static final int MAX_PROBLEM_LENGTH = 200;

    private ConfigFiles() {
    }

    /** The parsed file. Throws instead of returning an empty configuration for a file that is not YAML. */
    public static YamlConfiguration parse(File file) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        return yaml;
    }

    /** Why the file cannot be used, as one short line for the console or chat; empty when it parses. */
    public static Optional<String> problem(File file) {
        try {
            parse(file);
            return Optional.empty();
        } catch (InvalidConfigurationException invalid) {
            return Optional.of(describe(invalid));
        } catch (IOException | RuntimeException unreadable) {
            return Optional.of(oneLine(String.valueOf(unreadable.getMessage())));
        }
    }

    /** "line 12: found character '\t' that cannot start any token", where the parser says where. */
    public static String describe(InvalidConfigurationException invalid) {
        if (invalid.getCause() instanceof MarkedYAMLException marked && marked.getProblemMark() != null) {
            String problem = marked.getProblem() == null ? "invalid YAML" : marked.getProblem();
            return oneLine("line " + (marked.getProblemMark().getLine() + 1) + ": " + problem);
        }
        return oneLine(String.valueOf(invalid.getMessage()));
    }

    private static String oneLine(String text) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= MAX_PROBLEM_LENGTH ? flat : flat.substring(0, MAX_PROBLEM_LENGTH) + "...";
    }
}
