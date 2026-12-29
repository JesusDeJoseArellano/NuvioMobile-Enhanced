import AVFoundation
import ComposeApp
import MediaPlayer
import SwiftUI
import UIKit

/// What plays on the TV, for the bar and the lock screen.
@MainActor
final class TvRemoteModel: ObservableObject {
    static let shared = TvRemoteModel()

    @Published private(set) var playback: TvRemotePlayback?
    @Published var isParked = false

    private let lockScreen = TvLockScreen()

    private init() {}

    func show(_ newPlayback: TvRemotePlayback?) {
        playback = newPlayback
        lockScreen.update(newPlayback)
    }
}

final class TvRemoteHost: NSObject, NuvioTvRemoteHost {
    func park() -> Bool {
        MainActor.assumeIsolated { PlayerPictureInPictureParking.shared.parkForTv() }
    }

    func close() {
        MainActor.assumeIsolated {
            if PlayerPictureInPictureParking.shared.isParkedForTv {
                PlayerPictureInPictureParking.shared.closeParked()
            }
        }
    }

    func show(playback: TvRemotePlayback?) {
        MainActor.assumeIsolated { TvRemoteModel.shared.show(playback) }
    }
}

/// The bar above the tabs while the TV plays and the player screen is closed.
@available(iOS 16.0, *)
struct TvRemoteBar: View {
    @ObservedObject private var remote = TvRemoteModel.shared
    let bottomPadding: CGFloat

    var body: some View {
        if remote.isParked, let playback = remote.playback {
            bar(playback)
                .padding(.horizontal, 12)
                .padding(.bottom, bottomPadding)
                .frame(maxWidth: 560)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                .transition(.move(edge: .bottom).combined(with: .opacity))
        }
    }

    private func bar(_ playback: TvRemotePlayback) -> some View {
        HStack(spacing: 10) {
            Button {
                PlayerPictureInPictureParking.shared.restoreForTv()
            } label: {
                HStack(spacing: 10) {
                    artwork(playback)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(playback.title)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.white)
                        Text([playback.subtitle, playback.tvName].filter { !$0.isEmpty }.joined(separator: " · "))
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.7))
                    }
                    .lineLimit(1)
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)

            Button {
                NuvioTvRemote.shared.toggle()
            } label: {
                Image(systemName: playback.isPlaying ? "pause.fill" : "play.fill")
                    .font(.title3)
                    .foregroundStyle(.white)
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(playback.isPlaying ? "Pause" : "Play")

            Button {
                NuvioTvRemote.shared.showOptions()
            } label: {
                Image(systemName: "xmark")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.8))
                    .frame(width: 36, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("TV options")
        }
        .padding(.leading, 8)
        .padding(.trailing, 4)
        .padding(.vertical, 8)
        .background(Color(red: 0.13, green: 0.13, blue: 0.14))
        .overlay(alignment: .bottomLeading) {
            GeometryReader { proxy in
                Rectangle()
                    .fill(.white.opacity(0.85))
                    .frame(width: proxy.size.width * progress(playback), height: 2)
                    .frame(maxHeight: .infinity, alignment: .bottom)
            }
            .allowsHitTesting(false)
        }
        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        .shadow(color: .black.opacity(0.4), radius: 12, y: 4)
    }

    private func artwork(_ playback: TvRemotePlayback) -> some View {
        AsyncImage(url: playback.artworkUrl.flatMap(URL.init(string:))) { image in
            image.resizable().scaledToFill()
        } placeholder: {
            Image(systemName: "tv")
                .foregroundStyle(.white.opacity(0.7))
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(.white.opacity(0.1))
        }
        .frame(width: 44, height: 44)
        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
    }

    private func progress(_ playback: TvRemotePlayback) -> CGFloat {
        guard playback.durationMs > 0 else { return 0 }
        return min(1, max(0, CGFloat(playback.positionMs) / CGFloat(playback.durationMs)))
    }
}

/// Play, pause and skip for the TV on the lock screen.
///
/// iOS only offers these to an app that plays sound, and soon stops one that doesn't. So while the
/// app is in the background it plays silence, unless something else is playing on this phone.
@MainActor
final class TvLockScreen {
    private static let pausedLimit: TimeInterval = 15 * 60

    private var playback: TvRemotePlayback?
    private var silence: AVAudioPlayer?
    private var targets: [(MPRemoteCommand, Any)] = []
    private var artwork: (url: String, image: UIImage)?
    private var artworkTask: URLSessionDataTask?
    private var pausedSince: Date?
    private var isMixing = false

