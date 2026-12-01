package dev.praml.pibridge;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GithubDispatchTest {
    @TempDir
    Path temp;

    @Test
    void supervisedDispatchWithSyntheticDockerControlPlane() throws Exception {
        dispatchFixture("--synthetic-docker", 330);
    }

    @Test
    void automaticDispatchWithSyntheticDockerControlPlane() throws Exception {
        dispatchFixture("--synthetic-docker-auto", 150);
    }

    private void dispatchFixture(String mode, int seconds) throws Exception {
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var args = new ArrayList<>(List.of("/usr/bin/python3", "-B", "tests/github-dispatch.py", mode, java.toString()));
        ManagementFactory
                .getRuntimeMXBean()
                .getInputArguments()
                .stream()
                .filter(arg -> arg.startsWith("-javaagent:") && arg.contains("jacoco"))
                .forEach(args::add);
        var classpath = Objects.requireNonNull(System.getProperty("java.class.path"));
        args.addAll(List.of("--enable-native-access=ALL-UNNAMED", "-cp", classpath, GithubDispatchTest.class.getName()));
        var log = temp.resolve("dispatch.log");
        var run = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(run.waitFor(seconds, TimeUnit.SECONDS), () -> "synthetic dispatch timed out: " + read(log));
            assertEquals(0, run.exitValue(), () -> read(log));
        } finally {
            if (run.isAlive()) {
                run.descendants().forEach(ProcessHandle::destroyForcibly);
                run.destroyForcibly();
            }
        }
    }

    private static String read(Path log) {
        try {
            return Files.readString(log);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public static void main(String[] args) {
        String docker = Objects.requireNonNull(System.getenv("PI_BRIDGE_TEST_DOCKER"));
        if (args[0].equals("github")) {
            System.exit(PiBridge.withShutdown(args, () -> GithubCli.run(args, System.getenv(), System.out, System.err, Path.of(docker))));
        }
        System.exit(PiBridge.run(args, System.getenv(), System.in, System.out, System.err));
    }
}
