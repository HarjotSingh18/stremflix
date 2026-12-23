import CryptoKit
import Foundation
import Observation
import WebKit
#if os(iOS)
import UIKit
#elseif os(macOS)
import AppKit
#endif

@MainActor
@Observable
final class AppleBridgeModel {
    var activeBuiltInStream: StreamLaunchRequest?
    var activeTrailer: TrailerRequest?
    weak var webView: WKWebView?

    private let httpSession: URLSession

    init() {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 14
        config.timeoutIntervalForResource = 22
        config.httpMaximumConnectionsPerHost = 12
        config.waitsForConnectivity = false
        self.httpSession = URLSession(configuration: config)
    }

    func handleBridgeMessage(name: String, body: [String: Any]) {
        switch name {
        case "httpRequest":
            handleHTTPRequest(body)
        case "playVideo":
            handlePlayVideo(body)
        case "prepareLink":
            if let url = webURL(body["url"] as? String) {
                ExternalPlayerLauncher.prepare(url)
            }
        case "openTrailer":
            if let ytId = body["ytId"] as? String, !ytId.isEmpty {
                let title = (body["title"] as? String) ?? "Official Trailer"
                activeTrailer = TrailerRequest(id: ytId, title: title, youtubeId: ytId)
            }
        case "copyText":
            if let text = body["text"] as? String {
                copyToClipboard(text)
            }
        case "haptic":
            triggerHaptic()
        default:
            break
        }
    }

    /// Addresses come from addons: only web ones, never this computer's files or another app's links.
    private func webURL(_ string: String?) -> URL? {
        guard let string, let url = URL(string: string), ["http", "https"].contains(url.scheme?.lowercased()) else { return nil }
        return url
    }

    private func handleHTTPRequest(_ body: [String: Any]) {
        guard let reqId = body["reqId"] as? String,
              let urlString = body["url"] as? String,
              let url = webURL(urlString) else {
            return
        }
        let method = (body["method"] as? String) ?? "GET"
        let headers = (body["headers"] as? [String: String]) ?? [:]
        let requestBody = (body["body"] as? String) ?? ""
        let session = httpSession

        Task.detached(priority: .userInitiated) {
            var request = URLRequest(url: url)
            request.httpMethod = method.uppercased()
            request.setValue("StremFlix-Apple/1.0", forHTTPHeaderField: "User-Agent")
            for (k, v) in headers {
                request.setValue(v, forHTTPHeaderField: k)
            }
            if method.caseInsensitiveCompare("POST") == .orderedSame {
                request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
                request.httpBody = requestBody.data(using: .utf8)
            }

            do {
                let (data, response) = try await session.data(for: request)
                let status = (response as? HTTPURLResponse)?.statusCode ?? 200
                let text = String(data: data, encoding: .utf8) ?? ""
                await self.deliverHTTPResult(reqId: reqId, ok: true, status: status, body: text, error: "")
            } catch {
                await self.deliverHTTPResult(reqId: reqId, ok: false, status: 0, body: "", error: error.localizedDescription)
            }
        }
    }

    private func deliverHTTPResult(reqId: String, ok: Bool, status: Int, body: String, error: String) {
        let js = "window.__onNativeHttpResult && window.__onNativeHttpResult(\(jsQuote(reqId)), \(ok ? "true" : "false"), \(status), \(jsQuote(body)), \(jsQuote(error)));"
        webView?.evaluateJavaScript(js, completionHandler: nil)
    }

