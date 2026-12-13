import Foundation

struct StreamLaunchRequest: Identifiable, Sendable {
    let id: String
    let title: String
    let episodeLabel: String
    let url: URL
    let preferredPlayer: String
    let subtitleURL: URL?
    let season: Int
    let episode: Int
    let startSec: Int
}
