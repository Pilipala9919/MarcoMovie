package com.pilipala.marcomovie;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;

/** Only hand the current native login session to Quark, never to a browser or generic scanner. */
final class QuarkAppHandoff {
    private QuarkAppHandoff() {}

    interface Launcher {
        void launch(Intent intent);
    }

    static boolean open(NetdiskAuthService.QrSession session, Launcher launcher) {
        if (session == null
                || !NetdiskStore.DRIVE_QUARK.equals(session.driveKey)
                || session.token == null
                || session.token.isEmpty()
                || !NetdiskAuthService.quarkQrUrl("https://su.quark.cn", session.token)
                        .equals(session.qrUrl)) return false;
        // Same native open_url route and canonical login target as NetdiskService.swift.
        // Some Android builds have no handler. Do not fall through to the QR's web landing page.
        String link =
                "qklink://www.uc.cn/656bdcddd4758b39206a8181c91a7d14?src_pkg=kuake&src_ch=default&action=open_url&url="
                        + NetdiskAuthService.urlEncode(session.qrUrl);
        try {
            launcher.launch(
                    new Intent(Intent.ACTION_VIEW, Uri.parse(link))
                            .setPackage("com.quark.browser"));
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            return false;
        }
    }
}
