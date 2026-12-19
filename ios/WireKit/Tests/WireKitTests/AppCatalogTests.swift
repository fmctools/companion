import Foundation
import Testing
@testable import WireKit

/// Made by tools/app-catalog-vectors.ts from fmc_frontend's own resolveCatalog.
private struct Case: Decodable {
    struct Expect: Decodable { let category, companion: String; let companionUrl: String? }
    let name, slug, summary, description: String
    let expect: Expect
}

@Test func catalogAsTheSite() throws {
    let url = Bundle.module.url(forResource: "app-catalog-vectors", withExtension: "json")!
    for c in try JSONDecoder().decode([Case].self, from: Data(contentsOf: url)) {
        let got = resolveCatalog(name: c.name, slug: c.slug, summary: c.summary, description: c.description)
        #expect(got.category.rawValue == c.expect.category, "\(c.name)")
        #expect(got.companion.rawValue == c.expect.companion, "\(c.name)")
        #expect(got.companionURL == c.expect.companionUrl, "\(c.name)")
    }
}
