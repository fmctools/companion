import Foundation
import Testing
@testable import FMC_Companion

/// Same cases as android CatalogQueryTest.kt.
struct CatalogQueryTests {
    let me = "852gi1yb7gjr4tk"

    @Test func shelves() {
        #expect(CatalogQuery().filter == "published = true")
        #expect(CatalogQuery(shelf: .mine, user: me).filter == "owner = '852gi1yb7gjr4tk'")
        #expect(CatalogQuery(shelf: .liked, user: me).filter
                == "published = true && likes_via_watchface.user ?= '852gi1yb7gjr4tk'")
        // signed out, or an id that isn't one: nothing to ask for
        #expect(CatalogQuery(shelf: .liked).filter == nil)
        #expect(CatalogQuery(shelf: .mine, user: "x' || owner != '").filter == nil)
    }

    @Test func searchesNameAndAuthor() {
        #expect(CatalogQuery(search: "  Neo ").filter == "published = true && (name ~ 'Neo' || owner.name ~ 'Neo')")
        // a quote can't end the literal
        #expect(CatalogQuery(search: "it's\\").filter
                == "published = true && (name ~ 'it\\'s\\\\' || owner.name ~ 'it\\'s\\\\')")
    }

    @MainActor struct CatalogLikesTests {
        private final class Session: CatalogAccount {
            var user: User? = User(id: "aaaaaaaaaaaaaaa", email: "", name: "")
            var respond: (Session, URLRequest) async throws -> Data = { _, _ in
                Data(#"{"items":[{"watchface":"face","id":"old"}]}"#.utf8)
            }

            func catalogData(_ request: URLRequest) async throws -> Data { try await respond(self, request) }
        }

        private let face = Watchface(id: "face", collectionId: "", name: "", description: "", preview: "",
                                     bin: "", published: true, downloads: 0, created: "", likesCount: 4)

        @Test func failedRefreshKeepsOnlyTheSameUsersLikes() async {
            let catalog = Catalog(), session = Session()
            await catalog.loadMyLikes(session)
            session.respond = { _, _ in throw URLError(.notConnectedToInternet) }
            await catalog.loadMyLikes(session)
            #expect(catalog.liked(face))
            session.user?.id = "bbbbbbbbbbbbbbb"
            await catalog.loadMyLikes(session)
            #expect(!catalog.liked(face))
        }

        @Test func signedOutDuringLoad() async {
            let catalog = Catalog(), session = Session()
            session.respond = { session, _ in
                session.user = nil
                return Data(#"{"items":[{"watchface":"face","id":"old"}]}"#.utf8)
            }
            await catalog.loadMyLikes(session)
            #expect(!catalog.liked(face))
        }

        @Test func signedBackInBeforeOldLoadFinished() async {
            let catalog = Catalog(), session = Session()
            session.respond = { session, _ in
                let user = session.user
                session.user = nil
                await catalog.loadMyLikes(session)
                session.user = user
                session.respond = { _, _ in Data(#"{"items":[]}"#.utf8) }
                await catalog.loadMyLikes(session)
                return Data(#"{"items":[{"watchface":"face","id":"old"}]}"#.utf8)
            }
            await catalog.loadMyLikes(session)
            #expect(!catalog.liked(face))
        }

        @Test func switchedBeforeReload() async {
            let catalog = Catalog(), session = Session()
            await catalog.loadMyLikes(session)
            session.user?.id = "bbbbbbbbbbbbbbb"
            session.respond = { _, request in
                #expect(request.httpMethod == "POST")
                return Data(#"{"watchface":"face","id":"new"}"#.utf8)
            }
            await catalog.toggleLike(face, account: session)
            #expect(catalog.myLikes[face.id] == "new")
        }

        @Test(arguments: [true, false]) func switchedDuringToggle(unlike: Bool) async {
            let catalog = Catalog(), session = Session()
            if unlike { await catalog.loadMyLikes(session) }
            session.respond = { session, request in
                #expect(request.httpMethod == (unlike ? "DELETE" : "POST"))
                session.user?.id = "bbbbbbbbbbbbbbb"
                session.respond = { _, _ in Data(#"{"items":[]}"#.utf8) }
                await catalog.loadMyLikes(session)
                if unlike { throw URLError(.timedOut) }
                return Data(#"{"watchface":"face","id":"old"}"#.utf8)
            }
            await catalog.toggleLike(face, account: session)
            #expect(!catalog.liked(face))
        }
    }

    @Test func sorts() {
        #expect(CatalogQuery(sort: .new).order() == "-created,id")
        #expect(CatalogQuery(sort: .popular).order() == "-likes_count,-downloads,id")
        #expect(CatalogQuery(sort: .popular).order(likesCount: false) == "-downloads,-created,id")
        #expect(CatalogQuery(sort: .downloads).order() == "-downloads,-created,id")
    }

    @Test func cachesOnlyTheUnsearchedAll() {
        #expect(CatalogQuery(sort: .popular).cacheName == "catalog-popular")
        #expect(CatalogQuery(search: "a").cacheName == nil)
        #expect(CatalogQuery(shelf: .mine, user: me).cacheName == nil)
    }

    @Test func nextPageNearTheEnd() {
        #expect(!CatalogQuery.nearEnd(31, of: 40))
        #expect(CatalogQuery.nearEnd(32, of: 40))
        #expect(CatalogQuery.nearEnd(0, of: 3))
    }

    @Test func readsTheCountWhenTheServerHasIt() throws {
        let with = #"{"id":"a","collectionId":"c","name":"n","description":"","preview":"p.png","bin":"b.bin","published":true,"downloads":1,"created":"","likes_count":7}"#
        let without = #"{"id":"a","collectionId":"c","name":"n","description":"","preview":"p.png","bin":"b.bin","published":true,"downloads":1,"created":""}"#
        #expect(try JSONDecoder().decode(Watchface.self, from: Data(with.utf8)).likesCount == 7)
        let face = try JSONDecoder().decode(Watchface.self, from: Data(without.utf8))
        #expect(face.likesCount == nil)
        #expect(face.thumbURL?.absoluteString == "https://fmc.tools/api/files/c/a/p.png?thumb=300x300")
    }
}
