import AVKit
import SwiftUI

struct BuiltInPlayerSheet: View {
    let request: StreamLaunchRequest
    let onDismiss: () -> Void
    let onStop: (_ position: Double, _ duration: Double) -> Void
    @State private var player: AVPlayer?

    var body: some View {
        ZStack(alignment: .topLeading) {
            Color.black.ignoresSafeArea()

            if let player {
                VideoPlayer(player: player)
                    .ignoresSafeArea()
            } else {
                ProgressView("Loading Stream…")
                    .tint(.red)
                    .foregroundStyle(.white)
            }

            HStack(spacing: 12) {
                Button("Close", systemImage: "xmark") {
                    player?.pause()
                    onDismiss()
                }
                .labelStyle(.iconOnly)
                .font(.headline)
                .foregroundStyle(.white)
                .padding(10)
                .background(.ultraThinMaterial, in: Circle())

                VStack(alignment: .leading, spacing: 2) {
                    Text(request.title)
                        .font(.headline)
                        .foregroundStyle(.white)
                        .lineLimit(1)
                    if !request.episodeLabel.isEmpty {
                        Text(request.episodeLabel)
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.75))
                            .lineLimit(1)
                    }
                }
            }
            .padding(.top, 16)
            .padding(.leading, 18)
        }
        .task {
            let resolved = await ExternalPlayerLauncher.finalURL(for: request.url)
            let avPlayer = AVPlayer(url: resolved)
            if request.startSec > 3 {
                let target = CMTime(seconds: Double(request.startSec), preferredTimescale: 1)
                await avPlayer.seek(to: target)
            }
            self.player = avPlayer
            avPlayer.play()
        }
        .onDisappear {
            player?.pause()
            if let player, let item = player.currentItem {
                onStop(player.currentTime().seconds, item.duration.seconds)
            }
            player = nil
        }
    }
}
