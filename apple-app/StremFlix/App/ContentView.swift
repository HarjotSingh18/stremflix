import SwiftUI

struct ContentView: View {
    @State private var bridge = AppleBridgeModel()

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            StremFlixWebView(bridge: bridge)
                .ignoresSafeArea()
        }
        .preferredColorScheme(.dark)
        #if os(iOS)
        .fullScreenCover(item: $bridge.activeBuiltInStream) { req in
            BuiltInPlayerSheet(request: req) {
                bridge.activeBuiltInStream = nil
            } onStop: { position, duration in
                bridge.reportPosition(req, position: position, duration: duration)
            }
        }
        .sheet(item: $bridge.activeTrailer) { req in
            TrailerSheetView(request: req) {
                bridge.activeTrailer = nil
            }
            .presentationDetents([.large])
        }
        #elseif os(macOS)
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            bridge.readIINAPosition()
        }
        .sheet(item: $bridge.activeBuiltInStream) { req in
            BuiltInPlayerSheet(request: req) {
                bridge.activeBuiltInStream = nil
            } onStop: { position, duration in
                bridge.reportPosition(req, position: position, duration: duration)
            }
            .frame(minWidth: 960, minHeight: 540)
        }
        .sheet(item: $bridge.activeTrailer) { req in
            TrailerSheetView(request: req) {
                bridge.activeTrailer = nil
            }
            .frame(minWidth: 920, minHeight: 560)
        }
        #endif
    }
}
