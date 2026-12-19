// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import MarcoTVCore
import SwiftUI

/// Full-screen 10-foot Apple TV overlay enforcing non-dismissible remote blocking notices
/// and displaying dismissible announcements with scannable download QR codes.
struct RemoteNoticeOverlayView: View {
    @EnvironmentObject private var appModel: AppViewModel
    let notice: RemoteNotice

    @FocusState private var primaryFocused: Bool

    private var qrTargetUrl: String {
        if !notice.primaryActionUrl.isEmpty { return notice.primaryActionUrl }
        if !notice.secondaryActionUrl.isEmpty { return notice.secondaryActionUrl }
        if notice.primaryActionType == RemoteNoticeService.actionUpdate {
            return RemoteNoticeService.defaultOfficialUrl
        }
        return ""
    }

    var body: some View {
        ZStack {
            Color.black.opacity(notice.blocking ? 0.90 : 0.78)
                .ignoresSafeArea()

            HStack(alignment: .center, spacing: 48) {
                VStack(alignment: .leading, spacing: 22) {
                    if notice.blocking {
                        Text(notice.kind.lowercased() == "force_upgrade" ? "强制版本更新" : "重要系统通知")
                            .font(.system(size: 20, weight: .semibold))
                            .foregroundColor(Color(red: 1.0, green: 0.84, blue: 0.80))
                            .padding(.horizontal, 18)
                            .padding(.vertical, 8)
                            .background(Color.red.opacity(0.28))
                            .clipShape(Capsule())
                    }

                    Text(notice.effectiveTitle)
                        .font(.system(size: 42, weight: .bold))
                        .foregroundColor(.white)
                        .fixedSize(horizontal: false, vertical: true)

                    if !notice.message.isEmpty {
                        Text(notice.message)
                            .font(.system(size: 26, weight: .regular))
                            .foregroundColor(.white.opacity(0.88))
                            .lineSpacing(8)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    if let status = appModel.remoteNoticeStatusText, !status.isEmpty {
                        Text(status)
                            .font(.system(size: 22, weight: .medium))
                            .foregroundColor(.orange)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    HStack(spacing: 20) {
                        if notice.blocking {
                            if notice.allowRetryCheck {
                                Button(action: { appModel.refreshRemoteNotice(manualRetry: true) }) {
                                    Text("重新检查状态")
                                }
                                .buttonStyle(TvPillButtonStyle(prominent: true))
                                .focused($primaryFocused)
                            }
                        } else {
                            Button(action: { appModel.dismissCurrentRemoteAnnouncement() }) {
                                Text(notice.dismissLabel)
                            }
                            .buttonStyle(TvPillButtonStyle(prominent: true))
                            .focused($primaryFocused)
                        }
                    }
                    .padding(.top, 8)
                }
                .frame(maxWidth: 760, alignment: .leading)

                if !qrTargetUrl.isEmpty {
                    let isUpgrade = notice.kind.lowercased() == "force_upgrade"
                        || notice.primaryActionType == RemoteNoticeService.actionUpdate
                    VStack(spacing: 16) {
                        QrCodeImageView(payload: qrTargetUrl, size: 240)
                        Text(isUpgrade ? "手机扫码获取最新版本" : "手机扫码查看详情")
                            .font(.system(size: 24, weight: .semibold))
                            .foregroundColor(.white)
                        Text(qrTargetUrl)
                            .font(.system(size: 18, weight: .regular))
                            .foregroundColor(.white.opacity(0.76))
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: 320)
                    }
                    .padding(28)
                    .background(TvTheme.elevatedSurface.opacity(0.85))
                    .overlay(
                        RoundedRectangle(cornerRadius: 28, style: .continuous)
                            .strokeBorder(TvTheme.glassStroke, lineWidth: 1)
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 28, style: .continuous))
                }
            }
            .padding(54)
            .background(TvTheme.elevatedSurface.opacity(0.95))
            .overlay(
                RoundedRectangle(cornerRadius: 36, style: .continuous)
                    .strokeBorder(TvTheme.glassStroke, lineWidth: 1.5)
            )
            .clipShape(RoundedRectangle(cornerRadius: 36, style: .continuous))
            .shadow(color: .black.opacity(0.6), radius: 36, y: 16)
            .padding(.horizontal, 72)
        }
        .focusSection()
        .onAppear {
            DispatchQueue.main.async {
                primaryFocused = true
            }
        }
        .tvExitHandler {
            if !notice.blocking {
                appModel.dismissCurrentRemoteAnnouncement()
            }
        }
    }
}
