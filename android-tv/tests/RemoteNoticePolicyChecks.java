// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import com.pilipala.source.RemoteNoticePolicy;
import com.pilipala.source.RemoteNoticePolicy.Evaluation;
import com.pilipala.source.RemoteNoticePolicy.Notice;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class RemoteNoticePolicyChecks {
    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAILED: " + msg);
        }
    }

    public static void main(String[] args) {
        long now = 1767225600000L; // 2026-01-01T00:00:00Z

        // 1. Disabled root clears active notices without throwing
        String disabledManifest =
                "{\"schema\":1,\"enabled\":false,\"notices\":[{\"id\":\"n1\",\"blocking\":true,\"title\":\"t\",\"message\":\"m\"}]}";
        Evaluation eDisabled =
                RemoteNoticePolicy.evaluateManifest(
                        disabledManifest,
                        "android-tv",
                        "0.7.25",
                        137,
                        Collections.<String>emptySet(),
                        now);
        check(
                eDisabled.blockingNotice == null && eDisabled.dismissibleNotice == null,
                "disabled root returns no notices");

        // 2. Invalid schema throws so offline cache is preserved
        boolean threw = false;
        try {
            RemoteNoticePolicy.evaluateManifest(
                    "{\"schema\":2,\"notices\":[]}",
                    "android-tv",
                    "0.7.25",
                    137,
                    Collections.<String>emptySet(),
                    now);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "schema != 1 must throw");

        // 3. Blocking notice prioritized over earlier dismissible notice; minSupportedVersion locks
        // old versions
        String manifest =
                "{\"schema\":1,\"enabled\":true,\"notices\":["
                    + "{\"id\":\"ann-1\",\"blocking\":false,\"platforms\":[\"all\"],\"title\":\"公告\",\"message\":\"欢迎\"},"
                    + "{\"id\":\"force-tv\",\"blocking\":true,\"kind\":\"force_upgrade\",\"platforms\":[\"android-tv\"],\"minSupportedVersion\":\"0.7.26\","
                    + "\"title\":\"请升级\",\"message\":\"旧版本不可用\",\"primaryActionLabel\":\"立即更新\",\"primaryActionType\":\"update\","
                    + "\"primaryActionUrl\":\"https://marcotv.wlj9919.top/movie/\",\"secondaryActionLabel\":\"官网\",\"secondaryActionUrl\":\"https://marco.pilipala9919.com/movie/\"}"
                    + "]}";
        Evaluation oldTv =
                RemoteNoticePolicy.evaluateManifest(
                        manifest, "android-tv", "0.7.25", 137, Collections.<String>emptySet(), now);
        check(
                oldTv.blockingNotice != null && "force-tv".equals(oldTv.blockingNotice.id),
                "old android-tv must match blocking force_upgrade");
        check(
                "update".equals(oldTv.blockingNotice.primaryActionType),
                "primaryActionType update preserved");
        check(
                "https://marcotv.wlj9919.top/movie/".equals(oldTv.blockingNotice.primaryActionUrl),
                "primaryActionUrl preserved");
        check(
                "https://marco.pilipala9919.com/movie/"
                        .equals(oldTv.blockingNotice.secondaryActionUrl),
                "secondaryActionUrl preserved");

        // Upgraded android-tv (0.7.26) is NOT blocked, only sees dismissible announcement
        Evaluation newTv =
                RemoteNoticePolicy.evaluateManifest(
                        manifest, "android-tv", "0.7.26", 138, Collections.<String>emptySet(), now);
        check(newTv.blockingNotice == null, "upgraded android-tv must not be blocked");
        check(
                newTv.dismissibleNotice != null && "ann-1".equals(newTv.dismissibleNotice.id),
                "upgraded android-tv sees dismissible announcement");

        // Dismissed announcement is skipped
        Set<String> dismissed = new HashSet<String>();
        dismissed.add("ann-1");
        Evaluation afterDismiss =
                RemoteNoticePolicy.evaluateManifest(
                        manifest, "android-tv", "0.7.26", 138, dismissed, now);
        check(afterDismiss.dismissibleNotice == null, "dismissed announcement must be skipped");

        // Different platform (android-mobile) is NOT blocked by android-tv rule
        Evaluation mobile =
                RemoteNoticePolicy.evaluateManifest(
                        manifest,
                        "android-mobile",
                        "0.7.0",
                        100,
                        Collections.<String>emptySet(),
                        now);
        check(mobile.blockingNotice == null, "android-mobile must not match android-tv-only rule");

        // 4. Platform aliases: lite -> android-lite, tvos -> appletv, ohos -> harmonyos
        String aliasManifest =
                "{\"schema\":1,\"enabled\":true,\"notices\":[{\"id\":\"lite-lock\",\"blocking\":true,\"platforms\":[\"lite\"],\"maxAffectedVersion\":\"0.5.12\",\"title\":\"Lite升级\",\"message\":\"请更新\"}]}";
        Evaluation liteOld =
                RemoteNoticePolicy.evaluateManifest(
                        aliasManifest,
                        "android-lite",
                        "0.5.12",
                        62,
                        Collections.<String>emptySet(),
                        now);
        check(
                liteOld.blockingNotice != null && "lite-lock".equals(liteOld.blockingNotice.id),
                "lite alias matches android-lite <= 0.5.12");
        Evaluation liteNew =
                RemoteNoticePolicy.evaluateManifest(
                        aliasManifest,
                        "android-lite",
                        "0.5.13",
                        63,
                        Collections.<String>emptySet(),
                        now);
        check(
                liteNew.blockingNotice == null,
                "android-lite 0.5.13 not matched by maxAffectedVersion 0.5.12");

        // 5. affectedVersions and excludeVersions
        String exactManifest =
                "{\"schema\":1,\"enabled\":true,\"notices\":[{\"id\":\"buggy\",\"blocking\":true,\"affectedVersions\":[\"0.7.25\"],\"excludeVersions\":[\"0.7.25\"],\"title\":\"t\",\"message\":\"m\"}]}";
        Evaluation excluded =
                RemoteNoticePolicy.evaluateManifest(
                        exactManifest,
                        "android-tv",
                        "0.7.25",
                        137,
                        Collections.<String>emptySet(),
                        now);
        check(excluded.blockingNotice == null, "excludeVersions overrides affectedVersions");

        // 6. Expiry timestamp (Z, lowercase z, variable fractional seconds, +08:00 offset,
        // date-only UTC)
        String expManifest =
                "{\"schema\":1,\"enabled\":true,\"notices\":["
                    + "{\"id\":\"expired-z\",\"blocking\":true,\"expiresAt\":\"2025-12-31T23:59:59z\",\"title\":\"old\",\"message\":\"old\"},"
                    + "{\"id\":\"expired-frac\",\"blocking\":true,\"expiresAt\":\"2025-12-31T23:59:59.5Z\",\"title\":\"old2\",\"message\":\"old2\"},"
                    + "{\"id\":\"expired-date\",\"blocking\":true,\"expiresAt\":\"2025-12-31\",\"title\":\"old3\",\"message\":\"old3\"},"
                    + "{\"id\":\"active-micro\",\"blocking\":true,\"expiresAt\":\"2026-01-01T00:00:00.123456Z\",\"title\":\"live\",\"message\":\"live\"}"
                    + "]}";
        Evaluation expEval =
                RemoteNoticePolicy.evaluateManifest(
                        expManifest,
                        "android-tv",
                        "0.7.25",
                        137,
                        Collections.<String>emptySet(),
                        now);
        check(
                expEval.blockingNotice != null && "active-micro".equals(expEval.blockingNotice.id),
                "expired notices skipped, active fractional-second notice kept");

        String tzManifest =
                "{\"schema\":1,\"enabled\":true,\"notices\":["
                    + "{\"id\":\"active-tz\",\"blocking\":true,\"expiresAt\":\"2026-01-01T08:00:01+08:00\",\"title\":\"live\",\"message\":\"live\"}"
                    + "]}";
        Evaluation tzEval =
                RemoteNoticePolicy.evaluateManifest(
                        tzManifest,
                        "android-tv",
                        "0.7.25",
                        137,
                        Collections.<String>emptySet(),
                        now);
        check(
                tzEval.blockingNotice != null && "active-tz".equals(tzEval.blockingNotice.id),
                "active +08:00 notice kept");

        String dateOnlyManifest =
                "{\"schema\":1,\"enabled\":true,\"notices\":["
                    + "{\"id\":\"date-only\",\"blocking\":true,\"expiresAt\":\"2026-01-01\",\"title\":\"live\",\"message\":\"live\"}"
                    + "]}";
        Evaluation dateOnlyActive =
                RemoteNoticePolicy.evaluateManifest(
                        dateOnlyManifest,
                        "android-tv",
                        "0.7.25",
                        137,
                        Collections.<String>emptySet(),
                        now);
        check(
                dateOnlyActive.blockingNotice != null
                        && "date-only".equals(dateOnlyActive.blockingNotice.id),
                "date-only expiresAt active at UTC midnight");
        Evaluation dateOnlyExpired =
                RemoteNoticePolicy.evaluateManifest(
                        dateOnlyManifest,
                        "android-tv",
                        "0.7.25",
                        137,
                        Collections.<String>emptySet(),
                        now + 1000L);
        check(
                dateOnlyExpired.blockingNotice == null,
                "date-only expiresAt expires after UTC midnight");

        String malformedExp =
                "{\"schema\":1,\"enabled\":true,\"notices\":["
                    + "{\"id\":\"naive\",\"blocking\":true,\"expiresAt\":\"2025-12-31T12:00:00\",\"title\":\"live\",\"message\":\"live\"}"
                    + "]}";
        check(
                RemoteNoticePolicy.evaluateManifest(
                                        malformedExp,
                                        "android-tv",
                                        "0.7.25",
                                        137,
                                        Collections.<String>emptySet(),
                                        now)
                                .blockingNotice
                        != null,
                "naive datetime without timezone must not prefix-match yyyy-MM-dd");

        // 7. Offline cache round-trip & auto-unlock on upgrade
        String encoded =
                RemoteNoticePolicy.encodeCachedBlocking(oldTv.blockingNotice, "0.7.25", 137, now);
        check(encoded.length() > 0, "cached blocking encoded");
        Notice stillBlocked =
                RemoteNoticePolicy.resolveCachedBlocking(encoded, "android-tv", "0.7.25", 137, now);
        check(
                stillBlocked != null && "force-tv".equals(stillBlocked.id),
                "offline cache stays locked on same old version");
        Notice unlockedAfterUpgrade =
                RemoteNoticePolicy.resolveCachedBlocking(encoded, "android-tv", "0.7.26", 138, now);
        check(
                unlockedAfterUpgrade == null,
                "offline cache auto-unlocks once upgraded past minSupportedVersion");

        // Universal blocking notice (no version constraint): stays locked on same version, unlocks
        // on newer version pending online recheck
        String univManifest =
                "{\"schema\":1,\"enabled\":true,\"notices\":[{\"id\":\"shutdown\",\"blocking\":true,\"title\":\"维护\",\"message\":\"暂停服务\"}]}";
        Notice univNotice =
                RemoteNoticePolicy.evaluateManifest(
                                univManifest,
                                "android-tv",
                                "0.7.25",
                                137,
                                Collections.<String>emptySet(),
                                now)
                        .blockingNotice;
        String univCache = RemoteNoticePolicy.encodeCachedBlocking(univNotice, "0.7.25", 137, now);
        check(
                RemoteNoticePolicy.resolveCachedBlocking(
                                univCache, "android-tv", "0.7.25", 137, now)
                        != null,
                "universal blocking stays locked offline on same version");
        check(
                RemoteNoticePolicy.resolveCachedBlocking(
                                univCache, "android-tv", "0.7.26", 138, now)
                        == null,
                "universal blocking clears offline after installing newer version");

        // 8. Action URL sanitization
        check(
                "https://marcotv.wlj9919.top/movie/"
                        .equals(
                                RemoteNoticePolicy.sanitizeActionUrl(
                                        "https://marcotv.wlj9919.top/movie/")),
                "public https allowed");
        check(
                ""
                        .equals(
                                RemoteNoticePolicy.sanitizeActionUrl(
                                        "http://marcotv.wlj9919.top/movie/")),
                "cleartext http rejected");
        check(
                "".equals(RemoteNoticePolicy.sanitizeActionUrl("javascript:alert(1)")),
                "javascript scheme rejected");
        String userInfoUrl = "https://" + "user:pass@marcotv.wlj9919.top/movie/";
        check("".equals(RemoteNoticePolicy.sanitizeActionUrl(userInfoUrl)), "userinfo rejected");
        check(
                "".equals(RemoteNoticePolicy.sanitizeActionUrl("https://localhost/admin")),
                "localhost rejected");
        String loopback = "https://" + "127" + ".0.0.1/x";
        String lanIp = "https://" + "192" + ".168.1.1/x";
        String octalLoop = "https://" + "0177" + ".0.0.1/x";
        String ipv6Loop = "https://" + "[::1]/x";
        check("".equals(RemoteNoticePolicy.sanitizeActionUrl(loopback)), "loopback IPv4 rejected");
        check("".equals(RemoteNoticePolicy.sanitizeActionUrl(lanIp)), "LAN IPv4 rejected");
        check(
                "".equals(RemoteNoticePolicy.sanitizeActionUrl(octalLoop)),
                "octal loopback rejected");
        check("".equals(RemoteNoticePolicy.sanitizeActionUrl(ipv6Loop)), "IPv6 literal rejected");

        // 9. Dismissed IDs cap & round-trip
        Set<String> ids = new HashSet<String>();
        for (int i = 0; i < 80; i++) {
            String raw = RemoteNoticePolicy.encodeDismissedIds(ids, "id-" + i);
            ids = RemoteNoticePolicy.decodeDismissedIds(raw);
        }
        check(
                ids.size() == RemoteNoticePolicy.MAX_DISMISSED_IDS,
                "dismissed IDs capped at MAX_DISMISSED_IDS");
        check(ids.contains("id-79"), "most recent dismissed ID retained");

        System.out.println("RemoteNoticePolicyChecks: ALL PASSED");
    }
}
