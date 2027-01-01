import Foundation
import UIKit
import WireKit

/// Bounded in-memory cache of the always-on-screen thumbnail for a face's bin URL.
///
/// The face page used to download the whole face file on every open just to show the AOD switch. Repeat opens now
/// reuse the decoded image for the same bin URL; a new filename is a new URL and is fetched again. Failed fetches
/// and files with no AOD thumbnail are not cached, so a later open retries. Concurrent opens of the same URL share
/// one fetch.
actor AODPreviewCache {
    static let shared = AODPreviewCache()

    typealias Fetch = @Sendable (URL) async throws -> Data
    typealias Render = @Sendable (Data) -> UIImage?

    private let capacity: Int
    private let fetch: Fetch
    private let render: Render
    private var images: [URL: UIImage] = [:]
    /// Least-recently-used order; oldest first.
    private var recent: [URL] = []
    private var running: [URL: Task<UIImage?, Never>] = [:]

    init(capacity: Int = 24,
         fetch: @escaping Fetch = { try await AODPreviewCache.download($0) },
         render: @escaping Render = { aodThumbnail($0)?.image }) {
        self.capacity = max(1, capacity)
        self.fetch = fetch
        self.render = render
    }

    func image(for url: URL) async -> UIImage? {
        if let cached = images[url] {
            touch(url)
            return cached
        }
        if let task = running[url] {
            return await task.value
        }
        let task = Task.detached { [fetch, render] () -> UIImage? in
            guard let bin = try? await fetch(url) else { return nil }
            return render(bin)
        }
        running[url] = task
        let image = await task.value
        running[url] = nil
        if let image {
            store(image, for: url)
        }
        return image
    }

    /// The file's bytes, only for a 2xx HTTP response.
    static func download(_ url: URL, session: URLSession = .shared) async throws -> Data {
        let (data, response) = try await session.data(from: url)
        return try validate(data, response: response)
    }

    static func validate(_ data: Data, response: URLResponse) throws -> Data {
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw URLError(.badServerResponse)
        }
        return data
    }

    private func touch(_ url: URL) {
        recent.removeAll { $0 == url }
        recent.append(url)
    }

    private func store(_ image: UIImage, for url: URL) {
        images[url] = image
        touch(url)
        while recent.count > capacity {
            images[recent.removeFirst()] = nil
        }
    }
}
