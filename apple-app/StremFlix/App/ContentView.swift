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
            }
        }
        .sheet(item: $bridge.activeTrailer) { req in
            TrailerSheetView(request: req) {
                bridge.activeTrailer = nil
            }
            .presentationDetents([.large])
        }
        #elseif os(macOS)
        .sheet(item: $bridge.activeBuiltInStream) { req in
            BuiltInPlayerSheet(request: req) {
                bridge.activeBuiltInStream = nil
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
