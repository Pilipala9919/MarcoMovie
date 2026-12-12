package com.pilipala.marcomovie;

public final class MobilePlaybackPolicyChecks {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        for (int mode = 0; mode <= 2; mode++) {
            check(MobilePlaybackPolicy.detailTapMode(mode, false) == mode);
            check(MobilePlaybackPolicy.detailTapMode(mode, true) == (mode == 2 ? 0 : mode));
        }
        for (int api : new int[] {24, 26, 29, 30, 31, 35}) {
            for (int flags = 0; flags < 8; flags++) {
                boolean eligible =
                        MobilePlaybackPolicy.autoPip(
                                api, (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0);
                check(eligible == (api >= 26 && flags == 3));
                check(MobilePlaybackPolicy.enterOnLeave(api, eligible) == (eligible && api < 31));
            }
        }
        check(MobilePlaybackPolicy.windowBrightness(false, .6f) == -1f);
        check(MobilePlaybackPolicy.windowBrightness(true, .6f) == .6f);
        for (float level : new float[] {-1f, 0f, Float.NaN, 1.1f})
            check(MobilePlaybackPolicy.windowBrightness(true, level) == -1f);
        java.util.ArrayDeque<Runnable> jobs = new java.util.ArrayDeque<>();
        int[] latest = {0}, delivered = {0};
        MpvOutputRefresh[] gate = new MpvOutputRefresh[1];
        gate[0] =
                new MpvOutputRefresh(
                        jobs::offer,
                        () -> {
                            delivered[0] = latest[0];
                            if (delivered[0] == 1000) {
                                latest[0]++;
                                gate[0].request();
                            }
                        });
        for (int i = 1; i <= 1000; i++) {
            latest[0] = i;
            gate[0].request();
        }
        check(jobs.size() == 1);
        jobs.remove().run();
        check(delivered[0] == 1000 && jobs.size() == 1);
        jobs.remove().run();
        check(delivered[0] == 1001 && jobs.isEmpty());
        check(VideoOutput.shouldRequestWindowHdrColorMode(35, false, true, true, true));
        check(!VideoOutput.shouldRequestWindowHdrColorMode(35, false, false, true, true));
        check(!VideoOutput.shouldRequestWindowHdrColorMode(35, false, true, false, true));
        VideoTrackOption.SwitchState paused =
                VideoTrackOption.SwitchState.capture(false, true, 34222, false);
        check(paused.startPaused && paused.resumePositionMs == 34222);
        System.out.println("MobilePlaybackPolicyChecks OK");
    }
}
