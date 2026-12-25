package com.mystipixel.royalvotes.config;

import org.bukkit.configuration.InvalidConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigFilesTest {

    @TempDir
    Path folder;

    private File write(String content) throws IOException {
        Path file = folder.resolve("config.yml");
        Files.writeString(file, content);
        return file.toFile();
    }

    @Test
    void validYamlParses() throws Exception {
        File file = write("listener:\n  port: 8192\n  tokens:\n    default: \"abc\"\n");
        assertEquals("abc", ConfigFiles.parse(file).getString("listener.tokens.default"));
        assertEquals(Optional.empty(), ConfigFiles.problem(file));
    }

    // the case that used to end with config.yml rewritten: Bukkit's lenient loader returns an empty config
    @Test
    void aTabIsReportedWithItsLineInsteadOfAnEmptyConfig() throws Exception {
        File file = write("listener:\n  port: 8192\nrewards:\n\tvote:\n    commands: []\n");
        assertThrows(InvalidConfigurationException.class, () -> ConfigFiles.parse(file));
        String problem = ConfigFiles.problem(file).orElseThrow();
        assertTrue(problem.startsWith("line 4: "), problem);
        assertTrue(!problem.contains("\n") && problem.length() <= 210, problem);
    }

    @Test
    void badIndentAndNonMapAreProblems() throws Exception {
        assertTrue(ConfigFiles.problem(write("a:\n  b: 1\n c: 2\n")).isPresent());
        assertTrue(ConfigFiles.problem(write("just some text\n")).isPresent());
    }

    @Test
    void anEmptyFileIsNotAProblem() throws Exception {
        assertEquals(Optional.empty(), ConfigFiles.problem(write("")));
    }

    @Test
    void theTokenIsWrittenWithoutTouchingTheRestOfTheFile() {
        String config = "# mine\nother:\n  default: \"\"\nlistener:\n  tokens:\n    default: ''  # shared\nlist: [1,   2]\n";
        assertEquals(config.replace("''", "\"abc\""), ConfigFiles.withDefaultToken(config, "abc").orElseThrow());
        assertTrue(ConfigFiles.withDefaultToken("listener:\n  enabled: true\n", "abc").isEmpty());
    }
}
