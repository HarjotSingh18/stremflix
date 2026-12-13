import SwiftUI
import WebKit

struct TrailerRequest: Identifiable, Sendable {
    let id: String
    let title: String
    let youtubeId: String
}

private struct TrailerWebView: View {
    let youtubeId: String

    var body: some View {
        TrailerPlatformWebView(youtubeId: youtubeId)
    }
}

private func sanitizeYouTubeID(_ youtubeId: String) -> String {
    youtubeId.filter { $0.isLetter || $0.isNumber || $0 == "_" || $0 == "-" }
}

private func trailerHTML(for youtubeId: String) -> String {
    let safeId = sanitizeYouTubeID(youtubeId)
    return """
    <!DOCTYPE html>
    <html>
    <head>
      <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
      <style>
        html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #000; overflow: hidden; }
        iframe { position: fixed; inset: 0; width: 100%; height: 100%; border: 0; }
      </style>
    </head>
    <body>
      <iframe
        src="https://www.youtube-nocookie.com/embed/\(safeId)?autoplay=1&playsinline=1&rel=0&modestbranding=1&enablejsapi=1&origin=https://www.youtube-nocookie.com"
        allow="autoplay; encrypted-media; fullscreen; picture-in-picture"
        referrerpolicy="strict-origin-when-cross-origin"
        allowfullscreen>
      </iframe>
    </body>
    </html>
    """
}

#if os(iOS)
private struct TrailerPlatformWebView: UIViewRepresentable {
    let youtubeId: String

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        let wv = WKWebView(frame: .zero, configuration: config)
        wv.isOpaque = false
        wv.backgroundColor = .black
        wv.scrollView.isScrollEnabled = false
        wv.loadHTMLString(trailerHTML(for: youtubeId), baseURL: URL(string: "https://www.youtube-nocookie.com"))
        return wv
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
#elseif os(macOS)
private struct TrailerPlatformWebView: NSViewRepresentable {
    let youtubeId: String

    func makeNSView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.mediaTypesRequiringUserActionForPlayback = []
        let wv = WKWebView(frame: .zero, configuration: config)
        wv.setValue(false, forKey: "drawsBackground")
        wv.loadHTMLString(trailerHTML(for: youtubeId), baseURL: URL(string: "https://www.youtube-nocookie.com"))
        return wv
    }

    func updateNSView(_ nsView: WKWebView, context: Context) {}
}
#endif

struct TrailerSheetView: View {
    let request: TrailerRequest
    let onDismiss: () -> Void
    @Environment(\.openURL) private var openURL

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Text("\(request.title) — Official Trailer")
                    .font(.headline)
                    .foregroundStyle(.white)
                    .lineLimit(1)
                Spacer()
                Button("Open on YouTube", systemImage: "arrow.up.right.square") {
                    let safeId = sanitizeYouTubeID(request.youtubeId)
                    if !safeId.isEmpty, let url = URL(string: "https://www.youtube.com/watch?v=\(safeId)") {
                        openURL(url)
                    }
                }
                .buttonStyle(.bordered)
                .tint(.white)

                Button("Close", systemImage: "xmark") {
                    onDismiss()
                }
                .labelStyle(.iconOnly)
                .foregroundStyle(.white)
                .padding(8)
                .background(.white.opacity(0.14), in: Circle())
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
            .background(Color(white: 0.08))

            TrailerWebView(youtubeId: request.youtubeId)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .background(Color.black)
    }
}
