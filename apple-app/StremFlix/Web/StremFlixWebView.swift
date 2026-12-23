import SwiftUI
import WebKit

@MainActor
final class AppleBridgeHandler: NSObject, WKScriptMessageHandler {
    private static let allowedPagePath: String? = Bundle.main
        .url(forResource: "index", withExtension: "html", subdirectory: "www")?
        .resolvingSymlinksInPath()
        .standardizedFileURL
        .path

    private let onMessage: @MainActor (String, [String: Any]) -> Void

    init(onMessage: @escaping @MainActor (String, [String: Any]) -> Void) {
        self.onMessage = onMessage
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        // Only the app's own bundled index.html in the main frame may use the bridge
        guard message.frameInfo.isMainFrame,
              message.frameInfo.securityOrigin.protocol == "file",
              let allowedPath = Self.allowedPagePath,
              let reqURL = message.frameInfo.request.url,
              reqURL.isFileURL,
              reqURL.resolvingSymlinksInPath().standardizedFileURL.path == allowedPath,
              let dict = message.body as? [String: Any],
              let action = dict["action"] as? String else {
            return
        }
        onMessage(action, dict)
    }
}

@MainActor
private func buildAppleUserScript(platform: String) -> WKUserScript {
    let source = """
    window.StremFlixApple = {
      platform: '\(platform)',
      httpRequest: function(reqId, url, method, headersJson, body) {
        let headers = {};
        try { headers = JSON.parse(headersJson || '{}'); } catch (e) {}
        window.webkit.messageHandlers.appleBridge.postMessage({
          action: 'httpRequest',
          reqId: String(reqId),
          url: String(url),
          method: String(method || 'GET'),
          headers: headers,
          body: String(body || '')
        });
      },
      playVideo: function(payloadJson) {
        let payload = {};
        try { payload = JSON.parse(payloadJson || '{}'); } catch (e) {}
        payload.action = 'playVideo';
        window.webkit.messageHandlers.appleBridge.postMessage(payload);
      },
      prepareLink: function(url) {
        window.webkit.messageHandlers.appleBridge.postMessage({ action: 'prepareLink', url: String(url || '') });
      },
      copyText: function(text) {
        window.webkit.messageHandlers.appleBridge.postMessage({ action: 'copyText', text: String(text || '') });
      },
      openTrailer: function(title, ytId) {
        window.webkit.messageHandlers.appleBridge.postMessage({ action: 'openTrailer', title: String(title || ''), ytId: String(ytId || '') });
      },
      haptic: function() {
        window.webkit.messageHandlers.appleBridge.postMessage({ action: 'haptic' });
      }
    };
    """
    return WKUserScript(source: source, injectionTime: .atDocumentStart, forMainFrameOnly: true)
}

@MainActor
private func configureWebView(_ webView: WKWebView, bridge: AppleBridgeModel) {
    bridge.webView = webView
    if let indexURL = Bundle.main.url(forResource: "index", withExtension: "html", subdirectory: "www") {
        let wwwDir = indexURL.deletingLastPathComponent()
        webView.loadFileURL(indexURL, allowingReadAccessTo: wwwDir)
    }
}

#if os(iOS)
struct StremFlixWebView: UIViewRepresentable {
    let bridge: AppleBridgeModel

    func makeCoordinator() -> AppleBridgeHandler {
        AppleBridgeHandler { action, payload in
            bridge.handleBridgeMessage(name: action, body: payload)
        }
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        config.preferences.setValue(true, forKey: "allowFileAccessFromFileURLs")
        config.userContentController.addUserScript(buildAppleUserScript(platform: UIDevice.current.userInterfaceIdiom == .pad ? "ipad" : "iphone"))
        config.userContentController.add(context.coordinator, name: "appleBridge")

        let wv = WKWebView(frame: .zero, configuration: config)
        wv.isOpaque = false
        wv.backgroundColor = .black
        wv.scrollView.backgroundColor = .black
        wv.scrollView.contentInsetAdjustmentBehavior = .never
        wv.scrollView.bounces = true
        wv.allowsBackForwardNavigationGestures = false
        configureWebView(wv, bridge: bridge)
        return wv
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
#elseif os(macOS)
struct StremFlixWebView: NSViewRepresentable {
    let bridge: AppleBridgeModel

    func makeCoordinator() -> AppleBridgeHandler {
        AppleBridgeHandler { action, payload in
            bridge.handleBridgeMessage(name: action, body: payload)
        }
    }

    func makeNSView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.mediaTypesRequiringUserActionForPlayback = []
        config.preferences.setValue(true, forKey: "allowFileAccessFromFileURLs")
        config.userContentController.addUserScript(buildAppleUserScript(platform: "macos"))
        config.userContentController.add(context.coordinator, name: "appleBridge")

        let wv = WKWebView(frame: .zero, configuration: config)
        wv.setValue(false, forKey: "drawsBackground")
        wv.allowsMagnification = false
        configureWebView(wv, bridge: bridge)
        return wv
    }

    func updateNSView(_ nsView: WKWebView, context: Context) {}
}
#endif
