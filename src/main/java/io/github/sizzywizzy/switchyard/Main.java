package io.github.sizzywizzy.switchyard;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

/**
 * Entry point: load the config, start the balancer, then watch the config file
 * and hot-reload it when it changes.
 *
 * Run as: {@code java -jar switchyard.jar [path/to/switchyard.yaml]}
 */
public final class Main {

    public static void main(String[] args) throws IOException, InterruptedException {
        Path file = Path.of(args.length > 0 ? args[0] : "config/switchyard.yaml");
        Config config;
        try {
            config = Config.load(file);
        } catch (Config.ConfigException e) {
            // At startup a bad config is fatal: there is no older config to fall back on.
            System.err.println("config error in " + file + ": " + e.getMessage());
            System.exit(2);
            return;
        }

        Switchyard switchyard = new Switchyard(config);
        switchyard.start();
        watch(file, switchyard);
    }

    /**
     * Polls the file once a second and reloads when its modification time or
     * size changes.
     *
     * Polling rather than {@code WatchService}: file-change notifications do not
     * cross a Docker bind mount from a Windows or macOS host, and editors that
     * save by writing a temp file and renaming it produce confusing event
     * sequences. One {@code stat} call a second costs nothing and always works.
     */
    private static void watch(Path file, Switchyard switchyard) throws InterruptedException {
        FileTime lastModified = modified(file);
        long lastSize = size(file);
        while (true) {
            Thread.sleep(1000);
            FileTime modified = modified(file);
            long size = size(file);
            if (modified == null || (modified.equals(lastModified) && size == lastSize)) {
                continue;
            }
            lastModified = modified;
            lastSize = size;
            try {
                switchyard.reload(Config.load(file));
            } catch (Config.ConfigException | IOException e) {
                // A bad edit must never take down a running balancer. Say what is
                // wrong and carry on with the config that works.
                switchyard.metrics().reload(false);
                Log.event("config_rejected", "error", e.getMessage(), "keeping", "previous config");
            }
        }
    }

    private static FileTime modified(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return null;                                // mid-save or deleted: look again next second
        }
    }

    private static long size(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return -1;
        }
    }
}
