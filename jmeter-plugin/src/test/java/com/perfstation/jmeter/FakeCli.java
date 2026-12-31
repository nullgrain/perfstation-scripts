package com.perfstation.jmeter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** A shell script in place of the PerfStation CLI. It saves its arguments, its token and the uploaded file. */
final class FakeCli {

    static final String ITEM_ID = "00000000-0000-4000-8000-000000000002";

    final Path path;
    private final Path directory;
    private String dryRun = "exit 0";
    private String upload;

    FakeCli(Path directory) throws IOException {
        this.directory = directory;
        path = directory.resolve("perfstation");
        saveUrl(null);
        answer("printf '{\"dryRun\":false,\"itemId\":\"" + ITEM_ID + "\"}'");
    }

    /** @param command the last command of the script for an upload */
    void answer(String command) throws IOException {
        upload = command;
        write();
    }

    /** @param command the last command of the script for a check before the test */
    void answerDryRun(String command) throws IOException {
        dryRun = command;
        write();
    }

    private void write() throws IOException {
        String script = "#!/bin/sh\n"
                + "cd '" + directory + "'\n"
                + "[ \"$2\" = config ] && cat config && exit 0\n"
                + "case \" $* \" in *' --dry-run '*) printf '%s' \"$*\" > check; " + dryRun + ";; esac\n"
                + "for argument in \"$@\"; do printf '%s\\n' \"$argument\"; done > arguments\n"
                + "printf '%s' \"$PERFSTATION_CLI_API_TOKEN\" > token\n"
                + "for argument in \"$@\"; do case \"$argument\" in --file=*) cp \"${argument#--file=}\" upload;; esac; done\n"
                + upload + "\n";
        Files.write(path, script.getBytes(StandardCharsets.UTF_8));
        if (!path.toFile().setExecutable(true)) {
            throw new IOException("The script is not executable");
        }
    }

    void saveUrl(String url) throws IOException {
        String value = url == null ? "null" : '"' + url + '"';
        Files.write(directory.resolve("config"), ("{\"activeUrl\":" + value + "}").getBytes(StandardCharsets.UTF_8));
    }

    /** The arguments of the check before the test. */
    String check() throws IOException {
        return new String(Files.readAllBytes(directory.resolve("check")), StandardCharsets.UTF_8);
    }

    boolean uploaded() {
        return Files.exists(directory.resolve("arguments"));
    }

    List<String> arguments() throws IOException {
        return Files.readAllLines(directory.resolve("arguments"), StandardCharsets.UTF_8);
    }

    String token() throws IOException {
        return new String(Files.readAllBytes(directory.resolve("token")), StandardCharsets.UTF_8);
    }

    List<String> file() throws IOException {
        return Files.readAllLines(directory.resolve("upload"), StandardCharsets.UTF_8);
    }

    /** The path of the file that the plugin wrote. */
    Path source() throws IOException {
        for (String argument : arguments()) {
            if (argument.startsWith("--file=")) {
                return directory.resolve(argument.substring("--file=".length()));
            }
        }
        throw new IOException("The upload has no file");
    }
}