    init() {
        let center = NotificationCenter.default
        center.addObserver(forName: UIApplication.willResignActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.start() }
        }
        // Once more, in case the player's own audio session was in the way a moment ago.
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.start() }
        }
        center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.stop() }
        }
        center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            guard raw == AVAudioSession.InterruptionType.ended.rawValue else { return }
            MainActor.assumeIsolated { self?.resumeSilence() }
        }
    }

    func update(_ newPlayback: TvRemotePlayback?) {
        playback = newPlayback
        guard let newPlayback else {
            stop()
            return
        }
        guard let silence else { return }
        if !silence.isPlaying { resumeSilence() } // something stopped it, and iOS would stop the app next
        if newPlayback.isPlaying {
            pausedSince = nil
        } else {
            let since = pausedSince ?? Date()
            pausedSince = since
            if Date().timeIntervalSince(since) > Self.pausedLimit {
                stop()
                return
            }
        }
        publish()
    }

    private func start() {
        guard silence == nil, playback != nil else { return }
        let session = AVAudioSession.sharedInstance()
        // Next to someone's music it stays in the background: no lock screen buttons, but the TV stays connected.
        let mixes = session.isOtherAudioPlaying
        do {
            try session.setCategory(.playback, mode: .default, options: mixes ? [.mixWithOthers] : [])
            try session.setActive(true)
            let player = try AVAudioPlayer(data: Self.silentFile())
            player.numberOfLoops = -1
            guard player.play() else { return }
            silence = player
            isMixing = mixes
        } catch {
            print("[TvLockScreen] Could not start: \(error)")
            return
        }
        guard !mixes else { return }
        addTargets()
        publish()
    }

    private func resumeSilence() {
        guard let silence else { return }
        try? AVAudioSession.sharedInstance().setActive(true)
        silence.play()
        publish()
    }

    private func stop() {
        guard let silence else { return }
        silence.stop()
        self.silence = nil
        pausedSince = nil
        targets.forEach { command, token in command.removeTarget(token) }
        targets = []
        if !isMixing { MPNowPlayingInfoCenter.default().nowPlayingInfo = nil }
        isMixing = false
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func addTargets() {
        let center = MPRemoteCommandCenter.shared()
        center.skipForwardCommand.preferredIntervals = [10]
        center.skipBackwardCommand.preferredIntervals = [10]
        add(center.playCommand) { _ in NuvioTvRemote.shared.setPlaying(playing: true) }
        add(center.pauseCommand) { _ in NuvioTvRemote.shared.setPlaying(playing: false) }
        add(center.togglePlayPauseCommand) { _ in NuvioTvRemote.shared.toggle() }
        add(center.skipForwardCommand) { _ in NuvioTvRemote.shared.seekBy(offsetMs: 10_000) }
        add(center.skipBackwardCommand) { _ in NuvioTvRemote.shared.seekBy(offsetMs: -10_000) }
        add(center.changePlaybackPositionCommand) { event in
            guard let event = event as? MPChangePlaybackPositionCommandEvent else { return }
            NuvioTvRemote.shared.seekTo(positionMs: Int64(event.positionTime * 1_000))
        }
    }

    private func add(_ command: MPRemoteCommand, action: @escaping (MPRemoteCommandEvent) -> Void) {
        command.isEnabled = true
        let token = command.addTarget { event in
            DispatchQueue.main.async { action(event) }
            return .success
        }
        targets.append((command, token))
    }

    private func publish() {
        guard let playback, !isMixing else { return }
        loadArtwork(playback.artworkUrl)
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: playback.title,
            MPMediaItemPropertyArtist: [playback.subtitle, playback.tvName]
                .filter { !$0.isEmpty }.joined(separator: " · "),
            MPNowPlayingInfoPropertyMediaType: MPNowPlayingInfoMediaType.video.rawValue,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: Double(playback.positionMs) / 1_000,
            MPNowPlayingInfoPropertyPlaybackRate: playback.isPlaying ? Double(playback.speed) : 0
        ]
        if playback.durationMs > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = Double(playback.durationMs) / 1_000
        }
        if let artwork, artwork.url == playback.artworkUrl {
            let image = artwork.image
            info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }

    private func loadArtwork(_ address: String?) {
        guard let address, artwork?.url != address, artworkTask == nil, let url = URL(string: address) else { return }
        let task = URLSession.shared.dataTask(with: url) { [weak self] data, _, _ in
            let image = data.flatMap(UIImage.init(data:))
            DispatchQueue.main.async {
                guard let self else { return }
                self.artworkTask = nil
                guard let image else { return }
                self.artwork = (address, image)
                if self.silence != nil { self.publish() }
            }
        }
        artworkTask = task
        task.resume()
    }

    /// One second of silence as a WAV file.
    private static func silentFile() -> Data {
        let rate: UInt32 = 8_000
        let size = rate * 2
        var data = Data()
        func text(_ value: String) { data.append(contentsOf: Array(value.utf8)) }
        func number<T: FixedWidthInteger>(_ value: T) {
            withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) }
        }
        text("RIFF"); number(36 + size); text("WAVEfmt ")
        number(UInt32(16)); number(UInt16(1)); number(UInt16(1))
        number(rate); number(rate * 2); number(UInt16(2)); number(UInt16(16))
        text("data"); number(size)
        data.append(Data(count: Int(size)))
        return data
    }
}
