package com.pilipala.marcomovie;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Offline synthetic dispatcher workload. Not an assertion about provider or render latency. */
public final class SearchLatencyProbe {
    public static void main(String[] args) throws Exception {
        int samples = Integer.parseInt(args[0]);
        SearchCoordinator.configureThreads(8);
        for (int i = -4; i < samples; i++) {
            for (String scenario : Arrays.asList("warm-hit", "cold-control")) {
                run(scenario, i >= 0);
            }
        }
    }

    private static void run(String scenario, boolean report) throws Exception {
        List<Cms.Site> sites = new ArrayList<>();

        // 24 empty replies at 15 ms; the only useful reply costs 24 ms.
        TvSourceCheck history = new TvSourceCheck();
        Cms.Config config = new Cms.Config();
        history.prioritizeSearch(config, false, 1, sites, "", 0L);
        String target = "s24";
        for (int i = 0; i < 25; i++) {
            Cms.Site s = new Cms.Site();
            s.key = "s" + i;
            s.type = 1;
            s.api = "https://fixture.invalid/api";
            sites.add(s);
            if (scenario.equals("warm-hit")) {
                boolean hit = s.key.equals(target);
                history.recordSearchTiming(
                        s,
                        hit ? SearchCoordinator.Outcome.RESULT : SearchCoordinator.Outcome.EMPTY,
                        hit ? 24L : 15L,
                        50L);
            }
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
                                Thread.sleep(site.key.equals(target) ? 24 : 15);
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
                        0)) {
            long start = System.nanoTime();
            search.start(history.prioritizeSearch(config, false, 1, sites, "", 100L), "fixture");
            if (!completed.await(5, TimeUnit.SECONDS) || hits.get() != 1 || peak.get() > 8)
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
