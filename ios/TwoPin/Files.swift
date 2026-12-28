import CryptoKit
import Photos
import UIKit

/// Photos and GIFs of the chat, in the app's private storage.
enum Files {
    private static let folder = URL.applicationSupportDirectory.appending(path: "media")

    static func of(_ id: String) -> URL { folder.appending(path: id) }
    static func has(_ id: String) -> Bool { FileManager.default.fileExists(atPath: of(id).path) }
    static func delete(_ id: String) { try? FileManager.default.removeItem(at: of(id)) }

    /// Complete or not at all. Encrypted by iOS and left out of backups.
    static func write(_ id: String, _ data: Data) throws {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var target = folder
        try? target.setResourceValues(values)
        try data.write(to: of(id), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    static func keepOnly(_ ids: Set<String>) {
        for name in (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? [] where !ids.contains(name) { delete(name) }
    }

    /// Makes a photo from the library ready to be sent. It is scaled down and written anew, which leaves out
    /// where and when it was taken. GIFs stay as they are.
    static func prepare(_ data: Data) throws -> Media {
        if data.starts(with: Data("GIF8".utf8)) {
            guard data.count <= Sealed.maxFile else { throw Problem("This GIF is too large. The limit is 8 MB.") }
            guard let first = thumbnail(data, 4096) else { throw unreadable }
            return try store(data, first.size, gif: true)
        }
        guard let image = thumbnail(data, 2048) else { throw unreadable }
        return try store(jpeg(image, image.size), image.size, gif: false)
    }

    /// The middle of the photo as a small square.
    static func prepareFace(_ data: Data) throws -> Media {
        guard let image = thumbnail(data, 1024) else { throw unreadable }
        let side = CGSize(width: 256, height: 256)
        return try store(jpeg(image, side), side, gif: false)
    }

    /// Decodes only as much as needed, already turned the right way up.
    static func thumbnail(_ data: Data, _ side: Int) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                  kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                  kCGImageSourceShouldCacheImmediately: true, kCGImageSourceThumbnailMaxPixelSize: side,
              ] as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }

    private static let unreadable = Problem("This photo cannot be opened.")

    /// Fills the size and crops what sticks out. JPEG has no transparency, so the ground is white.
    private static func jpeg(_ image: UIImage, _ size: CGSize) -> Data {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        format.preferredRange = .standard
        return UIGraphicsImageRenderer(size: size, format: format).jpegData(withCompressionQuality: 0.85) { context in
            UIColor.white.setFill()
            context.fill(CGRect(origin: .zero, size: size))
            let scale = max(size.width / image.size.width, size.height / image.size.height)
            let full = CGSize(width: image.size.width * scale, height: image.size.height * scale)
            image.draw(in: CGRect(
                x: (size.width - full.width) / 2, y: (size.height - full.height) / 2, width: full.width, height: full.height
            ))
        }
    }

    private static func store(_ data: Data, _ size: CGSize, gif: Bool) throws -> Media {
        guard data.count <= Sealed.maxFile else { throw Problem("This photo is too large.") }
        let key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let media = Media(id: Keys.newID(), key: key.base64EncodedString(), url: nil, w: Int(size.width), h: Int(size.height), gif: gif)
        try write(media.id!, data)
        return media
    }

    /// Adds a photo to the phone's library.
    static func saveToAlbum(_ media: Media) async throws {
        guard let id = media.id else { return }
        guard await PHPhotoLibrary.requestAuthorization(for: .addOnly) == .authorized else {
            throw Problem("Allow TwoPin to add photos in Settings.")
        }
        let data = try Data(contentsOf: of(id))
        try await PHPhotoLibrary.shared().performChanges {
            PHAssetCreationRequest.forAsset().addResource(with: .photo, data: data, options: nil)
        }
    }
}
