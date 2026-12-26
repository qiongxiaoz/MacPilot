import Darwin
import Foundation

/// Only the Mac folder picker adds grants. They live in memory for this launch.
struct CodexProjects {
    enum Issue { case invalid, duplicate, full }

    private struct Grant: Encodable {
        let path: String
        let device: UInt64
        let inode: UInt64
        let identity: NSObjectProtocol

        // The helper compares these fields to Python's stat() before accepting a grant.
        enum CodingKeys: String, CodingKey { case path, device, inode }

        var nameKey: String {
            URL(fileURLWithPath:path, isDirectory:true).lastPathComponent
                .precomposedStringWithCanonicalMapping.folding(options:.caseInsensitive, locale:nil)
        }

        init?(_ folder: URL) {
            // Match the Python host's canonical path, including /private.
            guard folder.isFileURL, let resolved=realpath(folder.path,nil) else { return nil }
            defer { free(resolved) }
            guard let path=String(validatingCString:resolved) else { return nil }
            let url=URL(fileURLWithPath:path,isDirectory:true)
            let files=FileManager.default
            let name=url.lastPathComponent
            var info=Darwin.stat()
            guard path != "/",
                  !name.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,
                  !name.contains("\\"), name.rangeOfCharacter(from:.newlines) == nil,
                  name.range(of:#"\p{C}"#,options:.regularExpression) == nil,
                  let values=try? url.resourceValues(forKeys:[.isDirectoryKey,.isVolumeKey,.fileResourceIdentifierKey]),
                  let folderID=values.fileResourceIdentifier,
                  let homeID=try? files.homeDirectoryForCurrentUser.resourceValues(forKeys:[.fileResourceIdentifierKey]).fileResourceIdentifier,
                  !folderID.isEqual(homeID),
                  values.isDirectory == true, values.isVolume != true,
                  files.isReadableFile(atPath:path), files.isWritableFile(atPath:path),
                  files.isExecutableFile(atPath:path),
                  Darwin.lstat(resolved,&info) == 0, (info.st_mode & S_IFMT) == S_IFDIR,
                  let device=UInt64(exactly:info.st_dev)
            else { return nil }
            self.path=path
            self.identity=folderID
            self.device=device
            self.inode=info.st_ino
        }

        var valid: Bool {
            guard let current=Grant(URL(fileURLWithPath:path,isDirectory:true)) else { return false }
            return path.utf8.elementsEqual(current.path.utf8) && identity.isEqual(current.identity)
                && device == current.device && inode == current.inode
        }
    }

    private var grants=[Grant]()
    var paths: [String] { grants.map(\.path) }

    mutating func add(_ folder: URL) -> Issue? {
        guard grants.count < 64 else { return .full }
        guard let grant=Grant(folder) else { return .invalid }
        let key=grant.nameKey
        guard !grants.contains(where:{ $0.nameKey == key }) else { return .duplicate }
        grants.append(grant)
        return nil
    }

    mutating func revoke(_ path: String) {
        grants.removeAll { $0.path == path }
    }

    /// Drop missing or replaced folders without granting their replacements.
    mutating func command() throws -> String {
        grants.removeAll { !$0.valid }
        let data=try JSONEncoder().encode(["codexProjects":grants])
        return String(decoding:data,as:UTF8.self)
    }
}
