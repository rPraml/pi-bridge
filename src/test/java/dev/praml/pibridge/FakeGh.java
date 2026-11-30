package dev.praml.pibridge;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;

final class FakeGh {
    private FakeGh() {
    }

    static Path launcher(Path dir, InetSocketAddress address) throws IOException {
        var launcher = dir.resolve("fake-gh.py");
        Files.copy(Path.of("tests/fake-gh.py"), launcher, StandardCopyOption.REPLACE_EXISTING);
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"));
        String host = address.getAddress().getHostAddress();
        String origin = "http://[" + host + "]:" + address.getPort();
        if (!host.contains(":")) {
            origin = "http://" + host + ":" + address.getPort();
        }
        Files.writeString(dir.resolve("fake-gh.url"), origin);
        return launcher;
    }
}
