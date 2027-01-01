import Foundation
import Testing
import UIKit
@testable import FMC_Companion

struct AODPreviewCacheTests {
    private final class Box<T>: @unchecked Sendable {
        private let lock = NSLock()
        private var value: T
        init(_ value: T) { self.value = value }
        func withLock<R>(_ body: (inout T) -> R) -> R { lock.withLock { body(&value) } }
    }

    private let a = URL(string: "https://fmc.tools/api/files/c/id/face.bin")!
    private let b = URL(string: "https://fmc.tools/api/files/c/id/other.bin")!

    @Test func cachesByURL() async {
        let fetches = Box(0)
        let image = UIImage()
        let cache = AODPreviewCache(capacity: 4, fetch: { _ in
            fetches.withLock { $0 += 1 }
            return Data([1])
        }, render: { _ in image })

        #expect(await cache.image(for: a) === image)
        #expect(await cache.image(for: a) === image)
        #expect(await cache.image(for: b) === image)
        #expect(fetches.withLock { $0 } == 2)
    }

    @Test func failureIsNotCached() async {
        let attempts = Box(0)
        let image = UIImage()
        let cache = AODPreviewCache(capacity: 4, fetch: { _ in
            let n = attempts.withLock { $0 += 1; return $0 }
            if n == 1 { throw URLError(.timedOut) }
            return Data([1])
        }, render: { _ in image })

        #expect(await cache.image(for: a) == nil)
        #expect(await cache.image(for: a) === image)
        #expect(attempts.withLock { $0 } == 2)
    }

    @Test func missingThumbnailIsNotCached() async {
        let renders = Box(0)
        let image = UIImage()
        let cache = AODPreviewCache(capacity: 4, fetch: { _ in Data([1]) }, render: { _ in
            renders.withLock { $0 += 1 }
            return renders.withLock { $0 } == 1 ? nil : image
        })

        #expect(await cache.image(for: a) == nil)
        #expect(await cache.image(for: a) === image)
        #expect(renders.withLock { $0 } == 2)
    }

    @Test func coalescesConcurrentOpens() async {
        let fetches = Box(0)
        let image = UIImage()
        let cache = AODPreviewCache(capacity: 4, fetch: { _ in
            fetches.withLock { $0 += 1 }
            try await Task.sleep(for: .milliseconds(50))
            return Data([1])
        }, render: { _ in image })

        async let first = cache.image(for: a)
        async let second = cache.image(for: a)
        let (x, y) = await (first, second)
        #expect(x === image && y === image)
        #expect(fetches.withLock { $0 } == 1)
    }

    @Test func evictsOldestPastCapacity() async {
        let urls = (0..<3).map { URL(string: "https://fmc.tools/api/files/c/id/\($0).bin")! }
        let fetches = Box(0)
        let cache = AODPreviewCache(capacity: 2, fetch: { _ in
            fetches.withLock { $0 += 1 }
            return Data([1])
        }, render: { _ in UIImage() })

        for url in urls { _ = await cache.image(for: url) }
        #expect(fetches.withLock { $0 } == 3)
        // the most recent two stay; the oldest is fetched again
        _ = await cache.image(for: urls[1])
        _ = await cache.image(for: urls[2])
        #expect(fetches.withLock { $0 } == 3)
        _ = await cache.image(for: urls[0])
        #expect(fetches.withLock { $0 } == 4)
    }

    @Test func only2xxHTTPResponsesCount() throws {
        let body = Data([1, 2, 3])
        for code in [200, 204, 299] {
            let response = HTTPURLResponse(url: a, statusCode: code, httpVersion: nil, headerFields: nil)!
            #expect(try AODPreviewCache.validate(body, response: response) == body)
        }
        for code in [300, 404, 500] {
            let response = HTTPURLResponse(url: a, statusCode: code, httpVersion: nil, headerFields: nil)!
            #expect(throws: URLError.self) { try AODPreviewCache.validate(body, response: response) }
        }
        let other = URLResponse(url: a, mimeType: nil, expectedContentLength: 0, textEncodingName: nil)
        #expect(throws: URLError.self) { try AODPreviewCache.validate(body, response: other) }
    }
}
