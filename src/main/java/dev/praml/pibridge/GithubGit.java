package dev.praml.pibridge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Host Git only handles objects and an index. It never checks out or runs repository code.
 */
final class GithubGit {
    static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern RAW = Pattern.compile(":(000000|100644|100755) (000000|100644|100755) [0-9a-f]{40} [0-9a-f]{40} [ADM]");
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9._/-]{1,240}");
    private static final int PATCH_LIMIT = 1024 * 1024;
    private static final int OUTPUT_LIMIT = 128 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String DISPATCH_REF = "refs/heads/dispatch";
    private static final Set<String> PROTECTED = Set.of(".git", ".github", ".gitmodules", ".gitattributes");
    private final Path executable;
    private final GithubApi api;

    GithubGit(GithubApi api, String executable) throws IOException {
        var path = Path.of(executable);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException();
        }
        this.executable = path.toRealPath();
        if (!Files.isRegularFile(this.executable) || !Files.isExecutable(this.executable)) {
            throw new IOException("host Git is unavailable");
        }
        this.api = api;
    }

    Path fetch(Path scratch, String slug, String base, String expected) throws IOException, InterruptedException {
        Path source = Files.createDirectory(scratch.resolve("source"));
        run(source, null, false, "init", "--bare", "--object-format=sha1", "--initial-branch=dispatch", "--template=");
        var flags = List.of("fetch", "--no-tags", "--no-recurse-submodules", "--no-auto-maintenance", "--depth=1", "--");
        var fetch = new ArrayList<>(flags);
        fetch.add(url(slug));
        fetch.add("refs/heads/" + base + ":" + DISPATCH_REF);
        run(source, null, true, fetch.toArray(String[]::new));
        if (!expected.equals(line(run(source, null, false, "rev-parse", "--verify", DISPATCH_REF + "^{commit}")))) {
            throw new IOException("fetched commit did not match the reviewed base");
        }
        return source;
    }

    String candidate(Path source, Path patch, String base, int thread) throws IOException, InterruptedException {
        long size = Files.size(patch); // The only writable bind is a pre-created regular file; the container is gone.
        if (size == 0 || size > PATCH_LIMIT) {
            throw new IOException("missing or oversized GitHub patch");
        }
        run(source, null, false, "read-tree", base);
        run(source, null, false, "apply", "--cached", "--binary", "--whitespace=nowarn", "--", patch.toString());
        validatePaths(run(source, null, false, "diff", "--cached", "--raw", "--no-abbrev", "--no-renames", "-z", base, "--"));
        String tree = sha(run(source, null, false, "write-tree"));
        String commit = sha(run(source, null, false, "commit-tree", tree, "-p", base, "-m", "Supervised pi-bridge task for #" + thread));
        run(source, null, false, "update-ref", DISPATCH_REF, commit, base);
        return commit;
    }

    private static void validatePaths(byte[] raw) throws IOException {
        var entries = new String(raw, StandardCharsets.US_ASCII).split("\0", -1);
        if (entries.length < 3 || entries.length > 257 || entries.length % 2 != 1 || !entries[entries.length - 1].isEmpty()) {
            throw new IOException("empty or oversized change set");
        }
        for (int i = 0; i < entries.length - 1; i += 2) {
            String path = entries[i + 1];
            if (!RAW.matcher(entries[i]).matches() || !PATH.matcher(path).matches()) {
                throw new IOException("change contains a special file or unsupported path");
            }
            for (String part : path.toLowerCase(Locale.ROOT).split("/", -1)) {
                if (part.isEmpty() || part.endsWith(".") || PROTECTED.contains(part)) {
                    throw new IOException("change contains a protected path");
                }
            }
        }
    }

    void push(Path source, String slug, String commit, String branch) throws IOException, InterruptedException {
        String ref = "refs/heads/" + branch;
        Path hooks = Files.createDirectory(Objects.requireNonNull(source.getParent()).resolve("hooks"));
        // Unlike a preflight ls-remote, this checks the old OID Git actually uses for the push's
        // compare-and-swap. No force flags, and an existing branch can never be advanced by this push.
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Path prePush = Files.createFile(hooks.resolve("pre-push"), mode);
        Files.writeString(prePush, """
                #!/bin/sh
                set -eu
                IFS= read -r line
                test "$line" = '%s %s %s 0000000000000000000000000000000000000000'
                ! IFS= read -r extra
                """.formatted(DISPATCH_REF, commit, ref));
        String refspec = DISPATCH_REF + ":" + ref;
        run(source, hooks, true, "push", "--porcelain", "--no-follow-tags", "--recurse-submodules=no", "--", url(slug), refspec);
    }

    private byte[] run(Path source, @Nullable Path hooks, boolean remote, String... args) throws IOException, InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        var command = new ArrayList<>(List.of("/usr/bin/prlimit", "--fsize=67108864:67108864", "--", executable.toString()));
        command.addAll(List.of("-c", "core.hooksPath=" + (hooks == null ? "/dev/null" : hooks), "-c", "http.followRedirects=false"));
        command.addAll(List.of("-c", "fetch.fsckObjects=true", "-c", "core.protectNTFS=true", "-c", "core.protectHFS=true"));
        if (remote) {
            // Fixed shell syntax inside Git's credential-helper interface. Only the trusted gh executable path is quoted.
            String gh = "'" + api.executable().toString().replace("'", "'\\''") + "'";
            String helper = "credential.https://github.com.helper=!" + gh + " auth git-credential";
            command.addAll(List.of("-c", "credential.helper=", "-c", helper));
        }
        command.addAll(Arrays.asList(args));
        var builder = new ProcessBuilder(command)
                .directory(source.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        api.hostEnvironment(env);
        env.putAll(Map.of("GIT_CONFIG_NOSYSTEM", "1", "GIT_CONFIG_GLOBAL", "/dev/null", "GIT_TERMINAL_PROMPT", "0"));
        env.put("GIT_ALLOW_PROTOCOL", "https");
        String email = "pi-bridge@users.noreply.github.com";
        env.putAll(Map.of("GIT_AUTHOR_NAME", "pi-bridge", "GIT_AUTHOR_EMAIL", email));
        env.putAll(Map.of("GIT_COMMITTER_NAME", "pi-bridge", "GIT_COMMITTER_EMAIL", email));
        long end = System.nanoTime() + TIMEOUT.toNanos();
        var process = builder.start();
        var output = new FutureTask<>(() -> process.getInputStream().readNBytes(OUTPUT_LIMIT + 1));
        var reader = Thread.ofVirtual().start(output);
        try {
            if (!reader.join(TIMEOUT) || output.state() != java.util.concurrent.Future.State.SUCCESS) {
                throw new IOException("host Git output read failed");
            }
            byte[] data = output.resultNow();
            long left = Math.max(0, end - System.nanoTime());
            if (data.length > OUTPUT_LIMIT || !process.waitFor(left, TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                throw new IOException("host Git failed or exceeded its bounds");
            }
            return data;
        } finally {
            stop(process, reader);
        }
    }

    private static void stop(Process process, Thread reader) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        reader.interrupt();
        boolean interrupted = Thread.interrupted();
        try {
            process.waitFor(250, TimeUnit.MILLISECONDS);
            reader.join(Duration.ofMillis(250));
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String sha(byte[] data) throws IOException {
        String value = line(data);
        if (!SHA.matcher(value).matches()) {
            throw new IOException("invalid host Git object ID");
        }
        return value;
    }

    private static String line(byte[] data) {
        return new String(data, StandardCharsets.US_ASCII).strip();
    }

    private static String url(String slug) {
        return "https://github.com/" + slug + ".git";
    }
}
