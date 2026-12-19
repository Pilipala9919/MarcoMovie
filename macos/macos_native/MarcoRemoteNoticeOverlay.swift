// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import AppKit
import Foundation
import SwiftUI

struct MarcoRemoteNotice: Codable, Equatable, Identifiable, Sendable {
  let id: String
  let blocking: Bool
  let kind: String
  let title: String
  let message: String
  let primaryActionLabel: String
  let primaryActionType: String
  let primaryActionUrl: String
  let secondaryActionLabel: String
  let secondaryActionUrl: String
  let dismissLabel: String
  let allowRetryCheck: Bool
  let cacheOffline: Bool

  var effectiveTitle: String {
    let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
    if !trimmed.isEmpty { return trimmed }
    return blocking ? "版本升级提醒" : "系统公告"
  }

  var effectivePrimaryUrl: String {
    let p = primaryActionUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    if !p.isEmpty { return p }
    let s = secondaryActionUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    if !s.isEmpty { return s }
    return "https://marcotv.wlj9919.top/movie/"
  }

  enum CodingKeys: String, CodingKey {
    case id, blocking, kind, title, message
    case primaryActionLabel, primaryActionType, primaryActionUrl
    case secondaryActionLabel, secondaryActionUrl
    case dismissLabel, allowRetryCheck, cacheOffline
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    id = (try? c.decode(String.self, forKey: .id)) ?? ""
    blocking = (try? c.decode(Bool.self, forKey: .blocking)) ?? false
    kind = (try? c.decode(String.self, forKey: .kind)) ?? ""
    title = (try? c.decode(String.self, forKey: .title)) ?? ""
    message = (try? c.decode(String.self, forKey: .message)) ?? ""
    primaryActionLabel = (try? c.decode(String.self, forKey: .primaryActionLabel)) ?? ""
    primaryActionType = (try? c.decode(String.self, forKey: .primaryActionType)) ?? "none"
    primaryActionUrl = (try? c.decode(String.self, forKey: .primaryActionUrl)) ?? ""
    secondaryActionLabel = (try? c.decode(String.self, forKey: .secondaryActionLabel)) ?? ""
    secondaryActionUrl = (try? c.decode(String.self, forKey: .secondaryActionUrl)) ?? ""
    let d = (try? c.decode(String.self, forKey: .dismissLabel)) ?? "我知道了"
    dismissLabel = d.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "我知道了" : d
    allowRetryCheck = (try? c.decode(Bool.self, forKey: .allowRetryCheck)) ?? true
    cacheOffline = (try? c.decode(Bool.self, forKey: .cacheOffline)) ?? true
  }
}

struct MarcoRemoteNoticeCheckPayload: Codable {
  let ok: Bool
  let blocking: MarcoRemoteNotice?
  let dismissible: MarcoRemoteNotice?
  let error: String?
}

struct MarcoRemoteNoticeCachedPayload: Codable {
  let hasCache: Bool?
  let blocking: MarcoRemoteNotice?
}

@MainActor
struct MarcoRemoteNoticeOverlayView: View {
  @ObservedObject var store: MarcoAppStore
  let notice: MarcoRemoteNotice

  private var hasPrimary: Bool {
    notice.primaryActionType != "none"
  }

  private var primaryLabel: String {
    if !notice.primaryActionLabel.isEmpty { return notice.primaryActionLabel }
    return notice.primaryActionType == "update" ? "立即更新" : "前往下载"
  }

  var body: some View {
    ZStack {
      Rectangle()
        .fill(.ultraThinMaterial)
        .overlay(Color.black.opacity(notice.blocking ? 0.62 : 0.44))
        .ignoresSafeArea()
        .contentShape(Rectangle())
        .onTapGesture {
          // Swallow clicks outside the card; blocking gates cannot be dismissed.
        }

      VStack(alignment: .leading, spacing: 16) {
        if notice.blocking {
          Text(notice.kind.lowercased() == "force_upgrade" ? "强制版本更新" : "重要系统通知")
            .font(.system(size: 12, weight: .semibold))
            .foregroundColor(Color(red: 1.0, green: 0.84, blue: 0.80))
            .padding(.horizontal, 12)
            .padding(.vertical, 5)
            .background(Color.red.opacity(0.26))
            .clipShape(Capsule())
        }

        Text(notice.effectiveTitle)
          .font(.system(size: 22, weight: .bold))
          .foregroundColor(.primary)
          .fixedSize(horizontal: false, vertical: true)

        if !notice.message.isEmpty {
          ScrollView {
            Text(notice.message)
              .font(.system(size: 14))
              .foregroundColor(.secondary)
              .lineSpacing(4)
              .frame(maxWidth: .infinity, alignment: .leading)
              .textSelection(.enabled)
          }
          .frame(maxHeight: 240)
        }

        if let status = store.remoteNoticeStatusText, !status.isEmpty {
          Text(status)
            .font(.system(size: 13, weight: .medium))
            .foregroundColor(.orange)
            .fixedSize(horizontal: false, vertical: true)
        }

        HStack(spacing: 10) {
          if hasPrimary {
            Button(action: handlePrimaryAction) {
              Text(primaryLabel)
                .font(.system(size: 14, weight: .semibold))
                .frame(minWidth: 96)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
          }

          if !notice.secondaryActionLabel.isEmpty && !notice.secondaryActionUrl.isEmpty {
            Button(action: { openSanitizedExternalUrl(notice.secondaryActionUrl) }) {
              Text(notice.secondaryActionLabel)
                .font(.system(size: 14, weight: .medium))
            }
            .buttonStyle(.bordered)
            .controlSize(.large)
          }

          Spacer(minLength: 8)

          if notice.blocking {
            if notice.allowRetryCheck {
              Button(action: {
                Task { await store.refreshRemoteNotice(manualRetry: true) }
              }) {
                Text("重新检查状态")
                  .font(.system(size: 13, weight: .medium))
              }
              .buttonStyle(.bordered)
              .controlSize(.large)
            }

            Button(action: { NSApp.terminate(nil) }) {
              Text("退出应用")
                .font(.system(size: 13, weight: .medium))
            }
            .buttonStyle(.borderless)
            .foregroundColor(.secondary)
          } else {
            Button(action: {
              Task { await store.dismissRemoteAnnouncement() }
            }) {
              Text(notice.dismissLabel)
                .font(.system(size: 14, weight: .medium))
            }
            .buttonStyle(.bordered)
            .controlSize(.large)
          }
        }
        .padding(.top, 4)
      }
      .padding(28)
      .frame(maxWidth: 520)
      .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 22, style: .continuous))
      .overlay(
        RoundedRectangle(cornerRadius: 22, style: .continuous)
          .strokeBorder(Color.white.opacity(0.16), lineWidth: 1)
      )
      .shadow(color: Color.black.opacity(0.42), radius: 32, y: 14)
      .padding(32)
    }
  }

  private func handlePrimaryAction() {
    if !notice.blocking {
      Task { await store.dismissRemoteAnnouncement() }
    }
    if notice.primaryActionType == "update" {
      Task { @MainActor in
        await store.checkForUpdates(presentSheet: true)
      }
    } else {
      openSanitizedExternalUrl(notice.effectivePrimaryUrl)
    }
  }

  private func openSanitizedExternalUrl(_ raw: String) {
    let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty,
          let comps = URLComponents(string: trimmed),
          comps.scheme?.lowercased() == "https",
          comps.user == nil, comps.password == nil,
          let url = comps.url
    else { return }
    NSWorkspace.shared.open(url)
  }
}
