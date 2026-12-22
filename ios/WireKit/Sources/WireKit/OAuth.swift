import CryptoKit
import Foundation

// `fmc.login` of a settings page (docs/apps.md, "Settings pages"): OAuth 2 with PKCE (RFC 7636, S256) as a public
// client. The browser window, the requests and the storage are the app's; this is what goes over the wire.

/// Where the service sends the browser back. PKCE keeps the code useless to another app that takes the scheme.
public let oauthRedirect = "fmc://auth"

/// What a page asks to sign in with.
public struct OAuthRequest: Equatable, Sendable {
    public let authorize: String, token: URL, client: String, scope: String

    /// nil: an address that isn't https, or no client.
    public init?(authorize: String, token: String, client: String, scope: String) {
        guard httpsURL(Data(authorize.utf8)) != nil, !authorize.contains("#"), !client.isEmpty,
              let t = httpsURL(Data(token.utf8)) else { return nil }
        (self.authorize, self.token, self.client, self.scope) = (authorize, t, client, scope)
    }

    /// The page the browser opens.
    public func page(verifier: String, state: String) -> URL? {
        var f = [("response_type", "code"), ("client_id", client), ("redirect_uri", oauthRedirect), ("state", state),
                 ("code_challenge", oauthChallenge(verifier)), ("code_challenge_method", "S256")]
        if !scope.isEmpty { f.append(("scope", scope)) }
        return URL(string: authorize + (authorize.contains("?") ? "&" : "?") + form(f))
    }

    /// The body that turns the code into tokens.
    public func exchange(code: String, verifier: String) -> Data {
        Data(form([("grant_type", "authorization_code"), ("code", code), ("redirect_uri", oauthRedirect),
                   ("client_id", client), ("code_verifier", verifier)]).utf8)
    }
}

/// The code from the address the browser came back to; nil: a refusal, or an answer to another sign-in.
public func oauthCode(_ callback: URL, state: String) -> String? {
    let q = URLComponents(url: callback, resolvingAgainstBaseURL: false)?.queryItems ?? []
    let value = { (name: String) in q.first { $0.name == name }?.value }
    guard value("state") == state, let code = value("code"), !code.isEmpty else { return nil }
    return code
}

/// 32 random bytes as base64url: a verifier, a state.
public func oauthRandom() -> String { base64url(Data((0..<32).map { _ in UInt8.random(in: 0...255) })) }

func oauthChallenge(_ verifier: String) -> String { base64url(Data(SHA256.hash(data: Data(verifier.utf8)))) }

private func base64url(_ d: Data) -> String {
    d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_")
        .replacingOccurrences(of: "=", with: "")
}

private func form(_ fields: [(String, String)]) -> String {
    let plain = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
    return fields.map { "\($0)=\($1.addingPercentEncoding(withAllowedCharacters: plain) ?? "")" }.joined(separator: "&")
}

/// A sign-in as the phone keeps it, a secret like the headers.
public struct OAuthLogin: Codable, Equatable, Sendable {
    public var token: URL, client: String, access: String, refresh: String?
    /// nil: the service didn't say, it's good until a 401.
    public var expires: Date?

    /// A token endpoint's answer. nil: no bearer token in it, or one that can't go in a header.
    public init?(reply: Data, token: URL, client: String, now: Date) {
        guard let j = try? JSONSerialization.jsonObject(with: reply) as? [String: Any],
              let access = j["access_token"] as? String, !access.isEmpty,
              settingsHeader("Authorization", "Bearer " + access) != nil,
              (j["token_type"] as? String ?? "bearer").lowercased() == "bearer" else { return nil }
        (self.token, self.client, self.access) = (token, client, access)
        refresh = j["refresh_token"] as? String
        expires = (j["expires_in"] as? Double).map { now + $0 }
    }

    /// Time for a new access token: a minute before the old one ends.
    public func due(_ now: Date) -> Bool {
        guard refresh != nil, let expires else { return false }
        return expires.timeIntervalSince(now) < 60
    }

    public var renewal: Data {
        Data(form([("grant_type", "refresh_token"), ("refresh_token", refresh ?? ""), ("client_id", client)]).utf8)
    }

    /// The answer to `renewal`. A service that sends no new refresh token means the old one stays.
    public func renewed(_ reply: Data, now: Date) -> OAuthLogin? {
        var n = OAuthLogin(reply: reply, token: token, client: client, now: now)
        if n?.refresh == nil { n?.refresh = refresh }
        return n
    }
}

/// The service ended the sign-in (revoked, unused for too long): only a new one helps.
public func oauthEnded(code: Int, reply: Data) -> Bool {
    let j = try? JSONSerialization.jsonObject(with: reply) as? [String: Any]
    return (code == 400 || code == 401) && j?["error"] as? String == "invalid_grant"
}