    private func handlePlayVideo(_ body: [String: Any]) {
        guard let streamURL = webURL(body["url"] as? String) else {
            notifyToast("Invalid stream URL", isError: true)
            return
        }
        let itemId = (body["id"] as? String) ?? ""
        let title = (body["title"] as? String) ?? (body["name"] as? String) ?? "Now Playing"
        let epLabel = (body["episodeLabel"] as? String) ?? ""
        let preferred = (body["applePlayer"] as? String) ?? defaultApplePlayer()
        let subURL = webURL(body["subtitleUrl"] as? String)
        let season = (body["season"] as? Int) ?? 0
        let episode = (body["episode"] as? Int) ?? 0
        let startSec = (body["startSec"] as? Int) ?? 0

        let request = StreamLaunchRequest(
            id: itemId,
            title: title,
            episodeLabel: epLabel,
            url: streamURL,
            preferredPlayer: preferred,
            subtitleURL: subURL,
            season: season,
            episode: episode,
            startSec: startSec
        )

        if preferred.lowercased() == "builtin" {
            hideLaunchCurtainInWeb()
            activeBuiltInStream = request
            return
        }

        Task {
            let result = await ExternalPlayerLauncher.open(
                streamURL: streamURL,
                preferred: preferred,
                subtitleURL: subURL,
                startSec: startSec
            )
            hideLaunchCurtainInWeb()
            if result.opened {
                #if os(macOS)
                iinaPlayback = result.iinaAddress.map { (request, $0, .now) }
                #endif
                notifyToast("Opening in \(result.playerName)…", isError: false)
            } else {
                notifyToast(result.errorMessage ?? "Could not launch player", isError: true)
                activeBuiltInStream = request
            }
        }
    }

    /// Tells the page where a video was stopped, so Continue Watching and the other devices know.
    func reportPosition(_ request: StreamLaunchRequest, position: Double, duration: Double, at date: Date = .now) {
        guard position.isFinite, position > 0 else { return }
        let length = duration.isFinite ? Int(duration) : 0
        let js = "window.__onExternalProgress && window.__onExternalProgress(\(jsQuote(request.id)), \(request.season), \(request.episode), \(Int(position)), \(length), \(Int(date.timeIntervalSince1970 * 1000)));"
        webView?.evaluateJavaScript(js, completionHandler: nil)
    }

    #if os(macOS)
    private var iinaPlayback: (request: StreamLaunchRequest, address: String, since: Date)?

    /// IINA saves where a video was closed in a file named after the MD5 of its address. Read when this app comes back to the front.
    func readIINAPosition() {
        guard let playback = iinaPlayback else { return }
        let name = Insecure.MD5.hash(data: Data(playback.address.utf8)).map { String(format: "%02X", $0) }.joined()
        let file = URL.applicationSupportDirectory.appending(path: "com.colliderli.iina/watch_later/\(name)")
        guard let saved = try? FileManager.default.attributesOfItem(atPath: file.path)[.modificationDate] as? Date,
              saved > playback.since,
              let text = try? String(contentsOf: file, encoding: .utf8),
              let start = text.split(separator: "\n").first(where: { $0.hasPrefix("start=") }),
              let position = Double(start.dropFirst("start=".count)) else { return }
        iinaPlayback?.since = saved
        reportPosition(playback.request, position: position, duration: 0, at: saved)
    }
    #endif

    func hideLaunchCurtainInWeb() {
        webView?.evaluateJavaScript("window.__hideLaunchCurtain && window.__hideLaunchCurtain();", completionHandler: nil)
    }

    func notifyToast(_ message: String, isError: Bool) {
        let js = "window.__appleToast && window.__appleToast(\(jsQuote(message)), \(isError ? "true" : "false"));"
        webView?.evaluateJavaScript(js, completionHandler: nil)
    }

    func defaultApplePlayer() -> String {
        #if os(macOS)
        return "iina"
        #else
        return "outplayer"
        #endif
    }

    private func copyToClipboard(_ text: String) {
        #if os(iOS)
        UIPasteboard.general.string = text
        #elseif os(macOS)
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
        #endif
    }

    private func triggerHaptic() {
        #if os(iOS)
        let gen = UIImpactFeedbackGenerator(style: .light)
        gen.impactOccurred()
        #endif
    }

    private func jsQuote(_ string: String) -> String {
        guard let data = try? JSONEncoder().encode(string),
              let encoded = String(data: data, encoding: .utf8) else {
            return "\"\""
        }
        return encoded
    }
}
