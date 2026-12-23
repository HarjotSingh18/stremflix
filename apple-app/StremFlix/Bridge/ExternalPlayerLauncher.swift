import Foundation
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

private extension CharacterSet {
    /// Unlike .urlQueryAllowed this also encodes & and =. Left as they are, the rest of an addon's link would be
    /// read as more settings for the player, and IINA accepts mpv options that way.
    static let urlParameterValue = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
}

enum ExternalPlayerLauncher {
    struct LaunchResult: Sendable {
        let opened: Bool
        let playerName: String
        let errorMessage: String?
        /// Set when IINA opened it: IINA saves its position under this address.
        var iinaAddress: String? = nil
    }

    /// The stream Play would open, looked up while its title page is on screen.
    @MainActor private static var prepared: (url: URL, at: Date, final: Task<URL, Never>)?

    @MainActor
    static func prepare(_ url: URL) {
        guard freshlyPrepared(url) == nil else { return }
        prepared = (url, .now, Task { await resolveFinalURL(url) })
    }

    /// Debrid links expire, and an external player cannot ask for a new one.
    @MainActor
    private static func freshlyPrepared(_ url: URL) -> Task<URL, Never>? {
        guard let prepared, prepared.url == url, prepared.at.timeIntervalSinceNow > -20 * 60 else { return nil }
        return prepared.final
    }

    @MainActor
    static func finalURL(for url: URL) async -> URL {
        if let task = freshlyPrepared(url) { return await task.value }
        return await resolveFinalURL(url)
    }

    /// Follows any short debrid 302 redirect (e.g. TorBox/Torrentio resolve link) so external players open the final CDN URL directly.
    static func resolveFinalURL(_ rawURL: URL) async -> URL {
        var req = URLRequest(url: rawURL)
        req.httpMethod = "HEAD"
        req.timeoutInterval = 4.5
        req.setValue("StremFlix-Apple/1.0", forHTTPHeaderField: "User-Agent")
        do {
            let (_, response) = try await URLSession.shared.data(for: req)
            if let finalURL = response.url, ["http", "https"].contains(finalURL.scheme?.lowercased()) {
                return finalURL
            }
        } catch {
            // Fall back to the original URL cleanly if HEAD isn't supported
        }
        return rawURL
    }

    @MainActor
    static func open(streamURL: URL, preferred: String, subtitleURL: URL?, startSec: Int) async -> LaunchResult {
        let resolvedURL = await finalURL(for: streamURL)
        let raw = resolvedURL.absoluteString
        let encoded = raw.addingPercentEncoding(withAllowedCharacters: .urlParameterValue) ?? raw
        let subEncoded = subtitleURL?.absoluteString.addingPercentEncoding(withAllowedCharacters: .urlParameterValue)

        #if os(iOS)
        let choice = preferred.isEmpty ? "outplayer" : preferred.lowercased()
        let candidates: [(name: String, url: URL?)] = {
            switch choice {
            case "infuse":
                var s = "infuse://x-callback-url/play?url=\(encoded)"
                if let subEncoded { s += "&sub=\(subEncoded)" }
                return [("Infuse", URL(string: s))]
            case "vlc":
                var s = "vlc-x-callback://x-callback-url/stream?url=\(encoded)"
                if let subEncoded { s += "&sub=\(subEncoded)" }
                return [("VLC", URL(string: s))]
            case "vidhub":
                return [("VidHub", URL(string: "open-vidhub://x-callback-url/open?url=\(encoded)"))]
            default:
                // Outplayer accepts outplayer://<stream_url> (exact scheme used by Stremio on iOS/iPadOS)
                return [
                    ("Outplayer", URL(string: "outplayer://\(raw)")),
                    ("Infuse", URL(string: "infuse://x-callback-url/play?url=\(encoded)")),
                    ("VLC", URL(string: "vlc-x-callback://x-callback-url/stream?url=\(encoded)"))
                ]
            }
        }()

        for candidate in candidates {
            guard let target = candidate.url else { continue }
            if UIApplication.shared.canOpenURL(target) {
                let ok = await UIApplication.shared.open(target)
                if ok {
                    return LaunchResult(opened: true, playerName: candidate.name, errorMessage: nil)
                }
            }
        }

        // Even if LSApplicationQueriesSchemes check fails, attempt direct open on the user's primary choice
        if let primary = candidates.first?.url {
            let ok = await UIApplication.shared.open(primary)
            if ok {
                return LaunchResult(opened: true, playerName: candidates.first?.name ?? "Player", errorMessage: nil)
            }
        }
        return LaunchResult(
            opened: false,
            playerName: choice.capitalized,
            errorMessage: "Could not open \(choice.capitalized). Make sure it is installed from the App Store."
        )
        #elseif os(macOS)
        let choice = preferred.isEmpty ? "iina" : preferred.lowercased()
        let tryIINA: () -> Bool = {
            if let deepLink = URL(string: "iina://weblink?url=\(encoded)&mpv_start=\(startSec)"),
               NSWorkspace.shared.open(deepLink) {
                return true
            }
            let appURL = URL(fileURLWithPath: "/Applications/IINA.app")
            if FileManager.default.fileExists(atPath: appURL.path) {
                let proc = Process()
                proc.executableURL = URL(fileURLWithPath: "/usr/bin/open")
                proc.arguments = ["-a", "IINA", raw]
                return (try? proc.run()) != nil
            }
            return false
        }
        let tryVLC: () -> Bool = {
            let appURL = URL(fileURLWithPath: "/Applications/VLC.app")
            if FileManager.default.fileExists(atPath: appURL.path) {
                let proc = Process()
                proc.executableURL = URL(fileURLWithPath: "/usr/bin/open")
                proc.arguments = ["-a", "VLC", raw]
                return (try? proc.run()) != nil
            }
            if let deepLink = URL(string: "vlc://\(raw)") {
                return NSWorkspace.shared.open(deepLink)
            }
            return false
        }
        let tryInfuse: () -> Bool = {
            if let deepLink = URL(string: "infuse://x-callback-url/play?url=\(encoded)") {
                return NSWorkspace.shared.open(deepLink)
            }
            return false
        }

        switch choice {
        case "vlc":
            if tryVLC() { return LaunchResult(opened: true, playerName: "VLC", errorMessage: nil) }
        case "infuse":
            if tryInfuse() { return LaunchResult(opened: true, playerName: "Infuse", errorMessage: nil) }
        default:
            if tryIINA() { return LaunchResult(opened: true, playerName: "IINA", errorMessage: nil, iinaAddress: raw) }
            if tryVLC() { return LaunchResult(opened: true, playerName: "VLC", errorMessage: nil) }
            if tryInfuse() { return LaunchResult(opened: true, playerName: "Infuse", errorMessage: nil) }
        }
        return LaunchResult(
            opened: false,
            playerName: choice.uppercased(),
            errorMessage: "No desktop player (IINA / VLC / Infuse) could be opened."
        )
        #endif
    }
}
