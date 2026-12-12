package com.pilipala.marcomovie;

import android.content.Context;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

final class DownloadTransferChecks {
    static DownloadManager manager;
    static Cms.Site site = new Cms.Site();
    static String base;
    static int sequence;

    static void check(boolean valid, String label) {
        if (!valid) throw new AssertionError(label);
    }

    static DownloadManager.Task start(String path) throws Exception {
        Cms.Video video = new Cms.Video();
        video.id = "fixture-" + (++sequence);
        video.title = "Fixture";
        Cms.Line line = new Cms.Line();
        line.name = "test";
        Cms.Episode episode = new Cms.Episode();
        episode.name = "E" + sequence;
        episode.url = base + path;
        int index = manager.snapshot().size();
        check(
                manager.enqueue(site, video, line, Collections.singletonList(episode)) == 1,
                "enqueue");
        return manager.snapshot().get(index);
    }

    static void await(DownloadManager.Task t, int state) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < until
                && (t.state == DownloadManager.WAITING || t.state == DownloadManager.RUNNING))
            Thread.sleep(2);
        check(t.state == state, t.episode + " state " + t.state + " " + t.error);
    }

    static void benchmark(HttpServer server) throws Exception {
        int segments = 24;
        byte[] data = new byte[4 * 1024 * 1024];
        new Random(8675).nextBytes(data);
        data[0] = data[188] = data[376] = 0x47;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder text = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:4\n");
        for (int i = 0; i < segments; i++) {
            text.append("#EXTINF:4,\n/part").append(i).append(".ts\n");
            md.update(data);
        }
        byte[] expected = md.digest();
        byte[] playlist = text.append("#EXT-X-ENDLIST\n").toString().getBytes("UTF-8");
        server.createContext(
                "/bench.m3u8",
                x -> {
                    x.sendResponseHeaders(200, playlist.length);
                    try (OutputStream out = x.getResponseBody()) {
                        out.write(playlist);
                    }
                });
        server.createContext(
                "/part",
                x -> {
                    x.getResponseHeaders().set("Content-Type", "video/mp2t");
                    x.sendResponseHeaders(200, data.length);
                    try (OutputStream out = x.getResponseBody()) {
                        out.write(data);
                    }
                });
        long[] times = new long[5];
        for (int iter = -1; iter < times.length; iter++) {
            long start = System.nanoTime();
            DownloadManager.Task t = start("/bench.m3u8");
            await(t, DownloadManager.DONE);
            if (iter >= 0) times[iter] = System.nanoTime() - start;
            File f = new File(t.path);
            try (InputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            }
            check(Arrays.equals(expected, md.digest()), "HLS digest");
            check(f.delete(), "fixture teardown");
        }
        System.out.println("HLS 96MiB duration ns: " + Arrays.toString(times));
        Arrays.sort(times);
        System.out.printf(Locale.ROOT, "HLS median: %.1f MiB/s%n", 96e9 / times[2]);
    }

    static void resumeFixture(HttpServer server, String mode) throws Exception {
        byte[] original = new byte[512 * 1024], replacement = new byte[original.length];
        new Random(27).nextBytes(original);
        new Random(482).nextBytes(replacement);
        String path = "/" + mode + ".mp4";
        CountDownLatch unblock = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger requests =
                new java.util.concurrent.atomic.AtomicInteger();
        List<String> headers = new CopyOnWriteArrayList<>();
        server.createContext(
                path,
                x -> {
                    int n = requests.incrementAndGet();
                    String range = x.getRequestHeaders().getFirst("Range");
                    headers.add(
                            range
                                    + "|"
                                    + x.getRequestHeaders().getFirst("If-Range")
                                    + "|"
                                    + x.getRequestHeaders().getFirst("Authorization"));
                    x.getResponseHeaders().set("Content-Type", "video/mp4");
                    x.getResponseHeaders()
                            .set(
                                    "ETag",
                                    n == 1 && mode.equals("weak")
                                            ? "W/\"v1\""
                                            : n == 1
                                                            || mode.equals("valid")
                                                            || mode.equals("bad-range")
                                                    ? "\"v1\""
                                                    : "\"v2\"");
                    try {
                        if (n == 1) {
                            x.sendResponseHeaders(200, original.length);
                            x.getResponseBody().write(original, 0, original.length / 2);
                            x.getResponseBody().flush();
                            try {
                                unblock.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        } else if (range == null || mode.equals("ignored")) {
                            x.sendResponseHeaders(200, replacement.length);
                            x.getResponseBody().write(replacement);
                        } else if (mode.equals("416")) {
                            x.sendResponseHeaders(416, -1);
                        } else {
                            int start = Integer.parseInt(range.substring(6, range.length() - 1));
                            int declared = mode.equals("bad-range") ? start - 1 : start;
                            x.getResponseHeaders()
                                    .set(
                                            "Content-Range",
                                            "bytes "
                                                    + declared
                                                    + "-"
                                                    + (original.length - 1)
                                                    + "/"
                                                    + original.length);
                            x.sendResponseHeaders(206, original.length - start);
                            x.getResponseBody()
                                    .write(
                                            mode.equals("changed") ? replacement : original,
                                            start,
                                            original.length - start);
                        }
                    } finally {
                        x.close();
                    }
                });
        DownloadManager.Task task = start(path);
        File part;
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                Thread.sleep(5);
                part = new File(task.base + ".part");
            } while (part.length() < 131072 && System.nanoTime() < until);
            check(part.length() >= 131072, "partial bytes");
            manager.pause(task.id);
        } finally {
            unblock.countDown();
        }
        manager.resume(task.id);
        await(task, DownloadManager.DONE);
        byte[] got = java.nio.file.Files.readAllBytes(new File(task.path).toPath());
        check(
                Arrays.equals(got, mode.equals("valid") ? original : replacement),
                mode + " resume content");
        check(
                headers.size()
                        == (Arrays.asList("bad-range", "changed", "416").contains(mode) ? 3 : 2),
                mode + " wrong requests: " + headers);
        String full = "null|null|Bearer fixture";
        check(
                headers.get(0).equals(full) && (headers.size() < 3 || headers.get(2).equals(full)),
                "full request headers");
        check(
                mode.equals("weak")
                        ? headers.get(1).equals(full)
                        : headers.get(1).matches("bytes=[0-9]+-\\|\"v1\"\\|Bearer fixture"),
                mode + " range headers: " + headers);
    }

    static void hlsFixture(HttpServer server) throws Exception {
        byte[] clear = new byte[300000];
        new Random(7).nextBytes(clear);
        clear[0] = clear[188] = clear[376] = 0x47;
        byte[] prefixed = new byte[clear.length + 53];
        System.arraycopy(clear, 0, prefixed, 53, clear.length);
        byte[] key = new byte[16];
        new Random(3).nextBytes(key);
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.IvParameterSpec(new byte[16]));
        byte[] encrypted = cipher.doFinal(prefixed);
        server.createContext(
                "/key",
                x -> {
                    x.sendResponseHeaders(200, key.length);
                    try (OutputStream out = x.getResponseBody()) {
                        out.write(key);
                    }
                });
        server.createContext(
                "/cipher",
                x -> {
                    x.sendResponseHeaders(200, encrypted.length);
                    try (OutputStream out = x.getResponseBody()) {
                        out.write(encrypted);
                    }
                });
        server.createContext(
                "/data.ts",
                x -> {
                    x.getResponseHeaders().set("Content-Range", "bytes 5-10/20");
                    x.sendResponseHeaders(206, 6);
                    try (OutputStream out = x.getResponseBody()) {
                        out.write(clear, 0, 6);
                    }
                });
        for (String name : Arrays.asList("encrypted", "slice", "invalid")) {
            String p = "/" + name + ".m3u8";
            String segment =
                    name.equals("encrypted")
                            ? "#EXT-X-KEY:METHOD=AES-128,URI=\"/key\"\n/cipher"
                            : "#EXT-X-BYTERANGE:6@"
                                    + (name.equals("slice") ? "5" : "6")
                                    + "\n/data.ts";
            byte[] playlist =
                    ("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\n"
                                    + segment
                                    + "\n#EXT-X-ENDLIST\n")
                            .getBytes("UTF-8");
            server.createContext(
                    p,
                    x -> {
                        x.sendResponseHeaders(200, playlist.length);
                        try (OutputStream out = x.getResponseBody()) {
                            out.write(playlist);
                        }
                    });
            DownloadManager.Task task = start(p);
            if (name.equals("invalid")) {
                await(task, DownloadManager.FAILED);
                check(task.path.isEmpty(), "bad HLS range published");
            } else {
                await(task, DownloadManager.DONE);
                byte[] got = java.nio.file.Files.readAllBytes(new File(task.path).toPath());
                check(
                        Arrays.equals(got, name.equals("slice") ? Arrays.copyOf(clear, 6) : clear),
                        name + " HLS bytes");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        root.mkdirs();
        manager =
                DownloadManager.get(
                        new Context() {
                            public Context getApplicationContext() {
                                return this;
                            }

                            public File getFilesDir() {
                                return root;
                            }

                            public File getExternalFilesDir(String type) {
                                return new File(root, type);
                            }
                        });
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        server.setExecutor(executor);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        site.key = "fixture";
        site.name = "local";
        site.api = base + "/api";
        site.type = 1;
        site.headers.put("Authorization", "Bearer fixture");
        try {
            if (args.length > 1) benchmark(server);
            for (String mode :
                    Arrays.asList("valid", "changed", "bad-range", "ignored", "weak", "416"))
                resumeFixture(server, mode);
            hlsFixture(server);
            System.out.println(
                    "PASS: six direct pause/resume cases + AES, TS prefix, exact/invalid HLS slices");
        } finally {
            server.stop(0);
            executor.shutdownNow();
            manager.pool.shutdownNow();
            manager.saver.shutdown();
            manager.saver.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
