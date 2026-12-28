import Foundation

/// GIF search of klipy.com. The phone talks to it directly; TwoPin's own server is not involved.
enum Klipy {
    private static let server = "https://api.klipy.com/api/v1"

    struct Gif {
        let title: String
        let small: Media
        let large: Media
    }

    struct WrongKey: LocalizedError { var errorDescription: String? { "KLIPY did not accept the key." } }

    /// GIFs of KLIPY must not be stored, so nothing of this is written to the disk.
    private static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.urlCache = nil
        return URLSession(configuration: c)
    }()

    static func load(_ media: Media) async throws -> Data {
        guard media.isValid, let url = media.url.flatMap(URL.init(string:)) else { throw Problem("Not available") }
        let (data, response) = try await session.data(from: url)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw Problem("Not available") }
        return data
    }

    /// Without a query it returns what is popular right now.
    static func search(key: String, _ query: String, page: Int) async throws -> (gifs: [Gif], more: Bool) {
        let query = query.trimmingCharacters(in: .whitespaces)
        guard let safe = key.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              var c = URLComponents(string: "\(server)/\(safe)/gifs/\(query.isEmpty ? "trending" : "search")") else { throw WrongKey() }
        c.queryItems = (query.isEmpty ? [] : [URLQueryItem(name: "q", value: query)]) + [
            URLQueryItem(name: "page", value: "\(page)"), URLQueryItem(name: "per_page", value: "24"),
            URLQueryItem(name: "format_filter", value: "webp,gif"),
        ]
        c.percentEncodedQuery = c.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        guard let url = c.url else { throw WrongKey() }
        let (data, response): (Data, URLResponse)
        do { (data, response) = try await session.data(from: url) } catch let error as URLError where error.code != .cancelled {
            throw Problem("KLIPY could not be reached.")
        }
        switch (response as? HTTPURLResponse)?.statusCode ?? 0 {
        case 200: break
        case 401, 403, 404: throw WrongKey()
        case 429: throw Problem("Too many searches for this key. Try again later.")
        default: throw Problem("KLIPY could not be reached.")
        }
        guard let answer = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let part = answer["data"] as? [String: Any], let list = part["data"] as? [[String: Any]]
        else { throw Problem("KLIPY could not be reached.") }
        let gifs = list.compactMap { item -> Gif? in
            guard let file = item["file"] as? [String: Any] else { return nil } // for example an advertisement
            func pick(_ sizes: String...) -> Media? {
                for size in sizes {
                    for format in ["webp", "gif"] {
                        guard let f = (file[size] as? [String: Any])?[format] as? [String: Any], let url = f["url"] as? String,
                              let w = f["width"] as? Int, let h = f["height"] as? Int else { continue }
                        let media = Media(url: url, w: w, h: h, gif: true)
                        if media.isValid { return media }
                    }
                }
                return nil
            }
            guard let small = pick("sm", "xs", "md"), let large = pick("md", "hd", "sm") else { return nil }
            return Gif(title: item["title"] as? String ?? "", small: small, large: large)
        }
        return (gifs, part["has_next"] as? Bool ?? (list.count >= 24))
    }
}
