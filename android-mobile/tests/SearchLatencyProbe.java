package com.pilipala.marcomovie;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Offline synthetic dispatcher workload. Not an assertion about provider or render latency. */
public final class SearchLatencyProbe {
    public static void main(String[] args) throws Exception {
        int samples = Integer.parseInt(args[0]);
        for (int i = -4; i < samples; i++) {
            for (String scenario : Arrays.asList("plugin-hit", "http-hit", "small-heap")) {
                run(scenario, i >= 0);
            }
        }
    }

    private static void run(String scenario, boolean report) throws Exception {
        List<Cms.Site> sites = new ArrayList<>();

        // Both modes keep identical per-source costs; only the provider with a useful result
        // changes.
        int budget = scenario.equals("small-heap") ? 10 : 22;
        SearchCoordinator.configureThreads(budget == 10 ? 6 : 10);
        String target = scenario.equals("http-hit") ? "h0" : "p0";
        for (int i = 0; i < 6; i++) {
            Cms.Site s = new Cms.Site();
            s.key = "p" + i;
            s.type = 3;
            sites.add(s);
        }
        for (int i = 0; i < 32; i++) {
            Cms.Site s = new Cms.Site();
            s.key = "h" + i;
            s.type = 1;
            s.api = "https://fixture.invalid/api";
            sites.add(s);
        }
        CountDownLatch completed = new CountDownLatch(sites.size());
        Set<String> received = ConcurrentHashMap.newKeySet();
        AtomicInteger active = new AtomicInteger(),
                peak = new AtomicInteger(),
                hits = new AtomicInteger();
        AtomicLong first = new AtomicLong(), last = new AtomicLong();
        try (SearchCoordinator search =
                new SearchCoordinator(
                        (site, query) -> {
                            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                            try {
                                Thread.sleep(site.type == 1 ? 35 : site.key.equals("p0") ? 20 : 55);
                                if (!site.key.equals(target)) return Collections.emptyList();
                                Cms.Video hit = new Cms.Video();
                                hit.id = "fixture";
                                hit.title = query;
                                return Collections.singletonList(hit);
                            } finally {
                                active.decrementAndGet();
                            }
                        },
                        (site, videos, outcome) -> {
                            if (!received.add(site.key)) return;
                            long now = System.nanoTime();
                            if (outcome == SearchCoordinator.Outcome.RESULT && !videos.isEmpty()) {
                                first.compareAndSet(0, now);
                                hits.incrementAndGet();
                            } else if (outcome != SearchCoordinator.Outcome.EMPTY) return;
                            last.accumulateAndGet(now, Math::max);
                            completed.countDown();
                        },
                        3000,
                        10000,
                        24,
                        budget)) {
            long start = System.nanoTime();
            search.start(sites, "fixture");
            if (!completed.await(5, TimeUnit.SECONDS) || hits.get() != 1 || peak.get() > budget)
                throw new AssertionError("missing hit, dropped source or excess concurrency");
            if (report)
                System.out.println(
                        "sample "
                                + scenario
                                + " "
                                + (first.get() - start)
                                + " "
                                + (last.get() - start)
                                + " "
                                + peak.get());
        }
    }
}
