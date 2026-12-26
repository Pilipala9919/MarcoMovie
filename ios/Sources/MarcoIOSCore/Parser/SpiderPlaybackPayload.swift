// Copyright (C) 2026 Pilipala. SPDX-License-Identifier: GPL-3.0-only

import Foundation

/// Common playerContent fields used by TVBox-style scripts and remote spiders.
enum SpiderPlaybackPayload {
    static func unpack(_ response: [String: Any]) -> [String: Any] {
        guard let data = response["data"] as? [String: Any], data["url"] != nil else { return response }
        if let direct = response["url"] as? String, !CmsClient.isEmptyOrPlaceholderPlayUrl(direct) {
            return response
        }
        if !qualities(response["url"]).isEmpty { return response }
        var result = response.merging(data) { _, inner in inner }
        result["header"] = LiveCatalogParser.mergeHeaders([
            LiveCatalogParser.headers(from: response), LiveCatalogParser.headers(from: data)
        ])
        // Header shortcuts were already folded into the map above. Reapplying
        // an outer shortcut could otherwise overwrite a nested override.
        for key in ["headers", "ua", "user-agent", "referer", "origin"] { result.removeValue(forKey: key) }
        return result
    }

    static func qualities(_ value: Any?) -> [JsPlayQualityOption] {
        guard let items = value as? [Any], !items.isEmpty else { return [] }
        func clean(_ value: Any?) -> String {
            (value as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        }
        func isAddress(_ text: String) -> Bool {
            text.contains("://") || text.hasPrefix("/") || text.hasPrefix("data:")
        }
        // Some spiders return mixed [label, URL, object, ...] and truncate
        // the final pair. Keep independently usable entries in source order.
        let explicitAddresses = items.contains { $0 is [String: Any] || isAddress(clean($0)) }
        var results: [JsPlayQualityOption] = []
        var pendingLabel: String?
        for (index, raw) in items.enumerated() {
            let item = raw as? [String: Any]
            let url = clean(item?["url"] ?? raw)
            if item == nil && (explicitAddresses ? !isAddress(url) : items.count > 1 && index.isMultiple(of: 2)) {
                pendingLabel = CmsClient.isEmptyOrPlaceholderPlayUrl(url) ? nil : url
                continue
            }
            let label = item == nil ? (pendingLabel ?? "") : clean(item?["name"] ?? item?["label"])
            pendingLabel = nil
            guard !CmsClient.isEmptyOrPlaceholderPlayUrl(url) else { continue }
            results.append(JsPlayQualityOption(label: label.isEmpty ? "线路 \(results.count + 1)" : label, url: url))
        }
        return results
    }

    static func subtitles(_ obj: [String: Any]) -> [[String: String]] {
        var indexByURL: [String: Int] = [:]
        func isDefault(_ row: [String: String]) -> Bool {
            ["1", "yes", "true"].contains((row["default"] ?? row["isDefault"] ?? "").lowercased())
        }
        var result: [[String: String]] = []
        for field in ["subs", "subtitles", "subt"] {
            guard let value = obj[field] else { continue }
            for raw in (value as? [Any]) ?? [value] {
                var row: [String: String] = [:]
                if let map = raw as? [String: Any] {
                    for (key, value) in map {
                        let text = ((value as? String) ?? (value as? NSNumber)?.stringValue ?? "")
                            .trimmingCharacters(in: .whitespacesAndNewlines)
                        if !text.isEmpty { row[key] = text }
                    }
                } else if let text = raw as? String {
                    row["url"] = text.trimmingCharacters(in: .whitespacesAndNewlines)
                }
                guard let url = [row["url"], row["src"], row["link"]].compactMap({ $0 })
                    .first(where: { !CmsClient.isEmptyOrPlaceholderPlayUrl($0) }) else { continue }
                row["url"] = url
                if let index = indexByURL[url] {
                    // A later alias can supply language or default metadata missing
                    // from the plain URL originally returned by the source.
                    result[index].merge(row) { existing, _ in existing }
                    if isDefault(row) { result[index]["default"] = "1" }
                } else {
                    indexByURL[url] = result.count
                    result.append(row)
                }
            }
        }
        if let index = result.firstIndex(where: isDefault), index > 0 {
            let preferred = result.remove(at: index)
            result.insert(preferred, at: 0)
        }
        return result
    }
}
